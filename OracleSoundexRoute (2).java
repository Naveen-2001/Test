package com.aml.screeningengine.soundexroute;

import com.aml.screeningengine.util.FastSimilarity;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * ENGINE: the Soundex pass of AML_SP_CIP_FULL_SCAN. {@link #prepare} once per customer, {@link #esRoute} finds the
 * candidates, {@link #score} decides. The index fields are in {@link SoundexKeys}, the word
 * order search in {@link WordOrderSearch}, the similarities in {@link FastSimilarity}.
 *
 * <p><b>Legacy rule.</b> Noise words stay in the customer name, '-' becomes a space. A list name alerts if ONE word order of the
 * customer has the same 3 Soundex digits (first letter ignored) AND Jaro-Winkler &gt;= Jaro filter AND edit similarity &gt;= the
 * category threshold. Names with more words than AML_SCANNING_FACTOR_LIMT (10, counted before the hyphens are split) are
 * compared only in their own order, and with the first letter.
 *
 * <p>Thread-safe. Nothing logs, and no exception message contains a name.
 */
public final class OracleSoundexRoute {

    /** Groups of list-name lengths in the query. Measured: 1 gives 1.8 times the candidates, 6 costs 25% more time. */
    private static final int LENGTH_GROUPS = 3;
    private static final int MAXIMUM_WORDS = 30;
    private static final String PEP = "508";
    private static final Set<String> GENERAL = Set.of("507", "666", "1");
    private static final Set<String> GENERAL_LONG_NAMES = Set.of("507", "1", "666", "971", "91", "111", "900", "105", "999");

    private OracleSoundexRoute() {
    }

    // ================================================================================================ thresholds, customer

    /**
     * COMMON_PARAMETERS of the pass: AML_CATEGORY_1..3_LENGTH, AML_SIMILARITY_MATCH_PERCENTAGE_CATEGORY_1..4, the PEP
     * categories, AML_JARO_FILTER_PERCENTAGE, AML_SCANNING_FACTOR_LIMT. The category depends on the length without spaces.
     */
    public record Thresholds(int category1Length, int category2Length, int category3Length,
                             double general1, double general2, double general3, double general4,
                             double pep1, double pep2, double pep3,
                             double jaroFilter, int permutationWordLimit) {

        public Thresholds {
            if (category1Length < 0 || category2Length < category1Length || category3Length < category2Length
                    || permutationWordLimit < 1) {
                throw new IllegalArgumentException("category lengths must be ascending and the word limit at least 1");
            }
            for (double value : new double[]{general1, general2, general3, general4, pep1, pep2, pep3, jaroFilter}) {
                if (!(value >= 1.0 && value <= 100.0)) {
                    throw new IllegalArgumentException("percentages must be 1 to 100");
                }
            }
        }

        private double general(int length) {
            return length <= category1Length ? general1 : length <= category2Length ? general2
                    : length <= category3Length ? general3 : general4;
        }

        private double pep(int length) {
            return length <= category1Length ? pep1 : length <= category2Length ? pep2 : pep3;
        }
    }

    /** One customer, prepared once per screening. Immutable. */
    public static final class Customer {
        final boolean everyWordOrder;
        final byte[][] words;                           // UTF-8; the whole name as one "word" when only its own order counts
        final int[] sameWordBefore;                     // [w] = set of the equal words before word w
        final int byteLength;
        final short[] symbolOf = new short[256];         // byte -> small number; 0 = not in the customer name
        final int[] symbolCounts;
        final BitSet searchCodes = new BitSet();        // what the rule compares: digits, or letter + digits
        private final BitSet fullCodes = new BitSet();  // letter + digits of every word order
        private final String[] wordTexts;
        private final String name;                      // as bytes, see SoundexKeys.bytes
        private final double general;
        private final double pep;
        private final double jaroFilter;

        private Customer(String[] words, boolean everyWordOrder, Thresholds thresholds) {
            String text = String.join(" ", words);
            int length = text.replace(" ", "").length();
            this.wordTexts = words;
            this.everyWordOrder = everyWordOrder;
            this.name = SoundexKeys.bytes(text);
            this.byteLength = name.length();
            this.general = thresholds.general(length);
            this.pep = thresholds.pep(length);
            this.jaroFilter = thresholds.jaroFilter();
            this.words = new byte[words.length][];
            this.sameWordBefore = new int[words.length];
            for (int w = 0; w < words.length; w++) {
                this.words[w] = words[w].getBytes(StandardCharsets.UTF_8);
                for (int before = 0; before < w; before++) {
                    sameWordBefore[w] |= words[before].equals(words[w]) ? 1 << before : 0;
                }
            }
            int[] counts = new int[byteLength + 1];
            int symbols = 1;
            for (int i = 0; i < byteLength; i++) {
                char c = name.charAt(i);
                if (symbolOf[c] == 0) {
                    symbolOf[c] = (short) symbols++;
                }
                counts[symbolOf[c]]++;
            }
            this.symbolCounts = Arrays.copyOf(counts, symbols);
            collectCodes(0, 0, new HashSet<>());
            fullCodes.stream().forEach(code -> searchCodes.set(everyWordOrder ? code & 0x1FF : code));
        }

        /** The codes that can match: 3 digits each, or one full code above the word limit. */
        public Set<String> searchKeys() {
            return searchCodes.stream().mapToObj(SoundexKeys::text).collect(Collectors.toSet());
        }

        /** False without any letter A-Z: Oracle's SOUNDEX is NULL and the pass finds nothing. */
        public boolean searchable() {
            return !fullCodes.isEmpty();
        }

        /** The edit threshold for a GO code, or NaN when the pass does not screen it. */
        public double editThreshold(String goCode) {
            if (PEP.equals(goCode)) {
                return pep;
            }
            return goCode != null && (everyWordOrder ? GENERAL : GENERAL_LONG_NAMES).contains(goCode) ? general : Double.NaN;
        }

        boolean passesJaro(double jaroWinkler) {
            return (int) (jaroWinkler + 1.0e-9) >= jaroFilter;
        }

        /** The part of a Soundex state that the rule compares. */
        int compared(int state) {
            return everyWordOrder ? SoundexKeys.digits(state) : SoundexKeys.fullCode(state);
        }

        /** Soundex state after one more word. */
        int read(int state, int word) {
            return SoundexKeys.read(state == 0 ? 0 : SoundexKeys.read(state, ' '), wordTexts[word]);
        }

        /** A code is complete after a few words, so the orders need not be built. */
        private void collectCodes(int used, int state, Set<Long> visited) {
            if (SoundexKeys.complete(state) || used == (1 << words.length) - 1) {
                if (state != 0) {
                    fullCodes.set(SoundexKeys.fullCode(state));
                }
            } else if (visited.add((long) used << 32 | state & ~7)) {
                for (int w = 0; w < words.length; w++) {
                    if ((used & 1 << w) == 0) {
                        collectCodes(used | 1 << w, read(state, w), visited);
                    }
                }
            }
        }
    }

    /** @param rawName the customer name as received: hyphens and noise words still in it */
    public static Customer prepare(String rawName, Thresholds thresholds) {
        if (rawName == null || rawName.isBlank()) {
            throw new IllegalArgumentException("rawName must not be blank");
        }
        String upper = SoundexKeys.listName(rawName);
        String name = upper.replace('-', ' ').replaceAll("\\s+", " ");
        boolean everyWordOrder = upper.split("\\s+").length <= thresholds.permutationWordLimit();
        String[] words = everyWordOrder ? name.trim().split(" ") : new String[]{name};
        if (words.length > MAXIMUM_WORDS) {
            throw new IllegalArgumentException("rawName has too many hyphen-separated words");
        }
        return new Customer(words, everyWordOrder, thresholds);
    }

    // ============================================================================================================== search

    /** What a list name of shortest..longest bytes must share with the customer; 0 = no condition. */
    record LengthGroup(int shortest, int longest, int characters, int pairs, int charactersOtherFirst) {

        LengthGroup and(LengthGroup next) {
            return new LengthGroup(shortest, next.longest, Math.min(characters, next.characters),
                    Math.min(pairs, next.pairs), Math.min(charactersOtherFirst, next.charactersOtherFirst));
        }
    }

    /**
     * Why no condition drops a match. A, B = lengths of list name and customer, L = the longer, k = edits allowed at L:
     * <ul>
     *   <li>Characters: names within k edits share at least L - k characters, in every word order.</li>
     *   <li>Pairs: all word orders have the same pairs and one edit changes at most 2, so they share at least L + 1 - 2k.</li>
     *   <li>First letter: without a common beginning Jaro-Winkler has no bonus, so (m/A + m/B + 1) / 3 must reach the filter
     *       alone. That needs m &gt;= (3 * filter - 1) * A * B / (A + B) common characters.</li>
     * </ul>
     */
    static List<LengthGroup> plan(Customer customer, double threshold) {
        int b = customer.name.length();
        boolean firstLetterRule = customer.everyWordOrder
                && Arrays.stream(customer.words).allMatch(word -> word[0] >= 'A' && word[0] <= 'Z');
        double factor = 3.0 * customer.jaroFilter / 100.0 - 1.0;
        List<LengthGroup> single = new ArrayList<>();
        for (int a = 1; ; a++) {
            int longer = Math.max(a, b);
            int edits = FastSimilarity.oracleMaximumEdits(longer, threshold);
            int characters = longer - edits;
            if (characters > Math.min(a, b)) {
                if (a > b) {
                    break;
                }
                continue;
            }
            int other = firstLetterRule ? (int) Math.ceil(factor * a * b / (a + b) - 1.0e-9) : 0;
            single.add(new LengthGroup(a, a, characters, Math.max(0, longer + 1 - 2 * edits), Math.max(characters, other)));
        }
        int size = Math.max(1, (single.size() + LENGTH_GROUPS - 1) / LENGTH_GROUPS);
        List<LengthGroup> groups = new ArrayList<>();
        for (int from = 0; from < single.size(); from += size) {
            groups.add(single.subList(from, Math.min(single.size(), from + size)).stream().reduce(LengthGroup::and).orElseThrow());
        }
        return groups;
    }

    /**
     * The query inside the searchableNames nested query. GO codes with different thresholds get their own clauses.
     *
     * @return the JSON, or empty when nothing can match; then leave the route out
     */
    public static Optional<String> esRoute(Customer customer, Collection<String> goCodes, String nestedPath) {
        Map<Double, Set<String>> goCodesByThreshold = new TreeMap<>();
        for (String goCode : goCodes) {
            double threshold = customer.editThreshold(goCode);
            if (customer.searchable() && !Double.isNaN(threshold)) {
                goCodesByThreshold.computeIfAbsent(threshold, t -> new HashSet<>()).add(goCode);
            }
        }
        if (goCodesByThreshold.isEmpty()) {
            return Optional.empty();
        }
        Json json = new Json(nestedPath);
        String characters = String.join(" ", SoundexKeys.characters(customer.name));
        String pairs = String.join(" ", SoundexKeys.pairs(customer.name));
        List<String> searchCodes = customer.searchCodes.stream().mapToObj(SoundexKeys::text).toList();
        List<String> fullCodes = customer.fullCodes.stream().mapToObj(SoundexKeys::text).toList();
        String separator = Json.ANY_OF;
        for (Map.Entry<Double, Set<String>> entry : goCodesByThreshold.entrySet()) {
            for (LengthGroup group : plan(customer, entry.getKey())) {
                json.add(separator).add("{\"bool\":{\"filter\":[").terms(entry.getValue(), searchCodes, group);
                if (group.characters > 0) {
                    json.add(",").match(characters, group.characters);
                }
                if (group.pairs > 0) {
                    json.add(",").match(pairs, group.pairs);
                }
                if (group.charactersOtherFirst > group.characters) {
                    json.add(",").add(Json.ANY_OF).terms(entry.getValue(), fullCodes, group)
                            .add(",").match(characters, group.charactersOtherFirst).add(Json.END);
                }
                json.add("]}}");
                separator = ",";
            }
        }
        return Optional.of(json.add(Json.END).text.toString());
    }

    /** Writes the query into one buffer. Tokens contain only A-Z, 0-9, '_' and '.', so they need no escaping. */
    private static final class Json {
        private static final String ANY_OF = "{\"bool\":{\"should\":[";
        private static final String END = "],\"minimum_should_match\":1}}";
        private final StringBuilder text = new StringBuilder(4096);
        private final String nestedPath;

        Json(String nestedPath) {
            this.nestedPath = nestedPath;
        }

        Json add(String part) {
            text.append(part);
            return this;
        }

        Json terms(Set<String> goCodes, List<String> codes, LengthGroup group) {
            text.append("{\"terms\":{\"").append(nestedPath).append(".sxKeys\":[");
            for (String goCode : goCodes) {
                for (String code : codes) {
                    for (int length = group.shortest; length <= group.longest; length++) {
                        text.append('"').append(goCode).append('.').append(code).append('.').append(length).append("\",");
                    }
                }
            }
            text.setLength(text.length() - 1);
            return add("]}}");
        }

        Json match(String tokens, int minimum) {
            text.append("{\"match\":{\"").append(nestedPath).append(".sxParts\":{\"query\":\"").append(tokens)
                    .append("\",\"operator\":\"or\",\"minimum_should_match\":\"").append(minimum).append("\"}}}");
            return this;
        }
    }

    // =============================================================================================================== score

    /** The best customer word order. {@code editSimilarity} is the legacy MATCH_PERCENT, {@code exact} the match type 'F'. */
    public record Score(String customerOrder, int editSimilarity, int jaroWinkler, double appliedEditThreshold, boolean exact) {

        private boolean isBetterThan(Score other) {
            return editSimilarity > other.editSimilarity
                    || editSimilarity == other.editSimilarity && jaroWinkler > other.jaroWinkler;
        }
    }

    /** The best result over every spelling behind one index entry, or empty when Oracle would not alert. */
    public static Optional<Score> score(Customer customer, String goCode, Collection<String> listNames) {
        Optional<Score> best = Optional.empty();
        for (String listName : listNames) {
            Optional<Score> next = score(customer, goCode, listName);
            if (next.isPresent() && (best.isEmpty() || next.get().isBetterThan(best.get()))) {
                best = next;
            }
        }
        return best;
    }

    /** @param listName the list name as in {@link SoundexKeys#listName} */
    public static Optional<Score> score(Customer customer, String goCode, String listName) {
        double threshold = customer.editThreshold(goCode);
        if (Double.isNaN(threshold)) {
            return Optional.empty();
        }
        WordOrderSearch search = WordOrderSearch.ofThisThread();
        if (!search.find(customer, listName, threshold)) {
            return Optional.empty();
        }
        int similarity = FastSimilarity.oracleEditSimilarity(search.bestDistance(), search.longer());
        return Optional.of(new Score(search.bestOrder(), similarity, (int) search.bestJaro(), threshold, similarity == 100));
    }
}
