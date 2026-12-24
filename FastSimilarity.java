package com.aml.screeningengine.util;

/**
 * Jaro-Winkler and Levenshtein with exactly the results of commons-text
 * (JaroWinklerSimilarity.apply and LevenshteinDistance.getDefaultInstance().apply), but:
 *   - no heap allocation per call (one small scratch area per thread, reused)
 *   - Levenshtein: common prefix/suffix stripped, then Myers/Hyyro bit-parallel (one 64-bit word per text char)
 *     when the shorter string is at most 64 chars of code < 128; otherwise one reused DP row
 *   - Jaro-Winkler: matching done with 64-bit position masks when the longer string is at most 64 chars of code < 128;
 *     otherwise the same greedy loop over reused arrays
 * Both fast paths fall back to the plain algorithm, so every input gives the commons-text result.
 *
 * The section "Oracle" gives the values of UTL_MATCH instead. This is the only class of the engine that computes similarities:
 * blocks and routes call it and have no copy of their own.
 */
public final class FastSimilarity {

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private FastSimilarity() {
    }

    /** reused per thread; grows only for unusually long names */
    private static final class Scratch {
        final long[] positions = new long[128];      // char -> bit positions (always left all-zero after use)
        final int[] counts = new int[256];           // always left all-zero after use
        int[] row = new int[129];
        int[] matchIndexes = new int[128];
        boolean[] matchFlags = new boolean[128];

        int[] row(int size) {
            if (row.length < size) {
                row = new int[Math.max(size, row.length * 2)];
            }
            return row;
        }

        void ensureJaro(int minLength, int maxLength) {
            if (matchIndexes.length < minLength) {
                matchIndexes = new int[Math.max(minLength, matchIndexes.length * 2)];
            }
            if (matchFlags.length < maxLength) {
                matchFlags = new boolean[Math.max(maxLength, matchFlags.length * 2)];
            }
        }
    }

    // ================================================================== Levenshtein

    /** Same value as LevenshteinDistance.getDefaultInstance().apply(left, right). */
    public static int levenshtein(CharSequence left, CharSequence right) {
        if (left == null || right == null) {
            throw new IllegalArgumentException("CharSequences must not be null");
        }
        int start = 0;
        int endLeft = left.length();
        int endRight = right.length();
        while (start < endLeft && start < endRight && left.charAt(start) == right.charAt(start)) {
            start++;
        }
        while (endLeft > start && endRight > start && left.charAt(endLeft - 1) == right.charAt(endRight - 1)) {
            endLeft--;
            endRight--;
        }
        int n = endLeft - start;
        int m = endRight - start;
        if (n == 0) {
            return m;
        }
        if (m == 0) {
            return n;
        }
        // pattern = the shorter middle part
        CharSequence pattern = n <= m ? left : right;
        CharSequence text = n <= m ? right : left;
        int patternLength = Math.min(n, m);
        int textLength = Math.max(n, m);
        Scratch scratch = SCRATCH.get();
        if (patternLength <= 64 && asciiRange(pattern, start, patternLength)) {
            return myers(pattern, text, start, patternLength, textLength, scratch.positions);
        }
        return rowDistance(pattern, text, start, patternLength, textLength, scratch);
    }

    /**
     * Levenshtein distance when it is at most maxDistance, otherwise some value greater than maxDistance.
     * Same contract as NameSimilarityUtils.levenshteinWithin.
     */
    public static int levenshteinWithin(CharSequence left, CharSequence right, int maxDistance) {
        if (left == null || right == null) {
            throw new IllegalArgumentException("CharSequences must not be null");
        }
        if (maxDistance < 0) {
            throw new IllegalArgumentException("maxDistance must not be negative");
        }
        if (Math.abs(left.length() - right.length()) > maxDistance) {
            return maxDistance + 1;
        }
        int shorter = Math.min(left.length(), right.length());
        if (shorter <= 64 || maxDistance >= shorter) {
            return levenshtein(left, right);                     // Myers is already linear for these
        }
        return banded(left, right, maxDistance, SCRATCH.get());
    }

    /** diagonal band |i - j| <= maxDistance, stops when a whole row is above maxDistance (two reused rows) */
    private static int banded(CharSequence left, CharSequence right, int maxDistance, Scratch scratch) {
        int n = left.length();
        int m = right.length();
        int over = maxDistance + 1;
        int[] both = scratch.row(2 * (m + 1));
        int previous = 0;
        int current = m + 1;
        for (int j = 0; j <= m; j++) {
            both[previous + j] = j <= maxDistance ? j : over;
        }
        for (int i = 1; i <= n; i++) {
            int from = Math.max(1, i - maxDistance);
            int to = Math.min(m, i + maxDistance);
            both[current] = i <= maxDistance ? i : over;
            if (from > 1) {
                both[current + from - 1] = over;
            }
            int rowMinimum = both[current];
            char c = left.charAt(i - 1);
            for (int j = from; j <= to; j++) {
                int cost = c == right.charAt(j - 1) ? 0 : 1;
                int value = Math.min(Math.min(both[current + j - 1] + 1, both[previous + j] + 1), both[previous + j - 1] + cost);
                value = Math.min(value, over);
                both[current + j] = value;
                rowMinimum = Math.min(rowMinimum, value);
            }
            if (to < m) {
                both[current + to + 1] = over;
            }
            if (rowMinimum > maxDistance) {
                return over;
            }
            int swap = previous;
            previous = current;
            current = swap;
        }
        return both[previous + m];
    }

