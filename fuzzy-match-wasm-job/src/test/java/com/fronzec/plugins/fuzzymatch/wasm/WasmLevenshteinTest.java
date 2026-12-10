package com.fronzec.plugins.fuzzymatch.wasm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dylibso.chicory.wasm.ChicoryException;
import com.fronzec.plugins.fuzzymatch.wasm.WasmLevenshtein.TextPair;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** Calls the Rust code, compiled to Wasm and run with Chicory, through {@link WasmLevenshtein}. */
class WasmLevenshteinTest {

    private final WasmLevenshtein levenshtein = new WasmLevenshtein();

    @Test
    void computesTheDistanceOfClassicExamples() {
        assertThat(levenshtein.distance("kitten", "sitting")).isEqualTo(3);
        assertThat(levenshtein.distance("flaw", "lawn")).isEqualTo(2);
        assertThat(levenshtein.distance("", "abc")).isEqualTo(3);
        assertThat(levenshtein.distance("same", "same")).isZero();
    }

    @Test
    void countsCodePointsLikeJavaStrings() {
        assertThat(levenshtein.distance("Peña", "Pena")).isEqualTo(1);
        assertThat(levenshtein.distance("José", "Jose")).isEqualTo(1);
        // Each emoji is one code point but two Java chars and four UTF-8 bytes.
        assertThat(levenshtein.distance("a😀b", "ab")).isEqualTo(1);
        assertThat(levenshtein.distance("😀", "😃")).isEqualTo(1);
    }

    @Test
    void computesABatchInOrderWithOneCall() {
        int[] distances = levenshtein.distances(
                List.of(new TextPair("kitten", "sitting"), new TextPair("Peña", "Pena"), new TextPair("", "")));

        assertThat(distances).containsExactly(3, 1, 0);
    }

    @Test
    void returnsNoDistancesForAnEmptyBatch() {
        assertThat(levenshtein.distances(List.of())).isEmpty();
    }

    @Test
    void reportsAMalformedBufferAndKeepsWorking() {
        byte[] announcesOnePairButHasNone =
                ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(1).array();

        assertThatThrownBy(() -> levenshtein.call(announcesOnePairButHasNone, 1))
                .isInstanceOf(WasmLevenshteinException.class)
                .hasMessageContaining("malformed");
        assertThat(levenshtein.distance("kitten", "sitting")).isEqualTo(3);
    }

    @Test
    void reportsTextThatIsNotUtf8() {
        byte[] invalidUtf8 = ByteBuffer.allocate(14)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(1)
                .putInt(1)
                .put((byte) 0xFF)
                .putInt(1)
                .put((byte) 'a')
                .array();

        assertThatThrownBy(() -> levenshtein.call(invalidUtf8, 1))
                .isInstanceOf(WasmLevenshteinException.class)
                .hasMessageContaining("UTF-8");
    }

    @Test
    void turnsATrapInsideTheModuleIntoAJavaExceptionAndRecovers() {
        // An output this large cannot be allocated: the Rust allocator aborts, which traps the Wasm instance.
        int pairsThatDoNotFit = Integer.MAX_VALUE / Integer.BYTES;
        byte[] announcesTooManyPairs = ByteBuffer.allocate(4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(pairsThatDoNotFit)
                .array();

        assertThatThrownBy(() -> levenshtein.call(announcesTooManyPairs, pairsThatDoNotFit))
                .isInstanceOf(WasmLevenshteinException.class)
                .hasCauseInstanceOf(ChicoryException.class);
        assertThat(levenshtein.distance("kitten", "sitting")).isEqualTo(3);
    }

    @Test
    void importsNothingFromTheHost() {
        assertThat(FuzzyMatchModule.load().importSection().importCount()).isZero();
    }

    @Test
    void rejectsANullText() {
        assertThatThrownBy(() -> new TextPair(null, "a")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void givesEachConcurrentCallItsOwnInstance() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Integer>> calls = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                String suffix = "x".repeat(i % 20);
                calls.add(() -> levenshtein.distance("kitten" + suffix, "sitting"));
            }
            List<Future<Integer>> results = executor.invokeAll(calls);
            for (int i = 0; i < results.size(); i++) {
                assertThat(results.get(i).get()).isEqualTo(javaLevenshtein("kitten" + "x".repeat(i % 20), "sitting"));
            }
        } finally {
            executor.shutdownNow();
        }
    }

    /** Reference implementation over code points, to check results the examples above do not list. */
    private static int javaLevenshtein(String left, String right) {
        int[] a = left.codePoints().toArray();
        int[] b = right.codePoints().toArray();
        int[] previous = new int[b.length + 1];
        int[] current = new int[b.length + 1];
        for (int j = 0; j <= b.length; j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length; i++) {
            current[0] = i;
            for (int j = 1; j <= b.length; j++) {
                int substitution = previous[j - 1] + (a[i - 1] == b[j - 1] ? 0 : 1);
                current[j] = Math.min(substitution, Math.min(previous[j] + 1, current[j - 1] + 1));
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[b.length];
    }
}
