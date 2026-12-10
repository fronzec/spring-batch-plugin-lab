package com.fronzec.plugins.fuzzymatch.batch;

import com.fronzec.plugins.fuzzymatch.wasm.WasmLevenshtein;
import java.text.Normalizer;
import java.util.Locale;
import org.springframework.batch.core.scope.context.StepContext;
import org.springframework.batch.core.scope.context.StepSynchronizationManager;
import org.springframework.batch.infrastructure.item.ItemProcessor;

/**
 * Compares the two texts of a pair and flags likely duplicates. The distance comes from the Rust code, through
 * {@link WasmLevenshtein}.
 *
 * <p>Both texts are normalized first: Unicode NFC, so a composed and a decomposed "é" are the same code point; outer
 * whitespace removed; lower case. The similarity is {@code 1 - distance / length of the longer text}, and a pair whose
 * similarity reaches the {@value #THRESHOLD_PARAMETER} job parameter is a likely duplicate.
 *
 * <p>The processor keeps no per-execution state, so one instance can serve concurrent executions of the job: the
 * threshold is read from the job parameters of the step running on the current thread.
 */
public class FuzzyMatchItemProcessor implements ItemProcessor<TextPairRow, MatchResult> {

    /** Job parameter with the minimum similarity of a likely duplicate, from 0 to 1. */
    public static final String THRESHOLD_PARAMETER = "THRESHOLD";

    /** Threshold used when the job parameter is absent. */
    public static final double DEFAULT_THRESHOLD = 0.85;

    private final WasmLevenshtein levenshtein;

    /**
     * Creates the processor.
     *
     * @param levenshtein the Wasm-backed distance calculator
     */
    public FuzzyMatchItemProcessor(WasmLevenshtein levenshtein) {
        this.levenshtein = levenshtein;
    }

    @Override
    public MatchResult process(TextPairRow row) {
        if (row.leftText() == null || row.rightText() == null) {
            throw new MissingTextException(row.id());
        }
        String left = normalize(row.leftText());
        String right = normalize(row.rightText());

        int distance = levenshtein.distance(left, right);
        int longer = Math.max(left.codePointCount(0, left.length()), right.codePointCount(0, right.length()));
        double similarity = longer == 0 ? 1.0 : 1.0 - (double) distance / longer;

        return new MatchResult(row.id(), distance, similarity, similarity >= currentThreshold());
    }

    /**
     * Normalizes a text before comparison.
     *
     * @param text the raw text
     * @return the text in NFC, without outer whitespace, in lower case
     */
    static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC).strip().toLowerCase(Locale.ROOT);
    }

    /**
     * Returns the threshold of the step running on this thread, or the default outside a step.
     *
     * @return the threshold, from 0 to 1
     * @throws IllegalArgumentException if the job parameter is not a number from 0 to 1
     */
    static double currentThreshold() {
        StepContext context = StepSynchronizationManager.getContext();
        if (context == null) {
            return DEFAULT_THRESHOLD;
        }
        String value = context.getStepExecution().getJobParameters().getString(THRESHOLD_PARAMETER);
        return parseThreshold(value);
    }

    /**
     * Parses a threshold.
     *
     * @param value the parameter value, or {@code null} for the default
     * @return the threshold, from 0 to 1
     * @throws IllegalArgumentException if {@code value} is not a number from 0 to 1
     */
    public static double parseThreshold(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_THRESHOLD;
        }
        double threshold;
        try {
            threshold = Double.parseDouble(value.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(THRESHOLD_PARAMETER + " must be a number from 0 to 1: " + value, e);
        }
        if (!(threshold >= 0.0 && threshold <= 1.0)) {
            throw new IllegalArgumentException(THRESHOLD_PARAMETER + " must be a number from 0 to 1: " + value);
        }
        return threshold;
    }
}
