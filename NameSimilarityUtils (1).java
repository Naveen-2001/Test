package com.aml.screeningengine.util;

/**
 * The scoring interface of the algorithm blocks. Every Jaro-Winkler and edit-similarity value in the engine comes from
 * {@link ScoringEngine}, which reproduces Oracle UTL_MATCH: whole-number percentages, UTF-8 byte lengths.
 */
public final class NameSimilarityUtils {

    private NameSimilarityUtils() {
    }

    /** UTL_MATCH.JARO_WINKLER_SIMILARITY(left, right), 0 to 100. */
    public static double jaroWinklerPercentage(String left, String right) {
        validate(left, right);
        return ScoringEngine.jaroWinklerSimilarity(left, right);
    }

    /** UTL_MATCH.EDIT_DISTANCE_SIMILARITY(left, right), 0 to 100. */
    public static double editSimilarityPercentage(String left, String right) {
        validate(left, right);
        return ScoringEngine.editDistanceSimilarity(left, right);
    }

    /** Edit similarity for a known distance; {@code maximumLength} must be the {@link #length} of the longer name. */
    public static double editSimilarityFromDistance(int distance, int maximumLength) {
        return ScoringEngine.editSimilarity(distance, maximumLength);
    }

    /** Largest distance whose edit similarity still reaches the threshold at this length; -1 if none does. */
    public static int maximumEdits(int maximumLength, double threshold) {
        return ScoringEngine.maximumEdits(maximumLength, threshold);
    }

    /** The edit distance when it is at most {@code maxDistance}, otherwise some value greater than {@code maxDistance}. */
    public static int levenshteinWithin(CharSequence left, CharSequence right, int maxDistance) {
        validate(left, right);
        return ScoringEngine.editDistanceWithin(left, right, maxDistance);
    }

    /** Bytes that both names have, counted with repeats; needed: longer length - {@link #maximumEdits}. */
    public static int sharedCharacters(CharSequence left, CharSequence right) {
        validate(left, right);
        return ScoringEngine.sharedCharacters(left, right);
    }

    /** The length the similarity functions use: UTF-8 bytes (equal to {@code name.length()} for ASCII names). */
    public static int length(CharSequence name) {
        if (name == null) {
            throw new IllegalArgumentException("Names must not be null");
        }
        return ScoringEngine.length(name);
    }

    private static void validate(CharSequence left, CharSequence right) {
        if (left == null || right == null) {
            throw new IllegalArgumentException("Names must not be null");
        }
    }
}
