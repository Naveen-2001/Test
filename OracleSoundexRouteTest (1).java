package com.aml.screeningengine.soundexroute;

import com.aml.screeningengine.soundexroute.OracleSoundexRoute.Customer;
import com.aml.screeningengine.soundexroute.OracleSoundexRoute.Score;
import com.aml.screeningengine.soundexroute.OracleSoundexRoute.Thresholds;
import com.aml.screeningengine.soundexroute.SoundexKeys.IndexFields;
import com.aml.screeningengine.util.FastSimilarity;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link OracleSoundexRoute}, {@link SoundexKeys} and the Oracle part of {@link FastSimilarity}. Pure JUnit 5, no Spring, no Elasticsearch, no database.
 *
 * <ul>
 *   <li>{@code Legacy} (below) is the Soundex pass of AML_SP_CIP_FULL_SCAN written out literally: every word order, one
 *       full comparison each. The optimised scoring must give the same answer and the same score.</li>
 *   <li>{@code Emulator} (below) runs the real query JSON against the real index fields. Whatever Legacy finds must pass.</li>
 * </ul>
 * All names are invented. Fixed seeds: every run checks the same cases.
 */
class OracleSoundexRouteTest {

    private static final Thresholds PRODUCTION = new Thresholds(3, 8, 15, 50, 70, 75, 80, 60, 60, 60, 80, 10);

    // ------------------------------------------------------------------------------------------------ Oracle functions

    /** Results of the real Oracle grid run (UAT): H and W separate equal digits like vowels do. */
    @Test
    void soundexEqualsOracle() {
        assertEquals("A226", SoundexKeys.soundex("ASHCROFT"));
        assertEquals("T522", SoundexKeys.soundex("TYMCZAK"));
        assertEquals("P236", SoundexKeys.soundex("PFISTER"));
        assertEquals("R163", SoundexKeys.soundex("RUPERT"));
        assertEquals("M534", SoundexKeys.soundex("MOHAMMED ALI"));
        assertEquals("A400", SoundexKeys.soundex("123 ALI"));
        assertEquals("A116", SoundexKeys.soundex("AB FRAME"));       // a space separates equal digits
        assertEquals("A165", SoundexKeys.soundex("ABFRAME"));
        assertNull(SoundexKeys.soundex("123"));
    }

    /** Published results of real Oracle databases. UTL_MATCH rounds the edit similarity UP. */
    @Test
    void editSimilarityRoundsUpLikeOracle() {
        assertEquals(84, editPercent("Abroms", "Abrams"));
        assertEquals(70, editPercent("ABCDEFGHIJKLM", "ABCDEFGHI1234"));      // 69.23
        assertEquals(78, editPercent("ABCDEFGHI", "ABCDEFGXY"));              // 77.78
        assertEquals(80, editPercent("ABCDEFGHIJKLMNOPQRSTUVWX", "ABCDEFGHIJKLMNOPQRS12345"));    // 79.17
        assertEquals(100, editPercent("ALI", "ALI"));
        assertEquals(0, editPercent("ABC", "XYZ"));
    }

    /** Published results of real Oracle databases: truncated, bytes not characters, prefix bonus always on. */
    @Test
    void jaroWinklerEqualsOracle() {
        assertEquals(74, jaroPercent("Jérôme", "Jerome"));
        assertEquals(80, jaroPercent("a", "aaa"));
        assertEquals(95, jaroPercent("Jonathon", "Jonathan"));
        assertEquals(70, jaroPercent("AL", "AB"));
    }

    @Test
    void maximumEditsIsTheLargestPassingDistance() {
        for (int length = 1; length <= 120; length++) {
            for (int threshold = 1; threshold <= 100; threshold++) {
                int edits = FastSimilarity.oracleMaximumEdits(length, threshold);
                assertTrue(FastSimilarity.oracleEditSimilarity(edits, length) >= threshold, "largest allowed distance must pass");
                assertTrue(edits == length || FastSimilarity.oracleEditSimilarity(edits + 1, length) < threshold, "one more must fail");
            }
        }
    }

    // -------------------------------------------------------------------------------------------------- legacy examples

