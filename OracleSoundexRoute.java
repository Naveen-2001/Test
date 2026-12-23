package com.aml.screeningengine.soundexroute;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The Soundex pass of AML_SCAN_CIP_MSTR_PKG.AML_SP_CIP_FULL_SCAN, rebuilt for Elasticsearch + Java. One self-contained
 * file that depends only on the JDK. The SAME file is used by the sync job (index keys) and the engine (query + scoring).
 *
 * <h2>The legacy rule</h2>
 * The customer name keeps its noise words; '-' becomes a space. With W = number of words before the hyphens are split:
 * <ul>
 *   <li><b>W &lt;= AML_SCANNING_FACTOR_LIMT (10):</b> a list name alerts if ONE word order of the customer has the same
 *       3 Soundex digits (first letter ignored) AND Jaro-Winkler &gt;= AML_JARO_FILTER_PERCENTAGE AND edit similarity
 *       &gt;= the category threshold. GO codes: 508 (PEP threshold); 507, 666, 1 (general threshold).</li>
 *   <li><b>W &gt; limit:</b> only the original word order is used and the FULL code (letter + 3 digits) must be equal.
 *       GO codes: 508 (PEP); 507, 1, 666, 971, 91, 111, 900, 105, 999 (general).</li>
 * </ul>
 *
 * <h2>Contents</h2>
 * <ul>
 *   <li>{@link Oracle}: SOUNDEX, UTL_MATCH.EDIT_DISTANCE_SIMILARITY and UTL_MATCH.JARO_WINKLER_SIMILARITY.</li>
 *   <li>{@link Thresholds}, {@link Customer}: everything that depends only on the customer, built once per screening.</li>
 *   <li>{@link #indexFields}: the index fields {@code sxKeys} and {@code sxParts} (sync job).</li>
 *   <li>{@link #plan} and {@link #esRoute}: the zero-miss Elasticsearch prefilter.</li>
 *   <li>{@link #score}: the exact decision and score for one list name.</li>
 * </ul>
 *
 * All classes are stateless or immutable and thread-safe. Nothing logs, and no exception message contains a name.
 */
public final class OracleSoundexRoute {

    /** Version of {@code sxKeys} and {@code sxParts}. Sync job and engine must run the same version. */
    public static final int KEY_FORMAT_VERSION = 1;

    /** Key of a name without any letter A-Z. */
    static final String NO_CODE = "NONE";

    /** Length groups per threshold; see {@link #plan}. Measured: 1 gives 1.8 times the candidates, 6 costs 25% more time. */
    static final int LENGTH_GROUPS = 3;

    /** Word orders are tracked in a long. */
    private static final int MAXIMUM_ORDER_WORDS = 62;

    private static final String PEP_GO_CODE = "508";
    private static final Set<String> GENERAL_GO_CODES = Set.of("507", "666", "1");
    private static final Set<String> GENERAL_GO_CODES_LONG_NAMES =
            Set.of("507", "1", "666", "971", "91", "111", "900", "105", "999");

    private OracleSoundexRoute() {
    }

    // =====================================================================================================================
    // Oracle functions
    // =====================================================================================================================

    /** Oracle's own functions. Strings are compared byte by byte (UTF-8), as UTL_MATCH does in an AL32UTF8 database. */
    public static final class Oracle {

        /** Soundex digit of A..Z; 0 = no digit. */
        private static final String DIGITS = "01230120022455012623010202";
        private static final double THIRD = 1.0 / 3.0;

        private Oracle() {
        }

        /**
         * SOUNDEX(UPPER(text)): first letter + 3 digits, or null when the text has no letter A-Z. Differs from textbook
         * Soundex: H and W also separate two equal digits (ASHCROFT = A226), like vowels, spaces and punctuation.
         */
        public static String soundex(String text) {
            if (text == null) {
                return null;
            }
            SoundexState state = SoundexState.START;
            for (int i = 0; i < text.length(); i++) {
                state = state.next(text.charAt(i));
            }
            return state.code();
        }

        /** SUBSTR(SOUNDEX(UPPER(text)), 2, 5): the value of SOUNDEX_NUM_CODE. Null when the text has no letter. */
        public static String soundexDigits(String text) {
            String code = soundex(text);
            return code == null ? null : code.substring(1);
        }

        /** UTL_MATCH.EDIT_DISTANCE_SIMILARITY(left, right). Oracle rounds UP: 83.33 gives 84. */
        public static int editDistanceSimilarity(String left, String right) {
            byte[] a = bytes(left);
            byte[] b = bytes(right);
            return editSimilarity(editDistance(a, b), Math.max(a.length, b.length));
        }

        /** The similarity for a known distance: 100 - FLOOR(distance * 100 / longer), i.e. rounded up. */
        public static int editSimilarity(int distance, int longer) {
            return longer == 0 ? 100 : 100 - (int) ((long) distance * 100 / longer);
        }

        /** Largest distance whose similarity still reaches the threshold; -1 if none does. */
        public static int maximumEdits(int longer, double threshold) {
            int distance = -1;
            while (distance < longer && editSimilarity(distance + 1, longer) >= threshold) {
                distance++;
            }
            return distance;
        }

        /**
         * UTL_MATCH.JARO_WINKLER_SIMILARITY(left, right): bonus for up to 4 common first bytes at any score, half
         * transpositions dropped, percentage truncated. The order of the floating-point operations reproduces Oracle's
         * published results, including exact ties.
         */
        public static int jaroWinklerSimilarity(String left, String right) {
            return jaroWinkler(bytes(left), bytes(right)).similarity();
        }

        static byte[] bytes(String text) {
            if (text == null) {
                throw new IllegalArgumentException("text must not be null");
            }
            return text.getBytes(StandardCharsets.UTF_8);
        }

        static int editDistance(byte[] a, byte[] b) {
            int[] row = new int[b.length + 1];
            for (int j = 0; j <= b.length; j++) {
                row[j] = j;
            }
            for (byte x : a) {
                extendRow(row, x, b);
            }
            return row[b.length];
        }

        /** One more text byte: row[j] becomes the distance between the text so far and the first j bytes of the pattern. */
        static void extendRow(int[] row, byte textByte, byte[] pattern) {
            int diagonal = row[0];
            row[0]++;
            for (int j = 1; j <= pattern.length; j++) {
                int above = row[j];
                int value = diagonal + (pattern[j - 1] == textByte ? 0 : 1);
                row[j] = Math.min(value, Math.min(above, row[j - 1]) + 1);
                diagonal = above;
            }
        }

        /** The three counts that define a Jaro-Winkler score. */
        record JaroCounts(int matches, int halfTranspositions, int prefix, int leftLength, int rightLength) {

            int similarity() {
                if (matches == 0) {
                    return 0;
                }
                double jaro = ((double) matches / leftLength + (double) matches / rightLength
                        + (double) (matches - halfTranspositions) / matches) * THIRD;
                return (int) ((jaro + prefix * 0.1 * (1.0 - jaro)) * 100.0);
            }

            /**
             * True if the exact (unrounded) score reaches the threshold. Integer arithmetic, so an exact tie always
             * passes. Oracle's floating point can land just below a tie; this never misses one.
             */
            boolean reaches(double thresholdPercentage) {
                if (matches == 0) {
                    return thresholdPercentage <= 0.0;
                }
                long a = leftLength;
                long b = rightLength;
                long m = matches;
                long denominator = 3 * a * b * m;
                long numerator = m * m * (a + b) + (m - halfTranspositions) * a * b;
                long scaled = numerator * (10 - prefix) + prefix * denominator;             // JW = scaled / (10 * denominator)
                return scaled * 10 / denominator >= Math.ceil(thresholdPercentage);
            }
        }

        static JaroCounts jaroWinkler(byte[] left, byte[] right) {
            int window = Math.max(Math.max(left.length, right.length) / 2 - 1, 0);
            boolean[] used = new boolean[right.length];
            byte[] matched = new byte[Math.min(left.length, right.length)];
            int matches = 0;
            for (int i = 0; i < left.length; i++) {
                int to = Math.min(right.length, i + window + 1);
                for (int j = Math.max(0, i - window); j < to; j++) {
                    if (!used[j] && right[j] == left[i]) {
                        used[j] = true;
                        matched[matches++] = left[i];
                        break;
                    }
                }
            }
            int outOfOrder = 0;
            for (int j = 0, k = 0; j < right.length && k < matches; j++) {
                if (used[j] && right[j] != matched[k++]) {
                    outOfOrder++;
                }
            }
            int prefix = 0;
            int limit = Math.min(4, Math.min(left.length, right.length));
            while (prefix < limit && left[prefix] == right[prefix]) {
                prefix++;
            }
            return new JaroCounts(matches, outOfOrder / 2, prefix, left.length, right.length);
        }
    }

    /** Soundex computed character by character, so word orders can share the work of a common beginning. */
    private record SoundexState(char firstLetter, String digits, char previousDigit) {

        static final SoundexState START = new SoundexState('\0', "", '0');

        SoundexState next(char raw) {
            char c = raw >= 'a' && raw <= 'z' ? (char) (raw - 32) : raw;
            boolean letter = c >= 'A' && c <= 'Z';
            if (firstLetter == '\0') {
                return letter ? new SoundexState(c, "", Oracle.DIGITS.charAt(c - 'A')) : this;
            }
            if (digits.length() == 3) {
                return this;
            }
            char digit = letter ? Oracle.DIGITS.charAt(c - 'A') : '0';
            if (digit == previousDigit) {
                return this;
            }
            return new SoundexState(firstLetter, digit == '0' ? digits : digits + digit, digit);
        }

        SoundexState nextWord(String word) {
            SoundexState state = firstLetter == '\0' ? this : next(' ');
            for (int i = 0; i < word.length(); i++) {
                state = state.next(word.charAt(i));
            }
            return state;
        }

        String code() {
            return firstLetter == '\0' ? null : firstLetter + (digits + "000").substring(0, 3);
        }
    }

    // =====================================================================================================================
    // Thresholds and customer
    // =====================================================================================================================

    /**
     * COMMON_PARAMETERS used by the pass. Categories are chosen by the customer's length without spaces and hyphens.
     * The general thresholds are AML_SIMILARITY_MATCH_PERCENTAGE_CATEGORY_1..4 (the package does NOT read
     * AML_SOUNDEX_SIMILARITY_MATCH_PERCENTAGE_*); PEP categories 3 and 4 share one value.
     */
    public record Thresholds(int category1Length, int category2Length, int category3Length,
                             double general1, double general2, double general3, double general4,
                             double pep1, double pep2, double pep3,
                             double jaroFilter, int permutationWordLimit) {

        public Thresholds {
            if (category1Length < 0 || category2Length < category1Length || category3Length < category2Length) {
                throw new IllegalArgumentException("category lengths must be ascending");
            }
            for (double value : new double[]{general1, general2, general3, general4, pep1, pep2, pep3, jaroFilter}) {
                if (!Double.isFinite(value) || value < 1.0 || value > 100.0) {
                    throw new IllegalArgumentException("percentages must be 1 to 100");
                }
            }
            if (permutationWordLimit < 1) {
                throw new IllegalArgumentException("permutationWordLimit must be at least 1");
            }
        }

        double general(int nameLength) {
            return nameLength <= category1Length ? general1 : nameLength <= category2Length ? general2
                    : nameLength <= category3Length ? general3 : general4;
        }

        double pep(int nameLength) {
            return nameLength <= category1Length ? pep1 : nameLength <= category2Length ? pep2 : pep3;
        }
    }

    /** One customer, prepared once per screening. Immutable. */
    public static final class Customer {
        private final String legacyName;                // v_name_1 of the package
        private final boolean everyWordOrder;           // false: only the original order, full code
        private final String[] words;
        private final byte[][] wordBytes;
        private final Set<String> searchKeys;
        private final Set<String> firstLetterKeys;
        private final double generalThreshold;
        private final double pepThreshold;
        private final double jaroFilter;
        private final int byteLength;
        private final byte[] symbolOf;                  // byte value -> index into symbolCounts; 0 = not in the customer
        private final int[] symbolCounts;
        private final long[][] wordPositions;           // per word: symbol -> bit set of its positions in the word

        private Customer(String legacyName, boolean everyWordOrder, Thresholds thresholds) {
            this.legacyName = legacyName;
            this.everyWordOrder = everyWordOrder;
            this.words = legacyName.isBlank() ? new String[0] : legacyName.trim().split(" ");
            this.wordBytes = new byte[words.length][];
            for (int i = 0; i < words.length; i++) {
                wordBytes[i] = Oracle.bytes(words[i]);
            }
            int nameLength = legacyName.replace(" ", "").length();
            this.generalThreshold = thresholds.general(nameLength);
            this.pepThreshold = thresholds.pep(nameLength);
            this.jaroFilter = thresholds.jaroFilter();
            byte[] all = Oracle.bytes(everyWordOrder ? String.join(" ", words) : legacyName);
            this.byteLength = all.length;
            this.symbolOf = new byte[256];
            int symbols = 1;
            for (byte b : all) {
                if (symbolOf[b & 0xFF] == 0) {
                    symbolOf[b & 0xFF] = (byte) symbols++;
                }
            }
            this.symbolCounts = new int[symbols];
            for (byte b : all) {
                symbolCounts[symbolOf[b & 0xFF]]++;
            }
            this.wordPositions = new long[wordBytes.length][symbols];
            for (int w = 0; w < wordBytes.length; w++) {
                for (int i = 0; i < Math.min(64, wordBytes[w].length); i++) {
                    wordPositions[w][symbolOf[wordBytes[w][i] & 0xFF]] |= 1L << i;
                }
            }
            this.firstLetterKeys = everyWordOrder ? codesOfEveryOrder(words) : fullCode(legacyName);
            this.searchKeys = everyWordOrder ? digitsOf(firstLetterKeys) : firstLetterKeys;
        }

        /** Values of {@code sxKeys} that can match: 3-digit codes, or one full code for names above the word limit. */
        public Set<String> searchKeys() {
            return searchKeys;
        }

        /** Letter + 3 digits of every allowed word order. */
        public Set<String> firstLetterKeys() {
            return firstLetterKeys;
        }

        /** False when the name has no letter A-Z: Oracle's SOUNDEX is NULL and the pass finds nothing. */
        public boolean searchable() {
            return !searchKeys.isEmpty();
        }

        /** The threshold for a GO code, or NaN when the pass does not screen that GO code. */
        public double editThreshold(String goCode) {
            if (PEP_GO_CODE.equals(goCode)) {
                return pepThreshold;
            }
            Set<String> general = everyWordOrder ? GENERAL_GO_CODES : GENERAL_GO_CODES_LONG_NAMES;
            return goCode != null && general.contains(goCode) ? generalThreshold : Double.NaN;
        }

        private static Set<String> fullCode(String name) {
            String code = Oracle.soundex(name);
            return code == null ? Set.of() : Set.of(code);
        }

        private static Set<String> digitsOf(Set<String> codes) {
            Set<String> digits = new LinkedHashSet<>();
            for (String code : codes) {
                digits.add(code.substring(1));
            }
            return Set.copyOf(digits);
        }

        /** The codes of every word order, without building the orders: a code is complete after a few words. */
        private static Set<String> codesOfEveryOrder(String[] words) {
            Set<String> codes = new LinkedHashSet<>();
            collect(words, 0L, SoundexState.START, new HashSet<>(), codes);
            return Set.copyOf(codes);
        }

        private record Visit(long used, char firstLetter, String digits) {
        }

        private static void collect(String[] words, long used, SoundexState state, Set<Visit> visited, Set<String> out) {
            if (state.digits().length() == 3 || used == (1L << words.length) - 1) {
                String code = state.code();
                if (code != null) {
                    out.add(code);
                }
                return;
            }
            if (!visited.add(new Visit(used, state.firstLetter(), state.digits()))) {
                return;
            }
            for (int i = 0; i < words.length; i++) {
                if ((used & (1L << i)) == 0) {
                    collect(words, used | (1L << i), state.nextWord(words[i]), visited, out);
                }
            }
        }

        /** True if some word starts with something other than a letter, e.g. "3M" or "(ALI)". */
        private boolean wordStartsWithoutLetter() {
            for (String word : words) {
                if (word.charAt(0) < 'A' || word.charAt(0) > 'Z') {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * @param rawName the customer name as the legacy package receives it: hyphens still in it (they decide the word count)
     *                and noise words NOT removed
     */
    public static Customer prepare(String rawName, Thresholds thresholds) {
        Objects.requireNonNull(thresholds, "thresholds must not be null");
        if (rawName == null || rawName.isBlank()) {
            throw new IllegalArgumentException("rawName must not be blank");
        }
        String upper = listName(rawName);
        int wordsBeforeHyphenSplit = upper.split("\\s+").length;
        String legacyName = upper.replace('-', ' ').replaceAll("\\s+", " ");
        boolean everyWordOrder = wordsBeforeHyphenSplit <= thresholds.permutationWordLimit();
        if (everyWordOrder && legacyName.trim().split(" ").length > MAXIMUM_ORDER_WORDS) {
            throw new IllegalArgumentException("rawName has too many hyphen-separated words");
        }
        return new Customer(legacyName, everyWordOrder, thresholds);
    }

    // =====================================================================================================================
    // Index side (sync job)
    // =====================================================================================================================

    /**
     * SYNC JOB: one list name (one part of the ';'-separated source column) as Oracle keeps it in SPLIT_COLUMN: trimmed,
     * upper case, hyphens and punctuation KEPT. {@link #score} needs exactly this string.
     */
    public static String listName(String sourceName) {
        Objects.requireNonNull(sourceName, "sourceName must not be null");
        StringBuilder upper = new StringBuilder(sourceName.trim());
        for (int i = 0; i < upper.length(); i++) {
            upper.setCharAt(i, Character.toUpperCase(upper.charAt(i)));      // char by char: never changes the length
        }
        return upper.toString();
    }

    /** The two index fields of one Latin name. */
    public record IndexFields(List<String> keys, List<String> parts) {
        public IndexFields {
            keys = List.copyOf(keys);
            parts = List.copyOf(parts);
        }
    }

    /**
     * SYNC JOB, for one entry of {@code searchableNames}: the sync job merges names that differ only in hyphens
     * ("AL-SAUD", "AL SAUD"), but Oracle compares each spelling. The entry gets the keys and parts of all of them.
     *
     * @param listNames every spelling behind the entry, each from {@link #listName}
     */
    public static IndexFields indexFields(String goCode, Collection<String> listNames, String storedOracleCode) {
        Objects.requireNonNull(listNames, "listNames must not be null");
        Set<String> keys = new LinkedHashSet<>();
        Set<String> parts = new LinkedHashSet<>();
        for (String listName : listNames) {
            IndexFields one = indexFields(goCode, listName, storedOracleCode);
            keys.addAll(one.keys());
            parts.addAll(one.parts());
        }
        if (keys.size() > 1) {
            keys.remove(NO_CODE);
        }
        return new IndexFields(List.copyOf(keys), List.copyOf(parts));
    }

    /**
     * SYNC JOB, once per Latin name.
     * <ul>
     *   <li>{@code sxKeys}: GO code, Soundex code and name length in one term, once with the 3 digits and once with the
     *       full code. "ALI" of GO code 508: [508.400.3, 508.A400.3]. So one lookup finds exactly the names of the right
     *       GO code, code and length.</li>
     *   <li>{@code sxParts}: the characters of the name (A.1 L.1 I.1) and its neighbouring character pairs with a space
     *       added at both ends (_.A.1 A.L.1 L.I.1 I._.1). The last part is the occurrence number.</li>
     * </ul>
     * A name without any letter A-Z gets the single key {@code NONE} (Oracle's SOUNDEX is NULL, the pass never finds it),
     * so after a full sync every name has {@code sxKeys} and a missing field always means "not synced".
     *
     * @param goCode           GO code of the list record
     * @param listName         the list name from {@link #listName} (hyphens kept)
     * @param storedOracleCode Oracle's stored SOUNDEX_CODE for the row if available, otherwise null. About 0.2% of the
     *                         stored codes are out of date; indexing both means nothing Oracle finds is lost
     */
    public static IndexFields indexFields(String goCode, String listName, String storedOracleCode) {
        Objects.requireNonNull(goCode, "goCode must not be null");
        Objects.requireNonNull(listName, "listName must not be null");
        String code = Oracle.soundex(listName);
        Set<String> codes = new LinkedHashSet<>();
        if (code != null) {
            codes.add(code.substring(1));
            codes.add(code);
        }
        if (storedOracleCode != null && storedOracleCode.length() == 4 && !storedOracleCode.equals(code)) {
            codes.add(storedOracleCode.substring(1));
            codes.add(storedOracleCode);
            if (code != null) {
                codes.add(code.charAt(0) + storedOracleCode.substring(1));      // the real first letter, see plan()
            }
        }
        if (codes.isEmpty()) {
            return new IndexFields(List.of(NO_CODE), List.of());
        }
        byte[] name = Oracle.bytes(listName);
        List<String> keys = new ArrayList<>(codes.size());
        for (String c : codes) {
            keys.add(key(goCode, c, name.length));
        }
        List<String> parts = characterTokens(name);
        parts.addAll(pairTokens(name));
        return new IndexFields(keys, parts);
    }

    /**
     * SYNC JOB: optional 4th value of the name label. Empty when the entry has one spelling and it equals the indexed name
     * (about 95% of the names), otherwise all spellings joined with ';' (which cannot occur inside a name).
     */
    public static String spellingsToLabel(Collection<String> listNames, String indexedName) {
        Objects.requireNonNull(listNames, "listNames must not be null");
        Set<String> distinct = new LinkedHashSet<>(listNames);
        return distinct.equals(Set.of(indexedName)) ? "" : String.join(";", distinct);
    }

    /** ENGINE: the spellings for {@link #score(Customer, String, Collection, String)} from the 4th label value. */
    public static List<String> spellingsFromLabel(String labelValue, String indexedName) {
        return labelValue == null || labelValue.isEmpty() ? List.of(indexedName) : List.of(labelValue.split(";"));
    }

    private static String key(String goCode, String code, int length) {
        return goCode + "." + code + "." + length;
    }

    /** The UTF-8 bytes of the name, each with its occurrence number. */
    private static List<String> characterTokens(byte[] name) {
        int[] seen = new int[256];
        List<String> tokens = new ArrayList<>(2 * name.length + 1);
        for (byte b : name) {
            tokens.add(part(b) + "." + ++seen[b & 0xFF]);
        }
        return tokens;
    }

    /** Pairs of neighbouring UTF-8 bytes of " name ", each with its occurrence number. */
    private static List<String> pairTokens(byte[] name) {
        Map<String, Integer> seen = new HashMap<>();
        List<String> tokens = new ArrayList<>(name.length + 1);
        for (int i = 0; i <= name.length; i++) {
            String pair = part(i == 0 ? (byte) ' ' : name[i - 1]) + "." + part(i == name.length ? (byte) ' ' : name[i]);
            tokens.add(pair + "." + seen.merge(pair, 1, Integer::sum));
        }
        return tokens;
    }

    private static String part(byte b) {
        char c = (char) (b & 0xFF);
        if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
            return String.valueOf(c);
        }
        return c == ' ' ? "_" : "X" + Character.toUpperCase(Character.forDigit(c >> 4, 16))
                + Character.toUpperCase(Character.forDigit(c & 15, 16));
    }

    // =====================================================================================================================
    // Query side
    // =====================================================================================================================

    /**
     * What a list name of {@code shortest} to {@code longest} bytes must share with the customer. 0 = no condition.
     *
     * @param characters           characters in common
     * @param pairs                neighbouring pairs in common
     * @param charactersOtherFirst characters in common when no customer order has the full code (first letter) of the name
     */
    public record LengthGroup(int shortest, int longest, int characters, int pairs, int charactersOtherFirst) {
    }

    /**
     * The groups of list-name lengths that can match, each with its minimum. Why no condition ever drops a match: let A
     * and B be the byte lengths of list name and customer, L = max(A, B) and k the edits allowed at length L.
     * <ul>
     *   <li><b>Characters:</b> names within k edits share at least L - k characters. The word order does not matter.</li>
     *   <li><b>Pairs:</b> with a space at both ends, every word order of the customer has the SAME pairs. One edit
     *       changes at most 2 of them, so names within k edits share at least L + 1 - 2k pairs.</li>
     *   <li><b>First letter:</b> if the first letters differ, Jaro-Winkler gives no prefix bonus. The plain Jaro score
     *       (m/A + m/B + 1 - t/m) / 3 must then reach the threshold alone: m >= (3 * Jaro - 1) * A * B / (A + B).</li>
     * </ul>
     *
     * @param editThreshold the edit threshold of the GO codes this plan is for
     * @param maximumGroups more groups = fewer candidates but more clauses
     */
    public static List<LengthGroup> plan(Customer customer, double editThreshold, int maximumGroups) {
        Objects.requireNonNull(customer, "customer must not be null");
        if (maximumGroups < 1) {
            throw new IllegalArgumentException("maximumGroups must be > 0");
        }
        int b = customer.byteLength;
        boolean firstLetterRule = customer.everyWordOrder && !customer.wordStartsWithoutLetter();
        double jaroFactor = 3.0 * customer.jaroFilter / 100.0 - 1.0;
        List<LengthGroup> single = new ArrayList<>();
        for (int a = 1; ; a++) {
            int longer = Math.max(a, b);
            int edits = Oracle.maximumEdits(longer, editThreshold);
            int characters = longer - edits;
            if (characters > Math.min(a, b)) {
                if (a > b) {
                    break;                                      // longer names need even more
                }
                continue;                                       // too short to match
            }
            int other = characters;
            if (firstLetterRule) {
                other = Math.max(characters, (int) Math.ceil(jaroFactor * a * b / (a + b) - 1.0e-9));
            }
            single.add(new LengthGroup(a, a, characters, Math.max(0, longer + 1 - 2 * edits), other));
        }
        int size = Math.max(1, (single.size() + maximumGroups - 1) / maximumGroups);
        List<LengthGroup> groups = new ArrayList<>(maximumGroups);
        for (int from = 0; from < single.size(); from += size) {
            List<LengthGroup> part = single.subList(from, Math.min(single.size(), from + size));
            groups.add(new LengthGroup(part.get(0).shortest(), part.get(part.size() - 1).longest(),
                    part.stream().mapToInt(LengthGroup::characters).min().orElseThrow(),
                    part.stream().mapToInt(LengthGroup::pairs).min().orElseThrow(),
                    part.stream().mapToInt(LengthGroup::charactersOtherFirst).min().orElseThrow()));
        }
        return List.copyOf(groups);
    }

    /** The {@code sxKeys} of a group. {@code fullCode} true: letter + digits, false: the codes the legacy rule compares. */
    static List<String> groupKeys(Customer customer, Collection<String> goCodes, LengthGroup group, boolean fullCode) {
        Set<String> codes = fullCode ? customer.firstLetterKeys : customer.searchKeys;
        List<String> keys = new ArrayList<>();
        for (String goCode : goCodes) {
            for (String code : codes) {
                for (int length = group.shortest(); length <= group.longest(); length++) {
                    keys.add(key(goCode, code, length));
                }
            }
        }
        return keys;
    }

    /**
     * The SOUNDEX route as Elasticsearch query JSON (the part inside the searchableNames nested query). Wrap it with the
     * existing createEnglishRoute(...). GO codes with different thresholds get their own clauses.
     *
     * @param goCodes the GO codes of this request; those the legacy pass does not screen are ignored
     * @return the JSON, or empty when no list name can match (no letters, or no screened GO code)
     */
    public static Optional<String> esRoute(Customer customer, Collection<String> goCodes, String nestedPath) {
        Objects.requireNonNull(customer, "customer must not be null");
        Objects.requireNonNull(goCodes, "goCodes must not be null");
        Objects.requireNonNull(nestedPath, "nestedPath must not be null");
        if (!customer.searchable()) {
            return Optional.empty();
        }
        Map<Double, Set<String>> goCodesByThreshold = new TreeMap<>();
        for (String goCode : goCodes) {
            double threshold = customer.editThreshold(goCode);
            if (!Double.isNaN(threshold)) {
                goCodesByThreshold.computeIfAbsent(threshold, t -> new TreeSet<>()).add(goCode);
            }
        }
        String keysField = nestedPath + ".sxKeys";
        String partsField = nestedPath + ".sxParts";
        byte[] name = Oracle.bytes(customer.everyWordOrder ? String.join(" ", customer.words) : customer.legacyName);
        String characters = String.join(" ", characterTokens(name));
        String pairs = String.join(" ", pairTokens(name));
        List<String> clauses = new ArrayList<>();
        goCodesByThreshold.forEach((threshold, codes) -> {
            for (LengthGroup group : plan(customer, threshold, LENGTH_GROUPS)) {
                List<String> filters = new ArrayList<>(4);
                filters.add(terms(keysField, groupKeys(customer, codes, group, false)));
                if (group.characters() > 0) {
                    filters.add(match(partsField, characters, group.characters()));
                }
                if (group.pairs() > 0) {
                    filters.add(match(partsField, pairs, group.pairs()));
                }
                if (group.charactersOtherFirst() > group.characters()) {
                    filters.add(anyOf(List.of(terms(keysField, groupKeys(customer, codes, group, true)),
                            match(partsField, characters, group.charactersOtherFirst()))));
                }
                clauses.add("{\"bool\":{\"filter\":[" + String.join(",", filters) + "]}}");
            }
        });
        return clauses.isEmpty() ? Optional.empty() : Optional.of(anyOf(clauses));
    }

    private static String anyOf(List<String> queries) {
        return "{\"bool\":{\"should\":[" + String.join(",", queries) + "],\"minimum_should_match\":1}}";
    }

    private static String terms(String field, List<String> values) {
        return "{\"terms\":{\"" + field + "\":[\"" + String.join("\",\"", values) + "\"]}}";
    }

    /** Tokens contain only A-Z, 0-9, '_' and '.', so they need no JSON escaping. */
    private static String match(String field, String tokens, int minimum) {
        return "{\"match\":{\"" + field + "\":{\"query\":\"" + tokens
                + "\",\"operator\":\"or\",\"minimum_should_match\":\"" + minimum + "\"}}}";
    }

    // =====================================================================================================================
    // Scoring
    // =====================================================================================================================

    /**
     * The result for one list name: the best customer word order that passes all three legacy conditions.
     * {@code editSimilarity} is the legacy MATCH_PERCENT; {@code exact} is the legacy match type 'F'.
     */
    public record Score(String customerOrder, int editSimilarity, int jaroWinkler, double appliedEditThreshold, boolean exact) {
    }

    /**
     * @param goCode           GO code of the list record
     * @param oracleName       the list name exactly as Oracle stores it in SPLIT_COLUMN (upper case, hyphens KEPT)
     * @param storedOracleCode Oracle's stored SOUNDEX_CODE if it differs from the recomputed one, otherwise null
     * @return the best passing order, or empty when Oracle would not alert
     */
    public static Optional<Score> score(Customer customer, String goCode, String oracleName, String storedOracleCode) {
        Objects.requireNonNull(customer, "customer must not be null");
        if (oracleName == null || oracleName.isBlank()) {
            return Optional.empty();
        }
        double threshold = customer.editThreshold(goCode);
        if (Double.isNaN(threshold)) {
            return Optional.empty();
        }
        Set<String> codes = matchingCodes(customer, oracleName, storedOracleCode);
        if (codes.isEmpty()) {
            return Optional.empty();
        }
        byte[] list = Oracle.bytes(oracleName);
        int longer = Math.max(list.length, customer.byteLength);
        int maximumEdits = Oracle.maximumEdits(longer, threshold);
        if (Math.abs(list.length - customer.byteLength) > maximumEdits
                || sharedBytes(customer, list) < longer - maximumEdits) {
            return Optional.empty();
        }
        int[] wordCosts = customer.everyWordOrder ? wordCosts(customer, list) : null;
        if (wordCosts != null && wordCosts[0] > maximumEdits) {
            return Optional.empty();
        }
        OrderSearch search = new OrderSearch(customer, list, codes, maximumEdits, wordCosts);
        if (!search.run()) {
            return Optional.empty();
        }
        String order = new String(search.bestOrder, StandardCharsets.UTF_8);
        int similarity = Oracle.editSimilarity(search.bestDistance, longer);
        return Optional.of(new Score(order, similarity, search.bestJaro.similarity(), threshold, similarity == 100));
    }

    /** The best result over every spelling behind one index entry; see {@link #indexFields(String, Collection, String)}. */
    public static Optional<Score> score(Customer customer, String goCode, Collection<String> oracleNames,
                                        String storedOracleCode) {
        Objects.requireNonNull(oracleNames, "oracleNames must not be null");
        return oracleNames.stream()
                .map(name -> score(customer, goCode, name, storedOracleCode))
                .flatMap(Optional::stream)
                .max(Comparator.comparingInt(Score::editSimilarity).thenComparingInt(Score::jaroWinkler));
    }

    /** The codes of the list name that the customer also has. */
    private static Set<String> matchingCodes(Customer customer, String oracleName, String storedOracleCode) {
        Set<String> codes = new HashSet<>(4);
        for (String code : new String[]{Oracle.soundex(oracleName), storedOracleCode}) {
            if (code != null && code.length() == 4) {
                String key = customer.everyWordOrder ? code.substring(1) : code;
                if (customer.searchKeys.contains(key)) {
                    codes.add(key);
                }
            }
        }
        return codes;
    }

    private static int sharedBytes(Customer customer, byte[] list) {
        int[] left = customer.symbolCounts.clone();
        int shared = 0;
        for (byte b : list) {
            int symbol = customer.symbolOf[b & 0xFF];
            if (symbol != 0 && left[symbol]-- > 0) {
                shared++;
            }
        }
        return shared;
    }

    /**
     * [w + 1] = the smallest number of edits word w needs anywhere in the list name; [0] = a lower limit for every word
     * order: the sum of these plus the spaces the list name does not have. Myers' bit-parallel search, one step per byte.
     */
    private static int[] wordCosts(Customer customer, byte[] list) {
        int[] costs = new int[customer.wordBytes.length + 1];
        int listSpaces = 0;
        for (byte b : list) {
            if (b == ' ') {
                listSpaces++;
            }
        }
        int total = Math.max(0, customer.wordBytes.length - 1 - listSpaces);
        for (int w = 0; w < customer.wordBytes.length; w++) {
            int length = customer.wordBytes[w].length;
            if (length <= 64) {
                long[] positions = customer.wordPositions[w];
                long pv = -1L;
                long mv = 0L;
                int distance = length;
                int lowest = length;
                for (int j = 0; j < list.length && lowest > 0; j++) {
                    long equal = positions[customer.symbolOf[list[j] & 0xFF]];
                    long xv = equal | mv;
                    long xh = (((equal & pv) + pv) ^ pv) | equal;
                    long ph = mv | ~(xh | pv);
                    long mh = pv & xh;
                    distance += (int) (ph >>> (length - 1) & 1L) - (int) (mh >>> (length - 1) & 1L);
                    lowest = Math.min(lowest, distance);
                    ph <<= 1;                                   // the word may start anywhere: no "| 1"
                    mh <<= 1;
                    pv = mh | ~(xv | ph);
                    mv = ph & xv;
                }
                costs[w + 1] = lowest;
                total += lowest;
            }
        }
        costs[0] = total;
        return costs;
    }

    /** The edit distances between the beginning of a word order and every beginning of the list name, per search depth. */
    private interface Distances {

        /** Starts depth + 1 with the state of depth. */
        void copyDown(int depth);

        void append(int depth, byte orderByte);

        int distance(int depth);

        /** Smallest total distance still possible when {@code remaining} more bytes with at least these costs follow. */
        int lowestPossible(int depth, int remaining, int remainingWordCosts);

        /** The same with the exact cost of the remaining words: {@code costs[j]} = cost against list[j..end). */
        int lowestTotal(int depth, int[] costs);
    }

    /** Myers' bit-parallel edit distance for list names up to 64 bytes: one step per order byte instead of one per cell. */
    private static final class BitDistances implements Distances {
        private final Customer customer;
        private final int listLength;
        private final long[] positions;             // symbol -> bit set of its positions in the list name
        private final long[] up;
        private final long[] down;
        private final int[] last;
        private final int[] orderLength;

        BitDistances(Customer customer, byte[] list, int depths) {
            this.customer = customer;
            this.listLength = list.length;
            this.positions = new long[customer.symbolCounts.length];
            for (int i = 0; i < list.length; i++) {
                positions[customer.symbolOf[list[i] & 0xFF]] |= 1L << i;
            }
            positions[0] = 0L;                      // list bytes the customer does not have
            this.up = new long[depths];
            this.down = new long[depths];
            this.last = new int[depths];
            this.orderLength = new int[depths];
            up[0] = -1L;
            last[0] = list.length;
        }

        @Override
        public void copyDown(int depth) {
            up[depth + 1] = up[depth];
            down[depth + 1] = down[depth];
            last[depth + 1] = last[depth];
            orderLength[depth + 1] = orderLength[depth];
        }

        @Override
        public void append(int depth, byte orderByte) {
            long equal = positions[customer.symbolOf[orderByte & 0xFF]];
            long pv = up[depth];
            long mv = down[depth];
            long xv = equal | mv;
            long xh = (((equal & pv) + pv) ^ pv) | equal;
            long ph = mv | ~(xh | pv);
            long mh = pv & xh;
            last[depth] += (int) (ph >>> (listLength - 1) & 1L) - (int) (mh >>> (listLength - 1) & 1L);
            ph = (ph << 1) | 1L;
            mh <<= 1;
            up[depth] = mh | ~(xv | ph);
            down[depth] = ph & xv;
            orderLength[depth]++;
        }

        @Override
        public int distance(int depth) {
            return last[depth];
        }

        @Override
        public int lowestTotal(int depth, int[] costs) {
            int value = orderLength[depth];
            int lowest = value + costs[0];
            long pv = up[depth];
            long mv = down[depth];
            for (int j = 1; j <= listLength; j++, pv >>>= 1, mv >>>= 1) {
                value += (int) (pv & 1L) - (int) (mv & 1L);
                lowest = Math.min(lowest, value + costs[j]);
            }
            return lowest;
        }

        @Override
        public int lowestPossible(int depth, int remaining, int remainingWordCosts) {
            int value = orderLength[depth];
            int lowest = value + Math.max(remainingWordCosts, Math.abs(listLength - remaining));
            long pv = up[depth];
            long mv = down[depth];
            for (int j = 1; j <= listLength; j++, pv >>>= 1, mv >>>= 1) {
                value += (int) (pv & 1L) - (int) (mv & 1L);
                lowest = Math.min(lowest, value + Math.max(remainingWordCosts, Math.abs(listLength - j - remaining)));
            }
            return lowest;
        }
    }

    /** The same for longer list names, with plain rows. */
    private static final class RowDistances implements Distances {
        private final byte[] list;
        private final int[][] rows;

        RowDistances(byte[] list, int depths) {
            this.list = list;
            this.rows = new int[depths][list.length + 1];
            for (int j = 0; j <= list.length; j++) {
                rows[0][j] = j;
            }
        }

        @Override
        public void copyDown(int depth) {
            System.arraycopy(rows[depth], 0, rows[depth + 1], 0, rows[depth].length);
        }

        @Override
        public void append(int depth, byte orderByte) {
            Oracle.extendRow(rows[depth], orderByte, list);
        }

        @Override
        public int distance(int depth) {
            return rows[depth][list.length];
        }

        @Override
        public int lowestTotal(int depth, int[] costs) {
            int[] row = rows[depth];
            int lowest = Integer.MAX_VALUE;
            for (int j = 0; j < row.length; j++) {
                lowest = Math.min(lowest, row[j] + costs[j]);
            }
            return lowest;
        }

        @Override
        public int lowestPossible(int depth, int remaining, int remainingWordCosts) {
            int[] row = rows[depth];
            int lowest = Integer.MAX_VALUE;
            for (int j = 0; j < row.length; j++) {
                lowest = Math.min(lowest, row[j] + Math.max(remainingWordCosts, Math.abs(list.length - j - remaining)));
            }
            return lowest;
        }
    }

    /**
     * For a set of remaining words: the smallest edit distance of their best order (each word with a space before it)
     * against every ending of the list name. With it the search only continues where a good enough order really exists,
     * which bounds the time for names of many words. Filled on demand: the Soundex digits usually fix the first words, so
     * most sets are never needed.
     */
    private static final class RemainingCosts {
        private static final int MAXIMUM_WORDS = 14;
        private final Customer customer;
        private final byte[] list;
        private final int[][] costs;                // costs[set of remaining words][j]

        RemainingCosts(Customer customer, byte[] list) {
            this.customer = customer;
            this.list = list;
            this.costs = new int[1 << customer.words.length][];
            int n = list.length;
            costs[0] = new int[n + 1];
            for (int j = 0; j <= n; j++) {
                costs[0][j] = n - j;
            }
        }

        int[] of(int remainingWords) {
            if (costs[remainingWords] == null) {
                costs[remainingWords] = bestOf(remainingWords);
            }
            return costs[remainingWords];
        }

        private int[] bestOf(int set) {
            int[] best = new int[list.length + 1];
            Arrays.fill(best, Integer.MAX_VALUE);
            int[] row = new int[list.length + 1];
            for (int w = 0; w < customer.wordBytes.length; w++) {
                if ((set & (1 << w)) == 0) {
                    continue;
                }
                System.arraycopy(of(set & ~(1 << w)), 0, row, 0, row.length);
                byte[] word = customer.wordBytes[w];
                for (int i = word.length - 1; i >= 0; i--) {
                    prepend(row, word[i], list);
                }
                prepend(row, (byte) ' ', list);
                for (int j = 0; j < row.length; j++) {
                    best[j] = Math.min(best[j], row[j]);
                }
            }
            return best;
        }

        /** One edit-distance row for a byte added at the front, from the end of the list name to its beginning. */
        private static void prepend(int[] row, byte orderByte, byte[] list) {
            int diagonal = row[list.length];
            row[list.length]++;
            for (int j = list.length - 1; j >= 0; j--) {
                int above = row[j];
                int replace = diagonal + (list[j] == orderByte ? 0 : 1);
                row[j] = Math.min(replace, Math.min(above, row[j + 1]) + 1);
                diagonal = above;
            }
        }
    }

    /**
     * Finds the word order with the smallest edit distance among the orders that have a matching Soundex code and pass
     * Jaro-Winkler. Orders are built word by word; a beginning is dropped as soon as its digits differ or its best
     * possible distance is too large. So 10-word names do not need 3.6 million orders.
     */
    private static final class OrderSearch {
        private static final int LONG_SEARCH_STEPS = 400;
        private final Customer customer;
        private final byte[] list;
        private final Set<String> codes;
        private final Distances distances;
        private final byte[] order;
        private final int[] wordCosts;              // from wordCosts(...); null when only one order is allowed
        private RemainingCosts remainingCosts;      // built only when the search gets long
        private int steps;
        private int limit;                          // distances above this are not interesting any more
        private byte[] bestOrder;
        private int bestDistance;
        private Oracle.JaroCounts bestJaro;

        OrderSearch(Customer customer, byte[] list, Set<String> codes, int maximumEdits, int[] wordCosts) {
            this.customer = customer;
            this.list = list;
            this.codes = codes;
            this.limit = maximumEdits;
            this.wordCosts = wordCosts;
            this.distances = list.length <= 64
                    ? new BitDistances(customer, list, customer.words.length + 1)
                    : new RowDistances(list, customer.words.length + 1);
            this.order = new byte[customer.byteLength];
        }

        boolean run() {
            if (customer.everyWordOrder) {
                extend(0, 0L, 0, SoundexState.START, sum(wordCosts));
            } else {
                byte[] only = Oracle.bytes(customer.legacyName);
                System.arraycopy(only, 0, order, 0, only.length);
                offer(Oracle.editDistance(only, list));
            }
            return bestOrder != null;
        }

        private void extend(int depth, long used, int length, SoundexState state, int remainingWordCosts) {
            int words = customer.words.length;
            if (depth == words) {
                offer(distances.distance(depth));
                return;
            }
            for (int w = 0; w < words && limit >= 0; w++) {
                if ((used & (1L << w)) != 0 || sameWordEarlier(w, used)) {
                    continue;
                }
                SoundexState next = state.nextWord(customer.words[w]);
                if (!codePossible(next, depth + 1 == words)) {
                    continue;
                }
                distances.copyDown(depth);
                int end = length;
                if (depth > 0) {
                    order[end++] = ' ';
                    distances.append(depth + 1, (byte) ' ');
                }
                for (byte b : customer.wordBytes[w]) {
                    order[end++] = b;
                    distances.append(depth + 1, b);
                }
                int left = remainingWordCosts - wordCosts[w + 1];
                if (worthwhile(depth + 1, used | (1L << w), end, left)) {
                    extend(depth + 1, used | (1L << w), end, next, left);
                }
            }
        }

        private static int sum(int[] wordCosts) {
            int sum = 0;
            for (int w = 1; w < wordCosts.length; w++) {
                sum += wordCosts[w];
            }
            return sum;
        }

        private boolean worthwhile(int depth, long used, int length, int left) {
            if (distances.lowestPossible(depth, customer.byteLength - length, left) > limit) {
                return false;
            }
            int words = customer.words.length;
            if (++steps == LONG_SEARCH_STEPS && words <= RemainingCosts.MAXIMUM_WORDS) {
                remainingCosts = new RemainingCosts(customer, list);
            }
            return remainingCosts == null
                    || distances.lowestTotal(depth, remainingCosts.of((int) (((1L << words) - 1) & ~used))) <= limit;
        }

        /** Two equal words give the same orders: use only the first unused one. */
        private boolean sameWordEarlier(int w, long used) {
            for (int i = 0; i < w; i++) {
                if ((used & (1L << i)) == 0 && customer.words[i].equals(customer.words[w])) {
                    return true;
                }
            }
            return false;
        }

        private boolean codePossible(SoundexState state, boolean complete) {
            if (complete) {
                String code = state.code();
                return code != null && codes.contains(code.substring(1));
            }
            for (String code : codes) {
                if (code.startsWith(state.digits())) {
                    return true;
                }
            }
            return false;
        }

        private void offer(int distance) {
            if (distance > limit) {
                return;
            }
            Oracle.JaroCounts jaro = Oracle.jaroWinkler(list, order);
            if (!jaro.reaches(customer.jaroFilter)) {
                jaro = Oracle.jaroWinkler(order, list);         // the greedy matching can depend on the argument order
                if (!jaro.reaches(customer.jaroFilter)) {
                    return;
                }
            }
            bestOrder = order.clone();
            bestDistance = distance;
            bestJaro = jaro;
            limit = distance - 1;
        }
    }
}