    private static boolean asciiRange(CharSequence s, int start, int length) {
        for (int i = start, end = start + length; i < end; i++) {
            if (s.charAt(i) >= 128) {
                return false;
            }
        }
        return true;
    }

    /** Myers 1999 / Hyyro 2001 bit-vector edit distance, pattern length 1..64, pattern chars < 128. */
    private static int myers(CharSequence pattern, CharSequence text, int start, int m, int n, long[] peq) {
        for (int i = 0; i < m; i++) {
            peq[pattern.charAt(start + i)] |= 1L << i;
        }
        long pv = -1L;
        long mv = 0L;
        long last = 1L << (m - 1);
        int score = m;
        for (int j = 0; j < n; j++) {
            char c = text.charAt(start + j);
            long eq = c < 128 ? peq[c] : 0L;
            long xv = eq | mv;
            long xh = (((eq & pv) + pv) ^ pv) | eq;
            long ph = mv | ~(xh | pv);
            long mh = pv & xh;
            if ((ph & last) != 0) {
                score++;
            } else if ((mh & last) != 0) {
                score--;
            }
            ph = (ph << 1) | 1L;
            mh <<= 1;
            pv = mh | ~(xv | ph);
            mv = ph & xv;
        }
        for (int i = 0; i < m; i++) {
            peq[pattern.charAt(start + i)] = 0L;                // leave the table clean for the next call
        }
        return score;
    }

    /** plain DP, one reused row of the shorter length */
    private static int rowDistance(CharSequence pattern, CharSequence text, int start, int m, int n, Scratch scratch) {
        int[] row = scratch.row(m + 1);
        for (int i = 0; i <= m; i++) {
            row[i] = i;
        }
        for (int j = 1; j <= n; j++) {
            char c = text.charAt(start + j - 1);
            int diagonal = row[0];
            row[0] = j;
            for (int i = 1; i <= m; i++) {
                int above = row[i];
                int value = pattern.charAt(start + i - 1) == c ? diagonal : 1 + Math.min(diagonal, Math.min(above, row[i - 1]));
                diagonal = above;
                row[i] = value;
            }
        }
        return row[m];
    }

    // ================================================================== Jaro-Winkler

    /** Same value as new JaroWinklerSimilarity().apply(left, right) (commons-text 1.10+). */
    public static double jaroWinkler(CharSequence left, CharSequence right) {
        if (left == null || right == null) {
            throw new IllegalArgumentException("CharSequences must not be null");
        }
        if (contentEquals(left, right)) {
            return 1d;
        }
        CharSequence max;
        CharSequence min;
        if (left.length() > right.length()) {
            max = left;
            min = right;
        } else {
            max = right;
            min = left;
        }
        int matches;
        int transpositions;
        if (max.length() <= 64 && asciiRange(max, 0, max.length()) && asciiRange(min, 0, min.length())) {
            long packed = matchBits(min, max, SCRATCH.get().positions);
            matches = (int) (packed >>> 32);
            transpositions = (int) packed;
        } else {
            long packed = matchArrays(min, max, SCRATCH.get());
            matches = (int) (packed >>> 32);
            transpositions = (int) packed;
        }
        int prefix = 0;
        for (int mi = 0; mi < Math.min(4, min.length()); mi++) {
            if (left.charAt(mi) != right.charAt(mi)) {
                break;
            }
            prefix++;
        }
        double m = matches;
        if (m == 0) {
            return 0d;
        }
        double j = ((m / left.length() + m / right.length() + (m - (double) transpositions / 2) / m)) / 3;
        return j < 0.7d ? j : j + 0.1d * prefix * (1d - j);
    }

    /** greedy matching with position masks (max length <= 64, chars < 128); returns matches << 32 | transpositions */
    private static long matchBits(CharSequence min, CharSequence max, long[] positions) {
        int maxLength = max.length();
        int minLength = min.length();
        for (int i = 0; i < maxLength; i++) {
            positions[max.charAt(i)] |= 1L << i;
        }
        int range = Math.max(Math.max(minLength, maxLength) / 2 - 1, 0);
        long usedMax = 0L;
        long matchedMin = 0L;
        int matches = 0;
        for (int mi = 0; mi < minLength; mi++) {
            int from = Math.max(mi - range, 0);
            int to = Math.min(mi + range + 1, maxLength);           // exclusive
            if (from >= to) {
                continue;
            }
            long window = (to == 64 ? -1L : (1L << to) - 1) & -(1L << from);
            long candidates = positions[min.charAt(mi)] & ~usedMax & window;
            if (candidates != 0) {
                usedMax |= candidates & -candidates;                // lowest = first in scan order
                matchedMin |= 1L << mi;
                matches++;
            }
        }
        int transpositions = 0;
        long a = matchedMin;
        long b = usedMax;
        while (a != 0) {
            if (min.charAt(Long.numberOfTrailingZeros(a)) != max.charAt(Long.numberOfTrailingZeros(b))) {
                transpositions++;
            }
            a &= a - 1;
            b &= b - 1;
        }
        for (int i = 0; i < maxLength; i++) {
            positions[max.charAt(i)] = 0L;
        }
        return ((long) matches << 32) | transpositions;
    }