    @Test
    void trickyNamesEqualLegacy() {
        String[][] cases = {
                {"NOHAMMED ALI", "508", "MOHAMMED ALI"}, {"ALI MOHAMMED", "507", "MOHAMMED ALI"},
                {"ALI AL-HUSSEIN", "507", "ALI AL-HUSSEIN"}, {"ALI AL HUSSEIN", "507", "ALI AL-HUSSEIN"},
                {"ASHCROFT JOHN", "508", "ASHCROFT JON"}, {"MANDELA", "508", "MOHAMMED"},
                {"O'BRIEN PATRICK", "507", "OBRIEN PATRICK"}, {"JOSE GARCIA", "508", "JOSÉ GARCÍA"},
                {"MULLER HANS", "508", "MÜLLER HANS"}, {"ABDUL LATIF KHAN", "507", "ABDULLATIF KHAN"},
                {"KHAN", "507", "KAHN"}, {"ALI", "507", "ALY"}, {"ALI", "512", "ALI"}, {"123", "507", "ALI"},
                {"MOHD ALI BIN ABDUL AZIZ AL", "508", "ABDUL AZIZ AL MOHD ALI BIN"}, {"XU LI", "508", "LI XU"},
                {"A B C D E F G H I J K", "508", "A B C D E F G H I J K"},
                {"B A C D E F G H I J K", "508", "A B C D E F G H I J K"},
                {"A B C D E F G H I J K", "971", "A B C D E F G H I J K"}, {"ALI KHAN", "971", "ALI KHAN"}};
        for (String[] c : cases) {
            int legacy = Legacy.screen(c[0], c[1], c[2], PRODUCTION);
            Customer customer = OracleSoundexRoute.prepare(c[0], PRODUCTION);
            assertEquals(legacy, editSimilarity(OracleSoundexRoute.score(customer, c[1], c[2])),
                    c[0] + " | " + c[1] + " | " + c[2]);
        }
    }

    // -------------------------------------------------------------------------------- random equivalence and zero misses

    /**
     * Small alphabets and nearly equal names put very many pairs exactly on a threshold. Includes hyphens, commas, digits,
     * accents, names above the word limit and many threshold combinations.
     */
    @Test
    void neverMissesAndNeverChangesAScore() {
        String[] alphabets = {"AB", "AMN", "MNAOH", "ABDLMNRST", "ABCDEFGHIJKLMNOPQRSTUVWXYZ", "AEIMNR'", "AÉMÜN", "SCZKHW", "A1M2"};
        int[] editThresholds = {40, 50, 60, 70, 75, 80, 85, 90, 100};
        int[] jaroThresholds = {60, 70, 80, 85, 90};
        Random random = new Random(20261223);
        int legacyHits = 0;
        int filtered = 0;
        for (int i = 0; i < 4_000; i++) {
            String alphabet = alphabets[random.nextInt(alphabets.length)];
            int t = editThresholds[random.nextInt(editThresholds.length)];
            int g = editThresholds[random.nextInt(editThresholds.length)];
            Thresholds thresholds = new Thresholds(3, 8, 15, g, g, g, g, t, t, t,
                    jaroThresholds[random.nextInt(jaroThresholds.length)], random.nextInt(4) == 0 ? 1 + random.nextInt(3) : 10);
            String raw = randomName(random, alphabet);
            Customer customer = OracleSoundexRoute.prepare(raw, thresholds);
            String goCode = random.nextBoolean() ? "508" : "507";
            Optional<String> route = OracleSoundexRoute.esRoute(customer, List.of("508", "507", "512"), "searchableNames");
            Object query = route.map(Emulator::parse).orElse(null);
            for (int k = 0; k < 40; k++) {
                String name = SoundexKeys.listName(random.nextInt(3) == 0 ? randomName(random, alphabet) : near(random, raw, alphabet));
                int actual = editSimilarity(OracleSoundexRoute.score(customer, goCode, name));
                String message = raw + " | " + name + " | " + goCode + " | " + thresholds;
                assertEquals(Legacy.screen(raw, goCode, name, thresholds), actual, message);
                IndexFields fields = SoundexKeys.indexFields(goCode, List.of(name));
                boolean passes = query != null && Emulator.matches(query, fields);
                assertTrue(passes || actual < 0, "missed by the filter: " + message);
                legacyHits += actual >= 0 ? 1 : 0;
                filtered += passes ? 0 : 1;
            }
        }
        assertTrue(legacyHits > 20_000, "the test must see many hits: " + legacyHits);
        assertTrue(filtered > 50_000, "the filter must remove many names: " + filtered);
    }

