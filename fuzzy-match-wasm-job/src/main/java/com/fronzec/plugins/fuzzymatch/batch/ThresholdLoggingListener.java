package com.fronzec.plugins.fuzzymatch.batch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.listener.StepExecutionListener;
import org.springframework.batch.core.step.StepExecution;

/**
 * Logs the likely-duplicate threshold a step runs with, and whether it came from the {@code THRESHOLD} job parameter
 * or is the default.
 *
 * <p>Some launchers drop parameters a plugin declares: the host's single-job run endpoints pass only {@code DATE},
 * {@code ATTEMPT_NUMBER} and {@code DESCRIPTION} (issue #163). The log line tells a run that used the requested
 * threshold from one that fell back to the default.
 */
public class ThresholdLoggingListener implements StepExecutionListener {

    private static final Logger log = LoggerFactory.getLogger(ThresholdLoggingListener.class);

    @Override
    public void beforeStep(StepExecution stepExecution) {
        log.info(describe(stepExecution.getJobParameters().getString(FuzzyMatchItemProcessor.THRESHOLD_PARAMETER)));
    }

    /**
     * Describes the threshold a run uses.
     *
     * @param value the {@code THRESHOLD} job parameter, or {@code null} when the launcher did not pass it
     * @return the log message
     */
    static String describe(String value) {
        double threshold = FuzzyMatchItemProcessor.parseThreshold(value);
        if (value == null || value.isBlank()) {
            return "Likely-duplicate threshold: " + threshold + " (default; no "
                    + FuzzyMatchItemProcessor.THRESHOLD_PARAMETER + " job parameter was passed)";
        }
        return "Likely-duplicate threshold: " + threshold + " (from the " + FuzzyMatchItemProcessor.THRESHOLD_PARAMETER
                + " job parameter)";
    }
}
