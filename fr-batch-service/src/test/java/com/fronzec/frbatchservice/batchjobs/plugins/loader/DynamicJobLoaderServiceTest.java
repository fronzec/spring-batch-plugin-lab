/* 2024-2026 */
package com.fronzec.frbatchservice.batchjobs.plugins.loader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

import com.fronzec.api.BatchJobPlugin;
import com.fronzec.api.JobMetadata;
import com.fronzec.frbatchservice.batchjobs.plugins.PluginRegistrationException;
import com.fronzec.frbatchservice.batchjobs.plugins.PluginRegistryService;
import com.fronzec.frbatchservice.batchjobs.plugins.audit.AuditEvent;
import com.fronzec.frbatchservice.batchjobs.plugins.audit.AuditEventType;
import com.fronzec.frbatchservice.batchjobs.plugins.audit.AuditService;
import com.fronzec.frbatchservice.batchjobs.plugins.entity.JobDefinitionEntity;
import com.fronzec.frbatchservice.batchjobs.plugins.metrics.PluginMetrics;
import com.fronzec.frbatchservice.batchjobs.plugins.repository.JobDefinitionRepository;
import com.fronzec.frbatchservice.batchjobs.plugins.repository.JobExecutionAuditRepository;
import com.fronzec.frbatchservice.batchjobs.plugins.repository.JobParameterTemplateRepository;
import com.fronzec.frbatchservice.batchjobs.plugins.service.InvalidJarException;
import com.fronzec.frbatchservice.batchjobs.plugins.service.JarUploadService;
import com.fronzec.frbatchservice.batchjobs.plugins.util.ChecksumUtil;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;

@ExtendWith(MockitoExtension.class)
class DynamicJobLoaderServiceTest {

    @Mock
    private JobDefinitionRepository jobDefinitionRepository;

    @Mock
    private PluginRegistryService pluginRegistryService;

    @Mock
    private ApplicationContext applicationContext;

    @Mock
    private JobRepository jobRepository;

    @Mock
    private PlatformTransactionManager transactionManager;

    @Mock
    private AuditService auditService;

    @Mock
    private PluginMetrics pluginMetrics;

    @Mock
    private JobParameterTemplateRepository jobParameterTemplateRepository;

    @Mock
    private JobExecutionAuditRepository jobExecutionAuditRepository;

    @Mock
    private JarUploadService jarUploadService;

    @InjectMocks
    private DynamicJobLoaderService service;

    private Path tempDir;
    private String validJarPath;
    private String validJarChecksum;

    // ── Setup / teardown ──────────────────────────────────────────────────────

    @BeforeEach
    void setUp() throws Exception {
        tempDir = Files.createTempDirectory("loader-service-test-");
        // Create a real (empty) file so JAR existence validation passes
        Path jarFile = tempDir.resolve("test-plugin.jar");
        Files.createFile(jarFile);
        validJarPath = jarFile.toString();
        validJarChecksum = ChecksumUtil.computeSha256(jarFile);
    }