    /**
     * Names that start with the same digit get the Jaro-Winkler prefix bonus although their first LETTERS differ, so the
     * first-letter condition must be off for them.
     */
    @Test
    void neverMissesNamesStartingWithADigit() {
        Random random = new Random(3);
        Thresholds thresholds = new Thresholds(3, 8, 15, 40, 40, 40, 40, 40, 40, 40, 90, 10);
        int otherFirstLetter = 0;
        for (int i = 0; i < 60_000; i++) {
            String digits = "1234".substring(0, 1 + random.nextInt(4));
            String raw = digits + randomWord(random, "ABEMV", 5);
            String name = digits + randomWord(random, "ABEMV", 5);
            int legacy = Legacy.screen(raw, "508", name, thresholds);
            if (legacy < 0) {
                continue;
            }
            Customer customer = OracleSoundexRoute.prepare(raw, thresholds);
            String route = OracleSoundexRoute.esRoute(customer, List.of("508"), "searchableNames").orElseThrow();
            assertTrue(Emulator.matches(Emulator.parse(route), SoundexKeys.indexFields("508", List.of(name))), raw + " | " + name);
            otherFirstLetter += Legacy.soundex(raw).charAt(0) != Legacy.soundex(name).charAt(0) ? 1 : 0;
        }
        assertTrue(otherFirstLetter > 100, "the test must see such pairs: " + otherFirstLetter);
    }

    /** 7 words = 5,040 orders per comparison, so only a few names. */
    @Test
    void sevenWordNamesEqualEveryPermutation() {
        Random random = new Random(7);
        for (int i = 0; i < 6; i++) {
            List<String> words = new ArrayList<>();
            for (int w = 0; w < 7; w++) {
                words.add(randomWord(random, "ABDLMNRSTO", 7));
            }
            String raw = String.join(" ", words);
            Customer customer = OracleSoundexRoute.prepare(raw, PRODUCTION);
            for (int k = 0; k < 6; k++) {
                String name = near(random, raw, "ABDLMNRSTO");
                assertEquals(Legacy.screen(raw, "508", name, PRODUCTION),
                        editSimilarity(OracleSoundexRoute.score(customer, "508", name)), raw + " | " + name);
            }
        }
    }

    @Test
    void tenWordNamesFinishQuickly() {
        String raw = "JOINT STOCK COMMERCIAL TRADING BANK OF NORTHERN PUBLIC SERVICES HOLDING";
        Customer customer = OracleSoundexRoute.prepare(raw, PRODUCTION);
        long start = System.nanoTime();
        for (int i = 0; i < 20; i++) {
            OracleSoundexRoute.score(customer, "508", "JOINT STOCK INDUSTRIAL COMPANY OF SOUTHERN BUILDING MATERIALS AND PIPES");
        }
        assertTrue(System.nanoTime() - start < 5_000_000_000L, "20 comparisons must take far less than 5 seconds");
        assertEquals(100, editSimilarity(OracleSoundexRoute.score(customer, "508",
                "SERVICES HOLDING PUBLIC JOINT STOCK COMMERCIAL TRADING BANK OF NORTHERN")));
    }

