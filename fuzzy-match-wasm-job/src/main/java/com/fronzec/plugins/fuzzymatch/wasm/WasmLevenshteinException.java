package com.fronzec.plugins.fuzzymatch.wasm;

/** Thrown when the Wasm module fails to compute a distance: a trap inside the module, or an error code it returned. */
public class WasmLevenshteinException extends RuntimeException {

    /**
     * Creates the exception for an error code the module returned.
     *
     * @param message what the module reported
     */
    public WasmLevenshteinException(String message) {
        super(message);
    }

    /**
     * Creates the exception for a failure inside the module.
     *
     * @param message what failed
     * @param cause the exception Chicory raised
     */
    public WasmLevenshteinException(String message, Throwable cause) {
        super(message, cause);
    }
}
