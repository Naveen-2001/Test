package com.aml.screeningengine.util;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Oracle-compatible similarity functions: the single scoring implementation of the screening engine.
 * <ul>
 *   <li>{@link #editDistanceSimilarity}: UTL_MATCH.EDIT_DISTANCE_SIMILARITY, i.e. 100 - FLOOR(distance * 100 / longer)
 *       (83.33 gives 84).</li>
 *   <li>{@link #jaroWinklerSimilarity}: UTL_MATCH.JARO_WINKLER_SIMILARITY, i.e. prefix bonus for up to 4 equal leading
 *       bytes at any score, half transpositions rounded down, percentage truncated.</li>
 * </ul>
 * Text is compared as UTF-8 bytes, as UTL_MATCH does in an AL32UTF8 database. ASCII text (the usual case) is copied
 * into a per-thread scratch buffer, so a call allocates nothing; Levenshtein uses Myers' bit-parallel algorithm when
 * the shorter text has at most 64 bytes. Algorithm blocks call {@link NameSimilarityUtils}, not this class.
 */
public final class ScoringEngine {

    private static final String NULL_TEXT = "text must not be null";
    private static final int MAXIMUM_PREFIX = 4;
    private static final double THIRD = 1.0 / 3.0;
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private ScoringEngine() {
    }

    /** Releases the scratch buffers of the current thread; called at the end of each screening. */
    public static void clearThreadScratch() {
        SCRATCH.remove();
    }

    // ============================================================================================ text API

    /** Levenshtein distance between the UTF-8 bytes of the two texts. */
    public static int editDistance(CharSequence left, CharSequence right) {
        Scratch scratch = SCRATCH.get();
        scratch.load(left, right);
        return distance(scratch.left, scratch.leftLength, scratch.right, scratch.rightLength, scratch);
    }

    /** The edit distance when it is at most {@code maxDistance}, otherwise some value greater than {@code maxDistance}. */
    public static int editDistanceWithin(CharSequence left, CharSequence right, int maxDistance) {
        if (maxDistance < 0) {
            throw new IllegalArgumentException("maxDistance must not be negative");
        }
        Scratch scratch = SCRATCH.get();
        scratch.load(left, right);
        int n = scratch.leftLength;
        int m = scratch.rightLength;
        if (Math.abs(n - m) > maxDistance) {
            return maxDistance + 1;
        }
        int shorter = Math.min(n, m);
        if (shorter <= 64 || maxDistance >= shorter) {
            return distance(scratch.left, n, scratch.right, m, scratch);       // bit-parallel is already linear
        }
        return banded(scratch.left, n, scratch.right, m, maxDistance, scratch);
    }

    /** UTL_MATCH.EDIT_DISTANCE_SIMILARITY(left, right): 0 to 100. */
    public static int editDistanceSimilarity(CharSequence left, CharSequence right) {
        Scratch scratch = SCRATCH.get();
        scratch.load(left, right);
        int n = scratch.leftLength;
        int m = scratch.rightLength;
        return editSimilarity(distance(scratch.left, n, scratch.right, m, scratch), Math.max(n, m));
    }

    /** UTL_MATCH.JARO_WINKLER_SIMILARITY(left, right): 0 to 100. */
    public static int jaroWinklerSimilarity(CharSequence left, CharSequence right) {
        Scratch scratch = SCRATCH.get();
        scratch.load(left, right);
        return jaroWinkler(scratch.left, scratch.leftLength, scratch.right, scratch.rightLength, scratch);
    }

    /**
     * Bytes that both texts have, counted with repeats, in any order. Names with fewer than {@code longer - maximumEdits}
     * bytes in common cannot reach the threshold: a cheap check before the real scoring.
     */
    public static int sharedCharacters(CharSequence left, CharSequence right) {
        Scratch scratch = SCRATCH.get();
        scratch.load(left, right);
        long[] counts = scratch.peq;
        for (int i = 0; i < scratch.leftLength; i++) {
            counts[scratch.left[i] & 0xFF]++;
        }
        int shared = 0;
        for (int j = 0; j < scratch.rightLength; j++) {
            if (counts[scratch.right[j] & 0xFF]-- > 0) {
                shared++;
            }
        }
        Arrays.fill(counts, 0L);                                        // leave the table clean for the next call
        return shared;
    }

    /** The length Oracle compares: UTF-8 bytes. Equal to {@code text.length()} for ASCII text. */
    public static int length(CharSequence text) {
        if (text == null) {
            throw new IllegalArgumentException(NULL_TEXT);
        }
        int length = text.length();
        for (int i = 0; i < length; i++) {
            if (text.charAt(i) >= 128) {
                return text.toString().getBytes(StandardCharsets.UTF_8).length;
            }
        }
        return length;
    }

    // ============================================================================================ formulas

    /** Edit similarity for a known distance: 100 - FLOOR(distance * 100 / longer). */
    public static int editSimilarity(int distance, int longer) {
        if (distance < 0 || longer < 0) {
            throw new IllegalArgumentException("distance and longer must not be negative");
        }
        return longer == 0 ? 100 : 100 - (int) ((long) distance * 100 / longer);
    }

    /** Largest distance whose edit similarity still reaches the threshold; -1 if none does. */
    public static int maximumEdits(int longer, double threshold) {
        if (longer < 0) {
            throw new IllegalArgumentException("longer must not be negative");
        }
        if (!(threshold <= 100.0)) {
            return -1;
        }
        int lost = Math.min(100, (int) Math.floor(100.0 - threshold));     // FLOOR(distance * 100 / longer) may be at most this
        return longer == 0 ? 0 : Math.min(longer, (int) (((long) longer * (lost + 1) - 1) / 100));
    }

    // ============================================================================================ byte API (Soundex word-order search)

    public static byte[] utf8(CharSequence text) {
        if (text == null) {
            throw new IllegalArgumentException(NULL_TEXT);
        }
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** UTL_MATCH.JARO_WINKLER_SIMILARITY of the first bytes of two reused buffers; allocates nothing. */
    public static int jaroWinklerSimilarity(byte[] left, int leftLength, byte[] right, int rightLength) {
        return jaroWinkler(left, leftLength, right, rightLength, SCRATCH.get());
    }

    /** Plain Levenshtein distance of two byte arrays; allocates one row. */
    public static int editDistance(byte[] left, byte[] right) {
        int[] row = new int[right.length + 1];
        for (int j = 0; j <= right.length; j++) {
            row[j] = j;
        }
        for (byte x : left) {
            int diagonal = row[0];
            row[0]++;
            for (int j = 1; j <= right.length; j++) {
                int above = row[j];
                row[j] = Math.min(diagonal + (right[j - 1] == x ? 0 : 1), Math.min(above, row[j - 1]) + 1);
                diagonal = above;
            }
        }
        return row[right.length];
    }

    /** The counts behind a Jaro-Winkler score; the argument order matters (greedy matching), as in Oracle. */
    public static JaroCounts jaroCounts(byte[] left, byte[] right) {
        long packed = jaro(left, left.length, right, right.length,
                new boolean[right.length], new byte[Math.min(left.length, right.length)]);
        return new JaroCounts((int) (packed >>> 32), (int) packed / 2,
                prefix(left, left.length, right, right.length), left.length, right.length);
    }

    /** Matches, half transpositions and common prefix of two texts. */
    public record JaroCounts(int matches, int halfTranspositions, int prefix, int leftLength, int rightLength) {

        /** UTL_MATCH.JARO_WINKLER_SIMILARITY. */
        public int similarity() {
            return ScoringEngine.similarity(matches, halfTranspositions, prefix, leftLength, rightLength);
        }

        /**
         * True if the exact (unrounded) score reaches the threshold. Integer arithmetic, so an exact tie always passes;
         * Oracle's floating point can land just below a tie, so this never misses one.
         */
        public boolean reaches(double thresholdPercentage) {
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

    // ============================================================================================ internals

    private static int jaroWinkler(byte[] left, int n, byte[] right, int m, Scratch scratch) {
        long packed = n <= 64 && m <= 64
                ? jaroBits(left, n, right, m, scratch.peq)
                : jaro(left, n, right, m, scratch.used(m), scratch.matched(Math.min(n, m)));
        return similarity((int) (packed >>> 32), (int) packed / 2, prefix(left, n, right, m), n, m);
    }

    /**
     * The order of the floating-point operations reproduces Oracle's published results, including exact ties
     * (UTL_MATCH gives 74 for Jerome with and without its accents, although the exact value is 75): add no rounding margin.
     */
    private static int similarity(int matches, int halfTranspositions, int prefix, int leftLength, int rightLength) {
        if (matches == 0) {
            return 0;
        }
        double jaro = ((double) matches / leftLength + (double) matches / rightLength
                + (double) (matches - halfTranspositions) / matches) * THIRD;
        return (int) ((jaro + prefix * 0.1 * (1.0 - jaro)) * 100.0);
    }

    /** Greedy Jaro matching of left over right; returns matches << 32 | out-of-order matches. */
    private static long jaro(byte[] left, int n, byte[] right, int m, boolean[] used, byte[] matched) {
        int window = Math.max(Math.max(n, m) / 2 - 1, 0);
        int matches = 0;
        for (int i = 0; i < n; i++) {
            int to = Math.min(m, i + window + 1);
            for (int j = Math.max(0, i - window); j < to; j++) {
                if (!used[j] && right[j] == left[i]) {
                    used[j] = true;
                    matched[matches++] = left[i];
                    break;
                }
            }
        }
        int outOfOrder = 0;
        for (int j = 0, k = 0; j < m && k < matches; j++) {
            if (used[j] && right[j] != matched[k++]) {
                outOfOrder++;
            }
        }
        return ((long) matches << 32) | outOfOrder;
    }

    /** The same greedy matching with 64-bit position masks, for texts of at most 64 bytes. */
    private static long jaroBits(byte[] left, int n, byte[] right, int m, long[] positions) {
        for (int j = 0; j < m; j++) {
            positions[right[j] & 0xFF] |= 1L << j;
        }
        int window = Math.max(Math.max(n, m) / 2 - 1, 0);
        long usedRight = 0L;
        long matchedLeft = 0L;
        int matches = 0;
        for (int i = 0; i < n; i++) {
            int from = Math.max(0, i - window);
            int to = Math.min(m, i + window + 1);                       // exclusive
            if (from >= to) {
                continue;
            }
            long range = (to == 64 ? -1L : (1L << to) - 1) & -(1L << from);
            long candidates = positions[left[i] & 0xFF] & ~usedRight & range;
            if (candidates != 0) {
                usedRight |= candidates & -candidates;                  // lowest = first in scan order
                matchedLeft |= 1L << i;
                matches++;
            }
        }
        for (int j = 0; j < m; j++) {
            positions[right[j] & 0xFF] = 0L;                            // leave the table clean for the next call
        }
        int outOfOrder = 0;
        long l = matchedLeft;
        long r = usedRight;
        while (l != 0) {
            if (left[Long.numberOfTrailingZeros(l)] != right[Long.numberOfTrailingZeros(r)]) {
                outOfOrder++;
            }
            l &= l - 1;
            r &= r - 1;
        }
        return ((long) matches << 32) | outOfOrder;
    }

    private static int prefix(byte[] left, int n, byte[] right, int m) {
        int prefix = 0;
        int limit = Math.min(MAXIMUM_PREFIX, Math.min(n, m));
        while (prefix < limit && left[prefix] == right[prefix]) {
            prefix++;
        }
        return prefix;
    }

    private static int distance(byte[] a, int n, byte[] b, int m, Scratch scratch) {
        int start = 0;
        while (start < n && start < m && a[start] == b[start]) {
            start++;
        }
        while (n > start && m > start && a[n - 1] == b[m - 1]) {
            n--;
            m--;
        }
        int lengthA = n - start;
        int lengthB = m - start;
        if (lengthA == 0) {
            return lengthB;
        }
        if (lengthB == 0) {
            return lengthA;
        }
        byte[] pattern = lengthA <= lengthB ? a : b;
        byte[] text = lengthA <= lengthB ? b : a;
        int patternLength = Math.min(lengthA, lengthB);
        int textLength = Math.max(lengthA, lengthB);
        if (patternLength <= 64) {
            return myers(pattern, text, start, patternLength, textLength, scratch.peq);
        }
        return rows(pattern, text, start, patternLength, textLength, scratch.row(patternLength + 1));
    }

    /** Myers 1999 / Hyyro 2001 bit-vector edit distance, pattern length 1..64. */
    private static int myers(byte[] pattern, byte[] text, int start, int m, int n, long[] peq) {
        for (int i = 0; i < m; i++) {
            peq[pattern[start + i] & 0xFF] |= 1L << i;
        }
        long pv = -1L;
        long mv = 0L;
        long last = 1L << (m - 1);
        int score = m;
        for (int j = 0; j < n; j++) {
            long eq = peq[text[start + j] & 0xFF];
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
            peq[pattern[start + i] & 0xFF] = 0L;                     // leave the table clean for the next call
        }
        return score;
    }

    private static int rows(byte[] pattern, byte[] text, int start, int m, int n, int[] row) {
        for (int i = 0; i <= m; i++) {
            row[i] = i;
        }
        for (int j = 1; j <= n; j++) {
            byte c = text[start + j - 1];
            int diagonal = row[0];
            row[0] = j;
            for (int i = 1; i <= m; i++) {
                int above = row[i];
                row[i] = pattern[start + i - 1] == c ? diagonal : 1 + Math.min(diagonal, Math.min(above, row[i - 1]));
                diagonal = above;
            }
        }
        return row[m];
    }

    /** Diagonal band |i - j| <= maxDistance; stops when a whole row is above maxDistance. */
    private static int banded(byte[] left, int n, byte[] right, int m, int maxDistance, Scratch scratch) {
        int over = maxDistance + 1;
        int[] both = scratch.row(2 * (m + 1));
        int previous = 0;
        int current = m + 1;
        for (int j = 0; j <= m; j++) {
            both[j] = j <= maxDistance ? j : over;
        }
        for (int i = 1; i <= n; i++) {
            int from = Math.max(1, i - maxDistance);
            int to = Math.min(m, i + maxDistance);
            both[current] = i <= maxDistance ? i : over;
            if (from > 1) {
                both[current + from - 1] = over;
            }
            int rowMinimum = both[current];
            byte c = left[i - 1];
            for (int j = from; j <= to; j++) {
                int cost = c == right[j - 1] ? 0 : 1;
                int value = Math.min(Math.min(both[current + j - 1] + 1, both[previous + j] + 1),
                        both[previous + j - 1] + cost);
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

    /** Per-thread buffers; they grow only for unusually long names. */
    private static final class Scratch {
        final long[] peq = new long[256];                              // always left all-zero after use
        byte[] left;
        byte[] right;
        int leftLength;
        int rightLength;
        private byte[] leftBuffer = new byte[128];
        private byte[] rightBuffer = new byte[128];
        private int[] row = new int[130];
        private boolean[] used = new boolean[128];
        private byte[] matched = new byte[128];

        /** UTF-8 bytes of both texts: ASCII is copied into the reused buffers, anything else is encoded. */
        void load(CharSequence leftText, CharSequence rightText) {
            if (leftText == null || rightText == null) {
                throw new IllegalArgumentException(NULL_TEXT);
            }
            leftBuffer = capacity(leftBuffer, leftText.length());
            left = encode(leftText, leftBuffer);
            leftLength = left == leftBuffer ? leftText.length() : left.length;
            rightBuffer = capacity(rightBuffer, rightText.length());
            right = encode(rightText, rightBuffer);
            rightLength = right == rightBuffer ? rightText.length() : right.length;
        }

        private static byte[] capacity(byte[] buffer, int length) {
            return buffer.length >= length ? buffer : new byte[Math.max(length, buffer.length * 2)];
        }

        private static byte[] encode(CharSequence text, byte[] buffer) {
            for (int i = 0, length = text.length(); i < length; i++) {
                char c = text.charAt(i);
                if (c >= 128) {
                    return text.toString().getBytes(StandardCharsets.UTF_8);
                }
                buffer[i] = (byte) c;
            }
            return buffer;
        }

        int[] row(int size) {
            if (row.length < size) {
                row = new int[Math.max(size, row.length * 2)];
            }
            return row;
        }

        boolean[] used(int size) {
            if (used.length < size) {
                used = new boolean[Math.max(size, used.length * 2)];
            } else {
                Arrays.fill(used, 0, size, false);
            }
            return used;
        }

        byte[] matched(int size) {
            if (matched.length < size) {
                matched = new byte[Math.max(size, matched.length * 2)];
            }
            return matched;
        }
    }
}