    /** the commons-text loop on reused arrays, for long or non-ASCII names */
    private static long matchArrays(CharSequence min, CharSequence max, Scratch scratch) {
        int minLength = min.length();
        int maxLength = max.length();
        scratch.ensureJaro(minLength, maxLength);
        int[] matchIndexes = scratch.matchIndexes;
        boolean[] matchFlags = scratch.matchFlags;
        java.util.Arrays.fill(matchIndexes, 0, minLength, -1);
        java.util.Arrays.fill(matchFlags, 0, maxLength, false);
        int range = Math.max(Math.max(minLength, maxLength) / 2 - 1, 0);
        int matches = 0;
        for (int mi = 0; mi < minLength; mi++) {
            char c1 = min.charAt(mi);
            for (int xi = Math.max(mi - range, 0), xn = Math.min(mi + range + 1, maxLength); xi < xn; xi++) {
                if (!matchFlags[xi] && c1 == max.charAt(xi)) {
                    matchIndexes[mi] = xi;
                    matchFlags[xi] = true;
                    matches++;
                    break;
                }
            }
        }
        int transpositions = 0;
        int xi = 0;
        for (int mi = 0; mi < minLength; mi++) {
            if (matchIndexes[mi] == -1) {
                continue;
            }
            while (!matchFlags[xi]) {
                xi++;
            }
            if (min.charAt(mi) != max.charAt(xi)) {
                transpositions++;
            }
            xi++;
        }
        return ((long) matches << 32) | transpositions;
    }

    // ================================================================== Oracle

    private static final double THIRD = 1.0 / 3.0;

    /**
     * UTL_MATCH.EDIT_DISTANCE_SIMILARITY for a known distance. Oracle rounds UP: 83.33 gives 84.
     *
     * @param longer length of the longer string (bytes in an AL32UTF8 database)
     */
    public static int oracleEditSimilarity(int distance, int longer) {
        return longer == 0 ? 100 : 100 - (int) ((long) distance * 100 / longer);
    }

    /** The largest distance whose oracleEditSimilarity still reaches the threshold (0..100); -1 if none does. */
    public static int oracleMaximumEdits(int longer, double threshold) {
        int allowed = (int) Math.floor(100.0 - threshold);                  // distance * 100 / longer may be at most this
        return Math.min(longer, Math.floorDiv(longer * (allowed + 1) - 1, 100));
    }

    /**
     * UTL_MATCH.JARO_WINKLER_SIMILARITY before Oracle cuts off the decimals, 0..100. Different from commons-text: the bonus for
     * a common beginning is given at every score (not only from 70), and half transpositions are dropped. The order of the
     * floating-point operations reproduces published Oracle results. Compare {@code (int) (value + 1e-9)} with the
     * threshold: then an exact tie is never lost. The matching can depend on which string comes first.
     */
    public static double oracleJaroWinkler(CharSequence left, CharSequence right) {
        int a = left.length();
        int b = right.length();
        long packed = Math.max(a, b) <= 64 && asciiRange(left, 0, a) && asciiRange(right, 0, b)
                ? matchBits(left, right, SCRATCH.get().positions)
                : matchArrays(left, right, SCRATCH.get());
        int matches = (int) (packed >>> 32);
        if (matches == 0) {
            return 0.0;
        }
        int prefix = 0;
        int limit = Math.min(4, Math.min(a, b));
        while (prefix < limit && left.charAt(prefix) == right.charAt(prefix)) {
            prefix++;
        }
        int inOrder = matches - (int) packed / 2;
        double jaro = ((double) matches / a + (double) matches / b + (double) inOrder / matches) * THIRD;
        return (jaro + prefix * 0.1 * (1.0 - jaro)) * 100.0;
    }

    /** Characters both strings have, counted with repeats. Characters above 255 count as shared, so it is never too low. */
    public static int sharedCharacters(CharSequence left, CharSequence right) {
        int[] counts = SCRATCH.get().counts;
        for (int i = 0; i < left.length(); i++) {
            counts[left.charAt(i) & 0xFF]++;
        }
        int shared = 0;
        for (int i = 0; i < right.length(); i++) {
            if (right.charAt(i) > 0xFF || counts[right.charAt(i)]-- > 0) {
                shared++;
            }
        }
        java.util.Arrays.fill(counts, 0);
        return shared;
    }

    private static boolean contentEquals(CharSequence a, CharSequence b) {
        int length = a.length();
        if (length != b.length()) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            if (a.charAt(i) != b.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
