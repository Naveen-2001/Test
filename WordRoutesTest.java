package com.aml.screeningengine.wordroutes;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Equivalence and zero-miss tests for {@link WordRoutes}. Pure JUnit 5, no Spring, no Elasticsearch.
 *
 * <ul>
 *   <li>Scoring: the optimised Word Filter and Word Match give exactly the same output as the previous implementations
 *       (reproduced below as {@code Legacy}).</li>
 *   <li>Prefilters: whenever the previous Word Filter / Word Match alerts, the WORD_FILTER gate / WORD_MATCH key lets
 *       the name through (Elasticsearch is emulated by {@code passesGate}).</li>
 * </ul>
 * Fixed seeds: every run checks the same cases.
 */
class WordRoutesTest {

    private static final double[] EDIT_THRESHOLDS = {0.0, 50.0, 60.0, 70.0, 75.0, 77.78, 80.0, 85.0, 90.0, 100.0};
    private static final double[] JARO_THRESHOLDS = {0.0, 70.0, 80.0, 90.0};

    private static final List<String> VOCABULARY = List.of(
            "MOHAMMED", "MOHAMED", "MUHAMMAD", "ALI", "AL", "BIN", "BINT", "ABU", "ABD", "HASSAN", "HUSSEIN", "AHMAD",
            "AHMED", "KHAN", "EL", "DE", "LA", "VAN", "DER", "OOO", "LLC", "LTD", "CO", "TRADING", "GENERAL", "COMPANY",
            "PARS", "PETROCHEMICAL", "SHIPPING", "JOHN", "JON", "SMITH", "SMYTHE", "J", "S", "IVAN", "IVANOV", "PETROV",
            "O'NEIL", "NGUYEN", "VAN", "ANH", "A", "B", "ZZ", "MOHAMMEDALI", "ALMAZ", "ANTEI", "KONTSERNA", "PVO");

    private static final List<String> NOISE_POOL = List.of(
            "AL", "BIN", "BINT", "ABU", "ABD", "EL", "DE", "LA", "VAN", "DER", "OOO", "LLC", "LTD", "CO", "COMPANY",
            "GENERAL", "TRADING", "A");

    // ----------------------------------------------------------------------------------------------- similarity / text

    @Test
    void levenshteinWithinEqualsFullDistanceWhenWithinLimit() {
        Random random = new Random(11);
        for (int i = 0; i < 200_000; i++) {
            String left = randomString(random, "ABCDE", random.nextInt(14));
            String right = randomString(random, "ABCDE", random.nextInt(14));
            int limit = random.nextInt(9);
            int full = Legacy.levenshtein(left, right);
            int banded = WordRoutes.Similarity.levenshteinWithin(left, right, limit);
            if (full <= limit) {
                assertEquals(full, banded, "distance within limit for " + left + "/" + right);
            } else {
                assertTrue(banded > limit, "above limit must be reported above limit for " + left + "/" + right);
            }
        }
    }

    @Test
    void splitEqualsTheRegexSplit() {
        Random random = new Random(12);
        String alphabet = "AB c-,\t\n\u000B\f\r\u001C\u00A0e";
        for (int i = 0; i < 200_000; i++) {
            String name = randomString(random, alphabet, random.nextInt(12));
            assertEquals(Legacy.words(name), WordRoutes.Text.split(name), "split of [" + name + "]");
        }
    }

    @Test
    void noiseWordsArePreparedLikeBefore() {
        Set<String> raw = new LinkedHashSet<>(Arrays.asList(" al ", "Bin", null, "  ", "ltd"));
        assertEquals(Set.of("AL", "BIN", "LTD"), WordRoutes.Text.prepareNoiseWords(raw), "prepared noise");
        assertEquals(Set.of(), WordRoutes.Text.prepareNoiseWords(null), "null noise list");
    }

    // ----------------------------------------------------------------------------------------------- Word Filter

