package com.fronzec.plugins.fuzzymatch.batch;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ThresholdLoggingListenerTest {

    @Test
    void reportsTheDefaultWhenTheParameterWasNotPassed() {
        assertThat(ThresholdLoggingListener.describe(null))
                .isEqualTo("Likely-duplicate threshold: 0.85 (default; no THRESHOLD job parameter was passed)");
    }

    @Test
    void reportsAThresholdFromTheJobParameter() {
        assertThat(ThresholdLoggingListener.describe("0.95"))
                .isEqualTo("Likely-duplicate threshold: 0.95 (from the THRESHOLD job parameter)");
    }
}
