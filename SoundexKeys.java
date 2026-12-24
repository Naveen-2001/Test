package com.aml.screeningengine.soundexroute;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the Soundex route stores per list name: {@code sxKeys} and {@code sxParts}. Used by the sync job (to write them) and
 * the engine (to search them); both must have the same version of this file. JDK only, thread-safe.
 *
 * <p>Example, "ALI" of GO code 508:
 * <pre>
 *   sxKeys   508.400.3  508.A400.3                     GO code . Soundex digits (or full code) . length in bytes
 *   sxParts  A.1 L.1 I.1  _.A.1 A.L.1 L.I.1 I._.1      characters, then neighbouring pairs; the number counts repeats
 * </pre>
 */
public final class SoundexKeys {

    /** Raise it when the keys or parts change. Then a full re-sync is needed. */
    public static final int KEY_FORMAT_VERSION = 1;

    /** Key of a name without any letter A-Z: Oracle's SOUNDEX is NULL. So a missing field always means "not synced". */
    static final String NO_CODE = "NONE";

    /** Soundex digit of A..Z; 0 = no digit. */
    private static final String DIGITS = "01230120022455012623010202";

    private SoundexKeys() {
    }

    public record IndexFields(List<String> keys, List<String> parts) {
    }

    /** One list name (one part of the ';'-separated column) as Oracle keeps it: trimmed, upper case, hyphens KEPT. */
    public static String listName(String sourceName) {
        StringBuilder upper = new StringBuilder(sourceName.trim());
        for (int i = 0; i < upper.length(); i++) {
            upper.setCharAt(i, Character.toUpperCase(upper.charAt(i)));         // char by char: never changes the length
        }
        return upper.toString();
    }

    /**
     * SYNC JOB: the two index fields of one entry.
     *
     * @param listNames every spelling behind the entry ("AL-SAUD", "AL SAUD"), each from {@link #listName}
     */
    public static IndexFields indexFields(String goCode, Collection<String> listNames) {
        Set<String> keys = new LinkedHashSet<>();
        Set<String> parts = new LinkedHashSet<>();
        for (String name : listNames) {
            String code = soundex(name);
            if (code != null) {
                String bytes = bytes(name);
                keys.add(key(goCode, code.substring(1), bytes.length()));
                keys.add(key(goCode, code, bytes.length()));
                parts.addAll(characters(bytes));
                parts.addAll(pairs(bytes));
            }
        }
        return new IndexFields(keys.isEmpty() ? List.of(NO_CODE) : List.copyOf(keys), List.copyOf(parts));
    }

    /** SYNC JOB: 4th value of the name label. Empty when the only spelling is the indexed name itself. */
    public static String spellingsToLabel(Collection<String> listNames, String indexedName) {
        Set<String> distinct = new LinkedHashSet<>(listNames);
        return distinct.equals(Set.of(indexedName)) ? "" : String.join(";", distinct);
    }

    /** ENGINE: the spellings from the 4th label value. */
    public static List<String> spellingsFromLabel(String labelValue, String indexedName) {
        return labelValue == null || labelValue.isEmpty() ? List.of(indexedName) : List.of(labelValue.split(";"));
    }

    /**
     * Oracle's SOUNDEX(UPPER(text)), or null without a letter A-Z. Differs from textbook Soundex: H and W also separate two
     * equal digits (ASHCROFT = A226), like vowels, spaces and punctuation.
     */
    public static String soundex(String text) {
        int state = read(0, text);
        return state == 0 ? null : text(fullCode(state));
    }

    /** The 3 digits without the first letter (SOUNDEX_NUM_CODE), or null. */
    public static String soundexDigits(String text) {
        int state = read(0, text);
        return state == 0 ? null : text(digits(state));
    }

    // Soundex as one int, so that reading a name creates no objects and word orders can share a common beginning:
    // bits 0-2 previous digit, 3-4 number of digits, 5-13 the digits (3 bits each), 14-18 first letter (A = 1). 0 = no letter yet.

    /** Reads one more piece of text. */
    static int read(int state, String text) {
        for (int i = 0; i < text.length() && !complete(state); i++) {
            state = read(state, text.charAt(i));
        }
        return state;
    }

    static int read(int state, char raw) {
        char c = raw >= 'a' && raw <= 'z' ? (char) (raw - 32) : raw;
        boolean letter = c >= 'A' && c <= 'Z';
        int digit = letter ? DIGITS.charAt(c - 'A') - '0' : 0;
        if (state == 0) {
            return letter ? c - 'A' + 1 << 14 | digit : 0;
        }
        if (complete(state) || digit == (state & 7)) {
            return state;
        }
        int withoutPrevious = state & ~7;
        if (digit == 0) {
            return withoutPrevious;
        }
        int found = state >> 3 & 3;
        return withoutPrevious + (1 << 3) | digit << 11 - 3 * found | digit;
    }

    /** All 3 digits are found: more text changes nothing. */
    static boolean complete(int state) {
        return (state >> 3 & 3) == 3;
    }

    /** The digits found so far, filled with 0. */
    static int digits(int state) {
        return state >> 5 & 0x1FF;
    }

    /** First letter and digits. */
    static int fullCode(int state) {
        return state >> 5;
    }

    /** Can a name that begins like this still get these digits? */
    static boolean canBecome(int state, int digits) {
        int open = 9 - 3 * (state >> 3 & 3);
        return digits(state) >> open == digits >> open;
    }

    /** "A426", or "426" for a code without letter. */
    static String text(int code) {
        String digits = "" + (code >> 6 & 7) + (code >> 3 & 7) + (code & 7);
        return code >> 9 == 0 ? digits : (char) ('A' + (code >> 9) - 1) + digits;
    }

    static String key(String goCode, String code, int length) {
        return goCode + "." + code + "." + length;
    }

    /** The UTF-8 bytes of the text, one char each: UTL_MATCH compares bytes in an AL32UTF8 database. */
    static String bytes(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) >= 128) {
                return new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
            }
        }
        return text;
    }

    static List<String> characters(String bytes) {
        Map<String, Integer> seen = new HashMap<>();
        List<String> tokens = new ArrayList<>(bytes.length());
        for (int i = 0; i < bytes.length(); i++) {
            tokens.add(numbered(part(bytes.charAt(i)), seen));
        }
        return tokens;
    }

    /** Neighbouring pairs of " name ". With a space at both ends every word order has the same pairs. */
    static List<String> pairs(String bytes) {
        String padded = " " + bytes + " ";
        Map<String, Integer> seen = new HashMap<>();
        List<String> tokens = new ArrayList<>(padded.length());
        for (int i = 1; i < padded.length(); i++) {
            tokens.add(numbered(part(padded.charAt(i - 1)) + "." + part(padded.charAt(i)), seen));
        }
        return tokens;
    }

    private static String numbered(String token, Map<String, Integer> seen) {
        return token + "." + seen.merge(token, 1, Integer::sum);
    }

    private static String part(char c) {
        if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
            return String.valueOf(c);
        }
        return c == ' ' ? "_" : String.format("X%02X", (int) c);
    }
}
