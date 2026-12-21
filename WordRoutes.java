package com.aml.screeningengine.wordroutes;

import org.apache.commons.text.similarity.JaroWinklerSimilarity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Word Filter (Oracle pass 4) and Word Match (Oracle pass 5): optimised scoring, the zero-miss Elasticsearch prefilters
 * for both routes, and the route label-cap budget check. One self-contained file; depends only on the JDK and
 * commons-text (already used by the engine for Jaro-Winkler).
 *
 * <h2>Contents</h2>
 * <ul>
 *   <li>{@link Text}: word splitting and noise removal, byte-for-byte the rules of {@code NamePreparationUtils}.</li>
 *   <li>{@link Similarity}: Jaro-Winkler and edit similarity with the engine's 2-decimal rounding, plus a banded
 *       Levenshtein that stops once the distance exceeds a limit.</li>
 *   <li>{@link WordFilter}: the Word Filter score. Same output as the previous {@code WordFilterBlock}
 *       (same customer order, same JW, same EDS, same tie rule), about 100 to 400 times faster.</li>
 *   <li>{@link WordMatch}: the Word Match decision. Same output as the previous {@code WordMatchBlock}, no regex.</li>
 *   <li>{@link Gate}: the WORD_FILTER index fields (sync job) and the query plan (screening).</li>
 *   <li>{@link EsRoutes}: the WORD_FILTER and WORD_MATCH route queries as Elasticsearch JSON.</li>
 *   <li>{@link LabelCaps}: start-up validation of the per-route label caps against {@code search.max_buckets}.</li>
 * </ul>
 *
 * <h2>Invariants that keep the prefilters zero-miss</h2>
 * <ol>
 *   <li>The gate threshold is the SAME value WordFilter is called with ({@code FR_WORD_MATCHES}).</li>
 *   <li>The gate customer is the SAME compact string WordFilter permutes (first compact permutation).</li>
 *   <li>The noise list in the query is the SAME prepared list WordFilter uses for this screening.</li>
 *   <li>The sync job builds index fields from the UNION of all entities' active noise words.</li>
 *   <li>The name passed to the sync helpers is exactly the string the engine later receives as the matched name.</li>
 * </ol>
 *
 * <h2>Operational notes</h2>
 * All classes are stateless and thread-safe; {@code Prepared} objects are immutable and may be shared across threads.
 * No method logs, and no exception message contains a name (customer or list): names are personal data.
 */
public final class WordRoutes {

    private WordRoutes() {
    }

    // =====================================================================================================================
    // Text
    // =====================================================================================================================

    /** Word splitting and noise removal, identical to {@code NamePreparationUtils} (no regex is compiled or run). */
    public static final class Text {

        private Text() {
        }