    /** Rows of 64 cells: names of 65 to 200 bytes need several, and every border must be right. */
    @Test
    void namesAbove64BytesEqualEveryPermutation() {
        Random random = new Random(64);
        int hits = 0;
        int longNames = 0;
        for (int i = 0; i < 400; i++) {
            StringBuilder raw = new StringBuilder(randomWord(random, "ABDLMNRSTO", 60));
            for (int w = random.nextInt(4); w > 0; w--) {
                raw.append(' ').append(randomWord(random, "ABDLMNRSTO", 60));
            }
            Customer customer = OracleSoundexRoute.prepare(raw.toString(), PRODUCTION);
            for (int k = 0; k < 20; k++) {
                String name = near(random, raw.toString(), "ABDLMNRSTO");
                int legacy = Legacy.screen(raw.toString(), "507", name, PRODUCTION);
                assertEquals(legacy, editSimilarity(OracleSoundexRoute.score(customer, "507", name)), raw + " | " + name);
                hits += legacy >= 0 ? 1 : 0;
                longNames += name.length() > 64 ? 1 : 0;
            }
        }
        assertTrue(hits > 3_000 && longNames > 3_000, "the test must see many long names and hits: " + longNames + ", " + hits);
    }

    /** A name that does not alert must not create objects, whatever the number of word orders (10 words = 3.6 million). */
    @Test
    void comparisonsCreateNoObjects() {
        var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long thread = Thread.currentThread().getId();
        Customer customer = OracleSoundexRoute.prepare("JOINT STOCK COMMERCIAL TRADING BANK OF NORTHERN PUBLIC SERVICES HOLDING", PRODUCTION);
        String[] names = {"JOINT STOCK INDUSTRIAL COMPANY OF SOUTHERN BUILDING MATERIALS AND PIPES",
                "JOINT STOCK COMMERCIAL BANK OF NORTHERN TRADE", "MOHAMMED ALI KHAN"};
        long created = Long.MAX_VALUE;
        for (int round = 0; round < 5; round++) {                       // the first rounds warm up
            long before = threads.getThreadAllocatedBytes(thread);
            for (int i = 0; i < 3_000; i++) {
                if (OracleSoundexRoute.score(customer, "507", names[i % names.length]).isPresent()) {
                    throw new AssertionError("these names must not alert");
                }
            }
            created = Math.min(created, threads.getThreadAllocatedBytes(thread) - before);
        }
        assertTrue(created < 3_000, "3,000 comparisons created " + created + " bytes");
    }

    @Test
    void threadsDoNotDisturbEachOther() {
        String[] raws = {"MOHAMMED ALI KHAN", "KHAN", "JOSÉ GARCÍA LÓPEZ", "NORTHERN PUBLIC SERVICES HOLDING"};
        long hits = java.util.stream.IntStream.range(0, 200_000).parallel().filter(i -> {
            String raw = raws[i % raws.length];
            String name = raws[(i / raws.length) % raws.length];
            boolean hit = OracleSoundexRoute.score(OracleSoundexRoute.prepare(raw, PRODUCTION), "507", name).isPresent();
            assertEquals(raw.equals(name), hit, raw + " | " + name);
            return hit;
        }).count();
        assertEquals(50_000, hits);
    }

    // ----------------------------------------------------------------------------------------------- index fields, query

    @Test
    void indexFieldsHaveTheDocumentedForm() {
        IndexFields fields = SoundexKeys.indexFields("508", List.of("ALI"));
        assertEquals(List.of("508.400.3", "508.A400.3"), fields.keys());
        assertEquals(List.of("A.1", "L.1", "I.1", "_.A.1", "A.L.1", "L.I.1", "I._.1"), fields.parts());
        assertEquals(List.of("NONE"), SoundexKeys.indexFields("508", List.of("123")).keys());
    }

    @Test
    void spellingsWithAndWithoutHyphenAreBothFound() {
        List<String> spellings = List.of("ALI AL-SAUD", "ALI AL SAUD");
        IndexFields fields = SoundexKeys.indexFields("507", spellings);
        Customer customer = OracleSoundexRoute.prepare("AL SAUD ALI", PRODUCTION);
        assertTrue(Emulator.matches(Emulator.parse(OracleSoundexRoute.esRoute(customer, List.of("507"), "searchableNames").orElseThrow()), fields));
        assertEquals(100, editSimilarity(OracleSoundexRoute.score(customer, "507", spellings)));
    }