    @Test
    void wordFilterGivesExactlyTheLegacyResult() {
        Random random = new Random(13);
        int comparisons = 0;
        int alerts = 0;
        for (int customerIndex = 0; customerIndex < 120; customerIndex++) {
            List<String> customerWords = randomWords(random, 1 + random.nextInt(4));
            Set<String> noise = randomNoise(random);
            List<String> cleaned = customerWords.stream()
                    .filter(w -> !noise.contains(w)).collect(Collectors.toList());
            if (cleaned.isEmpty()) {
                continue;
            }
            List<String> orders = Legacy.compactOrders(cleaned);
            WordRoutes.WordFilter.Prepared prepared = WordRoutes.WordFilter.prepare(orders, noise);
            for (int candidateIndex = 0; candidateIndex < 25; candidateIndex++) {
                String candidate = mutate(random, String.join(" ", customerWords));
                if (Legacy.normalizesToNothing(candidate)) {
                    continue;                                       // documented difference: legacy threw here
                }
                for (double edit : EDIT_THRESHOLDS) {
                    for (double jaro : JARO_THRESHOLDS) {
                        Optional<WordRoutes.WordFilter.Score> expected = Legacy.wordFilter(orders, noise, candidate, jaro, edit);
                        Optional<WordRoutes.WordFilter.Score> actual = WordRoutes.WordFilter.score(prepared, candidate, jaro, edit);
                        assertEquals(expected, actual, "word filter edit=" + edit + " jaro=" + jaro);
                        comparisons++;
                        alerts += actual.isPresent() ? 1 : 0;
                    }
                }
            }
        }
        assertTrue(comparisons > 50_000, "enough comparisons: " + comparisons);
        assertTrue(alerts > 1_000, "enough alerts to be meaningful: " + alerts);
    }

    @Test
    void wordFilterHandlesNamesWithoutLetters() {
        WordRoutes.WordFilter.Prepared prepared = WordRoutes.WordFilter.prepare(List.of("JOHNSMITH"), Set.of());
        assertFalse(WordRoutes.WordFilter.score(prepared, "-", 0, 0).isPresent(), "a name of only '-' never alerts");
        assertThrows(IllegalArgumentException.class, () -> WordRoutes.WordFilter.score(prepared, "  ", 0, 0));
        assertThrows(IllegalArgumentException.class, () -> WordRoutes.WordFilter.score(prepared, "JOHN", 101, 0));
        assertThrows(IllegalArgumentException.class, () -> WordRoutes.WordFilter.prepare(List.of(" "), Set.of()));
    }

    // ----------------------------------------------------------------------------------------------- Word Match

    @Test
    void wordMatchGivesExactlyTheLegacyResult() {
        Random random = new Random(14);
        int alerts = 0;
        for (int i = 0; i < 60_000; i++) {
            String customer = String.join(" ", randomWords(random, 1 + random.nextInt(4)));
            String candidate = random.nextBoolean() ? mutateWords(random, customer)
                    : String.join(" ", randomWords(random, 1 + random.nextInt(4)));
            boolean expected = Legacy.wordMatch(customer, candidate);
            boolean actual = WordRoutes.WordMatch.matches(WordRoutes.WordMatch.prepare(customer), candidate);
            assertEquals(expected, actual, "word match " + customer + " / " + candidate);
            alerts += actual ? 1 : 0;
        }
        assertTrue(alerts > 1_000, "enough alerts to be meaningful: " + alerts);
    }

