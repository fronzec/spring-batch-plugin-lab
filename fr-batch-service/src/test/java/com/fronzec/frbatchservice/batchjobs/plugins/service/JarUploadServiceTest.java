/* 2024-2026 */
package com.fronzec.frbatchservice.batchjobs.plugins.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fronzec.frbatchservice.batchjobs.plugins.audit.AuditService;
import com.fronzec.frbatchservice.batchjobs.plugins.entity.JobDefinitionEntity;
import com.fronzec.frbatchservice.batchjobs.plugins.metrics.PluginMetrics;
import com.fronzec.frbatchservice.batchjobs.plugins.repository.JobDefinitionRepository;
import com.fronzec.frbatchservice.batchjobs.plugins.util.ChecksumUtil;
import com.fronzec.frbatchservice.config.AutoApproveConfig;
import com.fronzec.frbatchservice.web.dto.JarUploadResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

/** Verifies the upload pipeline of {@link JarUploadService}. */
@ExtendWith(MockitoExtension.class)
@DisplayName("JarUploadService")
class JarUploadServiceTest {

    @Mock
    private JobDefinitionRepository jobDefinitionRepository;

    @Mock
    private JarSignatureVerifier jarSignatureVerifier;

    @Mock
    private AuditService auditService;

    @Mock
    private PluginMetrics pluginMetrics;

    @TempDir
    private Path jarDir;

    private JarUploadService service;

    @BeforeEach
    void setUp() {
        service = new JarUploadService(
                jobDefinitionRepository,
                Optional.<AutoApproveConfig>empty(),
                jarSignatureVerifier,
                auditService,
                pluginMetrics,
                "permissive",
                jarDir.toString());
    }

    @Test
    @DisplayName("computes the persisted checksum from the stored file, never from the multipart stream")
    void uploadJar_checksumIsComputedFromStoredFile_notMultipartStream() throws IOException {
        byte[] jarBytes = minimalJar();
        MockMultipartFile file =
                new MockMultipartFile("file", "test-job-1.0.0.jar", "application/java-archive", jarBytes);

        when(jobDefinitionRepository.findByJobName("test-job")).thenReturn(Optional.empty());
        when(jarSignatureVerifier.verify(any())).thenReturn(new SignatureResult(true, null, List.of()));
        when(jobDefinitionRepository.save(any(JobDefinitionEntity.class))).thenAnswer(invocation -> {
            JobDefinitionEntity saved = invocation.getArgument(0);
            saved.setId(1L);
            return saved;
        });

        JarUploadResponse response;
        Path storedPath;
        try (MockedStatic<ChecksumUtil> checksum = mockStatic(ChecksumUtil.class)) {
            // Stub only the Path overload: the digest the service stores must come from
            // the persisted file. The multipart overload is left unstubbed so that a
            // regression to hashing the stream would surface a null checksum AND trip
            // the never() verification below.
            checksum.when(() -> ChecksumUtil.computeSha256(any(Path.class))).thenReturn("disk-digest");

            response = service.uploadJar(file, "test-job", "1.0.0", "com.example.MyPlugin");

            ArgumentCaptor<JobDefinitionEntity> captor = ArgumentCaptor.forClass(JobDefinitionEntity.class);
            verify(jobDefinitionRepository).save(captor.capture());
            storedPath = Path.of(captor.getValue().getJarFilePath());
            assertThat(captor.getValue().getJarChecksum())
                    .as("persisted checksum must be the digest of the stored file")
                    .isEqualTo("disk-digest");

            // The checksum was read from the persisted file, not from the upload stream.
            checksum.verify(() -> ChecksumUtil.computeSha256(storedPath));
            checksum.verify(() -> ChecksumUtil.computeSha256(any(MultipartFile.class)), never());
        }

        assertThat(storedPath)
                .as("JAR should be written to disk before hashing")
                .exists();
        assertThat(Files.readAllBytes(storedPath))
                .as("stored bytes should match the upload")
                .containsExactly(jarBytes);
        assertThat(response.jarChecksum())
                .as("response must expose the same checksum")
                .isEqualTo("disk-digest");
    }

