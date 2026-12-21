/**
 * Oracle SOUNDEX, rebuilt from Oracle's own answers (sx6 grid + 200,000 stored codes).
 *  - leading characters that are not A-Z/a-z are skipped (digits, space, '-', apostrophe, accented letters like É)
 *  - first letter kept (upper case); its own code counts as "previous code"
 *  - B F P V=1, C G J K Q S X Z=2, D T=3, L=4, M N=5, R=6
 *  - a coded letter is written unless it has the same code as the previous character AND that previous
 *    character was a coded letter (or the first letter). ANY other character in between - vowel, Y, H, W, space,
 *    hyphen, digit, punctuation, accented letter - breaks the run, so the same code is written again.
 *    (Oracle differs from textbook Soundex here: H and W also break the run: ASHCROFT = A226.)
 *  - first letter + 3 digits, padded with 0; no letter at all = null
 */
public final class OracleSoundex {
    private static final String CODES = "01230120022455012623010202"; // A..Z, 0 = no code

    public static String soundex(String s) {
        if (s == null) return null;
        int i = 0, n = s.length();
        char first = 0;
        while (i < n) { char c = up(s.charAt(i++)); if (c >= 'A' && c <= 'Z') { first = c; break; } }
        if (first == 0) return null;
        StringBuilder out = new StringBuilder(4).append(first);
        char prev = CODES.charAt(first - 'A');
        for (; i < n && out.length() < 4; i++) {
            char c = up(s.charAt(i));
            char code = (c >= 'A' && c <= 'Z') ? CODES.charAt(c - 'A') : '0';
            if (code == '0') { prev = '0'; continue; }
            if (code != prev) out.append(code);
            prev = code;
        }
        while (out.length() < 4) out.append('0');
        return out.toString();
    }
    /** what the legacy package compares: SUBSTR(SOUNDEX(UPPER(x)), 2, 5) */
    public static String digits(String s) { String x = soundex(s); return x == null ? null : x.substring(1); }
    private static char up(char c) { return (c >= 'a' && c <= 'z') ? (char) (c - 32) : c; }
}