    @Test
    void wordMatchKeysNeverDropAnAlert() {
        Random random = new Random(15);
        int alerts = 0;
        int removed = 0;
        for (int i = 0; i < 300_000; i++) {
            String customer = String.join(" ", randomWords(random, 1 + random.nextInt(4)));
            String candidate = random.nextBoolean() ? mutateWords(random, customer)
                    : String.join(" ", randomWords(random, 1 + random.nextInt(4)));
            WordRoutes.WordMatch.Prepared prepared = WordRoutes.WordMatch.prepare(customer);
            boolean keyPasses = prepared.wordCount() == 1
                    ? WordRoutes.WordMatch.wordCount(candidate) >= 1 && WordRoutes.WordMatch.wordCount(candidate) <= 2
                    : prepared.initialsKey().equals(WordRoutes.WordMatch.initialsKey(candidate));
            if (WordRoutes.WordMatch.matches(prepared, candidate)) {
                alerts++;
                assertTrue(keyPasses, "WORD_MATCH key dropped an alert: " + customer + " / " + candidate);
            } else if (!keyPasses) {
                removed++;
            }
        }
        assertTrue(alerts > 1_000 && removed > 10_000, "meaningful: alerts=" + alerts + " removed=" + removed);
    }

    // ----------------------------------------------------------------------------------------------- Gate

    @Test
    void gateNeverDropsAWordFilterAlert() {
        Random random = new Random(16);
        int alerts = 0;
        int removed = 0;
        for (int round = 0; round < 400; round++) {
            Set<String> union = randomNoise(random);
            union.addAll(randomNoise(random));
            Set<String> preparedUnion = WordRoutes.Text.prepareNoiseWords(union);

            // the active list: a subset of the union, sometimes plus a word added AFTER the names were indexed
            Set<String> active = new LinkedHashSet<>();
            for (String word : union) {
                if (random.nextInt(3) > 0) {
                    active.add(word);
                }
            }
            if (random.nextInt(4) == 0) {
                active.add(VOCABULARY.get(random.nextInt(VOCABULARY.size())));
            }
            Set<String> preparedActive = WordRoutes.Text.prepareNoiseWords(active);

            List<String> customerWords = randomWords(random, 1 + random.nextInt(4));
            List<String> cleaned = customerWords.stream().filter(w -> !preparedActive.contains(w)).collect(Collectors.toList());
            if (cleaned.isEmpty()) {
                continue;
            }
            WordRoutes.WordFilter.Prepared customer = WordRoutes.WordFilter.prepare(Legacy.compactOrders(cleaned), active);

            for (int c = 0; c < 60; c++) {
                String listName = random.nextBoolean() ? mutate(random, String.join(" ", customerWords))
                        : String.join(" ", randomWords(random, 1 + random.nextInt(5)));
                if (Legacy.normalizesToNothing(listName)) {
                    continue;
                }
                WordRoutes.Gate.IndexFields fields = WordRoutes.Gate.indexFields(listName, preparedUnion);
                for (double edit : EDIT_THRESHOLDS) {
                    List<WordRoutes.Gate.BucketClause> plan = WordRoutes.Gate.plan(customer.gateCustomer(), edit);
                    boolean passes = passesGate(fields, plan, preparedActive);
                    if (WordRoutes.WordFilter.score(customer, listName, 0.0, edit).isPresent()) {
                        alerts++;
                        assertTrue(passes, "gate dropped an alert at FR " + edit + ": " + listName);
                    } else if (!passes) {
                        removed++;
                    }
                }
            }
        }
        assertTrue(alerts > 5_000 && removed > 20_000, "meaningful: alerts=" + alerts + " removed=" + removed);
    }

