package com.fronzec.plugins.fuzzymatch.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.fronzec.plugins.fuzzymatch.wasm.WasmLevenshtein;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Runs the processor outside a step, so it uses the default threshold. */
class FuzzyMatchItemProcessorTest {

    private final FuzzyMatchItemProcessor processor = new FuzzyMatchItemProcessor(new WasmLevenshtein());

    @Test
    void comparesTheNormalizedTexts() {
        MatchResult result = processor.process(new TextPairRow(7, "  Peña NIETO ", "peña nieto"));

        assertThat(result.id()).isEqualTo(7);
        assertThat(result.distance()).isZero();
        assertThat(result.similarity()).isEqualTo(1.0);
        assertThat(result.likelyDuplicate()).isTrue();
    }

    @Test
    void measuresSimilarityAgainstTheLongerTextInCodePoints() {
        // "😀" is one code point; the longer text has 4 code points and one deletion separates them.
        MatchResult result = processor.process(new TextPairRow(1, "ab😀c", "abc"));

        assertThat(result.distance()).isEqualTo(1);
        assertThat(result.similarity()).isCloseTo(0.75, within(1e-9));
        assertThat(result.likelyDuplicate()).isFalse();
    }

    @Test
    void treatsTwoEmptyTextsAsIdentical() {
        MatchResult result = processor.process(new TextPairRow(1, " ", ""));

        assertThat(result.distance()).isZero();
        assertThat(result.similarity()).isEqualTo(1.0);
    }

    @Test
    void rejectsAMissingText() {
        assertThatThrownBy(() -> processor.process(new TextPairRow(3, null, "a")))
                .isInstanceOf(MissingTextException.class)
                .hasMessageContaining("id=3");
    }

    @Test
    void usesTheDefaultThresholdWhenTheParameterIsAbsent() {
        assertThat(FuzzyMatchItemProcessor.parseThreshold(null)).isEqualTo(FuzzyMatchItemProcessor.DEFAULT_THRESHOLD);
        assertThat(FuzzyMatchItemProcessor.parseThreshold(" ")).isEqualTo(FuzzyMatchItemProcessor.DEFAULT_THRESHOLD);
        assertThat(FuzzyMatchItemProcessor.parseThreshold(" 0.5 ")).isEqualTo(0.5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"-0.1", "1.01", "NaN", "abc"})
    void rejectsAThresholdOutsideZeroToOne(String value) {
        assertThatThrownBy(() -> FuzzyMatchItemProcessor.parseThreshold(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("THRESHOLD");
    }
}