    @Test
    void spellingsSurviveTheLabel() {
        assertEquals("", SoundexKeys.spellingsToLabel(List.of("ALI AL SAUD"), "ALI AL SAUD"));
        assertEquals(List.of("ALI AL SAUD"), SoundexKeys.spellingsFromLabel("", "ALI AL SAUD"));
        String label = SoundexKeys.spellingsToLabel(List.of("ALI AL-SAUD", "ALI AL SAUD", "ALI AL-SAUD"), "ALI AL SAUD");
        assertEquals(List.of("ALI AL-SAUD", "ALI AL SAUD"), SoundexKeys.spellingsFromLabel(label, "ALI AL SAUD"));
    }

    @Test
    void goCodesOutsideThePassAreNotSearched() {
        Customer customer = OracleSoundexRoute.prepare("MOHAMMED ALI", PRODUCTION);
        assertTrue(OracleSoundexRoute.esRoute(customer, List.of("512"), "searchableNames").isEmpty());
        assertTrue(OracleSoundexRoute.esRoute(customer, List.of("971"), "searchableNames").isEmpty());      // only above 10 words
        String route = OracleSoundexRoute.esRoute(customer, List.of("507", "508", "512"), "searchableNames").orElseThrow();
        assertTrue(route.contains("\"507.") && route.contains("\"508.") && !route.contains("\"512."));
        assertTrue(OracleSoundexRoute.esRoute(OracleSoundexRoute.prepare("123", PRODUCTION), List.of("508"), "searchableNames").isEmpty());
    }

    @Test
    void invalidInputIsRejectedWithoutTheName() {
        IllegalArgumentException blank = assertThrows(IllegalArgumentException.class, () -> OracleSoundexRoute.prepare(" ", PRODUCTION));
        assertFalse(blank.getMessage().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new Thresholds(3, 8, 15, 0, 70, 75, 80, 60, 60, 60, 80, 10));
        assertThrows(IllegalArgumentException.class, () -> new Thresholds(8, 3, 15, 50, 70, 75, 80, 60, 60, 60, 80, 10));
    }

    // ---------------------------------------------------------------------------------------------------------- helpers

    private static int editPercent(String left, String right) {
        return FastSimilarity.oracleEditSimilarity(FastSimilarity.levenshtein(left, right), Math.max(left.length(), right.length()));
    }

    private static int jaroPercent(String left, String right) {
        return (int) FastSimilarity.oracleJaroWinkler(SoundexKeys.bytes(left), SoundexKeys.bytes(right));
    }

    private static int editSimilarity(Optional<Score> score) {
        return score.map(Score::editSimilarity).orElse(-1);
    }

