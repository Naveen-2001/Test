package com.aml.screeningengine.algorithm;

import com.aml.screeningengine.model.CandidateRoute;
import com.aml.screeningengine.model.MatchResult;
import com.aml.screeningengine.model.MatchType;
import com.aml.screeningengine.model.ScreeningCandidate;
import com.aml.screeningengine.util.FastSimilarity;
import com.aml.screeningengine.util.NameSimilarityUtils;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Word Filter (Oracle pass 4). An alert needs some customer word order with edit similarity &gt;= editThreshold AND the
 * best Jaro-Winkler over all orders &gt;= jaroThreshold, against the list name cleaned with the active noise list.
 *
 * <p>Same output as the previous implementation (same order, same scores, same tie rule), but:
 * <ol>
 *   <li>the noise list and the customer letters are prepared ONCE per screening ({@link #prepare});</li>
 *   <li>names that cannot reach the edit threshold are dropped by a length check and a shared-letter check, before any
 *       per-order work (all orders have the same letters);</li>
 *   <li>Jaro-Winkler is computed only for orders that can still reach the Jaro threshold (upper bound from shared
 *       letters and that order's common prefix; covers Commons and Oracle variants and any rounding, 0.5 point margin).
 *       At a low edit threshold (e.g. FR_WORD_MATCHES 20) this is the check that removes most names;</li>
 *   <li>Levenshtein per order is computed only for names that passed Jaro-Winkler, and only up to the allowed edits
 *       (banded, stops early);</li>
 *   <li>no regex runs per name, and a name that does not alert creates no objects: the list name is cleaned in one text
 *       buffer per thread, and the noise words are looked up without cutting the name into strings.</li>
 * </ol>
 * Scores come from {@link NameSimilarityUtils}, exactly as before; distances and shared letters from {@link FastSimilarity}.
 */
public final class WordFilterBlock {

    /** Covers rounding of the Jaro-Winkler percentage (2 decimals, half-up to integer, or truncation). */
    private static final double JW_ROUNDING_MARGIN = 0.5;

    /** The cleaned list name; one buffer per thread, used again for every name. */
    private static final ThreadLocal<StringBuilder> COMPACT = ThreadLocal.withInitial(() -> new StringBuilder(128));

    private static final Set<MatchType> ELIGIBLE_MATCH_TYPES =
            EnumSet.of(MatchType.LATIN_NAME, MatchType.AKA_NAME_ENG, MatchType.FKA_NAME_ENG);

    /** Everything that depends only on the customer. Immutable and thread-safe. */
    public static final class Prepared {
        private final List<String> orders;
        private final NoiseWords noiseWords;
        private final boolean sameLettersInAllOrders;
        private final int length;

        private Prepared(List<String> orders, NoiseWords noiseWords) {
            this.orders = List.copyOf(orders);
            this.noiseWords = noiseWords;
            this.length = orders.get(0).length();
            char[] letters = sorted(orders.get(0));
            boolean same = true;
            for (String order : orders) {
                if (order.length() != length || !Arrays.equals(sorted(order), letters)) {
                    same = false;
                    break;
                }
            }
            this.sameLettersInAllOrders = same;
        }
    }

    /** Build ONCE per screening. */
    public static Prepared prepare(List<String> compactCustomerPermutations, Set<String> activeNoiseWords) {
        if (compactCustomerPermutations == null || compactCustomerPermutations.isEmpty()
                || compactCustomerPermutations.stream().anyMatch(name -> name == null || name.isBlank())) {
            throw new IllegalArgumentException("compactCustomerPermutations must contain valid names");
        }
        if (activeNoiseWords == null) {
            throw new IllegalArgumentException("activeNoiseWords must not be null");
        }
        Set<String> prepared = new LinkedHashSet<>();
        for (String word : activeNoiseWords) {
            if (word != null && !word.isBlank()) {
                prepared.add(word.trim().toUpperCase(Locale.ROOT));
            }
        }
        return new Prepared(compactCustomerPermutations, new NoiseWords(prepared));
    }

    /** Previous signature, still works. In a loop use prepare(...) once and the overload below. */
    public Optional<MatchResult> evaluate(ScreeningCandidate candidate, List<String> compactCustomerPermutations,
                                          Set<String> activeNoiseWords, double jaroThreshold, double editThreshold) {
        if (candidate == null) {
            throw new IllegalArgumentException("candidate must not be null");
        }
        return evaluate(candidate, prepare(compactCustomerPermutations, activeNoiseWords), jaroThreshold, editThreshold);
    }

    public Optional<MatchResult> evaluate(ScreeningCandidate candidate, Prepared customer,
                                          double jaroThreshold, double editThreshold) {
        if (candidate == null) {
            throw new IllegalArgumentException("candidate must not be null");
        }
        if (customer == null) {
            throw new IllegalArgumentException("customer must not be null");
        }
        requirePercentage(jaroThreshold, "jaroThreshold");
        requirePercentage(editThreshold, "editThreshold");
        if (!candidate.hasRoute(CandidateRoute.WORD_FILTER)
                || !ELIGIBLE_MATCH_TYPES.contains(candidate.matchedNameType())) {
            return Optional.empty();
        }
        StringBuilder compact = COMPACT.get();
        compactWithoutNoise(candidate.matchedName(), customer.noiseWords, compact);
        if (compact.isEmpty()) {
            return Optional.empty();
        }
        return customer.sameLettersInAllOrders
                ? scoreSameLetters(candidate, customer, compact, jaroThreshold, editThreshold)
                : scoreEveryOrder(candidate, customer.orders, compact, jaroThreshold, editThreshold);
    }

    private static Optional<MatchResult> scoreSameLetters(ScreeningCandidate candidate, Prepared customer, CharSequence compact,
                                                          double jaroThreshold, double editThreshold) {
        int longer = Math.max(customer.length, compact.length());
        int maxEdits = maximumAllowedEdits(longer, editThreshold);
        if (Math.abs(customer.length - compact.length()) > maxEdits) {
            return Optional.empty();
        }
        if (FastSimilarity.sharedCharacters(customer.orders.get(0), compact) < longer - maxEdits) {
            return Optional.empty();
        }
        double bestJaro = bestJaroIfReachable(customer, compact, jaroThreshold);
        if (bestJaro < jaroThreshold) {
            return Optional.empty();
        }
        String bestOrder = null;
        double bestEdit = -1.0;
        int bestDistance = maxEdits;
        for (String order : customer.orders) {
            int distance = FastSimilarity.levenshteinWithin(order, compact, bestDistance);
            if (distance > bestDistance) {
                continue;
            }
            double edit = NameSimilarityUtils.editSimilarityFromDistance(distance, longer);
            if (edit > bestEdit) {
                bestEdit = edit;
                bestOrder = order;
                bestDistance = distance;
                if (distance == 0) {
                    break;
                }
            }
        }
        if (bestOrder == null || bestEdit < editThreshold) {
            return Optional.empty();
        }
        return Optional.of(MatchResult.fromCandidate(candidate, CandidateRoute.WORD_FILTER, bestOrder,
                bestEdit, bestJaro, bestEdit, jaroThreshold, editThreshold, Double.compare(bestEdit, 100.0) == 0));
    }

    /**
     * The best Jaro-Winkler over all orders when it can reach the threshold; otherwise -1. Orders whose upper bound is
     * below the threshold are skipped: they cannot change a maximum that reaches the threshold.
     */
    private static double bestJaroIfReachable(Prepared customer, CharSequence compact, double jaroThreshold) {
        double boundThreshold = (jaroThreshold - JW_ROUNDING_MARGIN) / 100.0;
        int m = Math.min(FastSimilarity.sharedCharacters(customer.orders.get(0), compact), Math.min(customer.length, compact.length()));
        double jaroBound = m == 0 ? 0.0 : ((double) m / customer.length + (double) m / compact.length() + 1.0) / 3.0;
        if (jaroBound + 0.4 * (1.0 - jaroBound) < boundThreshold) {
            return -1.0;
        }
        double best = -1.0;
        String text = null;
        for (String order : customer.orders) {
            if (jaroBound + 0.1 * commonPrefix(order, compact) * (1.0 - jaroBound) < boundThreshold) {
                continue;
            }
            text = text == null ? compact.toString() : text;
            best = Math.max(best, NameSimilarityUtils.jaroWinklerPercentage(order, text));
        }
        return best;
    }

    private static int commonPrefix(String left, CharSequence right) {
        int limit = Math.min(4, Math.min(left.length(), right.length()));
        int prefix = 0;
        while (prefix < limit && left.charAt(prefix) == right.charAt(prefix)) {
            prefix++;
        }
        return prefix;
    }

    /** Fallback when the entries are not orders of the same words: the full computation. */
    private static Optional<MatchResult> scoreEveryOrder(ScreeningCandidate candidate, List<String> orders, CharSequence compact,
                                                         double jaroThreshold, double editThreshold) {
        String bestOrder = null;
        double bestEdit = -1.0;
        for (String order : orders) {
            int longer = Math.max(order.length(), compact.length());
            double edit = NameSimilarityUtils.editSimilarityFromDistance(FastSimilarity.levenshteinWithin(order, compact, longer), longer);
            if (edit > bestEdit) {
                bestEdit = edit;
                bestOrder = order;
            }
        }
        if (bestEdit < editThreshold) {
            return Optional.empty();
        }
        return withJaro(candidate, orders, compact, bestOrder, bestEdit, jaroThreshold, editThreshold);
    }

    private static Optional<MatchResult> withJaro(ScreeningCandidate candidate, List<String> orders, CharSequence compact,
                                                  String bestOrder, double bestEdit,
                                                  double jaroThreshold, double editThreshold) {
        double bestJaro = -1.0;
        for (String order : orders) {
            bestJaro = Math.max(bestJaro, NameSimilarityUtils.jaroWinklerPercentage(order, compact.toString()));
        }
        if (bestJaro < jaroThreshold) {
            return Optional.empty();
        }
        return Optional.of(MatchResult.fromCandidate(candidate, CandidateRoute.WORD_FILTER, bestOrder,
                bestEdit, bestJaro, bestEdit, jaroThreshold, editThreshold, Double.compare(bestEdit, 100.0) == 0));
    }

    /** The list name without noise words and spaces; same word rules as NamePreparationUtils, no regex. */
    static void compactWithoutNoise(String name, NoiseWords noiseWords, StringBuilder compact) {
        compact.setLength(0);
        if (name == null || name.isBlank()) {
            return;
        }
        String upper = name.toUpperCase(Locale.ROOT);               // the same object when it is upper case already
        int wordStart = 0;
        for (int i = 0; i < upper.length(); i++) {
            char c = upper.charAt(i);
            if (c == '-' || c == ',' || isRegexWhitespace(c)) {
                noiseWords.removeIfNoise(compact, wordStart);
                wordStart = compact.length();
            } else {
                compact.append(c);
            }
        }
        noiseWords.removeIfNoise(compact, wordStart);
    }

    /** A hash table of the noise words that can look up a piece of a text buffer. Immutable. */
    static final class NoiseWords {
        private final String[] table;

        NoiseWords(Set<String> words) {
            this.table = new String[Integer.highestOneBit(words.size() + 1) * 4];
            for (String word : words) {
                int slot = slot(word, 0);
                while (table[slot] != null) {
                    slot = slot + 1 & table.length - 1;
                }
                table[slot] = word;
            }
        }

        void removeIfNoise(StringBuilder text, int from) {
            if (from == text.length()) {
                return;
            }
            for (int slot = slot(text, from); table[slot] != null; slot = slot + 1 & table.length - 1) {
                if (table[slot].length() == text.length() - from && endsWith(text, from, table[slot])) {
                    text.setLength(from);
                    return;
                }
            }
        }

        private static boolean endsWith(StringBuilder text, int from, String word) {
            for (int i = 0; i < word.length(); i++) {
                if (text.charAt(from + i) != word.charAt(i)) {
                    return false;
                }
            }
            return true;
        }

        private int slot(CharSequence text, int from) {
            int hash = 0;
            for (int i = from; i < text.length(); i++) {
                hash = 31 * hash + text.charAt(i);
            }
            return (hash ^ hash >>> 16) & table.length - 1;
        }
    }

    /** Largest distance d with editSimilarityFromDistance(d, length) &gt;= threshold. */
    private static int maximumAllowedEdits(int length, double threshold) {
        for (int distance = 1; distance <= length; distance++) {
            if (NameSimilarityUtils.editSimilarityFromDistance(distance, length) < threshold) {
                return distance - 1;
            }
        }
        return length;
    }

    private static boolean isRegexWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\f' || c == '\r';
    }

    private static char[] sorted(String value) {
        char[] letters = value.toCharArray();
        Arrays.sort(letters);
        return letters;
    }

    private static void requirePercentage(double value, String field) {
        if (!Double.isFinite(value) || value < 0.0 || value > 100.0) {
            throw new IllegalArgumentException(field + " must be between 0 and 100");
        }
    }
}
