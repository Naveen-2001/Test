package com.aml.screeningengine.delta;

import com.aml.screeningengine.delta.DeltaNameMatcher.Settings;
import com.aml.screeningengine.soundexroute.OracleSoundexRoute;
import com.aml.screeningengine.soundexroute.SoundexKeys;
import com.aml.screeningengine.util.ScoringEngine;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.IntUnaryOperator;

/**
 * Reverse delta screening: customers are in Elasticsearch, a changed blacklist name is the query.
 *
 * <p>The query only answers "which customers could this name hit?". It returns too many customers, never too few. The decision
 * is made afterwards by {@link DeltaNameMatcher} and the engine blocks, with the customer as customer, exactly as online.
 *
 * <p>{@link #customerFields} is used by the job that writes the customer index, {@link #query} by the delta job. Both must have
 * the same {@link #FORMAT_VERSION}, thresholds categories, noise words and skip words. Thread-safe, logs nothing.
 */
public final class ReverseCustomerRoute {

    /** Raise it when a field changes; then the customer index must be built again. */
    public static final int FORMAT_VERSION = 1;

    private static final String PEP = "508";
    private static final Set<String> SOUNDEX_GENERAL = Set.of("507", "666", "1");
    private static final int PREFIX = 4;                // Jaro-Winkler looks at up to 4 common first letters
    private static final int RANKS = 2;                 // longest words used by the Fuzzy route
    private static final int LONGEST_NAME = 200;        // bytes
    private static final int MAXIMUM_WORDS = 20;
    /** Key of a customer beyond these limits: every query returns it, so it is never missed. */
    private static final String ALWAYS = "ALWAYS";

    private final Settings settings;

    public ReverseCustomerRoute(Settings settings) {
        this.settings = settings;
    }

    /**
     * Index fields of one customer name. All are searched only, never sorted or aggregated.
     *
     * @param length      bytes of the name without spaces (integer)
     * @param cleanLength the same without this entity's noise words, 0 when nothing is left (integer)
     * @param keys  Soundex codes, length category, word count and beginnings (keyword)
     * @param parts characters and pairs of the whole name (text, whitespace analyzer)
     * @param clean characters of the name without this entity's noise words (text, whitespace analyzer)
     * @param words words that may be the shared word of Word Filter and Word Match (keyword)
     * @param near  the longest words and what is left when one letter is removed (keyword)
     */
    public record CustomerFields(int length, int cleanLength, List<String> keys, List<String> parts, List<String> clean, List<String> words, List<String> near) {
    }

    // ================================================================================================ customer index job

    /**
     * @param rawName    the customer name as the online engine receives it: hyphens and noise words still in it
     * @param noiseWords active noise words of this customer's entity, upper case
     * @param skipWords  active words of AML_SKIP_WORDS, upper case
     */
    public CustomerFields customerFields(String rawName, Set<String> noiseWords, Set<String> skipWords) {
        OracleSoundexRoute.Customer customer = OracleSoundexRoute.prepare(rawName, settings.thresholds());
        String upper = SoundexKeys.listName(rawName);
        List<String> all = DeltaNameMatcher.splitWords(upper);
        List<String> cleaned = all.stream().filter(word -> !noiseWords.contains(word)).toList();
        // Above the word limit Oracle compares the name in its own order and does not trim it after the hyphens are gone.
        boolean everyWordOrder = customer.searchKeys().stream().allMatch(code -> code.length() == 3);
        String spaced = SoundexKeys.bytes(everyWordOrder ? String.join(" ", all) : upper.replace('-', ' ').replaceAll("\\s+", " "));
        String compact = String.join("", all);
        String compactClean = SoundexKeys.bytes(String.join("", cleaned));
        Set<String> keys = new LinkedHashSet<>();
        for (String code : customer.searchKeys()) {
            keys.add("S" + code + "." + spaced.length() + "." + category(compact.length()));
        }
        String start = SoundexKeys.bytes(compact);
        keys.add("G" + category(compact.length()));
        for (int n = 1; n <= Math.min(PREFIX, start.length()); n++) {
            keys.add("B" + start.substring(0, n));
        }
        if (!cleaned.isEmpty()) {
            for (String word : cleaned) {
                String bytes = SoundexKeys.bytes(word);
                for (int n = 1; n <= Math.min(PREFIX, bytes.length()); n++) {
                    keys.add("W" + bytes.substring(0, n));
                }
                if (bytes.length() < PREFIX) {
                    keys.add("E" + bytes);              // a short word: the next word continues the beginning
                }
            }
        }
        keys.add(all.size() == 1 ? "M1" : "M" + all.size() + "." + initials(all));
        if (spaced.length() > LONGEST_NAME || all.size() > MAXIMUM_WORDS) {
            keys.add(ALWAYS);
        }
        Set<String> words = new LinkedHashSet<>();
        for (String word : all) {
            if (word.length() >= 3 && !skipWords.contains(word)) {
                words.add(word);
            }
        }
        return new CustomerFields(start.length(), compactClean.length(), List.copyOf(keys), parts(spaced), characters(compactClean), List.copyOf(words), near(cleaned));
    }