        /**
         * The words of a name as noise removal sees them: upper case (ROOT), '-' and ',' become spaces, trimmed,
         * split on runs of the characters the regex {@code \s} matches. A name made only of '-' and ',' has no words.
         *
         * @throws IllegalArgumentException if the name is null or blank (same as {@code NamePreparationUtils})
         */
        public static List<String> words(String name) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("name must not be blank");
            }
            return split(name);
        }

        /** The noise list prepared once per screening: non-blank entries, trimmed, upper case (ROOT). */
        public static Set<String> prepareNoiseWords(Collection<String> activeNoiseWords) {
            if (activeNoiseWords == null || activeNoiseWords.isEmpty()) {
                return Set.of();
            }
            Set<String> prepared = new LinkedHashSet<>();
            for (String word : activeNoiseWords) {
                if (word != null && !word.isBlank()) {
                    prepared.add(word.trim().toUpperCase(Locale.ROOT));
                }
            }
            return Set.copyOf(prepared);
        }

        /** The name without noise words and without spaces. {@code preparedNoiseWords} from {@link #prepareNoiseWords}. */
        public static String compactWithoutNoise(String name, Set<String> preparedNoiseWords) {
            Objects.requireNonNull(preparedNoiseWords, "preparedNoiseWords must not be null");
            StringBuilder compact = new StringBuilder(name == null ? 0 : name.length());
            for (String word : words(name)) {
                if (!preparedNoiseWords.contains(word)) {
                    compact.append(word);
                }
            }
            return compact.toString();
        }

        /** Same split as {@link #words} but a null or blank name gives no words (Word Match rule). */
        static List<String> split(String name) {
            if (name == null) {
                return List.of();
            }
            String normalized = name.toUpperCase(Locale.ROOT).replace('-', ' ').replace(',', ' ').trim();
            if (normalized.isEmpty()) {
                return List.of();
            }
            List<String> words = new ArrayList<>(8);
            int start = -1;
            for (int i = 0; i < normalized.length(); i++) {
                if (isRegexWhitespace(normalized.charAt(i))) {
                    if (start >= 0) {
                        words.add(normalized.substring(start, i));
                        start = -1;
                    }
                } else if (start < 0) {
                    start = i;
                }
            }
            if (start >= 0) {
                words.add(normalized.substring(start));
            }
            return words;
        }

        /** The characters matched by the Java regex {@code \s}. */
        private static boolean isRegexWhitespace(char c) {
            return c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\f' || c == '\r';
        }
    }

    // =====================================================================================================================
    // Similarity
    // =====================================================================================================================

    /** Similarity measures with the engine's rounding (2 decimals, half up via Math.round). */
    public static final class Similarity {

        private static final JaroWinklerSimilarity JARO_WINKLER = new JaroWinklerSimilarity();

        private Similarity() {
        }

        /** Jaro-Winkler as a percentage, rounded to 2 decimals (same as NameSimilarityUtils). */
        public static double jaroWinklerPercentage(String left, String right) {
            requireNames(left, right);
            return round(JARO_WINKLER.apply(left, right) * 100.0);
        }

        /** Edit similarity percentage: (1 - distance / longer) * 100, rounded to 2 decimals. */
        public static double editSimilarityPercentage(String left, String right) {
            requireNames(left, right);
            int longer = Math.max(left.length(), right.length());
            return editSimilarityFromDistance(levenshteinWithin(left, right, longer), longer);
        }

        /** The edit similarity for a known distance; the one formula every caller uses. */
        public static double editSimilarityFromDistance(int distance, int longerLength) {
            if (longerLength == 0) {
                return 100.0;
            }
            return round(Math.max(0.0, (1.0 - (double) distance / longerLength) * 100.0));
        }

        /** Largest distance d with {@code editSimilarityFromDistance(d, length) >= threshold}. */
        public static int maximumAllowedEdits(int length, double threshold) {
            for (int distance = 1; distance <= length; distance++) {
                if (editSimilarityFromDistance(distance, length) < threshold) {
                    return distance - 1;
                }
            }
            return length;
        }

        /**
         * Levenshtein distance (identical to commons-text LevenshteinDistance) when it is at most {@code maxDistance};
         * otherwise some value greater than {@code maxDistance}. Computes only the band |i - j| <= maxDistance and stops
         * as soon as a whole row is above the limit.
         */
        public static int levenshteinWithin(CharSequence left, CharSequence right, int maxDistance) {
            if (left == null || right == null) {
                throw new IllegalArgumentException("names must not be null");
            }
            if (maxDistance < 0) {
                throw new IllegalArgumentException("maxDistance must not be negative");
            }
            int n = left.length();
            int m = right.length();
            if (Math.abs(n - m) > maxDistance) {
                return maxDistance + 1;
            }
            if (n == 0 || m == 0) {
                return Math.max(n, m);
            }
            int over = maxDistance + 1;
            int[] previous = new int[m + 1];
            int[] current = new int[m + 1];
            for (int j = 0; j <= m; j++) {
                previous[j] = j <= maxDistance ? j : over;
            }
            for (int i = 1; i <= n; i++) {
                int from = Math.max(1, i - maxDistance);
                int to = Math.min(m, i + maxDistance);
                current[0] = i <= maxDistance ? i : over;
                if (from > 1) {
                    current[from - 1] = over;
                }
                int rowMinimum = current[0];
                char c = left.charAt(i - 1);
                for (int j = from; j <= to; j++) {
                    int cost = c == right.charAt(j - 1) ? 0 : 1;
                    int value = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1), previous[j - 1] + cost);
                    current[j] = Math.min(value, over);
                    rowMinimum = Math.min(rowMinimum, current[j]);
                }
                if (to < m) {
                    current[to + 1] = over;
                }
                if (rowMinimum > maxDistance) {
                    return over;
                }
                int[] swap = previous;
                previous = current;
                current = swap;
            }
            return previous[m];
        }

        static void requirePercentage(double value, String field) {
            if (!Double.isFinite(value) || value < 0.0 || value > 100.0) {
                throw new IllegalArgumentException(field + " must be between 0 and 100");
            }
        }

        private static void requireNames(String left, String right) {
            if (left == null || right == null) {
                throw new IllegalArgumentException("names must not be null");
            }
        }

        private static double round(double value) {
            return Math.round(value * 100.0) / 100.0;
        }
    }

    // =====================================================================================================================
    // Word Filter (Oracle pass 4)
    // =====================================================================================================================

    /**
     * Word Filter score. An alert needs some customer word order with edit similarity >= editThreshold AND the best
     * Jaro-Winkler over all orders >= jaroThreshold, against the list name cleaned with the ACTIVE noise list.
     *
     * <p>All orders have the same length and letters, so before any per-order work:
     * <ol>
     *   <li>length check: |customer - candidate| > k means no order can pass;</li>
     *   <li>letter check: shared letters < longer - k means no order can pass;</li>
     *   <li>Levenshtein per order limited to k (banded, early exit);</li>
     *   <li>Jaro-Winkler only for candidates that passed the edit threshold.</li>
     * </ol>
     * k = {@link Similarity#maximumAllowedEdits}. Tie rule kept: the reported order is the FIRST order with the highest
     * edit similarity (as the previous Stream.max).
     */
    public static final class WordFilter {

        private WordFilter() {
        }

        /** The scoring result. {@code exact} = edit similarity is exactly 100. */
        public record Score(String customerOrder, double editSimilarity, double jaroWinkler, boolean exact) {
        }

        /** Everything that depends only on the customer. Build ONCE per screening; immutable, thread-safe. */
        public static final class Prepared {
            private final List<String> orders;
            private final Set<String> preparedNoiseWords;
            private final boolean sameLettersInAllOrders;
            private final int length;
            private final char[] sortedLetters;

            private Prepared(List<String> orders, Set<String> preparedNoiseWords) {
                this.orders = List.copyOf(orders);
                this.preparedNoiseWords = preparedNoiseWords;
                this.length = orders.get(0).length();
                this.sortedLetters = sorted(orders.get(0));
                boolean same = true;
                for (String order : orders) {
                    if (order.length() != length || !Arrays.equals(sorted(order), sortedLetters)) {
                        same = false;
                        break;
                    }
                }
                this.sameLettersInAllOrders = same;
            }

            /** The compact customer the gate must be planned with (first order). */
            public String gateCustomer() {
                return orders.get(0);
            }

            /** The prepared noise list the WORD_FILTER query must use for its kept-words clause. */
            public Set<String> preparedNoiseWords() {
                return preparedNoiseWords;
            }
        }

        /**
         * @param compactCustomerOrders the cleaned customer word orders without spaces (compactPermutations)
         * @param activeNoiseWords      the noise list of the screening entity (raw; prepared here)
         */
        public static Prepared prepare(List<String> compactCustomerOrders, Collection<String> activeNoiseWords) {
            if (compactCustomerOrders == null || compactCustomerOrders.isEmpty()
                    || compactCustomerOrders.stream().anyMatch(order -> order == null || order.isBlank())) {
                throw new IllegalArgumentException("compactCustomerOrders must contain non-blank names");
            }
            if (activeNoiseWords == null) {
                throw new IllegalArgumentException("activeNoiseWords must not be null");
            }
            return new Prepared(compactCustomerOrders, Text.prepareNoiseWords(activeNoiseWords));
        }

        /**
         * @param customer       from {@link #prepare}
         * @param matchedName    the list name exactly as received from the index (not cleaned)
         * @param jaroThreshold  JARO_FILTER (0..100)
         * @param editThreshold  FR_WORD_MATCHES (0..100)
         * @return the score if the candidate alerts, otherwise empty
         */
        public static Optional<Score> score(Prepared customer, String matchedName, double jaroThreshold, double editThreshold) {
            Objects.requireNonNull(customer, "customer must not be null");
            Similarity.requirePercentage(jaroThreshold, "jaroThreshold");
            Similarity.requirePercentage(editThreshold, "editThreshold");

            String candidate = Text.compactWithoutNoise(matchedName, customer.preparedNoiseWords);
            if (candidate.isBlank()) {
                return Optional.empty();
            }
            if (!customer.sameLettersInAllOrders) {
                return scoreEveryOrder(customer.orders, candidate, jaroThreshold, editThreshold);
            }

            int longer = Math.max(customer.length, candidate.length());
            int maxEdits = Similarity.maximumAllowedEdits(longer, editThreshold);
            if (Math.abs(customer.length - candidate.length()) > maxEdits) {
                return Optional.empty();
            }
            if (sharedLetters(customer.sortedLetters, sorted(candidate)) < longer - maxEdits) {
                return Optional.empty();
            }

            String bestOrder = null;
            double bestEdit = -1.0;
            int bestDistance = maxEdits;
            for (String order : customer.orders) {
                int distance = Similarity.levenshteinWithin(order, candidate, bestDistance);
                if (distance > bestDistance) {
                    continue;
                }
                double edit = Similarity.editSimilarityFromDistance(distance, longer);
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
            double bestJaro = bestJaro(customer.orders, candidate);
            if (bestJaro < jaroThreshold) {
                return Optional.empty();
            }
            return Optional.of(new Score(bestOrder, bestEdit, bestJaro, Double.compare(bestEdit, 100.0) == 0));
        }

        /** Fallback when the entries are not orders of the same words: the previous full computation. */
        private static Optional<Score> scoreEveryOrder(List<String> orders, String candidate,
                                                       double jaroThreshold, double editThreshold) {
            String bestOrder = null;
            double bestEdit = -1.0;
            for (String order : orders) {
                double edit = Similarity.editSimilarityPercentage(order, candidate);
                if (edit > bestEdit) {
                    bestEdit = edit;
                    bestOrder = order;
                }
            }
            if (bestEdit < editThreshold) {
                return Optional.empty();
            }
            double bestJaro = bestJaro(orders, candidate);
            if (bestJaro < jaroThreshold) {
                return Optional.empty();
            }
            return Optional.of(new Score(bestOrder, bestEdit, bestJaro, Double.compare(bestEdit, 100.0) == 0));
        }

        private static double bestJaro(List<String> orders, String candidate) {
            double best = -1.0;
            for (String order : orders) {
                best = Math.max(best, Similarity.jaroWinklerPercentage(order, candidate));
            }
            return best;
        }

        private static int sharedLetters(char[] a, char[] b) {
            int i = 0;
            int j = 0;
            int shared = 0;
            while (i < a.length && j < b.length) {
                if (a[i] == b[j]) {
                    shared++;
                    i++;
                    j++;
                } else if (a[i] < b[j]) {
                    i++;
                } else {
                    j++;
                }
            }
            return shared;
        }

        private static char[] sorted(String value) {
            char[] letters = value.toCharArray();
            Arrays.sort(letters);
            return letters;
        }
    }

    // =====================================================================================================================
    // Word Match (Oracle pass 5)
    // =====================================================================================================================

    /**
     * Word Match decision. Word-count rule: a 1-word customer matches 1- or 2-word list names, otherwise the counts must
     * be equal. Every customer word must pair with its own list word: first exact words (customer words longer than 2
     * characters; at least one is required), then prefix or initial matches.
     */
    public static final class WordMatch {

        private WordMatch() {
        }

        /** The customer words, split once per screening; immutable, thread-safe. */
        public static final class Prepared {
            private final String normalizedCustomerName;
            private final String[] words;

            private Prepared(String normalizedCustomerName) {
                this.normalizedCustomerName = normalizedCustomerName;
                this.words = Text.split(normalizedCustomerName).toArray(new String[0]);
            }

            public String normalizedCustomerName() {
                return normalizedCustomerName;
            }

            public int wordCount() {
                return words.length;
            }

            public String initialsKey() {
                return WordMatch.initialsKey(normalizedCustomerName);
            }
        }

        public static Prepared prepare(String normalizedCustomerName) {
            if (normalizedCustomerName == null || normalizedCustomerName.isBlank()) {
                throw new IllegalArgumentException("normalizedCustomerName must not be blank");
            }
            return new Prepared(normalizedCustomerName);
        }

        /** @param matchedName the list name exactly as received from the index */
        public static boolean matches(Prepared customer, String matchedName) {
            Objects.requireNonNull(customer, "customer must not be null");
            if (matchedName == null) {
                throw new IllegalArgumentException("matchedName must not be null");
            }
            String[] customerWords = customer.words;
            List<String> candidateList = Text.split(matchedName);
            if (!wordCountsAllowed(customerWords.length, candidateList.size())) {
                return false;
            }
            String[] candidateWords = candidateList.toArray(new String[0]);
            boolean[] matchedCustomer = new boolean[customerWords.length];
            boolean[] matchedCandidate = new boolean[candidateWords.length];

            int exactMatches = 0;
            for (int c = 0; c < customerWords.length; c++) {
                if (customerWords[c].length() <= 2) {
                    continue;
                }
                for (int b = 0; b < candidateWords.length; b++) {
                    if (!matchedCandidate[b] && customerWords[c].equals(candidateWords[b])) {
                        matchedCustomer[c] = true;
                        matchedCandidate[b] = true;
                        exactMatches++;
                        break;
                    }
                }
            }
            if (exactMatches == 0) {
                return false;
            }
            for (int c = 0; c < customerWords.length; c++) {
                if (matchedCustomer[c]) {
                    continue;
                }
                for (int b = 0; b < candidateWords.length; b++) {
                    if (!matchedCandidate[b] && prefixOrInitialMatch(customerWords[c], candidateWords[b])) {
                        matchedCustomer[c] = true;
                        matchedCandidate[b] = true;
                        break;
                    }
                }
                if (!matchedCustomer[c]) {
                    return false;
                }
            }
            return true;
        }

        /** Number of words (index field {@code wordCount}); split exactly as {@link #matches} splits. */
        public static int wordCount(String name) {
            return Text.split(name).size();
        }

        /** Sorted first letters (index field {@code wordInitials}). "SMITH JOHN" gives "JS"; no words gives "". */
        public static String initialsKey(String name) {
            List<String> words = Text.split(name);
            char[] initials = new char[words.size()];
            for (int i = 0; i < initials.length; i++) {
                initials[i] = words.get(i).charAt(0);
            }
            Arrays.sort(initials);
            return new String(initials);
        }

        private static boolean wordCountsAllowed(int customerCount, int candidateCount) {
            if (customerCount == 1) {
                return candidateCount == 1 || candidateCount == 2;
            }
            return candidateCount == customerCount;
        }

        private static boolean prefixOrInitialMatch(String customerWord, String candidateWord) {
            if (customerWord.charAt(0) != candidateWord.charAt(0)) {
                return false;
            }
            if (customerWord.length() == 1 || candidateWord.length() == 1) {
                return true;
            }
            String shorter = customerWord.length() <= candidateWord.length() ? customerWord : candidateWord;
            String longer = customerWord.length() > candidateWord.length() ? customerWord : candidateWord;
            return longer.startsWith(shorter);
        }
    }

    // =====================================================================================================================
    // Gate: WORD_FILTER prefilter (index side + query side)
    // =====================================================================================================================

    /**
     * Zero-miss Elasticsearch prefilter for the WORD_FILTER route.
     *
     * <p>Word Filter alerts only if, for the list name cleaned with the active noise list (length c) and the customer
     * (length a), with k(L) = edits allowed at length L: |c - a| <= k(max(a, c)) and shared letters >= max(a, c) - k.
     * The index cannot know the active noise list, so it stores the letters of every FORM of the name: the name with
     * any subset of its removable words (words that are noise in at least one entity list) taken out. The query asks,
     * per possible length, for the letters that length needs. A name whose kept word became noise later, and a name
     * that is not gated, always pass.
     *
     * <p>Token format (index and query): {@code B<bucket>_<letter>_<occurrence>}, e.g. {@code B11_M_2}. Letters A-Z and
     * 0-9 as they are, any other char as {@code X} + 4 upper-case hex digits. Lengths count Java chars, like Word Filter.
     */
    public static final class Gate {

        /**
         * Version of the token format. The sync job (index side) and the engine (query side) MUST run the same version;
         * any change to tokens, buckets or forms needs a new version, a full re-sync, and only then the engine change.
         */
        public static final int TOKEN_FORMAT_VERSION = 1;

        /** Above this many removable words the name is stored ungated (always passes): at most 2^8 = 256 forms. */
        public static final int MAX_REMOVABLE_WORDS = 8;

        /** Lengths up to this have their own bucket; longer lengths share buckets about 10% wide. */
        public static final int EXACT_LENGTH_LIMIT = 24;

        private static final int[] BUCKET_STARTS = bucketStarts();

        private Gate() {
        }

        /** What the sync job writes for one searchable name. {@code gated == false}: write no tokens. */
        public record IndexFields(List<String> letterTokens, List<String> keptWords, boolean gated) {
            public IndexFields {
                letterTokens = List.copyOf(letterTokens);
                keptWords = List.copyOf(keptWords);
            }
        }

        /** One should-clause: at least {@code minimumShouldMatch} of {@code tokens}. */
        public record BucketClause(int bucket, int minimumShouldMatch, List<String> tokens) {
            public BucketClause {
                tokens = List.copyOf(tokens);
            }
        }

        /**
         * SYNC JOB, once per searchable name.
         *
         * @param name               the name exactly as the engine later receives it as the matched name
         * @param preparedUnionNoise {@link Text#prepareNoiseWords} of the UNION of all entities' active noise words
         * @return the index fields; a null/blank name or more than {@link #MAX_REMOVABLE_WORDS} removable words gives an
         *         ungated result (always passes the gate)
         */
        public static IndexFields indexFields(String name, Set<String> preparedUnionNoise) {
            Objects.requireNonNull(preparedUnionNoise, "preparedUnionNoise must not be null");
            if (name == null || name.isBlank()) {
                return new IndexFields(List.of(), List.of(), false);
            }
            List<String> words = Text.words(name);
            List<String> removable = new ArrayList<>();
            Set<String> kept = new LinkedHashSet<>();
            for (String word : new LinkedHashSet<>(words)) {
                if (preparedUnionNoise.contains(word)) {
                    removable.add(word);
                } else {
                    kept.add(word);
                }
            }
            if (words.isEmpty() || removable.size() > MAX_REMOVABLE_WORDS) {
                return new IndexFields(List.of(), List.copyOf(kept), false);
            }
            Set<String> tokens = new LinkedHashSet<>();
            Set<String> forms = new LinkedHashSet<>();
            for (int mask = 0; mask < (1 << removable.size()); mask++) {
                StringBuilder form = new StringBuilder();
                for (String word : words) {
                    int index = removable.indexOf(word);
                    if (index < 0 || (mask & (1 << index)) == 0) {
                        form.append(word);
                    }
                }
                if (form.length() == 0 || !forms.add(form.toString())) {
                    continue;
                }
                tokens.addAll(tagged(letterTokens(form.toString()), bucket(form.length())));
            }
            return new IndexFields(List.copyOf(tokens), List.copyOf(kept), true);
        }

        /**
         * SCREENING, once per screening. An empty list means no gate is possible (threshold 0): send the route ungated.
         *
         * @param compactCustomer the compact cleaned customer ({@link WordFilter.Prepared#gateCustomer()})
         * @param editThreshold   the SAME FR_WORD_MATCHES value Word Filter is scored with
         */
        public static List<BucketClause> plan(String compactCustomer, double editThreshold) {
            if (compactCustomer == null || compactCustomer.isEmpty()) {
                throw new IllegalArgumentException("compactCustomer must not be empty");
            }
            Similarity.requirePercentage(editThreshold, "editThreshold");
            if (editThreshold == 0.0) {
                return List.of();
            }
            int a = compactCustomer.length();
            int lowest = Math.max(1, a - Similarity.maximumAllowedEdits(a, editThreshold));
            int highest = longestCandidate(a, editThreshold);
            Map<Integer, Integer> needByBucket = new LinkedHashMap<>();
            for (int c = lowest; c <= highest; c++) {
                int longer = Math.max(a, c);
                int need = longer - Similarity.maximumAllowedEdits(longer, editThreshold);
                needByBucket.merge(bucket(c), need, Math::min);
            }
            List<String> letters = letterTokens(compactCustomer);
            List<BucketClause> clauses = new ArrayList<>(needByBucket.size());
            for (Map.Entry<Integer, Integer> entry : needByBucket.entrySet()) {
                clauses.add(new BucketClause(entry.getKey(), Math.max(1, entry.getValue()), tagged(letters, entry.getKey())));
            }
            return List.copyOf(clauses);
        }

        /** Largest list length c >= a that can still reach the threshold: c - a <= k(c). */
        public static int longestCandidate(int a, double threshold) {
            if (threshold <= 0.0) {
                throw new IllegalArgumentException("threshold must be above 0");
            }
            int c = a;
            while ((c + 1) - a <= Similarity.maximumAllowedEdits(c + 1, threshold)) {
                c++;
            }
            return c;
        }

        /** Exact bucket up to 24, then integer buckets about 10% wide; identical on index and query side. */
        public static int bucket(int length) {
            if (length <= EXACT_LENGTH_LIMIT) {
                return length;
            }
            int index = 0;
            while (index + 1 < BUCKET_STARTS.length && BUCKET_STARTS[index + 1] <= length) {
                index++;
            }
            return EXACT_LENGTH_LIMIT + 1 + index;
        }

        /** One token per character occurrence: "AAB" gives A_1 A_2 B_1. */
        static List<String> letterTokens(String compact) {
            Map<String, Integer> seen = new LinkedHashMap<>();
            List<String> tokens = new ArrayList<>(compact.length());
            for (int i = 0; i < compact.length(); i++) {
                String letter = encode(compact.charAt(i));
                tokens.add(letter + "_" + seen.merge(letter, 1, Integer::sum));
            }
            return tokens;
        }

        private static List<String> tagged(List<String> tokens, int bucket) {
            String prefix = "B" + bucket + "_";
            List<String> out = new ArrayList<>(tokens.size());
            for (String token : tokens) {
                out.add(prefix + token);
            }
            return out;
        }

        private static String encode(char c) {
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
                return String.valueOf(c);
            }
            return String.format(Locale.ROOT, "X%04X", (int) c);
        }

        private static int[] bucketStarts() {
            List<Integer> starts = new ArrayList<>();
            int start = EXACT_LENGTH_LIMIT + 1;
            while (start <= 100_000) {
                starts.add(start);
                start += Math.max(1, start / 10);
            }
            return starts.stream().mapToInt(Integer::intValue).toArray();
        }
    }

    // =====================================================================================================================
    // Elasticsearch route queries (JSON, client independent)
    // =====================================================================================================================

    /**
     * The WORD_FILTER and WORD_MATCH route queries as Elasticsearch query JSON (the part inside the searchable-names
     * nested query). Use with the Java API client: {@code Query.of(q -> q.withJson(new StringReader(json)))}, then wrap
     * with the existing {@code createEnglishRoute(route, query)} so the matchedNameField filter and {@code _name} stay
     * as today.
     */
    public static final class EsRoutes {

        private EsRoutes() {
        }

        /** Full field paths. {@link #of(String)} builds them under the nested path, e.g. "searchableNames". */
        public record FieldNames(String name, String wfLetterTokens, String wfKeptWords, String wfGated,
                                 String wordCount, String wordInitials) {
            public FieldNames {
                Objects.requireNonNull(name, "name");
                Objects.requireNonNull(wfLetterTokens, "wfLetterTokens");
                Objects.requireNonNull(wfKeptWords, "wfKeptWords");
                Objects.requireNonNull(wfGated, "wfGated");
                Objects.requireNonNull(wordCount, "wordCount");
                Objects.requireNonNull(wordInitials, "wordInitials");
            }

            public static FieldNames of(String nestedPath) {
                String p = nestedPath + ".";
                return new FieldNames(p + "name", p + "wfLetterTokens", p + "wfKeptWords", p + "wfGated",
                        p + "wordCount", p + "wordInitials");
            }
        }

        /**
         * WORD_FILTER route: the unchanged significant-words match (Oracle CONTAINS) AND the gate. With an empty gate
         * plan only the significant-words match is returned.
         */
        public static String wordFilterRoute(List<String> significantWords, List<Gate.BucketClause> gate,
                                             Set<String> preparedActiveNoise, FieldNames fields) {
            requireWords(significantWords);
            Objects.requireNonNull(gate, "gate must not be null");
            Objects.requireNonNull(preparedActiveNoise, "preparedActiveNoise must not be null");
            Objects.requireNonNull(fields, "fields must not be null");
            String words = significantWordsMatch(significantWords, fields);
            if (gate.isEmpty()) {
                return words;
            }
            List<String> pass = new ArrayList<>(gate.size() + 2);
            for (Gate.BucketClause clause : gate) {
                pass.add("{\"match\":{" + str(fields.wfLetterTokens()) + ":{\"query\":" + str(String.join(" ", clause.tokens()))
                        + ",\"operator\":\"or\",\"minimum_should_match\":" + str(Integer.toString(clause.minimumShouldMatch())) + "}}}");
            }
            if (!preparedActiveNoise.isEmpty()) {
                pass.add("{\"terms\":{" + str(fields.wfKeptWords()) + ":" + strArray(preparedActiveNoise) + "}}");
            }
            pass.add("{\"bool\":{\"must_not\":[{\"term\":{" + str(fields.wfGated()) + ":{\"value\":true}}}]}}");
            String gateQuery = "{\"bool\":{\"should\":[" + String.join(",", pass) + "],\"minimum_should_match\":1}}";
            return "{\"bool\":{\"filter\":[" + words + "," + gateQuery + "]}}";
        }

        /**
         * WORD_MATCH route: the significant-words match AND the word-match key. 1-word customer: wordCount 1..2;
         * 2+ words: wordInitials equal. Records synced before the fields existed (no wordCount) always pass.
         */
        public static String wordMatchRoute(List<String> significantWords, WordMatch.Prepared customer, FieldNames fields) {
            requireWords(significantWords);
            Objects.requireNonNull(customer, "customer must not be null");
            Objects.requireNonNull(fields, "fields must not be null");
            if (customer.wordCount() == 0) {
                throw new IllegalArgumentException("customer has no words");
            }
            String key = customer.wordCount() == 1
                    ? "{\"range\":{" + str(fields.wordCount()) + ":{\"gte\":1,\"lte\":2}}}"
                    : "{\"term\":{" + str(fields.wordInitials()) + ":{\"value\":" + str(customer.initialsKey()) + "}}}";
            String notSynced = "{\"bool\":{\"must_not\":[{\"exists\":{\"field\":" + str(fields.wordCount()) + "}}]}}";
            String filter = "{\"bool\":{\"should\":[" + key + "," + notSynced + "],\"minimum_should_match\":1}}";
            return "{\"bool\":{\"filter\":[" + significantWordsMatch(significantWords, fields) + "," + filter + "]}}";
        }

        private static String significantWordsMatch(List<String> words, FieldNames fields) {
            return "{\"match\":{" + str(fields.name()) + ":{\"query\":" + str(String.join(" ", words))
                    + ",\"operator\":\"or\",\"minimum_should_match\":\"1\"}}}";
        }

        private static void requireWords(List<String> words) {
            if (words == null || words.isEmpty() || words.stream().anyMatch(w -> w == null || w.isBlank())) {
                throw new IllegalArgumentException("significantWords must contain non-blank words");
            }
        }

        private static String strArray(Collection<String> values) {
            List<String> out = new ArrayList<>(values.size());
            for (String value : values) {
                out.add(str(value));
            }
            return "[" + String.join(",", out) + "]";
        }

        /** JSON string literal with full escaping (quotes, backslash, all control characters). */
        static String str(String value) {
            StringBuilder b = new StringBuilder(value.length() + 2).append('"');
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                switch (c) {
                    case '"' -> b.append("\\\"");
                    case '\\' -> b.append("\\\\");
                    case '\n' -> b.append("\\n");
                    case '\r' -> b.append("\\r");
                    case '\t' -> b.append("\\t");
                    case '\b' -> b.append("\\b");
                    case '\f' -> b.append("\\f");
                    default -> {
                        if (c < 0x20 || c == '\u2028' || c == '\u2029') {
                            b.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                        } else {
                            b.append(c);
                        }
                    }
                }
            }
            return b.append('"').toString();
        }
    }

    // =====================================================================================================================
    // Label caps
    // =====================================================================================================================

    /**
     * Start-up check of the per-route label caps (terms aggregation sizes). Every route returns at most its cap; all
     * routes of one request together must stay under the cluster's {@code search.max_buckets}, otherwise the whole
     * screening request fails. Call once at application start and fail fast.
     */
    public static final class LabelCaps {

        /** Elasticsearch default for {@code search.max_buckets}. */
        public static final int ES_DEFAULT_MAX_BUCKETS = 65_536;

        private LabelCaps() {
        }

        /**
         * @param capsByRoute         route name to label cap, for every route that can be in ONE request
         * @param searchMaxBuckets    the cluster's search.max_buckets
         * @param otherBucketsPerRequest buckets used by other aggregations in the same request (0 if none)
         * @throws IllegalStateException with every problem found, if the configuration is unsafe
         */
        public static void validate(Map<String, Integer> capsByRoute, int searchMaxBuckets, int otherBucketsPerRequest) {
            Objects.requireNonNull(capsByRoute, "capsByRoute must not be null");
            List<String> problems = new ArrayList<>();
            long total = otherBucketsPerRequest;
            for (Map.Entry<String, Integer> entry : capsByRoute.entrySet()) {
                Integer cap = entry.getValue();
                if (cap == null || cap < 1) {
                    problems.add("label cap of route " + entry.getKey() + " must be at least 1");
                } else {
                    total += cap;
                }
            }
            if (searchMaxBuckets < 1) {
                problems.add("search.max_buckets must be at least 1");
            } else if (total > searchMaxBuckets) {
                problems.add("label caps total " + total + " exceed search.max_buckets " + searchMaxBuckets);
            }
            if (!problems.isEmpty()) {
                throw new IllegalStateException(String.join("; ", problems));
            }
        }
    }
}