    @Test
    void gateBucketsAndPlanAreStable() {
        assertEquals(24, WordRoutes.Gate.bucket(24), "exact bucket");
        assertEquals(25, WordRoutes.Gate.bucket(25), "first shared bucket");
        assertEquals(WordRoutes.Gate.bucket(25), WordRoutes.Gate.bucket(26), "25 and 26 share a bucket");
        assertTrue(WordRoutes.Gate.plan("MOHAMMEDALI", 0.0).isEmpty(), "threshold 0 means no gate");

        // worked example of the guide: MOHAMMEDALI at FR 80 -> lengths 9..13, need 9/9/9/10/11
        List<WordRoutes.Gate.BucketClause> plan = WordRoutes.Gate.plan("MOHAMMEDALI", 80.0);
        Map<Integer, Integer> need = new LinkedHashMap<>();
        plan.forEach(clause -> need.put(clause.bucket(), clause.minimumShouldMatch()));
        assertEquals(Map.of(9, 9, 10, 9, 11, 9, 12, 10, 13, 11), need, "plan for MOHAMMEDALI at 80");
        assertEquals("B9_M_1", plan.get(0).tokens().get(0), "token format");

        // golden index example: the sync job and the engine must produce exactly these tokens (format version 1)
        assertEquals(1, WordRoutes.Gate.TOKEN_FORMAT_VERSION, "token format version");
        WordRoutes.Gate.IndexFields golden = WordRoutes.Gate.indexFields("Mohammed Al-Ali", Set.of("AL"));
        assertTrue(golden.gated(), "golden name is gated");
        assertEquals(List.of("MOHAMMED", "ALI"), golden.keptWords(), "golden kept words");
        assertEquals(24, golden.letterTokens().size(), "golden token count (forms of length 13 and 11)");
        assertEquals(List.of("B13_M_1", "B13_O_1", "B13_H_1"), golden.letterTokens().subList(0, 3), "golden first tokens");
        assertEquals(List.of("B11_L_1", "B11_I_1"), golden.letterTokens().subList(22, 24), "golden last tokens");

        WordRoutes.Gate.IndexFields ungated = WordRoutes.Gate.indexFields(" ", Set.of());
        assertFalse(ungated.gated(), "blank name is stored ungated");
        assertTrue(WordRoutes.Gate.indexFields("JOSÉ", Set.of()).letterTokens().contains("B4_X00C9_1"),
                "non A-Z characters are hex-encoded in upper case");
    }

    // ----------------------------------------------------------------------------------------------- ES JSON

    @Test
    void routeJsonIsValidAndCarriesEveryClause() {
        WordRoutes.EsRoutes.FieldNames fields = WordRoutes.EsRoutes.FieldNames.of("searchableNames");
        List<WordRoutes.Gate.BucketClause> plan = WordRoutes.Gate.plan("MOHAMMEDALI", 80.0);
        String wordFilter = WordRoutes.EsRoutes.wordFilterRoute(List.of("MOHAMMED", "ALI"), plan, Set.of("AL"), fields);
        assertTrue(Json.isValid(wordFilter), "WORD_FILTER JSON must be valid: " + wordFilter);
        assertTrue(wordFilter.contains("\"searchableNames.wfLetterTokens\""), "letter clause");
        assertTrue(wordFilter.contains("\"terms\":{\"searchableNames.wfKeptWords\":[\"AL\"]}"), "kept-words clause");
        assertTrue(wordFilter.contains("\"must_not\":[{\"term\":{\"searchableNames.wfGated\":{\"value\":true}}}]"), "ungated clause");
        assertEquals(plan.size(), count(wordFilter, "\"searchableNames.wfLetterTokens\""), "one clause per bucket");

        String noGate = WordRoutes.EsRoutes.wordFilterRoute(List.of("ALI"), List.of(), Set.of(), fields);
        assertTrue(Json.isValid(noGate) && !noGate.contains("wfLetterTokens"), "no gate at threshold 0");

        String oneWord = WordRoutes.EsRoutes.wordMatchRoute(List.of("SMITH"), WordRoutes.WordMatch.prepare("SMITH"), fields);
        assertTrue(Json.isValid(oneWord) && oneWord.contains("\"gte\":1,\"lte\":2"), "1-word key");
        String twoWords = WordRoutes.EsRoutes.wordMatchRoute(List.of("JOHN", "SMITH"),
                WordRoutes.WordMatch.prepare("SMITH JOHN"), fields);
        assertTrue(Json.isValid(twoWords) && twoWords.contains("{\"value\":\"JS\"}"), "2-word key");

        String hostile = WordRoutes.EsRoutes.wordFilterRoute(List.of("A\"B\\C\u0001"), List.of(), Set.of(), fields);
        assertTrue(Json.isValid(hostile), "escaping of quotes, backslashes and control characters");
    }

