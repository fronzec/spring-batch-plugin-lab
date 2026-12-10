package com.fronzec.plugins.fuzzymatch.batch;

/**
 * One row of {@code fuzzy_match_pair}: two texts that may describe the same entity.
 *
 * @param id the row id
 * @param leftText the text from the first source, possibly {@code null}
 * @param rightText the text from the second source, possibly {@code null}
 */
public record TextPairRow(long id, String leftText, String rightText) {}