    // ─── upload JAR storage ────────────────────────────────────────────────────

    @Test
    @DisplayName("stores an upload under a unique name without overwriting an existing file")
    void uploadJar_storesUniqueFileWithoutOverwritingExistingJar() throws IOException {
        Path existing = jarDir.resolve("test-job-1.0.0.jar");
        Files.write(existing, "existing".getBytes());
        byte[] jarBytes = minimalJar();
        when(jobDefinitionRepository.findByJobName("test-job")).thenReturn(Optional.empty());
        when(jarSignatureVerifier.verify(any())).thenReturn(new SignatureResult(true, null, List.of()));
        when(jobDefinitionRepository.save(any(JobDefinitionEntity.class))).thenAnswer(invocation -> {
            JobDefinitionEntity saved = invocation.getArgument(0);
            saved.setId(1L);
            return saved;
        });

        JarUploadResponse response =
                service.uploadJar(replacementFile(jarBytes), "test-job", "1.0.0", "com.example.MyPlugin");

        assertThat(response.jarFileName()).matches("test-job-1\\.0\\.0-[0-9a-f]{8}\\.jar");
        assertThat(Files.readAllBytes(jarDir.resolve(response.jarFileName()))).containsExactly(jarBytes);
        assertThat(Files.readAllBytes(existing))
                .as("existing JAR must be untouched")
                .containsExactly("existing".getBytes());
    }

    @Test
    @DisplayName("keeps the winner's JAR and leaves no file when the unique key rejects a duplicate")
    void uploadJar_duplicateRejectedByUniqueKey_keepsOtherJarAndLeavesNoOwnFile() throws IOException {
        // The concurrent upload that won the race already stored its JAR and inserted its row.
        Path winnerJar = jarDir.resolve("test-job-1.0.0.jar");
        Files.write(winnerJar, "winner".getBytes());
        when(jobDefinitionRepository.findByJobName("test-job")).thenReturn(Optional.empty());
        when(jarSignatureVerifier.verify(any())).thenReturn(new SignatureResult(true, null, List.of()));
        when(jobDefinitionRepository.save(any(JobDefinitionEntity.class)))
                .thenThrow(new DataIntegrityViolationException("uk_job_name"));

        assertThrows(
                DuplicateJobDefinitionException.class,
                () -> service.uploadJar(replacementFile(minimalJar()), "test-job", "1.0.0", "com.example.MyPlugin"));

        assertThat(Files.readAllBytes(winnerJar))
                .as("the winner's JAR must be untouched")
                .containsExactly("winner".getBytes());
        assertThat(filesIn(jarDir))
                .as("the losing upload must leave no file of its own")
                .isOne();
    }

    @Test
    @DisplayName("keeps the stored upload when saving the definition fails with an unknown outcome")
    void uploadJar_saveFailsWithUnknownOutcome_keepsStoredFile() throws IOException {
        byte[] jarBytes = minimalJar();
        when(jobDefinitionRepository.findByJobName("test-job")).thenReturn(Optional.empty());
        when(jarSignatureVerifier.verify(any())).thenReturn(new SignatureResult(true, null, List.of()));
        // The row may have committed before the connection failure surfaced.
        when(jobDefinitionRepository.save(any(JobDefinitionEntity.class)))
                .thenThrow(new DataAccessResourceFailureException("connection lost"));

        assertThrows(
                DataAccessResourceFailureException.class,
                () -> service.uploadJar(replacementFile(jarBytes), "test-job", "1.0.0", "com.example.MyPlugin"));

        try (Stream<Path> files = Files.list(jarDir)) {
            List<Path> stored = files.toList();
            assertThat(stored)
                    .as("the JAR a committed definition may reference must be kept")
                    .hasSize(1);
            assertThat(Files.readAllBytes(stored.get(0))).containsExactly(jarBytes);
        }
    }