    // ----------------------------------------------------------------------------------------------- label caps

    @Test
    void labelCapsAreValidatedAgainstMaxBuckets() {
        Map<String, Integer> caps = new LinkedHashMap<>();
        caps.put("FUZZY", 20_000);
        caps.put("WORD_FILTER", 20_000);
        caps.put("WORD_MATCH", 20_000);
        WordRoutes.LabelCaps.validate(caps, WordRoutes.LabelCaps.ES_DEFAULT_MAX_BUCKETS, 0);
        caps.put("PERCENTAGE", 10_000);
        assertThrows(IllegalStateException.class,
                () -> WordRoutes.LabelCaps.validate(caps, WordRoutes.LabelCaps.ES_DEFAULT_MAX_BUCKETS, 0));
        caps.put("PERCENTAGE", 0);
        assertThrows(IllegalStateException.class, () -> WordRoutes.LabelCaps.validate(caps, 100_000, 0));
    }

    // ================================================================================================= helpers

    /** What Elasticsearch does with the WORD_FILTER gate. */
    private static boolean passesGate(WordRoutes.Gate.IndexFields fields, List<WordRoutes.Gate.BucketClause> plan,
                                      Set<String> preparedActive) {
        if (plan.isEmpty() || !fields.gated()) {
            return true;
        }
        for (String kept : fields.keptWords()) {
            if (preparedActive.contains(kept)) {
                return true;
            }
        }
        Set<String> stored = new HashSet<>(fields.letterTokens());
        for (WordRoutes.Gate.BucketClause clause : plan) {
            int matched = 0;
            for (String token : clause.tokens()) {
                if (stored.contains(token)) {
                    matched++;
                }
            }
            if (matched >= clause.minimumShouldMatch()) {
                return true;
            }
        }
        return false;
    }

