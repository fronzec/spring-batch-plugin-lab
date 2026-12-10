package com.fronzec.plugins.fuzzymatch;

import com.fronzec.api.BatchJobPlugin;
import com.fronzec.api.JobMetadata;
import com.fronzec.plugins.fuzzymatch.batch.FuzzyMatchItemProcessor;
import com.fronzec.plugins.fuzzymatch.batch.MatchResult;
import com.fronzec.plugins.fuzzymatch.batch.MatchResultWriter;
import com.fronzec.plugins.fuzzymatch.batch.MissingTextException;
import com.fronzec.plugins.fuzzymatch.batch.TextPairRow;
import com.fronzec.plugins.fuzzymatch.batch.ThresholdLoggingListener;
import com.fronzec.plugins.fuzzymatch.wasm.WasmLevenshtein;
import com.fronzec.plugins.fuzzymatch.wasm.WasmLevenshteinException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.InvalidJobParametersException;
import org.springframework.batch.core.job.parameters.JobParametersValidator;
import org.springframework.batch.core.listener.SkipListener;
import org.springframework.batch.core.listener.StepExecutionListener;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.database.JdbcCursorItemReader;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Spring Batch plugin whose processing runs in Rust: it compares pairs of texts with the Levenshtein distance to flag
 * likely duplicates, and the distance is computed by Rust code compiled to WebAssembly and run on the JVM with Chicory.
 *
 * <p>Implemented as a shaded standalone JAR loaded dynamically by the host service. No Spring annotations: the host
 * instantiates it with {@code getDeclaredConstructor().newInstance()}.
 *
 * <h3>Data</h3>
 * Reads every row of {@code fuzzy_match_pair} (Flyway migration {@code V9}) in id order and writes the distance,
 * similarity and duplicate flag back to the same row.
 *
 * <h3>Job parameters</h3>
 * <ul>
 *   <li>{@code DATE}: required identifying parameter for the job instance (yyyy-MM-dd)</li>
 *   <li>{@code ATTEMPT_NUMBER}: identifying parameter supplied by the host; a new value starts a new instance</li>
 *   <li>{@code THRESHOLD}: optional minimum similarity of a likely duplicate, from 0 to 1; default
 *       {@value FuzzyMatchItemProcessor#DEFAULT_THRESHOLD}. The host's single-job run endpoints do not pass it
 *       through yet (issue #163), so the default applies when the job runs from the REST API.</li>
 * </ul>
 *
 * <h3>Fault tolerance</h3>
 * A pair with a missing text ({@link MissingTextException}) or a failure inside the Wasm module
 * ({@link WasmLevenshteinException}) is skipped, up to {@value #SKIP_LIMIT} items. A trap in the Rust code surfaces
 * as a Java exception, so it never stops the host JVM.
 */
public class FuzzyMatchWasmJobPlugin implements BatchJobPlugin {

    private static final Logger log = LoggerFactory.getLogger(FuzzyMatchWasmJobPlugin.class);

    static final String JOB_NAME = "fuzzy-match-wasm-job";
    private static final String VERSION = "1.0.0";

    /** Number of items per chunk commit. */
    static final int CHUNK_SIZE = 100;

    /** Maximum number of skipped items before the step fails. */
    static final int SKIP_LIMIT = 10;

    /**
     * Reads every row, without filtering out rows that already have results: the reader's saved item count then
     * points at the same row on restart, and the writer's update is idempotent.
     */
    private static final String READER_SQL = "SELECT id, left_text, right_text FROM fuzzy_match_pair ORDER BY id";

    @Override
    public String getJobName() {
        return JOB_NAME;
    }

    @Override
    public String getVersion() {
        return VERSION;
    }

    /**
     * Configures the job: one fault-tolerant chunk step that reads {@code fuzzy_match_pair}, compares each pair with
     * the Wasm-backed processor, and writes the results back.
     *
     * @param jobRepository the shared job repository provided by the host
     * @param transactionManager the transaction manager provided by the host
     * @param parentContext the host's application context, used to obtain the {@link DataSource}
     * @return the configured {@link Job}
     */
    @Override
    public Job configureJob(
            JobRepository jobRepository,
            PlatformTransactionManager transactionManager,
            ApplicationContext parentContext) {
        log.info("Configuring {} plugin v{}", JOB_NAME, VERSION);

        DataSource dataSource = parentContext.getBean(DataSource.class);

        JdbcCursorItemReader<TextPairRow> reader = new JdbcCursorItemReader<>(
                dataSource,
                READER_SQL,
                (rs, rowNum) ->
                        new TextPairRow(rs.getLong("id"), rs.getString("left_text"), rs.getString("right_text")));
        reader.setName("fuzzyMatchPairReader");
        reader.setSaveState(true);

        FuzzyMatchItemProcessor processor = new FuzzyMatchItemProcessor(new WasmLevenshtein());
        MatchResultWriter writer = new MatchResultWriter(new JdbcTemplate(dataSource));

        var step = new StepBuilder("fuzzyMatchStep", jobRepository)
                .<TextPairRow, MatchResult>chunk(CHUNK_SIZE, transactionManager)
                .reader(reader)
                .processor(processor)
                .writer(writer)
                .listener((StepExecutionListener) new ThresholdLoggingListener())
                .faultTolerant()
                .skipLimit(SKIP_LIMIT)
                .skip(MissingTextException.class)
                .skip(WasmLevenshteinException.class)
                .listener(new LoggingSkipListener())
                .build();

        return new JobBuilder(JOB_NAME, jobRepository)
                .validator(thresholdValidator())
                .start(step)
                .build();
    }

    /**
     * Rejects a {@code THRESHOLD} that is not a number from 0 to 1 before the job starts.
     *
     * @return the validator
     */
    static JobParametersValidator thresholdValidator() {
        return parameters -> {
            try {
                FuzzyMatchItemProcessor.parseThreshold(
                        parameters.getString(FuzzyMatchItemProcessor.THRESHOLD_PARAMETER));
            } catch (IllegalArgumentException e) {
                throw new InvalidJobParametersException(e.getMessage());
            }
        };
    }

    /**
     * Returns the default job parameters.
     *
     * @return {@code DATE}, {@code ATTEMPT_NUMBER} and {@code THRESHOLD}
     */
    @Override
    public Map<String, String> getDefaultParameters() {
        return Map.of(
                "DATE",
                "2026-01-01",
                "ATTEMPT_NUMBER",
                "1",
                FuzzyMatchItemProcessor.THRESHOLD_PARAMETER,
                String.valueOf(FuzzyMatchItemProcessor.DEFAULT_THRESHOLD));
    }

    /**
     * Returns required runtime dependencies: none, since Chicory is shaded into the plugin JAR.
     *
     * @return an empty list
     */
    @Override
    public List<String> getRequiredDependencies() {
        return List.of();
    }

    @Override
    public JobMetadata getMetadata() {
        return new FuzzyMatchJobMetadata();
    }

    /** Logs each skipped pair; its row keeps empty results. */
    static class LoggingSkipListener implements SkipListener<TextPairRow, MatchResult> {

        @Override
        public void onSkipInProcess(TextPairRow item, Throwable t) {
            log.warn("Skipped fuzzy_match_pair.id={}: {}", item.id(), t.getMessage());
        }
    }

    /** Named static inner class so the compiled {@code .class} file is discoverable. */
    public static class FuzzyMatchJobMetadata implements JobMetadata {

        @Override
        public String getDisplayName() {
            return "Fuzzy Match (Rust/Wasm)";
        }

        @Override
        public String getDescription() {
            return "Flags likely duplicate text pairs with the Levenshtein distance, computed by Rust code compiled"
                    + " to WebAssembly and run on the JVM with Chicory.";
        }

        @Override
        public String getAuthor() {
            return "fronzec";
        }

        @Override
        public List<String> getTags() {
            return List.of("wasm", "rust", "chicory", "fuzzy-matching", "fault-tolerant");
        }

        @Override
        public Duration getEstimatedRuntime() {
            return Duration.ofMinutes(1);
        }
    }
}