    private static String randomWord(Random random, String alphabet, int maximum) {
        StringBuilder word = new StringBuilder();
        for (int i = 1 + random.nextInt(maximum); i > 0; i--) {
            word.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return word.toString();
    }

    private static String randomName(Random random, String alphabet) {
        StringBuilder name = new StringBuilder(randomWord(random, alphabet, 7));
        for (int i = random.nextInt(5); i > 0; i--) {
            name.append(random.nextInt(8) == 0 ? "-" : random.nextInt(12) == 0 ? ", " : random.nextInt(20) == 0 ? " - " : " ");
            name.append(randomWord(random, alphabet, 7));
        }
        return name.toString();
    }

    /** The name with its words shuffled (half of the time) and 0 to 4 random edits. */
    private static String near(Random random, String name, String alphabet) {
        List<String> words = new ArrayList<>(List.of(name.trim().split(" ")));
        if (random.nextBoolean()) {
            Collections.shuffle(words, random);
        }
        StringBuilder text = new StringBuilder(String.join(" ", words));
        for (int i = random.nextInt(5); i > 0 && text.length() > 1; i--) {
            int position = random.nextInt(text.length());
            char c = alphabet.charAt(random.nextInt(alphabet.length()));
            switch (random.nextInt(3)) {
                case 0 -> text.setCharAt(position, c);
                case 1 -> text.deleteCharAt(position);
                default -> text.insert(position, c);
            }
        }
        String result = text.toString().trim();
        return result.isEmpty() ? "A" : result;
    }

    /** The legacy pass, written out literally. Shares no code with the class under test. */
    private static final class Legacy {

        static int screen(String raw, String goCode, String splitColumn, Thresholds t) {
            boolean loop = raw.trim().split("\\s+").length <= t.permutationWordLimit();             // before the hyphen split
            Set<String> general = loop ? Set.of("507", "666", "1")
                    : Set.of("507", "1", "666", "971", "91", "111", "900", "105", "999");
            if (!goCode.equals("508") && !general.contains(goCode)) {
                return -1;
            }
            String name1 = raw.trim().replace('-', ' ').replaceAll("\\s+", " ");
            int length = name1.replace(" ", "").length();
            boolean pep = goCode.equals("508");
            double threshold = length <= t.category1Length() ? (pep ? t.pep1() : t.general1())
                    : length <= t.category2Length() ? (pep ? t.pep2() : t.general2())
                    : length <= t.category3Length() ? (pep ? t.pep3() : t.general3()) : (pep ? t.pep3() : t.general4());
            String listCode = soundex(splitColumn);
            if (listCode == null || name1.isBlank()) {
                return -1;
            }
            Set<String> orders = new LinkedHashSet<>();
            if (loop) {
                permute(new ArrayList<>(List.of(name1.trim().split(" "))), new ArrayList<>(), orders);
            } else {
                orders.add(name1);
            }
            int best = -1;
            for (String order : orders) {
                String code = soundex(order);
                if (code == null || !(loop ? code.substring(1).equals(listCode.substring(1)) : code.equals(listCode))) {
                    continue;
                }
                byte[] a = splitColumn.getBytes(StandardCharsets.UTF_8);
                byte[] b = order.getBytes(StandardCharsets.UTF_8);
                int longer = Math.max(a.length, b.length);
                int edit = 100 - editDistance(a, b) * 100 / longer;                                 // rounds up
                if (edit >= threshold && (jaroWinkler(a, b) >= t.jaroFilter() || jaroWinkler(b, a) >= t.jaroFilter())) {
                    best = Math.max(best, edit);
                }
            }
            return best;
        }

        private static void permute(List<String> left, List<String> chosen, Set<String> out) {
            if (left.isEmpty()) {
                out.add(String.join(" ", chosen));
                return;
            }
            for (int i = 0; i < left.size(); i++) {
                List<String> rest = new ArrayList<>(left);
                List<String> next = new ArrayList<>(chosen);
                next.add(rest.remove(i));
                permute(rest, next, out);
            }
        }

        static String soundex(String text) {
            String digits = "01230120022455012623010202";
            StringBuilder code = new StringBuilder();
            char previous = '0';
            for (char c : text.toCharArray()) {
                if (c < 'A' || c > 'Z') {
                    previous = '0';                     // a space or punctuation separates two equal digits
                    continue;
                }
                char digit = digits.charAt(c - 'A');
                if (code.isEmpty()) {
                    code.append(c);
                } else if (digit != '0' && digit != previous && code.length() < 4) {
                    code.append(digit);
                }
                previous = digit;
            }
            return code.isEmpty() ? null : (code + "000").substring(0, 4);
        }

        private static int editDistance(byte[] a, byte[] b) {
            int[][] d = new int[a.length + 1][b.length + 1];
            for (int i = 0; i <= a.length; i++) {
                for (int j = 0; j <= b.length; j++) {
                    d[i][j] = i == 0 ? j : j == 0 ? i : Math.min(d[i - 1][j - 1] + (a[i - 1] == b[j - 1] ? 0 : 1),
                            Math.min(d[i - 1][j], d[i][j - 1]) + 1);
                }
            }
            return d[a.length][b.length];
        }

        /** Exact fractions, so a value exactly on the threshold passes. */
        private static int jaroWinkler(byte[] a, byte[] b) {
            int window = Math.max(0, Math.max(a.length, b.length) / 2 - 1);
            boolean[] usedA = new boolean[a.length];
            boolean[] usedB = new boolean[b.length];
            int m = 0;
            for (int i = 0; i < a.length; i++) {
                for (int j = Math.max(0, i - window); j <= Math.min(b.length - 1, i + window); j++) {
                    if (!usedB[j] && a[i] == b[j]) {
                        usedA[i] = true;
                        usedB[j] = true;
                        m++;
                        break;
                    }
                }
            }
            if (m == 0) {
                return 0;
            }
            int half = 0;
            int j = 0;
            for (int i = 0; i < a.length; i++) {
                if (usedA[i]) {
                    while (!usedB[j]) {
                        j++;
                    }
                    half += a[i] != b[j++] ? 1 : 0;
                }
            }
            int prefix = 0;
            while (prefix < Math.min(4, Math.min(a.length, b.length)) && a[prefix] == b[prefix]) {
                prefix++;
            }
            java.math.BigInteger la = java.math.BigInteger.valueOf(a.length);
            java.math.BigInteger lb = java.math.BigInteger.valueOf(b.length);
            java.math.BigInteger mm = java.math.BigInteger.valueOf(m);
            java.math.BigInteger denominator = la.multiply(lb).multiply(mm).multiply(java.math.BigInteger.valueOf(3));
            java.math.BigInteger numerator = mm.multiply(mm).multiply(la.add(lb))
                    .add(la.multiply(lb).multiply(java.math.BigInteger.valueOf(m - half / 2)));
            // JW = J + p/10 (1 - J) = (J (10 - p) + p) / 10
            java.math.BigInteger top = numerator.multiply(java.math.BigInteger.valueOf(10 - prefix))
                    .add(denominator.multiply(java.math.BigInteger.valueOf(prefix)));
            return top.multiply(java.math.BigInteger.valueOf(10)).divide(denominator).intValue();
        }
    }

    /** Runs the query JSON (bool, terms, match) against the index fields of one name, as Elasticsearch would. */
    private static final class Emulator {
        private final String json;
        private int position;

        private Emulator(String json) {
            this.json = json;
        }

        static Object parse(String json) {
            return new Emulator(json).value();
        }

        private Object value() {
            char c = json.charAt(position);
            if (c == '{') {
                Map<String, Object> map = new LinkedHashMap<>();
                while (json.charAt(position++) != '}') {
                    if (json.charAt(position) == '}') {
                        position++;
                        break;
                    }
                    String key = (String) value();
                    position++;
                    map.put(key, value());
                }
                return map;
            }
            if (c == '[') {
                List<Object> list = new ArrayList<>();
                while (json.charAt(position++) != ']') {
                    list.add(value());
                }
                return list;
            }
            int from = position;
            if (c == '"') {
                position = json.indexOf('"', from + 1) + 1;
                return json.substring(from + 1, position - 1);
            }
            while (Character.isDigit(json.charAt(position))) {
                position++;
            }
            return Integer.valueOf(json.substring(from, position));
        }

        @SuppressWarnings("unchecked")
        static boolean matches(Object query, IndexFields fields) {
            Map.Entry<String, Object> entry = ((Map<String, Object>) query).entrySet().iterator().next();
            Map<String, Object> body = (Map<String, Object>) entry.getValue();
            switch (entry.getKey()) {
                case "bool" -> {
                    for (Object filter : (List<Object>) body.getOrDefault("filter", List.of())) {
                        if (!matches(filter, fields)) {
                            return false;
                        }
                    }
                    List<Object> should = (List<Object>) body.getOrDefault("should", List.of());
                    return should.isEmpty() || should.stream().anyMatch(one -> matches(one, fields));
                }
                case "terms" -> {
                    assertTrue(body.containsKey("searchableNames.sxKeys"));
                    return !Collections.disjoint(new HashSet<>((List<Object>) body.get("searchableNames.sxKeys")), fields.keys());
                }
                case "match" -> {
                    Map<String, Object> match = (Map<String, Object>) body.get("searchableNames.sxParts");
                    Set<String> parts = new HashSet<>(fields.parts());
                    long found = List.of(((String) match.get("query")).split(" ")).stream().filter(parts::contains).count();
                    return found >= Integer.parseInt((String) match.get("minimum_should_match"));
                }
                default -> throw new IllegalStateException("unexpected query " + entry.getKey());
            }
        }
    }
}