    @AfterEach
    void tearDown() {
        if (tempDir != null) {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // best-effort cleanup
                    }
                });
            } catch (IOException ignored) {
                // best-effort cleanup
            }
        }
    }

    // ── Helper: entity stub ───────────────────────────────────────────────────

    private JobDefinitionEntity createEntity(long id, String jobName, boolean enabled, String loadStatus) {
        JobDefinitionEntity entity = new JobDefinitionEntity();
        entity.setId(id);
        entity.setJobName(jobName);
        entity.setJarFilePath(validJarPath);
        entity.setJarChecksum(validJarChecksum);
        entity.setMainClassName("com.test.TestPlugin");
        entity.setEnabled(enabled);
        entity.setLoadStatus(loadStatus);
        entity.setApprovalStatus("APPROVED");
        return entity;
    }

    /** Reads the reference-counted lifecycle holder map for white-box assertions. */
    @SuppressWarnings("unchecked")
    private static Map<Long, ?> lifecycleLocksOf(DynamicJobLoaderService target) throws Exception {
        var field = DynamicJobLoaderService.class.getDeclaredField("lifecycleLocks");
        field.setAccessible(true);
        return (Map<Long, ?>) field.get(target);
    }

    @SuppressWarnings("unchecked")
    private static Map<Long, DynamicJobClassLoader> classLoadersOf(DynamicJobLoaderService target) throws Exception {
        var field = DynamicJobLoaderService.class.getDeclaredField("classLoaders");
        field.setAccessible(true);
        return (Map<Long, DynamicJobClassLoader>) field.get(target);
    }

    // ── Successful load ───────────────────────────────────────────────────────

    @Test
    void loadJob_validPlugin_registersAndReturnsLoaded() throws Exception {
        JobDefinitionEntity entity = createEntity(1L, "test-job", true, null);

        when(jobDefinitionRepository.findById(1L)).thenReturn(Optional.of(entity));
        doNothing().when(pluginRegistryService).registerDynamicPlugin(any(BatchJobPlugin.class));

        try (MockedConstruction<DynamicJobClassLoader> mocked =
                mockConstruction(DynamicJobClassLoader.class, (mock, ctx) -> {
                    when(mock.loadClass("com.test.TestPlugin")).thenAnswer(inv -> TestBatchJobPlugin.class);
                })) {

            LoadResult result = service.loadJob(1L);

            assertThat(result.jobName()).isEqualTo("test-job");
            assertThat(result.status()).isEqualTo(LoadResult.LOADED);
            assertThat(result.message()).contains("Successfully loaded");
            assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.LOADED);
            assertThat(entity.getLoadError()).isNull();

            verify(pluginRegistryService).registerDynamicPlugin(any(BatchJobPlugin.class));
        }
    }

    // ── Load failures ─────────────────────────────────────────────────────────

    @Test
    void loadJob_missingJarFile_setsFailed() {
        JobDefinitionEntity entity = createEntity(2L, "missing-jar-job", true, null);
        entity.setJarFilePath("/nonexistent/path.jar");

        when(jobDefinitionRepository.findById(2L)).thenReturn(Optional.of(entity));

        JobLoadException ex = assertThrows(JobLoadException.class, () -> service.loadJob(2L));
        assertThat(ex).hasMessageContaining("JAR file not found");
        assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.FAILED);
        assertThat(entity.getLoadError()).isNotNull();
    }

    @Test
    void loadJob_checksumMismatch_setsFailed() {
        JobDefinitionEntity entity = createEntity(18L, "tampered-job", true, null);
        // Use a known-wrong checksum — the actual file on disk will have a different hash
        entity.setJarChecksum("0000000000000000000000000000000000000000000000000000000000000000");

        when(jobDefinitionRepository.findById(18L)).thenReturn(Optional.of(entity));

        JobLoadException ex = assertThrows(JobLoadException.class, () -> service.loadJob(18L));
        assertThat(ex).hasMessageContaining("Checksum mismatch");
        assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.FAILED);
        assertThat(entity.getLoadError()).isNotNull();
        assertThat(entity.getLoadError()).contains("Checksum mismatch");
    }

    @Test
    void loadJob_classNotImplementingBatchJobPlugin_setsFailed() throws Exception {
        JobDefinitionEntity entity = createEntity(3L, "bad-plugin-job", true, null);

        when(jobDefinitionRepository.findById(3L)).thenReturn(Optional.of(entity));

        try (MockedConstruction<DynamicJobClassLoader> mocked =
                mockConstruction(DynamicJobClassLoader.class, (mock, ctx) -> {
                    when(mock.loadClass("com.test.TestPlugin")).thenAnswer(inv -> String.class);
                })) {

            JobLoadException ex = assertThrows(JobLoadException.class, () -> service.loadJob(3L));
            assertThat(ex).hasMessageContaining("does not implement BatchJobPlugin");
            assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.FAILED);
            assertThat(entity.getLoadError()).isNotNull();
        }
    }

    @Test
    void loadJob_nameMismatch_setsFailed() throws Exception {
        JobDefinitionEntity entity = createEntity(4L, "other-name", true, null);

        when(jobDefinitionRepository.findById(4L)).thenReturn(Optional.of(entity));

        try (MockedConstruction<DynamicJobClassLoader> mocked =
                mockConstruction(DynamicJobClassLoader.class, (mock, ctx) -> {
                    when(mock.loadClass("com.test.TestPlugin")).thenAnswer(inv -> TestBatchJobPlugin.class);
                })) {

            JobLoadException ex = assertThrows(JobLoadException.class, () -> service.loadJob(4L));
            assertThat(ex).hasMessageContaining("declares jobName=");
            assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.FAILED);
        }
    }

    @Test
    void loadJob_classNotFound_setsFailed() throws Exception {
        JobDefinitionEntity entity = createEntity(5L, "bad-class-job", true, null);

        when(jobDefinitionRepository.findById(5L)).thenReturn(Optional.of(entity));

        try (MockedConstruction<DynamicJobClassLoader> mocked =
                mockConstruction(DynamicJobClassLoader.class, (mock, ctx) -> {
                    when(mock.loadClass("com.test.TestPlugin"))
                            .thenThrow(new ClassNotFoundException("com.test.TestPlugin"));
                })) {

            JobLoadException ex = assertThrows(JobLoadException.class, () -> service.loadJob(5L));
            assertThat(ex).hasMessageContaining("Failed to load job");
            assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.FAILED);
            assertThat(entity.getLoadError()).isNotNull();
        }
    }

    @Test
    void loadJob_configureJobFails_setsFailed() throws Exception {
        JobDefinitionEntity entity = createEntity(17L, "test-job", true, null);

        when(jobDefinitionRepository.findById(17L)).thenReturn(Optional.of(entity));
        doThrow(new PluginRegistrationException("configureJob failed"))
                .when(pluginRegistryService)
                .registerDynamicPlugin(any(BatchJobPlugin.class));

        try (MockedConstruction<DynamicJobClassLoader> mocked =
                mockConstruction(DynamicJobClassLoader.class, (mock, ctx) -> {
                    when(mock.loadClass("com.test.TestPlugin")).thenAnswer(inv -> TestBatchJobPlugin.class);
                })) {

            JobLoadException ex = assertThrows(JobLoadException.class, () -> service.loadJob(17L));
            assertThat(ex).hasMessageContaining("configureJob failed");
            assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.FAILED);
            assertThat(entity.getLoadError()).isNotNull();
        }
    }

    @Test
    void loadJob_lateFailureAfterRegistration_unregistersBeforeClassLoaderCleanup() throws Exception {
        JobDefinitionEntity entity = createEntity(19L, "test-job", true, null);
        RuntimeException loadFailure = new RuntimeException("persisting LOADED failed");

        when(jobDefinitionRepository.findById(19L)).thenReturn(Optional.of(entity));
        when(jobDefinitionRepository.save(entity)).thenAnswer(invocation -> {
            if (LoadResult.LOADED.equals(entity.getLoadStatus())) {
                throw loadFailure;
            }
            return entity;
        });

        try (MockedConstruction<DynamicJobClassLoader> mocked = mockConstruction(
                DynamicJobClassLoader.class,
                (mock, ctx) ->
                        when(mock.loadClass("com.test.TestPlugin")).thenAnswer(inv -> TestBatchJobPlugin.class))) {
            JobLoadException thrown = assertThrows(JobLoadException.class, () -> service.loadJob(19L));
            DynamicJobClassLoader candidate = mocked.constructed().getFirst();
            InOrder rollbackOrder = inOrder(pluginRegistryService, candidate);

            assertThat(thrown.getCause()).isSameAs(loadFailure);
            rollbackOrder.verify(pluginRegistryService).unregisterDynamicPlugin("test-job");
            rollbackOrder.verify(candidate).cleanup();
            assertThat(classLoadersOf(service)).doesNotContainKey(19L);
        }
    }

    @Test
    void loadJob_rollbackUnregisterFails_retainsClassLoaderOwnership() throws Exception {
        JobDefinitionEntity entity = createEntity(20L, "test-job", true, null);
        RuntimeException loadFailure = new RuntimeException("persisting LOADED failed");
        RuntimeException rollbackFailure = new RuntimeException("unregister failed");

        when(jobDefinitionRepository.findById(20L)).thenReturn(Optional.of(entity));
        when(jobDefinitionRepository.save(entity)).thenAnswer(invocation -> {
            if (LoadResult.LOADED.equals(entity.getLoadStatus())) {
                throw loadFailure;
            }
            return entity;
        });
        doThrow(rollbackFailure).when(pluginRegistryService).unregisterDynamicPlugin("test-job");

        try (MockedConstruction<DynamicJobClassLoader> mocked = mockConstruction(
                DynamicJobClassLoader.class,
                (mock, ctx) ->
                        when(mock.loadClass("com.test.TestPlugin")).thenAnswer(inv -> TestBatchJobPlugin.class))) {
            JobLoadException thrown = assertThrows(JobLoadException.class, () -> service.loadJob(20L));
            DynamicJobClassLoader candidate = mocked.constructed().getFirst();

            assertThat(thrown.getCause()).isSameAs(loadFailure);
            assertThat(loadFailure.getSuppressed()[0]).isSameAs(rollbackFailure);
            assertThat(classLoadersOf(service).get(20L)).isSameAs(candidate);
            verify(candidate, never()).cleanup();
        }
    }

    // ── Initial LOADING persistence failures ──────────────────────────────────

    @Test
    void loadJob_initialLoadingSaveFails_marksFailedWithOriginalCause() throws Exception {
        JobDefinitionEntity entity = createEntity(21L, "test-job", true, null);
        RuntimeException initialFailure = new RuntimeException("persisting LOADING failed");

        when(jobDefinitionRepository.findById(21L)).thenReturn(Optional.of(entity));
        when(jobDefinitionRepository.save(entity)).thenAnswer(invocation -> {
            if ("LOADING".equals(entity.getLoadStatus())) {
                throw initialFailure;
            }
            return entity;
        });

        try (MockedConstruction<DynamicJobClassLoader> mocked = mockConstruction(DynamicJobClassLoader.class)) {
            JobLoadException thrown = assertThrows(JobLoadException.class, () -> service.loadJob(21L));

            assertThat(thrown.getCause()).isSameAs(initialFailure);
            assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.FAILED);
            assertThat(entity.getLoadError()).isEqualTo("persisting LOADING failed");
            assertThat(mocked.constructed()).as("no classloader may be created").isEmpty();
        }

        verify(pluginRegistryService, never()).registerDynamicPlugin(any());
        verify(auditService).logEvent(argThat(event -> AuditEvent.FAILURE.equals(event.outcome())));
        assertThat(classLoadersOf(service)).isEmpty();
        assertThat(lifecycleLocksOf(service))
                .as("lifecycle lock must be released")
                .isEmpty();
    }

    @Test
    void loadJob_initialAndFailedSavesFail_keepsOriginalCauseAndSuppressesSecond() {
        JobDefinitionEntity entity = createEntity(22L, "test-job", true, null);
        RuntimeException initialFailure = new RuntimeException("persisting LOADING failed");
        RuntimeException failedSaveFailure = new RuntimeException("persisting FAILED failed");

        when(jobDefinitionRepository.findById(22L)).thenReturn(Optional.of(entity));
        when(jobDefinitionRepository.save(entity)).thenThrow(initialFailure).thenThrow(failedSaveFailure);

        JobLoadException thrown = assertThrows(JobLoadException.class, () -> service.loadJob(22L));

        assertThat(thrown.getCause()).isSameAs(initialFailure);
        assertThat(initialFailure.getSuppressed()).containsExactly(new Throwable[] {failedSaveFailure});
        assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.FAILED);
    }

    @Test
    void loadJob_afterInitialLoadingSaveFailure_retrySucceeds() throws Exception {
        JobDefinitionEntity entity = createEntity(23L, "test-job", true, null);

        when(jobDefinitionRepository.findById(23L)).thenReturn(Optional.of(entity));
        when(jobDefinitionRepository.save(entity))
                .thenThrow(new RuntimeException("persisting LOADING failed"))
                .thenReturn(entity);

        try (MockedConstruction<DynamicJobClassLoader> mocked = mockConstruction(
                DynamicJobClassLoader.class,
                (mock, ctx) ->
                        when(mock.loadClass("com.test.TestPlugin")).thenAnswer(inv -> TestBatchJobPlugin.class))) {
            assertThrows(JobLoadException.class, () -> service.loadJob(23L));

            LoadResult result = service.loadJob(23L);

            assertThat(result.status()).isEqualTo(LoadResult.LOADED);
            assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.LOADED);
            assertThat(mocked.constructed()).hasSize(1);
            verify(pluginRegistryService, times(1)).registerDynamicPlugin(any());
        }
    }

    // ── Pre-condition validations ─────────────────────────────────────────────

    @Test
    void loadJob_definitionNotFound_throwsNoSuchElementException() {
        when(jobDefinitionRepository.findById(999L)).thenReturn(Optional.empty());

        assertThrows(NoSuchElementException.class, () -> service.loadJob(999L));
    }

    @Test
    void loadJob_nonexistentId_doesNotRetainLock() throws Exception {
        when(jobDefinitionRepository.findById(999L)).thenReturn(Optional.empty());

        assertThrows(NoSuchElementException.class, () -> service.loadJob(999L));

        assertThat(lifecycleLocksOf(service))
                .as("loadJob must not retain a per-definition lock for a nonexistent id")
                .isEmpty();
    }

    @Test
    void loadJob_disabledDefinition_throwsIllegalStateException() {
        JobDefinitionEntity entity = createEntity(6L, "disabled-job", false, null);

        when(jobDefinitionRepository.findById(6L)).thenReturn(Optional.of(entity));

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> service.loadJob(6L));
        assertThat(ex).hasMessageContaining("disabled");
    }

    @Test
    void loadJob_alreadyLoaded_throwsIllegalStateException() {
        // Persisted status is intentionally NOT LOADED: the guard must fire purely
        // because the job is in the live registry, proving it consults the registry
        // and not the DB column.
        JobDefinitionEntity entity = createEntity(7L, "already-loaded", true, LoadResult.UNLOADED);

        when(jobDefinitionRepository.findById(7L)).thenReturn(Optional.of(entity));
        when(pluginRegistryService.getRegisteredJobNames()).thenReturn(Set.of("already-loaded"));

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> service.loadJob(7L));
        assertThat(ex).hasMessageContaining("already loaded");
    }

    // ── Unload ────────────────────────────────────────────────────────────────

    @Test
    void unloadJob_success_releasesClassLoaderOwnershipAndUpdatesStatus() throws Exception {
        JobDefinitionEntity entity = createEntity(8L, "unloadable-job", true, LoadResult.LOADED);
        DynamicJobClassLoader classLoader = mock(DynamicJobClassLoader.class);
        classLoadersOf(service).put(8L, classLoader);

        when(jobDefinitionRepository.findById(8L)).thenReturn(Optional.of(entity));
        when(jobRepository.findRunningJobExecutions("unloadable-job")).thenReturn(Collections.emptySet());
        doNothing().when(pluginRegistryService).unregisterDynamicPlugin("unloadable-job");

        LoadResult result = service.unloadJob(8L, false);

        assertThat(result.jobName()).isEqualTo("unloadable-job");
        assertThat(result.status()).isEqualTo(LoadResult.UNLOADED);
        assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.UNLOADED);
        verify(pluginRegistryService).unregisterDynamicPlugin("unloadable-job");
        verify(classLoader).cleanup();
        assertThat(classLoadersOf(service)).doesNotContainKey(8L);
    }

    @Test
    void unloadJob_runningExecutions_notForced_throwsConflict() {
        JobDefinitionEntity entity = createEntity(9L, "running-job", true, LoadResult.LOADED);

        when(jobDefinitionRepository.findById(9L)).thenReturn(Optional.of(entity));
        when(jobRepository.findRunningJobExecutions("running-job")).thenReturn(Set.of(mock(JobExecution.class)));

        JobUnloadConflictException ex =
                assertThrows(JobUnloadConflictException.class, () -> service.unloadJob(9L, false));
        assertThat(ex).hasMessageContainingAll("running execution", "force=true");
        verify(pluginRegistryService, never()).unregisterDynamicPlugin(any());
    }

    @Test
    void unloadJob_runningExecutions_forced_succeeds() {
        JobDefinitionEntity entity = createEntity(10L, "force-unload-job", true, LoadResult.LOADED);

        when(jobDefinitionRepository.findById(10L)).thenReturn(Optional.of(entity));
        doNothing().when(pluginRegistryService).unregisterDynamicPlugin("force-unload-job");

        LoadResult result = service.unloadJob(10L, true);

        assertThat(result.status()).isEqualTo(LoadResult.UNLOADED);
        verify(pluginRegistryService).unregisterDynamicPlugin("force-unload-job");
    }

    @Test
    void unloadJob_definitionNotFound_throwsNoSuchElementException() {
        when(jobDefinitionRepository.findById(999L)).thenReturn(Optional.empty());

        assertThrows(NoSuchElementException.class, () -> service.unloadJob(999L, false));
    }

    // ── Delete ────────────────────────────────────────────────────────────────

    /** Returns the single {@code JOB_DELETED} audit event emitted by the service. */
    private AuditEvent singleDeletedAuditEvent() {
        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditService, atLeastOnce()).logEvent(captor.capture());
        List<AuditEvent> deleted = captor.getAllValues().stream()
                .filter(event -> event.type() == AuditEventType.JOB_DELETED)
                .toList();
        assertThat(deleted).hasSize(1);
        return deleted.get(0);
    }

    @Test
    void deleteJob_loadedPlugin_unloadsDeletesRowsInOneTransactionThenDeletesJar() throws Exception {
        JobDefinitionEntity entity = createEntity(40L, "delete-loaded-job", true, LoadResult.LOADED);
        DynamicJobClassLoader classLoader = mock(DynamicJobClassLoader.class);
        classLoadersOf(service).put(40L, classLoader);
        Path jar = Path.of(validJarPath);

        when(jobDefinitionRepository.findById(40L)).thenReturn(Optional.of(entity));
        when(jobExecutionAuditRepository.existsByJobDefinitionId(40L)).thenReturn(false);
        when(jobRepository.findRunningJobExecutions("delete-loaded-job")).thenReturn(Collections.emptySet());
        doAnswer(invocation -> {
                    assertThat(jar)
                            .as("JAR must still exist when the transaction commits")
                            .exists();
                    return null;
                })
                .when(transactionManager)
                .commit(any());

        service.deleteJob(40L);

        InOrder order = inOrder(
                pluginRegistryService, jobParameterTemplateRepository, jobDefinitionRepository, transactionManager);
        order.verify(pluginRegistryService).unregisterDynamicPlugin("delete-loaded-job");
        order.verify(jobParameterTemplateRepository).deleteByJobDefinitionId(40L);
        order.verify(jobDefinitionRepository).deleteById(40L);
        order.verify(transactionManager).commit(any());
        verify(classLoader).cleanup();
        assertThat(classLoadersOf(service)).doesNotContainKey(40L);
        assertThat(jar).as("JAR must be deleted after commit").doesNotExist();
        assertThat(lifecycleLocksOf(service)).isEmpty();

        AuditEvent deleted = singleDeletedAuditEvent();
        assertThat(deleted.outcome()).isEqualTo(AuditEvent.SUCCESS);
        assertThat(deleted.jobName()).isEqualTo("delete-loaded-job");
    }

    @Test
    void deleteJob_notLoadedDefinition_succeeds() {
        JobDefinitionEntity entity = createEntity(41L, "delete-unloaded-job", true, LoadResult.UNLOADED);

        when(jobDefinitionRepository.findById(41L)).thenReturn(Optional.of(entity));
        when(jobExecutionAuditRepository.existsByJobDefinitionId(41L)).thenReturn(false);
        when(jobRepository.findRunningJobExecutions("delete-unloaded-job")).thenReturn(Collections.emptySet());

        service.deleteJob(41L);

        verify(jobParameterTemplateRepository).deleteByJobDefinitionId(41L);
        verify(jobDefinitionRepository).deleteById(41L);
        assertThat(Path.of(validJarPath)).doesNotExist();
        assertThat(singleDeletedAuditEvent().outcome()).isEqualTo(AuditEvent.SUCCESS);
    }

    @Test
    void deleteJob_runningExecutions_throwsDeleteConflictAndDeletesNothing() throws Exception {
        JobDefinitionEntity entity = createEntity(42L, "delete-running-job", true, LoadResult.LOADED);
        DynamicJobClassLoader classLoader = mock(DynamicJobClassLoader.class);
        classLoadersOf(service).put(42L, classLoader);

        when(jobDefinitionRepository.findById(42L)).thenReturn(Optional.of(entity));
        when(jobExecutionAuditRepository.existsByJobDefinitionId(42L)).thenReturn(false);
        when(jobRepository.findRunningJobExecutions("delete-running-job")).thenReturn(Set.of(mock(JobExecution.class)));

        JobDeleteConflictException ex = assertThrows(JobDeleteConflictException.class, () -> service.deleteJob(42L));
        assertThat(ex).hasMessageContainingAll("running execution", "wait");
        assertThat(ex.getMessage()).doesNotContain("force");

        verify(pluginRegistryService, never()).unregisterDynamicPlugin(any());
        verify(classLoader, never()).cleanup();
        assertThat(classLoadersOf(service).get(42L)).isSameAs(classLoader);
        verifyNoInteractions(jobParameterTemplateRepository, transactionManager);
        verify(jobDefinitionRepository, never()).deleteById(any());
        assertThat(Path.of(validJarPath)).as("JAR must be kept on conflict").exists();

        AuditEvent deleted = singleDeletedAuditEvent();
        assertThat(deleted.outcome()).isEqualTo(AuditEvent.FAILURE);
        assertThat(deleted.details()).contains("id=42", "running execution");
    }

    @Test
    void deleteJob_executionHistory_throwsDeleteConflictBeforeUnload() throws Exception {
        JobDefinitionEntity entity = createEntity(48L, "delete-history-job", true, LoadResult.LOADED);
        DynamicJobClassLoader classLoader = mock(DynamicJobClassLoader.class);
        classLoadersOf(service).put(48L, classLoader);

        when(jobDefinitionRepository.findById(48L)).thenReturn(Optional.of(entity));
        when(jobExecutionAuditRepository.existsByJobDefinitionId(48L)).thenReturn(true);

        JobDeleteConflictException ex = assertThrows(JobDeleteConflictException.class, () -> service.deleteJob(48L));
        assertThat(ex).hasMessageContainingAll("execution history", "disable");

        verifyNoInteractions(pluginRegistryService, jobRepository, jobParameterTemplateRepository, transactionManager);
        verify(classLoader, never()).cleanup();
        assertThat(classLoadersOf(service).get(48L)).isSameAs(classLoader);
        verify(jobDefinitionRepository, never()).save(any());
        verify(jobDefinitionRepository, never()).deleteById(any());
        assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.LOADED);
        assertThat(Path.of(validJarPath))
                .as("JAR must be kept on a history conflict")
                .exists();
        assertThat(lifecycleLocksOf(service)).isEmpty();

        AuditEvent deleted = singleDeletedAuditEvent();
        assertThat(deleted.outcome()).isEqualTo(AuditEvent.FAILURE);
        assertThat(deleted.details()).contains("id=48", "execution history");
        verify(auditService, never()).logEvent(argThat(event -> event.type() == AuditEventType.JOB_UNLOADED));
    }

    @Test
    void deleteJob_missingJar_succeeds() {
        JobDefinitionEntity entity = createEntity(44L, "delete-missing-jar-job", true, null);
        String missingJar = tempDir.resolve("already-gone.jar").toString();
        entity.setJarFilePath(missingJar);

        when(jobDefinitionRepository.findById(44L)).thenReturn(Optional.of(entity));
        when(jobExecutionAuditRepository.existsByJobDefinitionId(44L)).thenReturn(false);

        service.deleteJob(44L);

        verify(jobDefinitionRepository).deleteById(44L);
        AuditEvent deleted = singleDeletedAuditEvent();
        assertThat(deleted.outcome()).isEqualTo(AuditEvent.SUCCESS);
        assertThat(deleted.details()).contains(missingJar);
    }

    @Test
    void deleteJob_jarDeleteFails_stillSucceedsAndNamesOrphanJarInAudit() throws Exception {
        // A non-empty directory cannot be removed by Files.deleteIfExists, which simulates an
        // I/O failure on the JAR path after the database transaction committed.
        Path undeletable = tempDir.resolve("undeletable.jar");
        Files.createDirectory(undeletable);
        Files.createFile(undeletable.resolve("blocker"));
        JobDefinitionEntity entity = createEntity(45L, "delete-orphan-job", true, null);
        entity.setJarFilePath(undeletable.toString());

        when(jobDefinitionRepository.findById(45L)).thenReturn(Optional.of(entity));
        when(jobExecutionAuditRepository.existsByJobDefinitionId(45L)).thenReturn(false);

        assertDoesNotThrow(() -> service.deleteJob(45L));

        verify(jobDefinitionRepository).deleteById(45L);
        assertThat(undeletable).exists();
        AuditEvent deleted = singleDeletedAuditEvent();
        assertThat(deleted.outcome()).isEqualTo(AuditEvent.SUCCESS);
        assertThat(deleted.details()).contains("orphan", undeletable.toString());
    }

    @Test
    void deleteJob_databaseDeleteFails_auditsFailureRollsBackAndKeepsJar() {
        JobDefinitionEntity entity = createEntity(46L, "delete-db-failure-job", true, null);
        DataIntegrityViolationException failure = new DataIntegrityViolationException("db down");

        when(jobDefinitionRepository.findById(46L)).thenReturn(Optional.of(entity));
        when(jobExecutionAuditRepository.existsByJobDefinitionId(46L)).thenReturn(false);
        doThrow(failure).when(jobDefinitionRepository).deleteById(46L);

        DataIntegrityViolationException thrown =
                assertThrows(DataIntegrityViolationException.class, () -> service.deleteJob(46L));

        assertThat(thrown).isSameAs(failure);
        verify(transactionManager).rollback(any());
        verify(transactionManager, never()).commit(any());
        assertThat(Path.of(validJarPath))
                .as("JAR must be kept when the DB delete fails")
                .exists();

        AuditEvent deleted = singleDeletedAuditEvent();
        assertThat(deleted.outcome()).isEqualTo(AuditEvent.FAILURE);
        assertThat(deleted.jobName()).isEqualTo("delete-db-failure-job");
        assertThat(deleted.details()).contains("id=46", "db down");
    }

    @Test
    void deleteJob_executionStartsDuringDelete_throwsDeleteConflictAndAuditsReason() throws Exception {
        JobDefinitionEntity entity = createEntity(49L, "delete-race-job", true, null);
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("fk_job_executions_audit_job_definition_id");

        when(jobDefinitionRepository.findById(49L)).thenReturn(Optional.of(entity));
        // No history at the guard; an execution on another instance writes it before the commit.
        when(jobExecutionAuditRepository.existsByJobDefinitionId(49L)).thenReturn(false, true);
        doThrow(failure).when(jobDefinitionRepository).deleteById(49L);

        JobDeleteConflictException thrown =
                assertThrows(JobDeleteConflictException.class, () -> service.deleteJob(49L));

        assertThat(thrown.getCause()).isSameAs(failure);
        assertThat(thrown).hasMessageContainingAll("execution history", "id=49", "POST /jobs/definitions/49/load");
        verify(transactionManager).rollback(any());
        verify(transactionManager, never()).commit(any());
        verify(pluginRegistryService).unregisterDynamicPlugin("delete-race-job");
        assertThat(Path.of(validJarPath))
                .as("JAR must be kept when the delete conflicts")
                .exists();
        assertThat(lifecycleLocksOf(service)).isEmpty();

        AuditEvent deleted = singleDeletedAuditEvent();
        assertThat(deleted.outcome()).isEqualTo(AuditEvent.FAILURE);
        assertThat(deleted.details())
                .contains("id=49", "gained execution history while it was being deleted", "The plugin was unloaded");
    }

    @Test
    void deleteJob_historyRecheckFails_rethrowsOriginalWithRecheckFailureSuppressed() {
        JobDefinitionEntity entity = createEntity(50L, "delete-recheck-fails-job", true, null);
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("fk_job_executions_audit_job_definition_id");
        RuntimeException readFailure = new RuntimeException("database unreachable");

        when(jobDefinitionRepository.findById(50L)).thenReturn(Optional.of(entity));
        when(jobExecutionAuditRepository.existsByJobDefinitionId(50L))
                .thenReturn(false)
                .thenThrow(readFailure);
        doThrow(failure).when(jobDefinitionRepository).deleteById(50L);

        DataIntegrityViolationException thrown =
                assertThrows(DataIntegrityViolationException.class, () -> service.deleteJob(50L));

        assertThat(thrown).isSameAs(failure);
        assertThat(List.of(thrown.getSuppressed())).contains(readFailure);
        assertThat(Path.of(validJarPath))
                .as("JAR must be kept when the DB delete fails")
                .exists();
        AuditEvent deleted = singleDeletedAuditEvent();
        assertThat(deleted.outcome()).isEqualTo(AuditEvent.FAILURE);
        assertThat(deleted.details()).contains("id=50");
    }

    @Test
    void deleteJob_nonexistentId_throwsNotFoundAndRetainsNoLock() throws Exception {
        when(jobDefinitionRepository.findById(999L)).thenReturn(Optional.empty());

        assertThrows(NoSuchElementException.class, () -> service.deleteJob(999L));

        assertThat(lifecycleLocksOf(service)).isEmpty();
        verify(jobDefinitionRepository, never()).deleteById(any());
        verifyNoInteractions(pluginRegistryService, jobParameterTemplateRepository);
    }

    @Test
    void deleteJob_holdsDefinitionLockThroughDatabaseDelete() throws Exception {
        JobDefinitionEntity entity = createEntity(47L, "delete-lock-job", true, LoadResult.LOADED);
        when(jobDefinitionRepository.findById(47L)).thenReturn(Optional.of(entity));
        when(jobExecutionAuditRepository.existsByJobDefinitionId(47L)).thenReturn(false);

        AtomicInteger unregisterCalls = new AtomicInteger();
        CountDownLatch secondUnregisterEntered = new CountDownLatch(1);
        doAnswer(invocation -> {
                    if (unregisterCalls.incrementAndGet() == 2) {
                        secondUnregisterEntered.countDown();
                    }
                    return null;
                })
                .when(pluginRegistryService)
                .unregisterDynamicPlugin("delete-lock-job");

        CountDownLatch dbDeleteEntered = new CountDownLatch(1);
        CountDownLatch releaseDbDelete = new CountDownLatch(1);
        doAnswer(invocation -> {
                    dbDeleteEntered.countDown();
                    assertThat(releaseDbDelete.await(5, TimeUnit.SECONDS)).isTrue();
                    return null;
                })
                .when(jobDefinitionRepository)
                .deleteById(47L);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> delete = pool.submit(() -> service.deleteJob(47L));
            assertThat(dbDeleteEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<?> concurrentUnload = pool.submit(() -> service.unloadJob(47L, true));
            assertThat(secondUnregisterEntered.await(250, TimeUnit.MILLISECONDS))
                    .as("Concurrent unload must not enter while delete owns the lifecycle lock")
                    .isFalse();

            releaseDbDelete.countDown();
            delete.get(5, TimeUnit.SECONDS);
            concurrentUnload.get(5, TimeUnit.SECONDS);
            assertThat(unregisterCalls.get()).isEqualTo(2);
            assertThat(lifecycleLocksOf(service)).isEmpty();
        } finally {
            releaseDbDelete.countDown();
            pool.shutdownNow();
        }
    }

    // ── Replace JAR ───────────────────────────────────────────────────────────

    private static final String NEW_VERSION = "2.0.0";
    private static final String NEW_MAIN_CLASS = "com.test.ReplacementPlugin";

    private final MockMultipartFile replacementUpload =
            new MockMultipartFile("file", "replacement.jar", "application/java-archive", new byte[] {1});

    /** Returns the single {@code JAR_REPLACED} audit event emitted by the service. */
    private AuditEvent singleReplacedAuditEvent() {
        ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
        verify(auditService, atLeastOnce()).logEvent(captor.capture());
        List<AuditEvent> replaced = captor.getAllValues().stream()
                .filter(event -> event.type() == AuditEventType.JAR_REPLACED)
                .toList();
        assertThat(replaced).hasSize(1);
        return replaced.get(0);
    }

    /** Creates a stored replacement JAR on disk, as {@link JarUploadService} would. */
    private JarUploadService.StoredJar storedReplacement(String jobName) throws IOException {
        Path stored = tempDir.resolve(jobName + "-" + NEW_VERSION + "-0a1b2c3d.jar");
        Files.write(stored, new byte[] {1});
        return new JarUploadService.StoredJar(stored, "new-checksum");
    }

    private void stubSaveReturnsArgument() {
        when(jobDefinitionRepository.save(any(JobDefinitionEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    void replaceJar_loadedPlugin_storesThenUnloadsUpdatesDefinitionResetsApprovalThenDeletesOldJar() throws Exception {
        JobDefinitionEntity entity = createEntity(60L, "replace-job", true, LoadResult.LOADED);
        entity.setVersion("1.0.0");
        entity.setApprovedBy("alice");
        entity.setApprovedAt(java.time.LocalDateTime.now());
        DynamicJobClassLoader classLoader = mock(DynamicJobClassLoader.class);
        classLoadersOf(service).put(60L, classLoader);
        Path oldJar = Path.of(validJarPath);
        JarUploadService.StoredJar newJar = storedReplacement("replace-job");

        when(jobDefinitionRepository.findById(60L)).thenReturn(Optional.of(entity));
        when(jobRepository.findRunningJobExecutions("replace-job")).thenReturn(Collections.emptySet());
        when(jarUploadService.storeReplacementJar(replacementUpload, "replace-job", NEW_VERSION, NEW_MAIN_CLASS))
                .thenReturn(newJar);
        stubSaveReturnsArgument();
        doAnswer(invocation -> {
                    assertThat(oldJar)
                            .as("Old JAR must still exist when the update commits")
                            .exists();
                    return null;
                })
                .when(transactionManager)
                .commit(any());

        JobDefinitionEntity result = service.replaceJar(60L, replacementUpload, NEW_VERSION, NEW_MAIN_CLASS);

        InOrder order = inOrder(pluginRegistryService, jarUploadService, transactionManager);
        order.verify(jarUploadService)
                .storeReplacementJar(replacementUpload, "replace-job", NEW_VERSION, NEW_MAIN_CLASS);
        order.verify(pluginRegistryService).unregisterDynamicPlugin("replace-job");
        order.verify(transactionManager).commit(any());
        order.verify(jarUploadService).autoApproveIfEnabled(result);
        verify(classLoader).cleanup();
        assertThat(classLoadersOf(service)).doesNotContainKey(60L);

        assertThat(result.getId()).isEqualTo(60L);
        assertThat(result.getJobName()).isEqualTo("replace-job");
        assertThat(result.getJarFilePath()).isEqualTo(newJar.path().toString());
        assertThat(result.getJarChecksum()).isEqualTo("new-checksum");
        assertThat(result.getVersion()).isEqualTo(NEW_VERSION);
        assertThat(result.getMainClassName()).isEqualTo(NEW_MAIN_CLASS);
        assertThat(result.getApprovalStatus()).isEqualTo("PENDING");
        assertThat(result.getApprovedBy()).isNull();
        assertThat(result.getApprovedAt()).isNull();
        assertThat(result.getLoadStatus()).isEqualTo(LoadResult.UNLOADED);
        assertThat(result.getEnabled()).as("enabled must be unchanged").isTrue();

        assertThat(oldJar).as("Old JAR must be deleted after commit").doesNotExist();
        assertThat(newJar.path()).exists();
        assertThat(lifecycleLocksOf(service)).isEmpty();

        AuditEvent replaced = singleReplacedAuditEvent();
        assertThat(replaced.outcome()).isEqualTo(AuditEvent.SUCCESS);
        assertThat(replaced.jobName()).isEqualTo("replace-job");
        assertThat(replaced.details()).contains("id=60", NEW_VERSION, "PENDING", validJarPath);
    }

    @Test
    void replaceJar_autoApproveFails_stillSucceedsWithPendingApproval() throws Exception {
        JobDefinitionEntity entity = createEntity(61L, "replace-approve-job", false, null);
        JarUploadService.StoredJar newJar = storedReplacement("replace-approve-job");

        when(jobDefinitionRepository.findById(61L)).thenReturn(Optional.of(entity));
        when(jobRepository.findRunningJobExecutions("replace-approve-job")).thenReturn(Collections.emptySet());
        when(jarUploadService.storeReplacementJar(any(), any(), any(), any())).thenReturn(newJar);
        stubSaveReturnsArgument();
        when(jarUploadService.autoApproveIfEnabled(any())).thenAnswer(invocation -> {
            JobDefinitionEntity target = invocation.getArgument(0);
            target.setApprovalStatus("APPROVED");
            target.setApprovedBy("system");
            throw new DataIntegrityViolationException("approve save failed");
        });

        JobDefinitionEntity result = service.replaceJar(61L, replacementUpload, NEW_VERSION, NEW_MAIN_CLASS);

        assertThat(result.getApprovalStatus()).isEqualTo("PENDING");
        assertThat(result.getApprovedBy()).isNull();
        assertThat(result.getEnabled()).as("enabled must be unchanged").isFalse();
        AuditEvent replaced = singleReplacedAuditEvent();
        assertThat(replaced.outcome()).isEqualTo(AuditEvent.SUCCESS);
        assertThat(replaced.details()).contains("auto-approval failed");
    }

    @Test
    void replaceJar_runningExecutions_throwsConflictDiscardsNewJarAndChangesNothing() throws Exception {
        JobDefinitionEntity entity = createEntity(62L, "replace-running-job", true, LoadResult.LOADED);
        DynamicJobClassLoader classLoader = mock(DynamicJobClassLoader.class);
        classLoadersOf(service).put(62L, classLoader);
        JarUploadService.StoredJar newJar = storedReplacement("replace-running-job");

        when(jobDefinitionRepository.findById(62L)).thenReturn(Optional.of(entity));
        when(jobRepository.findRunningJobExecutions("replace-running-job"))
                .thenReturn(Set.of(mock(JobExecution.class)));
        // The new JAR is validated and stored before the unload rejects the running executions.
        when(jarUploadService.storeReplacementJar(any(), any(), any(), any())).thenReturn(newJar);

        JobUnloadConflictException conflict = assertThrows(
                JobUnloadConflictException.class,
                () -> service.replaceJar(62L, replacementUpload, NEW_VERSION, NEW_MAIN_CLASS));
        assertThat(conflict).hasMessageContainingAll("running execution", "wait");
        assertThat(conflict.getMessage()).doesNotContain("force");

        verifyNoInteractions(transactionManager);
        verify(jarUploadService, never()).autoApproveIfEnabled(any());
        verify(pluginRegistryService, never()).unregisterDynamicPlugin(any());
        verify(classLoader, never()).cleanup();
        assertThat(classLoadersOf(service).get(62L)).isSameAs(classLoader);
        verify(jobDefinitionRepository, never()).save(any());
        assertThat(entity.getJarFilePath()).isEqualTo(validJarPath);
        assertThat(entity.getLoadStatus()).as("the plugin must stay loaded").isEqualTo(LoadResult.LOADED);
        assertThat(Path.of(validJarPath))
                .as("Current JAR must be kept on conflict")
                .exists();
        assertThat(newJar.path())
                .as("The stored new JAR must be discarded on conflict")
                .doesNotExist();
        try (var files = Files.list(tempDir)) {
            assertThat(files.count()).as("No new JAR may be left behind").isOne();
        }
        assertThat(lifecycleLocksOf(service)).isEmpty();

        AuditEvent replaced = singleReplacedAuditEvent();
        assertThat(replaced.outcome()).isEqualTo(AuditEvent.FAILURE);
        assertThat(replaced.details()).contains("id=62", "running execution");
        assertThat(replaced.details()).doesNotContain("force");
        assertThat(replaced.details()).contains("Nothing was changed", newJar.path() + " was deleted");
    }

    @Test
    void replaceJar_invalidJar_throwsAndKeepsLoadedPluginDefinitionAndCurrentJar() throws Exception {
        JobDefinitionEntity entity = createEntity(63L, "replace-invalid-job", true, LoadResult.LOADED);
        entity.setVersion("1.0.0");
        DynamicJobClassLoader classLoader = mock(DynamicJobClassLoader.class);
        classLoadersOf(service).put(63L, classLoader);
        InvalidJarException invalid = new InvalidJarException("Main class not found in JAR");

        when(jobDefinitionRepository.findById(63L)).thenReturn(Optional.of(entity));
        when(jarUploadService.storeReplacementJar(any(), any(), any(), any())).thenThrow(invalid);

        InvalidJarException thrown = assertThrows(
                InvalidJarException.class,
                () -> service.replaceJar(63L, replacementUpload, NEW_VERSION, NEW_MAIN_CLASS));

        assertThat(thrown).isSameAs(invalid);
        verifyNoInteractions(transactionManager);
        verify(jarUploadService, never()).autoApproveIfEnabled(any());
        verify(pluginRegistryService, never()).unregisterDynamicPlugin(any());
        verify(classLoader, never()).cleanup();
        assertThat(classLoadersOf(service).get(63L))
                .as("the plugin must stay loaded")
                .isSameAs(classLoader);
        verify(jobDefinitionRepository, never()).save(any());
        assertThat(entity.getJarFilePath()).isEqualTo(validJarPath);
        assertThat(entity.getJarChecksum()).isEqualTo(validJarChecksum);
        assertThat(entity.getVersion()).isEqualTo("1.0.0");
        assertThat(entity.getApprovalStatus()).isEqualTo("APPROVED");
        assertThat(entity.getLoadStatus()).as("the load status is unchanged").isEqualTo(LoadResult.LOADED);
        assertThat(Path.of(validJarPath)).as("Current JAR must be kept").exists();
        try (var files = Files.list(tempDir)) {
            assertThat(files.count()).as("No new JAR may be left behind").isOne();
        }
        assertThat(lifecycleLocksOf(service)).isEmpty();

        AuditEvent replaced = singleReplacedAuditEvent();
        assertThat(replaced.outcome()).isEqualTo(AuditEvent.FAILURE);
        assertThat(replaced.details())
                .contains("id=63", "Main class not found", "Nothing was changed", "no new JAR was stored");
        assertThat(replaced.details()).doesNotContain("stays unloaded");
    }

    @Test
    void replaceJar_unloadedStatusSaveFails_auditsUnregisteredPluginAndDiscardsNewJar() throws Exception {
        JobDefinitionEntity entity = createEntity(65L, "replace-unload-save-job", true, LoadResult.LOADED);
        DynamicJobClassLoader classLoader = mock(DynamicJobClassLoader.class);
        classLoadersOf(service).put(65L, classLoader);
        JarUploadService.StoredJar newJar = storedReplacement("replace-unload-save-job");
        DataIntegrityViolationException failure = new DataIntegrityViolationException("db down");

        when(jobDefinitionRepository.findById(65L)).thenReturn(Optional.of(entity));
        when(jobRepository.findRunningJobExecutions("replace-unload-save-job")).thenReturn(Collections.emptySet());
        when(jarUploadService.storeReplacementJar(any(), any(), any(), any())).thenReturn(newJar);
        // The unload unregisters the plugin and closes its classloader, then saving UNLOADED fails.
        when(jobDefinitionRepository.save(any(JobDefinitionEntity.class))).thenThrow(failure);

        DataIntegrityViolationException thrown = assertThrows(
                DataIntegrityViolationException.class,
                () -> service.replaceJar(65L, replacementUpload, NEW_VERSION, NEW_MAIN_CLASS));

        assertThat(thrown).isSameAs(failure);
        verify(pluginRegistryService).unregisterDynamicPlugin("replace-unload-save-job");
        verify(classLoader).cleanup();
        verifyNoInteractions(transactionManager);
        assertThat(newJar.path()).as("The stored new JAR must be discarded").doesNotExist();
        assertThat(Path.of(validJarPath)).as("Current JAR must be kept").exists();
        assertThat(lifecycleLocksOf(service)).isEmpty();

        AuditEvent replaced = singleReplacedAuditEvent();
        assertThat(replaced.outcome()).isEqualTo(AuditEvent.FAILURE);
        assertThat(replaced.details()).contains("id=65", "db down");
        assertThat(replaced.details()).doesNotContain("Nothing was changed");
        assertThat(replaced.details())
                .contains(
                        "no longer runnable on this instance",
                        "load status could not be saved as UNLOADED",
                        validJarPath + " were kept",
                        newJar.path() + " was deleted");
    }

    @Test
    void replaceJar_databaseUpdateFails_deletesNewJarKeepsOldJarAndAuditsFailure() throws Exception {
        JobDefinitionEntity entity = createEntity(64L, "replace-db-failure-job", true, null);
        JarUploadService.StoredJar newJar = storedReplacement("replace-db-failure-job");
        DataIntegrityViolationException failure = new DataIntegrityViolationException("db down");

        // The last read is the re-read after the failure: the rolled-back row keeps the current JAR.
        when(jobDefinitionRepository.findById(64L))
                .thenReturn(
                        Optional.of(entity),
                        Optional.of(entity),
                        Optional.of(entity),
                        Optional.of(entity),
                        Optional.of(createEntity(64L, "replace-db-failure-job", true, LoadResult.UNLOADED)));
        when(jobRepository.findRunningJobExecutions("replace-db-failure-job")).thenReturn(Collections.emptySet());
        when(jarUploadService.storeReplacementJar(any(), any(), any(), any())).thenReturn(newJar);
        // First save persists the unload; the second one is the replacement update.
        when(jobDefinitionRepository.save(any(JobDefinitionEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0))
                .thenThrow(failure);

        DataIntegrityViolationException thrown = assertThrows(
                DataIntegrityViolationException.class,
                () -> service.replaceJar(64L, replacementUpload, NEW_VERSION, NEW_MAIN_CLASS));

        assertThat(thrown).isSameAs(failure);
        verify(transactionManager).rollback(any());
        verify(transactionManager, never()).commit(any());
        verify(jarUploadService, never()).autoApproveIfEnabled(any());
        assertThat(newJar.path())
                .as("New JAR must be deleted when the update fails")
                .doesNotExist();
        assertThat(Path.of(validJarPath)).as("Current JAR must be kept").exists();

        AuditEvent replaced = singleReplacedAuditEvent();
        assertThat(replaced.outcome()).isEqualTo(AuditEvent.FAILURE);
        assertThat(replaced.jobName()).isEqualTo("replace-db-failure-job");
        assertThat(replaced.details()).contains("id=64", "db down", newJar.path() + " was deleted");
    }

    @Test
    void replaceJar_commitOutcomeUnknownButDefinitionReferencesNewJar_keepsNewJarDeletesOldJar() throws Exception {
        JobDefinitionEntity entity = createEntity(66L, "replace-commit-unknown-job", true, null);
        JarUploadService.StoredJar newJar = storedReplacement("replace-commit-unknown-job");
        TransientDataAccessResourceException failure =
                new TransientDataAccessResourceException("connection lost during commit");
        JobDefinitionEntity committed = createEntity(66L, "replace-commit-unknown-job", true, LoadResult.UNLOADED);
        committed.setJarFilePath(newJar.path().toString());

        // The last read is the re-read after the failure: the commit reached the database.
        when(jobDefinitionRepository.findById(66L))
                .thenReturn(
                        Optional.of(entity),
                        Optional.of(entity),
                        Optional.of(entity),
                        Optional.of(entity),
                        Optional.of(committed));
        when(jobRepository.findRunningJobExecutions("replace-commit-unknown-job"))
                .thenReturn(Collections.emptySet());
        when(jarUploadService.storeReplacementJar(any(), any(), any(), any())).thenReturn(newJar);
        when(jobDefinitionRepository.save(any(JobDefinitionEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0))
                .thenThrow(failure);

        TransientDataAccessResourceException thrown = assertThrows(
                TransientDataAccessResourceException.class,
                () -> service.replaceJar(66L, replacementUpload, NEW_VERSION, NEW_MAIN_CLASS));

        assertThat(thrown).isSameAs(failure);
        verify(jarUploadService, never()).autoApproveIfEnabled(any());
        assertThat(newJar.path()).as("The referenced new JAR must be kept").exists();
        assertThat(Path.of(validJarPath))
                .as("The unreferenced old JAR must be deleted")
                .doesNotExist();
        assertThat(lifecycleLocksOf(service)).isEmpty();

        AuditEvent replaced = singleReplacedAuditEvent();
        assertThat(replaced.outcome()).isEqualTo(AuditEvent.FAILURE);
        assertThat(replaced.details())
                .contains(
                        "id=66",
                        "connection lost during commit",
                        "already references the new JAR " + newJar.path(),
                        "JAR deleted: " + validJarPath);
        assertThat(replaced.details()).doesNotContain("was deleted");
    }

    @Test
    void replaceJar_transactionFailsAndDefinitionGone_deletesNewJarKeepsOldJar() throws Exception {
        JobDefinitionEntity entity = createEntity(68L, "replace-gone-job", true, null);
        JarUploadService.StoredJar newJar = storedReplacement("replace-gone-job");
        TransientDataAccessResourceException failure =
                new TransientDataAccessResourceException("connection lost during commit");

        // The last read is the re-read after the failure: the definition no longer exists.
        when(jobDefinitionRepository.findById(68L))
                .thenReturn(
                        Optional.of(entity),
                        Optional.of(entity),
                        Optional.of(entity),
                        Optional.of(entity),
                        Optional.empty());
        when(jobRepository.findRunningJobExecutions("replace-gone-job")).thenReturn(Collections.emptySet());
        when(jarUploadService.storeReplacementJar(any(), any(), any(), any())).thenReturn(newJar);
        when(jobDefinitionRepository.save(any(JobDefinitionEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0))
                .thenThrow(failure);

        assertThrows(
                TransientDataAccessResourceException.class,
                () -> service.replaceJar(68L, replacementUpload, NEW_VERSION, NEW_MAIN_CLASS));

        assertThat(newJar.path()).as("The unreferenced new JAR must be deleted").doesNotExist();
        assertThat(Path.of(validJarPath)).as("The current JAR must be kept").exists();
        assertThat(singleReplacedAuditEvent().details())
                .as("audit must name the deleted new JAR")
                .contains(newJar.path() + " was deleted");
    }

    @Test
    void replaceJar_commitOutcomeUnknownAndRereadFails_keepsNewJarAsPossibleOrphan() throws Exception {
        JobDefinitionEntity entity = createEntity(67L, "replace-reread-fails-job", true, null);
        JarUploadService.StoredJar newJar = storedReplacement("replace-reread-fails-job");
        TransientDataAccessResourceException failure =
                new TransientDataAccessResourceException("connection lost during commit");
        TransientDataAccessResourceException readFailure =
                new TransientDataAccessResourceException("database unreachable");

        // The last read is the re-read after the failure, and it fails too.
        when(jobDefinitionRepository.findById(67L))
                .thenReturn(Optional.of(entity), Optional.of(entity), Optional.of(entity))
                .thenReturn(Optional.of(entity))
                .thenThrow(readFailure);
        when(jobRepository.findRunningJobExecutions("replace-reread-fails-job")).thenReturn(Collections.emptySet());
        when(jarUploadService.storeReplacementJar(any(), any(), any(), any())).thenReturn(newJar);
        when(jobDefinitionRepository.save(any(JobDefinitionEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0))
                .thenThrow(failure);

        TransientDataAccessResourceException thrown = assertThrows(
                TransientDataAccessResourceException.class,
                () -> service.replaceJar(67L, replacementUpload, NEW_VERSION, NEW_MAIN_CLASS));

        assertThat(thrown).isSameAs(failure);
        assertThat(List.of(thrown.getSuppressed())).contains(readFailure);
        assertThat(newJar.path())
                .as("The new JAR must be kept when the outcome is unknown")
                .exists();
        assertThat(Path.of(validJarPath)).as("The current JAR must be kept").exists();
        assertThat(lifecycleLocksOf(service)).isEmpty();

        AuditEvent replaced = singleReplacedAuditEvent();
        assertThat(replaced.outcome()).isEqualTo(AuditEvent.FAILURE);
        assertThat(replaced.details())
                .contains(
                        "id=67", "database unreachable", "new JAR " + newJar.path() + " was kept as a possible orphan");
    }

    @Test
    void replaceJar_oldJarDeleteFails_stillSucceedsAndNamesOrphanJarInAudit() throws Exception {
        // A non-empty directory cannot be removed by Files.deleteIfExists, which simulates an
        // I/O failure on the previous JAR path after the update committed.
        Path undeletable = tempDir.resolve("undeletable-old.jar");
        Files.createDirectory(undeletable);
        Files.createFile(undeletable.resolve("blocker"));
        JobDefinitionEntity entity = createEntity(65L, "replace-orphan-job", true, null);
        entity.setJarFilePath(undeletable.toString());
        JarUploadService.StoredJar newJar = storedReplacement("replace-orphan-job");

        when(jobDefinitionRepository.findById(65L)).thenReturn(Optional.of(entity));
        when(jobRepository.findRunningJobExecutions("replace-orphan-job")).thenReturn(Collections.emptySet());
        when(jarUploadService.storeReplacementJar(any(), any(), any(), any())).thenReturn(newJar);
        stubSaveReturnsArgument();

        JobDefinitionEntity result =
                assertDoesNotThrow(() -> service.replaceJar(65L, replacementUpload, NEW_VERSION, NEW_MAIN_CLASS));

        assertThat(result.getJarFilePath()).isEqualTo(newJar.path().toString());
        assertThat(undeletable).exists();
        AuditEvent replaced = singleReplacedAuditEvent();
        assertThat(replaced.outcome()).isEqualTo(AuditEvent.SUCCESS);
        assertThat(replaced.details()).contains("orphan", undeletable.toString());
    }

    @Test
    void replaceJar_oldJarAlreadyMissing_succeeds() throws Exception {
        JobDefinitionEntity entity = createEntity(66L, "replace-missing-job", true, null);
        String missingJar = tempDir.resolve("already-gone.jar").toString();
        entity.setJarFilePath(missingJar);
        JarUploadService.StoredJar newJar = storedReplacement("replace-missing-job");

        when(jobDefinitionRepository.findById(66L)).thenReturn(Optional.of(entity));
        when(jobRepository.findRunningJobExecutions("replace-missing-job")).thenReturn(Collections.emptySet());
        when(jarUploadService.storeReplacementJar(any(), any(), any(), any())).thenReturn(newJar);
        stubSaveReturnsArgument();

        service.replaceJar(66L, replacementUpload, NEW_VERSION, NEW_MAIN_CLASS);

        AuditEvent replaced = singleReplacedAuditEvent();
        assertThat(replaced.outcome()).isEqualTo(AuditEvent.SUCCESS);
        assertThat(replaced.details()).contains("already absent");
    }

    @Test
    void replaceJar_nonexistentId_throwsNotFoundAndRetainsNoLock() throws Exception {
        when(jobDefinitionRepository.findById(999L)).thenReturn(Optional.empty());

        assertThrows(
                NoSuchElementException.class,
                () -> service.replaceJar(999L, replacementUpload, NEW_VERSION, NEW_MAIN_CLASS));

        assertThat(lifecycleLocksOf(service)).isEmpty();
        verifyNoInteractions(pluginRegistryService, jarUploadService, transactionManager);
    }

    @Test
    void replaceJar_holdsDefinitionLockWhileStoringAndUpdating() throws Exception {
        JobDefinitionEntity entity = createEntity(67L, "replace-lock-job", true, LoadResult.LOADED);
        JarUploadService.StoredJar newJar = storedReplacement("replace-lock-job");
        when(jobDefinitionRepository.findById(67L)).thenReturn(Optional.of(entity));
        when(jobRepository.findRunningJobExecutions("replace-lock-job")).thenReturn(Collections.emptySet());
        stubSaveReturnsArgument();

        AtomicInteger unregisterCalls = new AtomicInteger();
        CountDownLatch secondUnregisterEntered = new CountDownLatch(1);
        doAnswer(invocation -> {
                    if (unregisterCalls.incrementAndGet() == 2) {
                        secondUnregisterEntered.countDown();
                    }
                    return null;
                })
                .when(pluginRegistryService)
                .unregisterDynamicPlugin("replace-lock-job");

        CountDownLatch storeEntered = new CountDownLatch(1);
        CountDownLatch releaseStore = new CountDownLatch(1);
        when(jarUploadService.storeReplacementJar(any(), any(), any(), any())).thenAnswer(invocation -> {
            storeEntered.countDown();
            assertThat(releaseStore.await(5, TimeUnit.SECONDS)).isTrue();
            return newJar;
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> replace =
                    pool.submit(() -> service.replaceJar(67L, replacementUpload, NEW_VERSION, NEW_MAIN_CLASS));
            assertThat(storeEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<?> concurrentUnload = pool.submit(() -> service.unloadJob(67L, true));
            assertThat(secondUnregisterEntered.await(250, TimeUnit.MILLISECONDS))
                    .as("Concurrent unload must not enter while replace owns the lifecycle lock")
                    .isFalse();

            releaseStore.countDown();
            replace.get(5, TimeUnit.SECONDS);
            concurrentUnload.get(5, TimeUnit.SECONDS);
            assertThat(unregisterCalls.get()).isEqualTo(2);
            assertThat(lifecycleLocksOf(service)).isEmpty();
        } finally {
            releaseStore.countDown();
            pool.shutdownNow();
        }
    }

    // ── Reload ────────────────────────────────────────────────────────────────

    @Test
    void reloadJob_unloadsThenLoads_atomic() throws Exception {
        JobDefinitionEntity entity = createEntity(11L, "test-job", true, LoadResult.LOADED);

        when(jobDefinitionRepository.findById(11L)).thenReturn(Optional.of(entity));
        doNothing().when(pluginRegistryService).unregisterDynamicPlugin("test-job");
        doNothing().when(pluginRegistryService).registerDynamicPlugin(any(BatchJobPlugin.class));

        try (MockedConstruction<DynamicJobClassLoader> mocked =
                mockConstruction(DynamicJobClassLoader.class, (mock, ctx) -> {
                    when(mock.loadClass("com.test.TestPlugin")).thenAnswer(inv -> TestBatchJobPlugin.class);
                })) {

            LoadResult result = service.reloadJob(11L);

            assertThat(result.status()).isEqualTo(LoadResult.LOADED);
            verify(pluginRegistryService).unregisterDynamicPlugin("test-job");
            verify(pluginRegistryService).registerDynamicPlugin(any(BatchJobPlugin.class));
        }
    }

    @Test
    void reloadJob_holdsOneLockAcrossUnloadAndReplacementLoad() throws Exception {
        JobDefinitionEntity entity = createEntity(21L, "test-job", true, LoadResult.LOADED);
        entity.setMainClassName(TestBatchJobPlugin.class.getName());
        when(jobDefinitionRepository.findById(21L)).thenReturn(Optional.of(entity));

        AtomicInteger unregisterCalls = new AtomicInteger();
        CountDownLatch secondUnregisterEntered = new CountDownLatch(1);
        doAnswer(invocation -> {
                    if (unregisterCalls.incrementAndGet() == 2) {
                        secondUnregisterEntered.countDown();
                    }
                    return null;
                })
                .when(pluginRegistryService)
                .unregisterDynamicPlugin("test-job");

        CountDownLatch replacementRegisterEntered = new CountDownLatch(1);
        CountDownLatch releaseReplacementRegister = new CountDownLatch(1);
        doAnswer(invocation -> {
                    replacementRegisterEntered.countDown();
                    assertThat(releaseReplacementRegister.await(5, TimeUnit.SECONDS))
                            .isTrue();
                    return null;
                })
                .when(pluginRegistryService)
                .registerDynamicPlugin(any(BatchJobPlugin.class));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> reload = pool.submit(() -> service.reloadJob(21L));
            assertThat(replacementRegisterEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<?> concurrentUnload = pool.submit(() -> service.unloadJob(21L, true));
            assertThat(secondUnregisterEntered.await(250, TimeUnit.MILLISECONDS))
                    .as("Concurrent unload must not enter while reload owns the lifecycle lock")
                    .isFalse();

            releaseReplacementRegister.countDown();
            reload.get(5, TimeUnit.SECONDS);
            concurrentUnload.get(5, TimeUnit.SECONDS);
            assertThat(unregisterCalls.get()).isEqualTo(2);
        } finally {
            releaseReplacementRegister.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void reloadJob_unregisterFailureAbortsReplacementAndPreservesLoadedState() throws Exception {
        JobDefinitionEntity entity = createEntity(22L, "test-job", true, LoadResult.LOADED);
        DynamicJobClassLoader oldLoader = mock(DynamicJobClassLoader.class);
        classLoadersOf(service).put(22L, oldLoader);
        when(jobDefinitionRepository.findById(22L)).thenReturn(Optional.of(entity));
        doThrow(new RuntimeException("unregister failed"))
                .when(pluginRegistryService)
                .unregisterDynamicPlugin("test-job");

        assertThrows(RuntimeException.class, () -> service.reloadJob(22L));

        verify(pluginRegistryService, never()).registerDynamicPlugin(any(BatchJobPlugin.class));
        verify(oldLoader, never()).cleanup();
        verify(jobDefinitionRepository, never()).save(entity);
        assertThat(classLoadersOf(service).get(22L)).isSameAs(oldLoader);
        assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.LOADED);
    }

    @Test
    void reloadJob_replacementFailureCleansCandidateAndPersistsFailed() throws Exception {
        JobDefinitionEntity entity = createEntity(23L, "test-job", true, LoadResult.LOADED);
        DynamicJobClassLoader oldLoader = mock(DynamicJobClassLoader.class);
        classLoadersOf(service).put(23L, oldLoader);
        when(jobDefinitionRepository.findById(23L)).thenReturn(Optional.of(entity));

        try (MockedConstruction<DynamicJobClassLoader> mocked = mockConstruction(
                DynamicJobClassLoader.class,
                (mock, context) -> when(mock.loadClass("com.test.TestPlugin"))
                        .thenThrow(new ClassNotFoundException("replacement missing")))) {
            assertThrows(JobLoadException.class, () -> service.reloadJob(23L));
            verify(oldLoader).cleanup();
            verify(mocked.constructed().getFirst()).cleanup();
        }

        verify(pluginRegistryService).unregisterDynamicPlugin("test-job");
        verify(pluginRegistryService, never()).registerDynamicPlugin(any(BatchJobPlugin.class));
        verify(jobDefinitionRepository, atLeastOnce()).save(entity);
        assertThat(classLoadersOf(service)).isEmpty();
        assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.FAILED);
    }

    @Test
    void loadJob_recoversFailedDefinitionWithOneRegistrationAndClassLoader() throws Exception {
        JobDefinitionEntity entity = createEntity(24L, "test-job", true, LoadResult.FAILED);
        when(jobDefinitionRepository.findById(24L)).thenReturn(Optional.of(entity));

        try (MockedConstruction<DynamicJobClassLoader> mocked = mockConstruction(
                DynamicJobClassLoader.class,
                (mock, context) -> when(mock.loadClass("com.test.TestPlugin"))
                        .thenAnswer(invocation -> TestBatchJobPlugin.class))) {
            assertThat(service.loadJob(24L).status()).isEqualTo(LoadResult.LOADED);
            assertThat(mocked.constructed()).hasSize(1);
        }

        verify(pluginRegistryService, times(1)).registerDynamicPlugin(any(BatchJobPlugin.class));
        assertThat(classLoadersOf(service)).hasSize(1);
        assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.LOADED);
    }

    @Test
    void loadJob_failedRecoveryLeavesFailedWithoutLoaderOrRegistration() throws Exception {
        JobDefinitionEntity entity = createEntity(25L, "test-job", true, LoadResult.FAILED);
        when(jobDefinitionRepository.findById(25L)).thenReturn(Optional.of(entity));

        try (MockedConstruction<DynamicJobClassLoader> mocked = mockConstruction(
                DynamicJobClassLoader.class,
                (mock, context) -> when(mock.loadClass("com.test.TestPlugin"))
                        .thenThrow(new ClassNotFoundException("recovery missing")))) {
            assertThrows(JobLoadException.class, () -> service.loadJob(25L));
            verify(mocked.constructed().getFirst()).cleanup();
        }

        verify(pluginRegistryService, never()).registerDynamicPlugin(any(BatchJobPlugin.class));
        assertThat(classLoadersOf(service)).isEmpty();
        assertThat(entity.getLoadStatus()).isEqualTo(LoadResult.FAILED);
    }

    // ── loadAllEnabled ────────────────────────────────────────────────────────

    @Test
    void loadAllEnabled_skipsAlreadyLoaded_loadsOthers() throws Exception {
        JobDefinitionEntity loaded = createEntity(12L, "already-loaded", true, LoadResult.LOADED);
        JobDefinitionEntity pending = createEntity(13L, "test-job", true, null);

        when(jobDefinitionRepository.findByEnabled(true)).thenReturn(List.of(loaded, pending));
        when(jobDefinitionRepository.findById(13L)).thenReturn(Optional.of(pending));
        // The "already-loaded" definition is the one currently in the live registry;
        // "test-job" is not, so it must actually load.
        when(pluginRegistryService.getRegisteredJobNames()).thenReturn(Set.of("already-loaded"));
        doNothing().when(pluginRegistryService).registerDynamicPlugin(any(BatchJobPlugin.class));

        try (MockedConstruction<DynamicJobClassLoader> mocked =
                mockConstruction(DynamicJobClassLoader.class, (mock, ctx) -> {
                    when(mock.loadClass("com.test.TestPlugin")).thenAnswer(inv -> TestBatchJobPlugin.class);
                })) {

            Map<String, LoadResult> results = service.loadAllEnabled();

            assertThat(results).hasSize(2);
            assertThat(results).containsKey("already-loaded");
            assertThat(results.get("already-loaded").status()).isEqualTo(LoadResult.LOADED);
            assertThat(results.get("already-loaded").message()).contains("Already loaded");

            assertThat(results).containsKey("test-job");
            assertThat(results.get("test-job").status()).isEqualTo(LoadResult.LOADED);
        }
    }

    @Test
    void loadAllEnabled_oneFails_othersStillLoaded() throws Exception {
        JobDefinitionEntity good = createEntity(14L, "test-job", true, null);
        JobDefinitionEntity bad = createEntity(15L, "bad-job", true, null);
        bad.setJarFilePath("/nonexistent/bad.jar");

        when(jobDefinitionRepository.findByEnabled(true)).thenReturn(List.of(good, bad));
        when(jobDefinitionRepository.findById(14L)).thenReturn(Optional.of(good));
        when(jobDefinitionRepository.findById(15L)).thenReturn(Optional.of(bad));
        doNothing().when(pluginRegistryService).registerDynamicPlugin(any(BatchJobPlugin.class));

        try (MockedConstruction<DynamicJobClassLoader> mocked =
                mockConstruction(DynamicJobClassLoader.class, (mock, ctx) -> {
                    when(mock.loadClass("com.test.TestPlugin")).thenAnswer(inv -> TestBatchJobPlugin.class);
                })) {

            Map<String, LoadResult> results = service.loadAllEnabled();

            assertThat(results).hasSize(2);
            assertThat(results.get("test-job").status()).isEqualTo(LoadResult.LOADED);
            assertThat(results.get("bad-job").status()).isEqualTo(LoadResult.FAILED);
            assertThat(results.get("bad-job").message()).contains("JAR file not found");
        }
    }

    // ── Concurrency ───────────────────────────────────────────────────────────

    @Test
    void withDefinitionLock_sameIdExcludesConcurrentCallers() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondEntered = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = pool.submit(() -> service.withDefinitionLock(30L, () -> {
                firstEntered.countDown();
                await(releaseFirst);
            }));
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            Future<?> second = pool.submit(() -> service.withDefinitionLock(30L, secondEntered::countDown));

            assertThat(secondEntered.await(200, TimeUnit.MILLISECONDS)).isFalse();
            releaseFirst.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            assertThat(lifecycleLocksOf(service).size()).isZero();
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void withDefinitionLock_differentIdsProceedIndependently() throws Exception {
        CountDownLatch bothEntered = new CountDownLatch(2);
        CountDownLatch releaseBoth = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = pool.submit(() -> service.withDefinitionLock(31L, () -> {
                bothEntered.countDown();
                await(releaseBoth);
            }));
            Future<?> second = pool.submit(() -> service.withDefinitionLock(32L, () -> {
                bothEntered.countDown();
                await(releaseBoth);
            }));

            assertThat(bothEntered.await(5, TimeUnit.SECONDS)).isTrue();
            releaseBoth.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            assertThat(lifecycleLocksOf(service)).isEmpty();
        } finally {
            releaseBoth.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void withDefinitionLock_queuedCallersShareHolderUntilAllComplete() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch queuedEntered = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<?> first = pool.submit(() -> service.withDefinitionLock(33L, () -> {
                firstEntered.countDown();
                await(releaseFirst);
            }));
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            Future<?> second = pool.submit(() -> service.withDefinitionLock(33L, queuedEntered::countDown));
            Future<?> third = pool.submit(() -> service.withDefinitionLock(33L, queuedEntered::countDown));

            assertThat(lifecycleLocksOf(service).size()).isOne();
            releaseFirst.countDown();
            assertThat(queuedEntered.await(5, TimeUnit.SECONDS)).isTrue();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            third.get(5, TimeUnit.SECONDS);
            assertThat(lifecycleLocksOf(service)).isEmpty();
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void withDefinitionLock_reclaimsHolderAfterFailure() throws Exception {
        assertThrows(
                IllegalStateException.class,
                () -> service.withDefinitionLock(34L, () -> {
                    throw new IllegalStateException("failure");
                }));

        assertThat(lifecycleLocksOf(service)).isEmpty();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while awaiting test synchronization", exception);
        }
    }

    /**
     * Two concurrent {@code loadJob} calls for the SAME definition id must be serialized: only one may
     * proceed through the load body (opening a classloader / JAR file-handle and registering); the
     * loser must observe the winner's registration and be rejected, never opening a second handle.
     *
     * <p>Uses a REAL {@link DynamicJobClassLoader} rather than {@code mockConstruction}, because
     * Mockito's construction mocking is thread-confined and would not intercept the pool threads. The
     * parent-last classloader resolves {@link TestBatchJobPlugin} from the application classloader, so
     * the load succeeds on both threads. The winner is parked inside {@code registerDynamicPlugin}
     * (holding the per-id lock under the fix); the registration only becomes visible once it returns,
     * modelling the real race window. Without serialization the contender sails past the already-loaded
     * guard and reaches {@code registerDynamicPlugin} a second time; serialized, it parks on the lock
     * and is rejected by the guard. The bounded {@link CountDownLatch} awaits assert this
     * deterministically, without timing-dependent sleeps.
     */
    @Test
    void loadJob_concurrentSameId_serializesAndOpensSingleClassloader() throws Exception {
        JobDefinitionEntity entity = createEntity(20L, "test-job", true, null);
        // Real parent-last classloader resolves this class from the application classloader.
        entity.setMainClassName(TestBatchJobPlugin.class.getName());
        when(jobDefinitionRepository.findById(20L)).thenReturn(Optional.of(entity));

        // Stateful registry: a registration only becomes visible once register() returns, modelling the
        // real race window between the already-loaded guard and the registry write.
        Set<String> registeredNames = ConcurrentHashMap.newKeySet();
        AtomicInteger guardCalls = new AtomicInteger();
        CountDownLatch secondGuardReached = new CountDownLatch(1);
        when(pluginRegistryService.getRegisteredJobNames()).thenAnswer(inv -> {
            if (guardCalls.incrementAndGet() == 2) {
                secondGuardReached.countDown();
            }
            return new HashSet<>(registeredNames);
        });

        CountDownLatch registerEntered = new CountDownLatch(1);
        CountDownLatch releaseRegister = new CountDownLatch(1);
        doAnswer(inv -> {
                    registerEntered.countDown();
                    releaseRegister.await();
                    BatchJobPlugin plugin = inv.getArgument(0);
                    registeredNames.add(plugin.getJobName());
                    return null;
                })
                .when(pluginRegistryService)
                .registerDynamicPlugin(any(BatchJobPlugin.class));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Winner: blocks inside registerDynamicPlugin while holding the per-id lock (under the fix).
            Future<?> winner = pool.submit(() -> service.loadJob(20L));
            assertThat(registerEntered.await(5, TimeUnit.SECONDS))
                    .as("Winning thread never reached registerDynamicPlugin")
                    .isTrue();

            // Contender: same id. Serialized, it parks on the lock and never reaches the guard again;
            // unserialized, it passes the guard and reaches registerDynamicPlugin a second time.
            Future<?> contender = pool.submit(() -> {
                try {
                    service.loadJob(20L);
                } catch (IllegalStateException alreadyLoaded) {
                    // Expected once serialized: the contender sees the winner's registration.
                }
            });

            boolean contenderPassedGuard = secondGuardReached.await(1, TimeUnit.SECONDS);

            releaseRegister.countDown();
            winner.get(5, TimeUnit.SECONDS);
            contender.get(5, TimeUnit.SECONDS);

            assertThat(contenderPassedGuard)
                    .as("Second concurrent load entered the load body while the first held the lock — "
                            + "loadJob is not serialized per definition id")
                    .isFalse();
            // Serialized: only the winner registers; the contender is rejected by the guard.
            verify(pluginRegistryService, times(1)).registerDynamicPlugin(any(BatchJobPlugin.class));

            // Release the real classloader/temp-JAR handle opened by the successful load.
            service.unloadJob(20L, true);
        } finally {
            // Unblock any thread still parked in registerDynamicPlugin so shutdown cannot hang.
            releaseRegister.countDown();
            pool.shutdownNow();
        }
    }

    // ── Inner test plugin ─────────────────────────────────────────────────────

    /**
     * Minimal {@link BatchJobPlugin} implementation used in {@code mockConstruction} tests where the
     * mocked classloader returns this class.
     *
     * <p>Must be {@code public} so it can be instantiated via reflection from a mocked classloader
     * context.
     */
    public static class TestBatchJobPlugin implements BatchJobPlugin {

        @Override
        public String getJobName() {
            return "test-job";
        }

        @Override
        public String getVersion() {
            return "1.0-test";
        }

        @Override
        public Job configureJob(
                JobRepository jobRepository,
                PlatformTransactionManager transactionManager,
                ApplicationContext parentContext) {
            return new JobBuilder("test-job", jobRepository)
                    .start(new StepBuilder("test-step", jobRepository)
                            .tasklet((c, cc) -> RepeatStatus.FINISHED)
                            .build())
                    .build();
        }

        @Override
        public Map<String, String> getDefaultParameters() {
            return Collections.emptyMap();
        }

        @Override
        public List<String> getRequiredDependencies() {
            return Collections.emptyList();
        }

        @Override
        public JobMetadata getMetadata() {
            return new JobMetadata() {
                @Override
                public String getDisplayName() {
                    return "Test Plugin";
                }

                @Override
                public String getDescription() {
                    return "Test BatchJobPlugin implementation";
                }

                @Override
                public String getAuthor() {
                    return "test";
                }

                @Override
                public List<String> getTags() {
                    return Collections.emptyList();
                }

                @Override
                public Duration getEstimatedRuntime() {
                    return Duration.ZERO;
                }
            };
        }
    }
}
