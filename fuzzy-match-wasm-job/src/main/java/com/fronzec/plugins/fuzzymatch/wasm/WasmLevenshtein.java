package com.fronzec.plugins.fuzzymatch.wasm;

import com.dylibso.chicory.runtime.ExportFunction;
import com.dylibso.chicory.runtime.Instance;
import com.dylibso.chicory.runtime.Memory;
import com.dylibso.chicory.wasm.ChicoryException;
import com.dylibso.chicory.wasm.WasmModule;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Computes Levenshtein distances with the Rust code of this plugin, compiled to WebAssembly and run on the JVM with
 * Chicory.
 *
 * <p>The Rust crate in {@code rust/} defines the module and its buffer format. At build time Chicory translates the
 * module into JVM bytecode ({@link FuzzyMatchModule}), so it runs like any other class of the plugin JAR: there is no
 * native library and nothing to unload when the plugin's classloader is discarded.
 *
 * <p>A Chicory {@link Instance} owns the module's linear memory and is not safe to share between threads. This class
 * keeps a pool of instances instead: each call borrows one, and returns it when the call succeeds. An instance whose
 * call failed inside the module is dropped, since its memory may be left in an inconsistent state. The pool holds no
 * thread-local state, so it is collected with the object that owns it.
 *
 * <p>The distance counts Unicode code points, the same unit as {@link String#codePoints()}.
 */
public final class WasmLevenshtein {

    /** Returned by {@code levenshtein_batch} when the input buffer does not follow the format. */
    static final int ERROR_MALFORMED = -1;

    /** Returned by {@code levenshtein_batch} when a text is not valid UTF-8. */
    static final int ERROR_INVALID_UTF8 = -2;

    private static final int INT_BYTES = Integer.BYTES;

    private final WasmModule module = FuzzyMatchModule.load();

    private final Queue<Instance> idleInstances = new ConcurrentLinkedQueue<>();

    /**
     * Returns the Levenshtein distance between two texts.
     *
     * @param left the first text
     * @param right the second text
     * @return the number of code-point insertions, deletions and substitutions that turn {@code left} into
     *     {@code right}
     * @throws WasmLevenshteinException if the Wasm module fails
     */
    public int distance(String left, String right) {
        return distances(List.of(new TextPair(left, right)))[0];
    }

    /**
     * Returns the Levenshtein distance of every pair, in order, with one call into the Wasm module.
     *
     * @param pairs the text pairs; neither text may be {@code null}
     * @return the distances, one per pair
     * @throws WasmLevenshteinException if the Wasm module fails
     */
    public int[] distances(List<TextPair> pairs) {
        if (pairs.isEmpty()) {
            return new int[0];
        }
        return call(encode(pairs), pairs.size());
    }

    /**
     * Sends an encoded buffer to {@code levenshtein_batch} and decodes its distances.
     *
     * <p>Package-private so tests can send buffers that break the format.
     *
     * @param input the buffer, in the format of the Rust crate
     * @param count the number of pairs the buffer announces
     * @return the distances
     */
    int[] call(byte[] input, int count) {
        Instance instance = borrowInstance();
        boolean reusable = false;
        try {
            ExportFunction alloc = instance.export("alloc");
            ExportFunction dealloc = instance.export("dealloc");
            Memory memory = instance.memory();

            int outputLength = count * INT_BYTES;
            int inputPointer = (int) alloc.apply(input.length)[0];
            int outputPointer = (int) alloc.apply(outputLength)[0];
            memory.write(inputPointer, input);

            int result = (int) instance.export("levenshtein_batch").apply(inputPointer, input.length, outputPointer)[0];
            byte[] output = result == count ? memory.readBytes(outputPointer, outputLength) : null;

            dealloc.apply(inputPointer, input.length);
            dealloc.apply(outputPointer, outputLength);
            reusable = true;

            if (output == null) {
                throw new WasmLevenshteinException(describeError(result, count));
            }
            return decode(output, count);
        } catch (ChicoryException e) {
            throw new WasmLevenshteinException("The Wasm module failed: " + e.getMessage(), e);
        } finally {
            if (reusable) {
                idleInstances.offer(instance);
            }
        }
    }

    private Instance borrowInstance() {
        Instance instance = idleInstances.poll();
        if (instance != null) {
            return instance;
        }
        return Instance.builder(module)
                .withMachineFactory(FuzzyMatchModule::create)
                .build();
    }

    private static byte[] encode(List<TextPair> pairs) {
        byte[][] texts = new byte[pairs.size() * 2][];
        int length = INT_BYTES;
        for (int i = 0; i < pairs.size(); i++) {
            texts[2 * i] = pairs.get(i).left().getBytes(StandardCharsets.UTF_8);
            texts[2 * i + 1] = pairs.get(i).right().getBytes(StandardCharsets.UTF_8);
            length += 2 * INT_BYTES + texts[2 * i].length + texts[2 * i + 1].length;
        }
        ByteBuffer buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(pairs.size());
        for (byte[] text : texts) {
            buffer.putInt(text.length).put(text);
        }
        return buffer.array();
    }

    private static int[] decode(byte[] output, int count) {
        ByteBuffer buffer = ByteBuffer.wrap(output).order(ByteOrder.LITTLE_ENDIAN);
        int[] distances = new int[count];
        for (int i = 0; i < count; i++) {
            distances[i] = buffer.getInt();
        }
        return distances;
    }

    private static String describeError(int result, int count) {
        return switch (result) {
            case ERROR_MALFORMED -> "The Wasm module rejected the input buffer as malformed";
            case ERROR_INVALID_UTF8 -> "The Wasm module rejected a text that is not valid UTF-8";
            default -> "The Wasm module returned " + result + " distances for " + count + " pairs";
        };
    }

    /**
     * Two texts to compare.
     *
     * @param left the first text, not {@code null}
     * @param right the second text, not {@code null}
     */
    public record TextPair(String left, String right) {

        /** Rejects {@code null} texts, which have no UTF-8 encoding to send. */
        public TextPair {
            if (left == null || right == null) {
                throw new IllegalArgumentException("Both texts must be non-null");
            }
        }
    }
}
