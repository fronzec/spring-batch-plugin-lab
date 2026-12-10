package com.fronzec.plugins.fuzzymatch.batch;

/**
 * The result of comparing the two texts of a {@link TextPairRow}.
 *
 * @param id the row id
 * @param distance the Levenshtein distance between the normalized texts, in code points
 * @param similarity {@code 1 - distance / length of the longer text}, from 0 to 1
 * @param likelyDuplicate whether {@code similarity} reaches the job's threshold
 */
public record MatchResult(long id, int distance, double similarity, boolean likelyDuplicate) {}