    private int category(int length) {
        var t = settings.thresholds();
        return length <= t.category1Length() ? 1 : length <= t.category2Length() ? 2 : length <= t.category3Length() ? 3 : 4;
    }

    private static List<String> characters(String bytes) {
        return SoundexKeys.characters(bytes);
    }

    private static List<String> parts(String bytes) {
        List<String> tokens = new ArrayList<>(SoundexKeys.characters(bytes));
        tokens.addAll(SoundexKeys.pairs(bytes));
        return tokens;
    }

    /** First letters, sorted; "R" when one repeats, because Oracle can then use a list word twice. */
    private static String initials(List<String> words) {
        String letters = words.stream().map(word -> word.substring(0, 1)).sorted().reduce("", String::concat);
        return letters.chars().distinct().count() == letters.length() ? letters : "R";
    }

    /** Longest words first. "1:ALI 1:LI 1:AI 1:AL": two words within one edit always share one of these. "2:-": no second word. */
    private static List<String> near(List<String> cleaned) {
        Set<String> tokens = new LinkedHashSet<>();
        List<String> longest = cleaned.stream().distinct()
                .sorted(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder())).toList();
        for (int rank = 1; rank <= RANKS && !longest.isEmpty(); rank++) {
            if (rank > longest.size()) {
                tokens.add(rank + ":-");
            } else {
                for (String form : forms(longest.get(rank - 1))) {
                    tokens.add(rank + ":" + form);
                }
            }
        }
        // Word Fuzzy: at least 3 words of 4 or more letters, every one inside a word of the list name
        List<String> inside = cleaned.stream().filter(word -> word.length() >= 4).toList();
        if (inside.size() >= 3) {
            longest.stream().filter(word -> word.length() >= 4).limit(1).forEach(word -> tokens.add("I:" + word));
        }
        return List.copyOf(tokens);
    }

    private static Set<String> forms(String word) {
        Set<String> forms = new LinkedHashSet<>();
        forms.add(word);
        for (int i = 0; i < word.length(); i++) {
            forms.add(word.substring(0, i) + word.substring(i + 1));
        }
        return forms;
    }

    // ========================================================================================================== delta job

    /**
     * The query for one changed name, all rules together.
     *
     * @param oracleName    the list name with its hyphens, from {@link SoundexKeys#listName}
     * @param fuzzyPatterns the prepared fuzzy patterns of the record (GO code 507), usually none
     * @param noiseWords    noise words of the entities this query is for; entities with other noise words need their own query
     * @return the JSON of a bool query; add filters (entity, active customer) around it
     */
    public String query(String goCode, String oracleName, Collection<String> fuzzyPatterns, Set<String> noiseWords) {
        boolean pep = PEP.equals(goCode);
        boolean general = settings.generalGoCodes().contains(goCode);
        List<String> rules = new ArrayList<>();
        if (pep || general) {
            List<String> words = DeltaNameMatcher.splitWords(oracleName);
            String compact = SoundexKeys.bytes(String.join("", words));
            soundex(goCode, pep, oracleName, rules);
            fuzzy(words, rules);
            Set<String> shared = new LinkedHashSet<>();
            words.stream().filter(word -> word.length() >= 3).forEach(shared::add);
            if (pep) {
                wordFilter("parts", "length", compact, shared, settings.jaroMatch(), "B", rules);
            } else {
                percentage(compact, rules);
                String cleaned = SoundexKeys.bytes(String.join("", words.stream().filter(word -> !noiseWords.contains(word)).toList()));
                wordFilter("clean", "cleanLength", cleaned, shared, settings.thresholds().jaroFilter(), "W", rules);
                wordMatch(oracleName, shared, rules);
                wordFuzzy(words, rules);
            }
        }
        for (String pattern : fuzzyPatterns) {
            jaro("clean", "cleanLength", SoundexKeys.bytes(pattern), settings.fuzzyPatternJaro(), 0.0, "W", List.of(), rules);
        }
        if (rules.isEmpty()) {
            return "{\"match_none\":{}}";
        }
        rules.add(terms("keys", List.of(ALWAYS)));
        return anyOf(rules);
    }

    private double threshold(int category, boolean pep) {
        var t = settings.thresholds();
        return switch (category) {
            case 1 -> pep ? t.pep1() : t.general1();
            case 2 -> pep ? t.pep2() : t.general2();
            case 3 -> pep ? t.pep3() : t.general3();
            default -> pep ? t.pep3() : t.general4();
        };
    }

    /** Same digits, and enough characters and pairs in common for the allowed edits (see OracleSoundexRoute.plan). */
    private void soundex(String goCode, boolean pep, String oracleName, List<String> rules) {
        String code = SoundexKeys.soundex(oracleName);
        if (code == null) {
            return;
        }
        String list = SoundexKeys.bytes(oracleName);
        TreeMap<Integer, List<String>> keys = new TreeMap<>();              // characters in common / 2 -> keys
        TreeMap<Integer, int[]> needs = new TreeMap<>();                    // the same -> fewest characters, fewest pairs
        for (int b = 1; b <= LONGEST_NAME; b++) {
            int longer = Math.max(list.length(), b);
            for (int category = category(b / 6); category <= category(b); category++) {     // at least 1 of 6 bytes is a letter
                int edits = ScoringEngine.maximumEdits(longer, threshold(category, pep));
                int characters = longer - edits;
                if (characters > Math.min(list.length(), b)) {
                    continue;
                }
                List<String> group = keys.computeIfAbsent(step(characters) / 2, g -> new ArrayList<>());
                String end = "." + b + "." + category;
                if (pep || SOUNDEX_GENERAL.contains(goCode)) {
                    group.add("S" + code.substring(1) + end);
                }
                group.add("S" + code + end);                        // names above the word limit compare the first letter too
                int pairs = longer + 1 - 2 * edits;
                needs.merge(step(characters) / 2, new int[]{characters, pairs},
                        (x, y) -> new int[]{Math.min(x[0], y[0]), Math.min(x[1], y[1])});
            }
        }
        String characters = String.join(" ", SoundexKeys.characters(list));
        String pairs = String.join(" ", SoundexKeys.pairs(list));
        keys.forEach((group, values) -> rules.add(allOf(List.of(terms("keys", values),
                match("parts", characters, needs.get(group)[0]), match("parts", pairs, needs.get(group)[1])))));
    }

    private void percentage(String compact, List<String> rules) {
        String characters = String.join(" ", SoundexKeys.characters(compact));
        for (int category = 1; category <= 4; category++) {
            double threshold = threshold(category, false);
            byLength("length", compact.length(), characters, "parts", List.of(terms("keys", List.of("G" + category))),
                    c -> {
                        int longer = Math.max(compact.length(), c);
                        return longer - ScoringEngine.maximumEdits(longer, threshold);
                    }, rules);
        }
    }

    private void wordFilter(String field, String lengthField, String list, Set<String> shared, double jaro, String startKey,
                            List<String> rules) {
        if (!shared.isEmpty() && !list.isEmpty()) {
            jaro(field, lengthField, list, jaro, settings.wordFilterEdit(), startKey, List.of(terms("words", shared)), rules);
        }
    }

    /**
     * Jaro-Winkler with p common first letters reaches T only if Jaro reaches (T - p/10) / (1 - p/10). Jaro is at most
     * (m/A + m/B + 1) / 3 for m characters in common. So a customer without the right beginning needs more characters.
     */
    private void jaro(String field, String lengthField, String list, double jaro, double edit, String startKey, List<String> extra,
                      List<String> rules) {
        String characters = String.join(" ", SoundexKeys.characters(list));
        int a = list.length();
        for (int p = 0; p <= Math.min(PREFIX, a); p++) {
            double plain = (jaro / 100.0 - 0.1 * p) / (1.0 - 0.1 * p);
            List<String> filters = new ArrayList<>(extra);
            if (p > 0) {
                Set<String> starts = new LinkedHashSet<>();
                starts.add(startKey + list.substring(0, p));
                for (int q = 1; q < p && startKey.equals("W"); q++) {
                    starts.add("E" + list.substring(0, q));
                }
                filters.add(terms("keys", starts));
            }
            byLength(lengthField, a, characters, field, filters, c -> {
                int longer = Math.max(a, c);
                int byJaro = (int) Math.ceil((3.0 * plain - 1.0) * a * c / (a + c) - 1.0e-6);
                return Math.max(1, Math.max(byJaro, longer - ScoringEngine.maximumEdits(longer, edit)));
            }, rules);
        }
    }

    /** Long names share clauses, because Elasticsearch limits their number. */
    private static int step(int need) {
        return need <= 16 ? need : need <= 32 ? need / 4 * 4 : need / 16 * 16;
    }

    /** One clause for every (step of) characters in common, with the range of customer lengths that need it. */
    private static void byLength(String lengthField, int listLength, String characters, String field, List<String> filters,
                                 IntUnaryOperator needOf, List<String> rules) {
        TreeMap<Integer, int[]> ranges = new TreeMap<>();
        for (int c = 1; c <= LONGEST_NAME; c++) {
            int need = needOf.applyAsInt(c);
            if (need <= Math.min(listLength, c)) {
                ranges.merge(step(need), new int[]{c, c, need}, (x, y) -> new int[]{x[0], y[1], Math.min(x[2], y[2])});
            }
        }
        ranges.forEach((step, range) -> {
            List<String> all = new ArrayList<>(filters);
            all.add("{\"range\":{\"" + lengthField + "\":{\"gte\":" + range[0] + ",\"lte\":" + range[1] + "}}}");
            all.add(match(field, characters, range[2]));
            rules.add(allOf(all));
        });
    }

    /** The two longest customer words must each be within one edit of a word of the list name. */
    private void fuzzy(List<String> words, List<String> rules) {
        if (words.isEmpty()) {
            return;
        }
        List<String> filters = new ArrayList<>();
        for (int rank = 1; rank <= RANKS; rank++) {
            Set<String> values = new LinkedHashSet<>();
            for (String word : words) {
                for (String form : forms(word)) {
                    values.add(rank + ":" + form);
                }
            }
            if (rank > 1) {
                values.add(rank + ":-");
            }
            filters.add(terms("near", values));
        }
        rules.add(allOf(filters));
    }

    /** Oracle splits the list name at spaces only; a customer of one word also accepts two list words. */
    private static void wordMatch(String oracleName, Set<String> shared, List<String> rules) {
        List<String> words = List.of(oracleName.trim().split(" +"));
        Set<String> keys = new LinkedHashSet<>();
        if (words.size() <= 2) {
            keys.add("M1");
        }
        if (words.size() > 1) {
            keys.add("M" + words.size() + "." + initials(words));
            keys.add("M" + words.size() + ".R");
        }
        Set<String> exact = new LinkedHashSet<>(shared);
        words.stream().filter(word -> word.length() >= 3).forEach(exact::add);
        if (!exact.isEmpty()) {
            rules.add(allOf(List.of(terms("keys", keys), terms("words", exact))));
        }
    }

    private static void wordFuzzy(List<String> words, List<String> rules) {
        Set<String> values = new LinkedHashSet<>();
        for (String word : words) {
            for (int from = 0; from < word.length(); from++) {
                for (int to = from + 4; to <= word.length(); to++) {
                    values.add("I:" + word.substring(from, to));
                }
            }
        }
        if (!values.isEmpty()) {
            rules.add(terms("near", values));
        }
    }

    // =============================================================================================================== JSON

    private static String anyOf(List<String> queries) {
        return "{\"bool\":{\"should\":[" + String.join(",", queries) + "],\"minimum_should_match\":1}}";
    }

    private static String allOf(List<String> queries) {
        if (queries.size() == 1) {
            return queries.get(0);
        }
        return "{\"bool\":{\"filter\":[" + String.join(",", queries) + "]}}";
    }

    private static String terms(String field, Collection<String> values) {
        StringBuilder json = new StringBuilder("{\"terms\":{\"").append(field).append("\":[");
        for (String value : values) {
            json.append('"');
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '"' || c == '\\' || c < ' ') {
                    json.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                } else {
                    json.append(c);
                }
            }
            json.append("\",");
        }
        json.setCharAt(json.length() - 1, ']');
        return json.append("}}").toString();
    }

    private static String match(String field, String tokens, int minimum) {
        if (minimum <= 0 || tokens.isEmpty()) {
            return "{\"match_all\":{}}";
        }
        return "{\"match\":{\"" + field + "\":{\"query\":\"" + tokens + "\",\"operator\":\"or\",\"minimum_should_match\":\"" + minimum + "\"}}}";
    }
}
