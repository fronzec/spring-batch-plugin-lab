package com.fronzec.plugins.fuzzymatch.batch;

/** Thrown for a pair with a missing text. The step skips the pair, which keeps empty results. */
public class MissingTextException extends RuntimeException {

    /**
     * Creates the exception for one pair.
     *
     * @param id the id of the pair with a missing text
     */
    public MissingTextException(long id) {
        super("fuzzy_match_pair.id=" + id + " has a missing text");
    }
}