    private static List<String> randomWords(Random random, int count) {
        List<String> words = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            words.add(VOCABULARY.get(random.nextInt(VOCABULARY.size())));
        }
        return words;
    }

    private static Set<String> randomNoise(Random random) {
        Set<String> noise = new LinkedHashSet<>();
        int size = random.nextInt(6);
        for (int i = 0; i < size; i++) {
            noise.add(NOISE_POOL.get(random.nextInt(NOISE_POOL.size())));
        }
        return noise;
    }

    /** Typical list-side variation: letter typo, dropped/added/swapped letter, word swap, extra word, punctuation. */
    private static String mutate(Random random, String name) {
        StringBuilder b = new StringBuilder(name);
        int edits = random.nextInt(4);
        for (int e = 0; e < edits && b.length() > 0; e++) {
            int p = random.nextInt(b.length());
            switch (random.nextInt(7)) {
                case 0 -> b.setCharAt(p, (char) ('A' + random.nextInt(26)));
                case 1 -> b.deleteCharAt(p);
                case 2 -> b.insert(p, (char) ('A' + random.nextInt(26)));
                case 3 -> {
                    if (p + 1 < b.length()) {
                        char c = b.charAt(p);
                        b.setCharAt(p, b.charAt(p + 1));
                        b.setCharAt(p + 1, c);
                    }
                }
                case 4 -> b.insert(p, '-');
                case 5 -> b.append(' ').append(NOISE_POOL.get(random.nextInt(NOISE_POOL.size())));
                default -> b.insert(0, VOCABULARY.get(random.nextInt(VOCABULARY.size())) + " ");
            }
        }
        String out = b.toString();
        return out.isBlank() ? "X" : (random.nextInt(5) == 0 ? out.toLowerCase(Locale.ROOT) : out);
    }

    private static String mutateWords(Random random, String name) {
        List<String> words = new ArrayList<>(Arrays.asList(name.split(" ")));
        int i = random.nextInt(words.size());
        String word = words.get(i);
        switch (random.nextInt(4)) {
            case 0 -> words.set(i, word.substring(0, 1));
            case 1 -> words.set(i, word.substring(0, Math.max(1, word.length() - 1)));
            case 2 -> java.util.Collections.shuffle(words, random);
            default -> words.add(VOCABULARY.get(random.nextInt(VOCABULARY.size())));
        }
        return String.join(random.nextBoolean() ? " " : ", ", words);
    }

    private static String randomString(Random random, String alphabet, int length) {
        StringBuilder b = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            b.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return b.toString();
    }

    private static int count(String text, String part) {
        int n = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + 1)) {
            n++;
        }
        return n;
    }

    // ================================================================================================= legacy reference

    /** The previous implementations, kept verbatim in behaviour (regex split, full JW + full Levenshtein, every order). */
    private static final class Legacy {

        static List<String> words(String name) {
            if (name == null) {
                return List.of();
            }
            String normalized = name.toUpperCase(Locale.ROOT).replace('-', ' ').replace(',', ' ').trim()
                    .replaceAll("\\s+", " ");
            return normalized.isEmpty() ? List.of() : Arrays.asList(normalized.split(" "));
        }

        static boolean normalizesToNothing(String name) {
            return name.isBlank() || words(name).isEmpty();
        }

        static List<String> compactOrders(List<String> words) {
            Set<String> orders = new LinkedHashSet<>();
            permute(words, new boolean[words.size()], new ArrayList<>(), orders);
            return orders.stream().map(o -> o.replace(" ", "")).distinct().collect(Collectors.toList());
        }

        private static void permute(List<String> words, boolean[] used, List<String> current, Set<String> out) {
            if (current.size() == words.size()) {
                out.add(String.join(" ", current));
                return;
            }
            Set<String> usedAtDepth = new HashSet<>();
            for (int i = 0; i < words.size(); i++) {
                if (used[i] || !usedAtDepth.add(words.get(i))) {
                    continue;
                }
                used[i] = true;
                current.add(words.get(i));
                permute(words, used, current, out);
                current.remove(current.size() - 1);
                used[i] = false;
            }
        }

        static Optional<WordRoutes.WordFilter.Score> wordFilter(List<String> orders, Set<String> noise, String candidate,
                                                                double jaro, double edit) {
            Set<String> prepared = noise.stream().filter(w -> w != null && !w.isBlank())
                    .map(w -> w.trim().toUpperCase(Locale.ROOT)).collect(Collectors.toSet());
            String compact = words(candidate).stream().filter(w -> !prepared.contains(w)).collect(Collectors.joining(""));
            if (compact.isBlank()) {
                return Optional.empty();
            }
            String bestJaroOrder = null;
            double bestJaro = 0;
            String bestEditOrder = null;
            double bestEdit = 0;
            for (String order : orders) {                                   // Stream.max keeps the first maximum
                double j = round(new org.apache.commons.text.similarity.JaroWinklerSimilarity().apply(order, compact) * 100.0);
                double e = round(Math.max(0.0, (1.0 - (double) levenshtein(order, compact)
                        / Math.max(order.length(), compact.length())) * 100.0));
                if (bestJaroOrder == null || j > bestJaro) {
                    bestJaroOrder = order;
                    bestJaro = j;
                }
                if (bestEditOrder == null || e > bestEdit) {
                    bestEditOrder = order;
                    bestEdit = e;
                }
            }
            if (bestJaro < jaro || bestEdit < edit) {
                return Optional.empty();
            }
            return Optional.of(new WordRoutes.WordFilter.Score(bestEditOrder, bestEdit, bestJaro,
                    Double.compare(bestEdit, 100.0) == 0));
        }

        static boolean wordMatch(String customer, String candidate) {
            List<String> cw = words(customer);
            List<String> bw = words(candidate);
            boolean countOk = cw.size() == 1 ? (bw.size() == 1 || bw.size() == 2) : bw.size() == cw.size();
            if (!countOk) {
                return false;
            }
            boolean[] mc = new boolean[cw.size()];
            boolean[] mb = new boolean[bw.size()];
            int exact = 0;
            for (int c = 0; c < cw.size(); c++) {
                if (cw.get(c).length() <= 2) {
                    continue;
                }
                for (int b = 0; b < bw.size(); b++) {
                    if (!mb[b] && cw.get(c).equals(bw.get(b))) {
                        mc[c] = true;
                        mb[b] = true;
                        exact++;
                        break;
                    }
                }
            }
            if (exact == 0) {
                return false;
            }
            int total = exact;
            for (int c = 0; c < cw.size(); c++) {
                if (mc[c]) {
                    continue;
                }
                for (int b = 0; b < bw.size(); b++) {
                    if (!mb[b] && prefix(cw.get(c), bw.get(b))) {
                        mc[c] = true;
                        mb[b] = true;
                        total++;
                        break;
                    }
                }
            }
            return total == cw.size();
        }

        private static boolean prefix(String a, String b) {
            if (a.charAt(0) != b.charAt(0)) {
                return false;
            }
            if (a.length() == 1 || b.length() == 1) {
                return true;
            }
            String shorter = a.length() <= b.length() ? a : b;
            String longer = a.length() > b.length() ? a : b;
            return longer.startsWith(shorter);
        }

        static int levenshtein(String a, String b) {
            int[] prev = new int[b.length() + 1];
            int[] cur = new int[b.length() + 1];
            for (int j = 0; j <= b.length(); j++) {
                prev[j] = j;
            }
            for (int i = 1; i <= a.length(); i++) {
                cur[0] = i;
                for (int j = 1; j <= b.length(); j++) {
                    cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
                }
                int[] t = prev;
                prev = cur;
                cur = t;
            }
            return prev[b.length()];
        }

        private static double round(double value) {
            return Math.round(value * 100.0) / 100.0;
        }
    }

    /** Minimal strict JSON validator (objects, arrays, strings, numbers, true/false/null). */
    private static final class Json {
        private final String s;
        private int i;

        private Json(String s) {
            this.s = s;
        }

        static boolean isValid(String text) {
            Json json = new Json(text);
            try {
                json.value();
                json.ws();
                return json.i == text.length();
            } catch (RuntimeException e) {
                return false;
            }
        }

        private void value() {
            ws();
            char c = s.charAt(i);
            if (c == '{') {
                i++;
                ws();
                if (s.charAt(i) == '}') {
                    i++;
                    return;
                }
                do {
                    ws();
                    string();
                    ws();
                    expect(':');
                    value();
                    ws();
                } while (s.charAt(i++) == ',');
                if (s.charAt(i - 1) != '}') {
                    throw new IllegalStateException();
                }
            } else if (c == '[') {
                i++;
                ws();
                if (s.charAt(i) == ']') {
                    i++;
                    return;
                }
                do {
                    value();
                    ws();
                } while (s.charAt(i++) == ',');
                if (s.charAt(i - 1) != ']') {
                    throw new IllegalStateException();
                }
            } else if (c == '"') {
                string();
            } else if (s.startsWith("true", i) || s.startsWith("null", i)) {
                i += 4;
            } else if (s.startsWith("false", i)) {
                i += 5;
            } else {
                int start = i;
                while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
                    i++;
                }
                if (start == i) {
                    throw new IllegalStateException();
                }
            }
        }

        private void string() {
            expect('"');
            while (s.charAt(i) != '"') {
                char c = s.charAt(i++);
                if (c < 0x20) {
                    throw new IllegalStateException();
                }
                if (c == '\\') {
                    char e = s.charAt(i++);
                    if (e == 'u') {
                        i += 4;
                    } else if ("\"\\/bfnrt".indexOf(e) < 0) {
                        throw new IllegalStateException();
                    }
                }
            }
            i++;
        }

        private void expect(char c) {
            if (s.charAt(i++) != c) {
                throw new IllegalStateException();
            }
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }
    }
}
