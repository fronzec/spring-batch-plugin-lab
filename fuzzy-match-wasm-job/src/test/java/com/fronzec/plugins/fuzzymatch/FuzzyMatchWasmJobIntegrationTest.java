package com.fronzec.plugins.fuzzymatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.InvalidJobParametersException;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.support.TaskExecutorJobLauncher;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.JdbcJobRepositoryFactoryBean;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Runs the whole job, Rust distance included, against an in-memory H2 database with the {@code fuzzy_match_pair}
 * table of migration {@code V9}.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FuzzyMatchWasmJobIntegrationTest {

    private JdbcTemplate jdbc;
    private JobRepository jobRepository;
    private Job job;
    private int attempt;

    @BeforeAll
    void setUpDatabaseAndJob() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:fuzzy-match-it-" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = new JdbcTemplate(dataSource);
        PlatformTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);

        try (Connection connection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(
                    connection, new ClassPathResource("org/springframework/batch/core/schema-h2.sql"));
        }
        // Same columns as fr-batch-service migration V9__fuzzy_match_tables.sql.
        jdbc.execute("CREATE TABLE fuzzy_match_pair ("
                + " id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                + " left_text VARCHAR(500) NULL,"
                + " right_text VARCHAR(500) NULL,"
                + " distance INT NULL,"
                + " similarity DECIMAL(5, 4) NULL,"
                + " likely_duplicate BOOLEAN NULL,"
                + " matched_at TIMESTAMP NULL,"
                + " created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)");

        JdbcJobRepositoryFactoryBean factory = new JdbcJobRepositoryFactoryBean();
        factory.setDataSource(dataSource);
        factory.setTransactionManager(transactionManager);
        factory.afterPropertiesSet();
        jobRepository = factory.getObject();

        StaticApplicationContext hostContext = new StaticApplicationContext();
        hostContext.getBeanFactory().registerSingleton("dataSource", dataSource);
        hostContext.refresh();
        job = new FuzzyMatchWasmJobPlugin().configureJob(jobRepository, transactionManager, hostContext);
    }

    @BeforeEach
    void emptyTable() {
        jdbc.execute("DELETE FROM fuzzy_match_pair");
    }

    @Test
    void storesTheDistanceSimilarityAndDuplicateFlagOfEveryPair() throws Exception {
        long sameAfterNormalization = insert("  JOSÉ PÉREZ ", "josé pérez");
        long typo = insert("Juan Carlos Ramírez", "Juan Carlos Ramirez");
        long different = insert("María López", "Pedro Gómez");

        JobExecution execution = run(Map.of());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(result(sameAfterNormalization))
                .containsEntry("distance", 0)
                .containsEntry("similarity", new BigDecimal("1.0000"))
                .containsEntry("likely_duplicate", true);
        // One substitution in 19 code points: similarity 18/19.
        assertThat(result(typo))
                .containsEntry("distance", 1)
                .containsEntry("similarity", new BigDecimal("0.9474"))
                .containsEntry("likely_duplicate", true);
        assertThat(result(different)).containsEntry("likely_duplicate", false);
        assertThat((Integer) result(different).get("distance")).isGreaterThan(5);
    }

    @Test
    void comparesComposedAndDecomposedAccentsAsTheSameText() throws Exception {
        long id = insert("José", "José");

        run(Map.of());

        assertThat(result(id)).containsEntry("distance", 0);
    }

    @Test
    void appliesTheThresholdJobParameter() throws Exception {
        long id = insert("Juan Carlos Ramírez", "Juan Carlos Ramirez");

        run(Map.of("THRESHOLD", "0.99"));

        assertThat(result(id)).containsEntry("likely_duplicate", false);
    }

    @Test
    void skipsPairsWithAMissingTextAndKeepsTheirResultsEmpty() throws Exception {
        long missingLeft = insert(null, "Pedro Gómez");
        long missingRight = insert("Pedro Gómez", null);
        long complete = insert("Pedro Gómez", "Pedro Gomez");

        JobExecution execution = run(Map.of());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        StepExecution step = execution.getStepExecutions().iterator().next();
        assertThat(step.getProcessSkipCount()).isEqualTo(2);
        assertThat(step.getWriteCount()).isEqualTo(1);
        assertThat(result(missingLeft)).containsEntry("distance", null).containsEntry("matched_at", null);
        assertThat(result(missingRight)).containsEntry("distance", null).containsEntry("matched_at", null);
        assertThat(result(complete)).containsEntry("distance", 1);
    }

    @Test
    void failsTheStepWhenSkipsExceedTheLimit() throws Exception {
        for (int i = 0; i <= FuzzyMatchWasmJobPlugin.SKIP_LIMIT; i++) {
            insert(null, "text");
        }

        JobExecution execution = run(Map.of());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.FAILED);
    }

    @Test
    void rejectsAThresholdOutsideZeroToOneBeforeStarting() {
        assertThatThrownBy(() -> run(Map.of("THRESHOLD", "1.5")))
                .isInstanceOf(InvalidJobParametersException.class)
                .hasMessageContaining("THRESHOLD");
        assertThatThrownBy(() -> run(Map.of("THRESHOLD", "high")))
                .isInstanceOf(InvalidJobParametersException.class)
                .hasMessageContaining("THRESHOLD");
    }

    @Test
    void leavesTheSameResultsWhenRunAgain() throws Exception {
        long id = insert("Juan Carlos Ramírez", "Juan Carlos Ramirez");
        run(Map.of());
        Map<String, Object> first = result(id);

        run(Map.of());

        assertThat(result(id))
                .containsEntry("distance", first.get("distance"))
                .containsEntry("similarity", first.get("similarity"))
                .containsEntry("likely_duplicate", first.get("likely_duplicate"));
    }

    @Test
    void processesMoreRowsThanOneChunk() throws Exception {
        int rows = FuzzyMatchWasmJobPlugin.CHUNK_SIZE * 2 + 7;
        for (int i = 0; i < rows; i++) {
            insert("customer " + i, "customer " + (i + 1));
        }

        JobExecution execution = run(Map.of());

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM fuzzy_match_pair WHERE distance IS NOT NULL", Integer.class))
                .isEqualTo(rows);
    }

    private long insert(String left, String right) {
        jdbc.update("INSERT INTO fuzzy_match_pair (left_text, right_text) VALUES (?, ?)", left, right);
        return jdbc.queryForObject("SELECT MAX(id) FROM fuzzy_match_pair", Long.class);
    }

    private Map<String, Object> result(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT distance, similarity, likely_duplicate, matched_at FROM fuzzy_match_pair WHERE id = ?", id);
        return rows.get(0);
    }

    private JobExecution run(Map<String, String> extraParameters) throws Exception {
        JobParametersBuilder builder = new JobParametersBuilder()
                .addString("DATE", "2026-12-10")
                .addString("ATTEMPT_NUMBER", String.valueOf(++attempt));
        extraParameters.forEach(builder::addString);
        JobParameters parameters = builder.toJobParameters();

        TaskExecutorJobLauncher launcher = new TaskExecutorJobLauncher();
        launcher.setJobRepository(jobRepository);
        launcher.afterPropertiesSet();
        return launcher.run(job, parameters);
    }
}