    @Test
    @DisplayName("two concurrent uploads of the same job keep the winner's JAR intact")
    void uploadJar_concurrentDuplicate_neverOverwritesWinnersJar() throws Exception {
        for (int i = 0; i < 20; i++) {
            Path dir = Files.createDirectory(jarDir.resolve("race" + i));
            JobDefinitionRepository repository = mock(JobDefinitionRepository.class);
            JarSignatureVerifier verifier = mock(JarSignatureVerifier.class);
            CyclicBarrier bothPassedDuplicateCheck = new CyclicBarrier(2);
            CountDownLatch bothStored = new CountDownLatch(2);
            when(repository.findByJobName("test-job")).thenAnswer(invocation -> {
                bothPassedDuplicateCheck.await(5, TimeUnit.SECONDS);
                return Optional.empty();
            });
            when(verifier.verify(any())).thenAnswer(invocation -> {
                bothStored.countDown();
                return new SignatureResult(true, null, List.of());
            });
            AtomicBoolean first = new AtomicBoolean(true);
            AtomicReference<JobDefinitionEntity> winner = new AtomicReference<>();
            when(repository.save(any(JobDefinitionEntity.class))).thenAnswer(invocation -> {
                JobDefinitionEntity entity = invocation.getArgument(0);
                if (!first.compareAndSet(true, false)) {
                    throw new DataIntegrityViolationException("uk_job_name");
                }
                // The loser has stored its file before the winner's insert commits.
                bothStored.await(5, TimeUnit.SECONDS);
                entity.setId(1L);
                winner.set(entity);
                return entity;
            });
            JarUploadService racing = new JarUploadService(
                    repository,
                    Optional.<AutoApproveConfig>empty(),
                    verifier,
                    auditService,
                    pluginMetrics,
                    "permissive",
                    dir.toString());

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<Future<JarUploadResponse>> uploads = new ArrayList<>();
                // Different bytes per upload; the mocked verifier never parses the second one.
                for (byte[] bytes : List.of(minimalJar(), "PK\3\4other".getBytes())) {
                    uploads.add(pool.submit(() ->
                            racing.uploadJar(replacementFile(bytes), "test-job", "1.0.0", "com.example.MyPlugin")));
                }
                int duplicates = 0;
                for (Future<JarUploadResponse> upload : uploads) {
                    try {
                        upload.get(10, TimeUnit.SECONDS);
                    } catch (ExecutionException e) {
                        assertThat(e.getCause()).isInstanceOf(DuplicateJobDefinitionException.class);
                        duplicates++;
                    }
                }
                assertThat(duplicates)
                        .as("exactly one upload must lose the race")
                        .isOne();
                Path winnerJar = Path.of(winner.get().getJarFilePath());
                assertThat(ChecksumUtil.computeSha256(winnerJar))
                        .as("the winner's JAR must hold its own bytes")
                        .isEqualTo(winner.get().getJarChecksum());
                assertThat(filesIn(dir))
                        .as("the losing upload must leave no file of its own")
                        .isOne();
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    @DisplayName("deletes the stored upload when strict signature verification fails")
    void uploadJar_strictSignatureFailure_rejectsAndDeletesStoredFile() throws IOException {
        JarUploadService strictService = new JarUploadService(
                jobDefinitionRepository,
                Optional.<AutoApproveConfig>empty(),
                jarSignatureVerifier,
                auditService,
                pluginMetrics,
                "strict",
                jarDir.toString());
        when(jobDefinitionRepository.findByJobName("test-job")).thenReturn(Optional.empty());
        when(jarSignatureVerifier.verify(any())).thenReturn(new SignatureResult(false, null, List.of("unsigned")));

        assertThrows(
                InvalidJarException.class,
                () -> strictService.uploadJar(
                        replacementFile(minimalJar()), "test-job", "1.0.0", "com.example.MyPlugin"));

        assertThat(filesIn(jarDir)).as("a rejected upload must leave no file").isZero();
        verify(jobDefinitionRepository, never()).save(any());
    }

    // ─── replacement JAR storage ───────────────────────────────────────────────

    @Test
    @DisplayName("stores a replacement JAR under a unique name without overwriting the current file")
    void storeReplacementJar_storesUniqueFileWithoutOverwritingCurrentJar() throws IOException {
        Path currentJar = jarDir.resolve("test-job-1.0.0.jar");
        Files.write(currentJar, "current".getBytes());
        byte[] jarBytes = minimalJar();
        when(jarSignatureVerifier.verify(any())).thenReturn(new SignatureResult(true, null, List.of()));

        JarUploadService.StoredJar first =
                service.storeReplacementJar(replacementFile(jarBytes), "test-job", "1.0.0", "com.example.MyPlugin");
        JarUploadService.StoredJar second =
                service.storeReplacementJar(replacementFile(jarBytes), "test-job", "1.0.0", "com.example.MyPlugin");

        assertThat(first.path()).isNotEqualTo(currentJar);
        assertThat(second.path())
                .as("each replacement must get a unique file name")
                .isNotEqualTo(first.path());
        assertThat(first.path().getFileName().toString())
                .as(first.path().toString())
                .matches("test-job-1\\.0\\.0-[0-9a-f]{8}\\.jar");
        assertThat(first.path()).hasParentRaw(jarDir.toAbsolutePath().normalize());
        assertThat(Files.readAllBytes(first.path())).containsExactly(jarBytes);
        assertThat(Files.readAllBytes(currentJar))
                .as("current JAR must be untouched")
                .containsExactly("current".getBytes());
        assertThat(first.checksum()).isEqualTo(ChecksumUtil.computeSha256(first.path()));
        verifyNoInteractions(jobDefinitionRepository, auditService);
    }

    @Test
    @DisplayName("rejects a replacement JAR that does not contain the main class and stores nothing")
    void storeReplacementJar_missingMainClassEntry_rejectsAndLeavesNoFile() throws IOException {
        InvalidJarException ex = assertThrows(
                InvalidJarException.class,
                () -> service.storeReplacementJar(
                        replacementFile(minimalJar()), "test-job", "2.0.0", "com.example.Other"));

        assertThat(ex).hasMessageContaining("com.example.Other");
        assertThat(filesIn(jarDir)).isZero();
        verifyNoInteractions(jarSignatureVerifier);
    }

    @Test
    @DisplayName("rejects a replacement that is not a JAR before storing anything")
    void storeReplacementJar_notAJar_rejectsWithoutStoring() throws IOException {
        MockMultipartFile notAJar =
                new MockMultipartFile("file", "plugin.jar", "application/java-archive", "hello".getBytes());

        assertThrows(
                InvalidJarException.class,
                () -> service.storeReplacementJar(notAJar, "test-job", "2.0.0", "com.example.MyPlugin"));

        assertThat(filesIn(jarDir)).isZero();
        verifyNoInteractions(jarSignatureVerifier);
    }

    @Test
    @DisplayName("deletes the stored replacement when strict signature verification fails")
    void storeReplacementJar_strictSignatureFailure_rejectsAndDeletesStoredFile() throws IOException {
        JarUploadService strictService = new JarUploadService(
                jobDefinitionRepository,
                Optional.<AutoApproveConfig>empty(),
                jarSignatureVerifier,
                auditService,
                pluginMetrics,
                "strict",
                jarDir.toString());
        when(jarSignatureVerifier.verify(any())).thenReturn(new SignatureResult(false, null, List.of("unsigned")));

        InvalidJarException ex = assertThrows(
                InvalidJarException.class,
                () -> strictService.storeReplacementJar(
                        replacementFile(minimalJar()), "test-job", "2.0.0", "com.example.MyPlugin"));

        assertThat(ex).hasMessageContaining("strict");
        assertThat(filesIn(jarDir)).isZero();
    }

    // ─── auto-approval ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("auto-approves and re-saves a definition when auto-approval is configured")
    void autoApproveIfEnabled_withConfig_approvesAndSaves() {
        AutoApproveConfig autoApprove = mock(AutoApproveConfig.class);
        JarUploadService autoApproveService = new JarUploadService(
                jobDefinitionRepository,
                Optional.of(autoApprove),
                jarSignatureVerifier,
                auditService,
                pluginMetrics,
                "permissive",
                jarDir.toString());
        JobDefinitionEntity entity = new JobDefinitionEntity();

        assertThat(autoApproveService.autoApproveIfEnabled(entity)).isTrue();

        verify(autoApprove).approve(entity);
        verify(jobDefinitionRepository).save(entity);
    }

    @Test
    @DisplayName("leaves a definition untouched when auto-approval is not configured")
    void autoApproveIfEnabled_withoutConfig_returnsFalseWithoutSaving() {
        assertThat(service.autoApproveIfEnabled(new JobDefinitionEntity())).isFalse();

        verifyNoInteractions(jobDefinitionRepository);
    }

    @Test
    @DisplayName("deletes a partially written replacement JAR when the copy fails mid-stream")
    void storeReplacementJar_copyFailsMidStream_leavesNoPartialFile() throws IOException {
        byte[] jarBytes = minimalJar();
        MultipartFile failingFile = mock(MultipartFile.class);
        when(failingFile.getOriginalFilename()).thenReturn("plugin.jar");
        // Each stream yields the first bytes (enough for the header check) and then fails.
        when(failingFile.getInputStream()).thenAnswer(invocation -> failingAfter(jarBytes, 16));

        RuntimeException ex = assertThrows(
                RuntimeException.class,
                () -> service.storeReplacementJar(failingFile, "test-job", "2.0.0", "com.example.MyPlugin"));

        assertThat(ex).hasMessageContaining("Failed to store JAR");
        assertThat(filesIn(jarDir)).as("no partial replacement JAR may remain").isZero();
    }

    @Test
    @DisplayName("never deletes an existing file when the unique replacement name collides")
    void storeReplacementJar_nameCollision_keepsExistingFile() throws IOException {
        UUID fixed = UUID.fromString("abcdef12-0000-0000-0000-000000000000");
        Path existing = jarDir.resolve("test-job-2.0.0-abcdef12.jar");
        Files.write(existing, "someone-else".getBytes());

        try (MockedStatic<UUID> uuid = mockStatic(UUID.class)) {
            uuid.when(UUID::randomUUID).thenReturn(fixed);

            assertThrows(
                    RuntimeException.class,
                    () -> service.storeReplacementJar(
                            replacementFile(minimalJar()), "test-job", "2.0.0", "com.example.MyPlugin"));
        }

        assertThat(Files.readAllBytes(existing))
                .as("a colliding file that this call did not write must be kept")
                .containsExactly("someone-else".getBytes());
    }

    /** Returns a stream that yields the first {@code limit} bytes and then throws. */
    private static InputStream failingAfter(byte[] bytes, int limit) {
        return new InputStream() {
            private int position;

            @Override
            public int read() throws IOException {
                if (position >= limit) {
                    throw new IOException("simulated stream failure");
                }
                return position < bytes.length ? bytes[position++] & 0xFF : -1;
            }
        };
    }

    private static MockMultipartFile replacementFile(byte[] jarBytes) {
        return new MockMultipartFile("file", "plugin.jar", "application/java-archive", jarBytes);
    }

    private static long filesIn(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.count();
        }
    }

    /** Builds a minimal valid (unsigned) JAR with a manifest and one entry. */
    private static byte[] minimalJar() throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (JarOutputStream jar = new JarOutputStream(out, manifest)) {
            jar.putNextEntry(new ZipEntry("com/example/MyPlugin.class"));
            jar.write("stub".getBytes());
            jar.closeEntry();
        }
        return out.toByteArray();
    }
}
