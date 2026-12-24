package com.aml.screeningengine.soundexroute;

import com.aml.screeningengine.util.FastSimilarity;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Compares ONE list name with ALL word orders of a customer and finds the order with the fewest edits that has the right
 * Soundex code and passes Jaro-Winkler.
 *
 * <p><b>Memory:</b> there is one instance per thread, a few KB, and its arrays are used again for every name. A comparison
 * creates no objects, whatever the number of word orders.
 *
 * <p><b>Speed:</b> a row of the edit-distance table is stored as bits. Neighbouring cells differ by -1, 0 or +1, so 64 cells
 * fit into two longs ({@code up}, {@code down}) and one more letter costs a few machine instructions for all of them (Myers 1999,
 * Hyyro 2003). Row r, cell j = first[r] + number of up bits below j - number of down bits below j. The same rows answer
 * three questions:
 * <ol>
 *   <li>Is there a place for each word at all? Their sum is a lower limit for every order; most names end here.</li>
 *   <li>Word order search: can this beginning still end within the limit?</li>
 *   <li>Names with many words: what do the remaining words cost at least, in their best order?</li>
 * </ol>
 */
final class WordOrderSearch {

    private static final ThreadLocal<WordOrderSearch> PER_THREAD = ThreadLocal.withInitial(WordOrderSearch::new);
    /** From this many beginnings on, {@link #rest} is worth its cost. */
    private static final int LONG_SEARCH = 150;
    private static final int MAXIMUM_REST_WORDS = 11;

    /** Text in a reused byte array, for FastSimilarity. */
    private static final class Text implements CharSequence {
        private byte[] bytes = new byte[128];
        private int length;

        @Override
        public int length() {
            return length;
        }

        @Override
        public char charAt(int index) {
            return (char) (bytes[index] & 0xFF);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            throw new UnsupportedOperationException();
        }

        private void ensure(int size) {
            if (bytes.length < size) {
                bytes = Arrays.copyOf(bytes, Math.max(size, 2 * bytes.length));
            }
        }

        @Override
        public String toString() {
            return new String(bytes, 0, length, StandardCharsets.UTF_8);
        }
    }

    private OracleSoundexRoute.Customer customer;       // only set while find is running
    private final Text list = new Text();
    private final Text order = new Text();
    private final Text best = new Text();
    private final int[] charactersLeft = new int[257];
    private final int[] wordCosts = new int[32];
    private int blocks;                                 // longs per row: 1 up to 64 bytes
    private long[] positions = new long[64];            // symbol -> its places in the list name
    private long[] reversedPositions = new long[64];
    private long[] up = new long[64];                   // rows 0..words: beginnings of an order; then one spare row
    private long[] down = new long[64];
    private final int[] first = new int[33];
    private long[] restUp = new long[0];                // row = set of remaining words
    private long[] restDown = new long[0];
    private int[] restFirst = new int[0];
    private long[] restDone = new long[0];              // = search number when the row is ready, so nothing has to be cleared
    private long search;
    private int steps;
    private int code;
    private int limit;                                  // more edits than this are not interesting any more
    private int bestDistance;
    private double bestJaro;

    private WordOrderSearch() {
    }

    static WordOrderSearch ofThisThread() {
        return PER_THREAD.get();
    }

    int bestDistance() {
        return bestDistance;
    }

    double bestJaro() {
        return bestJaro;
    }

    /** Length of the longer name in bytes, valid after {@link #find}. */
    int longer() {
        return Math.max(list.length, order.length);
    }

    String bestOrder() {
        return best.toString();
    }

    /** @return true if a word order alerts; the results are valid until the next call in this thread */
    boolean find(OracleSoundexRoute.Customer customer, String listName, double threshold) {
        this.customer = customer;
        try {
            load(listName);
            int longer = Math.max(list.length, customer.byteLength);
            limit = FastSimilarity.oracleMaximumEdits(longer, threshold);
            if (Math.abs(list.length - customer.byteLength) > limit || sharedCharacters() < longer - limit) {
                return false;
            }
            indexPositions();
            int missingSpaces = missingSpaces();
            int costs = sumOfWordCosts(limit - missingSpaces);
            if (missingSpaces + costs > limit) {
                return false;                           // most names end here
            }
            int state = SoundexKeys.read(0, listName);
            code = customer.compared(state);
            if (state == 0 || !customer.searchCodes.get(code)) {
                return false;
            }
            bestDistance = -1;
            steps = 0;
            search++;
            order.ensure(customer.byteLength);
            order.length = 0;
            startRow(0, -1L);
            extend(0, 0, 0, costs);
            order.length = customer.byteLength;
            return bestDistance >= 0;
        } finally {
            this.customer = null;
        }
    }

    private void load(String name) {
        list.ensure(name.length());
        list.length = name.length();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c >= 128) {                             // rare; UTL_MATCH compares UTF-8 bytes
                list.bytes = name.getBytes(StandardCharsets.UTF_8);
                list.length = list.bytes.length;
                return;
            }
            list.bytes[i] = (byte) c;
        }
    }

    private int sharedCharacters() {
        System.arraycopy(customer.symbolCounts, 0, charactersLeft, 0, customer.symbolCounts.length);
        int shared = 0;
        for (int i = 0; i < list.length; i++) {
            if (charactersLeft[customer.symbolOf[list.bytes[i] & 0xFF]]-- > 0) {
                shared++;
            }
        }
        return shared;
    }

    private void indexPositions() {
        blocks = Math.max(1, (list.length + 63) / 64);
        int size = customer.symbolCounts.length * blocks;
        if (positions.length < size) {
            positions = new long[2 * size];
            reversedPositions = new long[2 * size];
        }
        int rows = (customer.words.length + 2) * blocks;
        if (up.length < rows) {
            up = new long[2 * rows];
            down = new long[2 * rows];
        }
        Arrays.fill(positions, 0, size, 0L);
        for (int i = 0; i < list.length; i++) {
            positions[customer.symbolOf[list.bytes[i] & 0xFF] * blocks + (i >> 6)] |= 1L << i;
        }
    }

    // ================================================================================================================ rows

    /** upBits -1: cell j = j, the distance to an empty text. upBits 0: all cells 0, the text may start anywhere. */
    private void startRow(int row, long upBits) {
        Arrays.fill(up, row * blocks, (row + 1) * blocks, upBits);
        Arrays.fill(down, row * blocks, (row + 1) * blocks, 0L);
        first[row] = 0;
    }

    /** One more letter of the text: all cells of the row at once. */
    private void append(long[] up, long[] down, int row, long[] positions, byte letter) {
        int symbol = customer.symbolOf[letter & 0xFF] * blocks;
        long plus = 1L;
        long minus = 0L;
        for (int b = 0; b < blocks; b++) {
            long pv = up[row + b];
            long mv = down[row + b];
            long equal = positions[symbol + b];
            long xv = equal | mv;
            equal |= minus;
            long xh = (((equal & pv) + pv) ^ pv) | equal;
            long ph = mv | ~(xh | pv);
            long mh = pv & xh;
            long nextPlus = ph >>> 63;
            long nextMinus = mh >>> 63;
            ph = ph << 1 | plus;
            mh = mh << 1 | minus;
            up[row + b] = mh | ~(xv | ph);
            down[row + b] = ph & xv;
            plus = nextPlus;
            minus = nextMinus;
        }
    }

    private void appendWord(int row, byte[] word) {
        for (byte letter : word) {
            append(up, down, row * blocks, positions, letter);
        }
        first[row] += word.length;
    }

    /** Bits of the last block that belong to the list name. */
    private long used(int block) {
        int bits = list.length - 64 * block;
        return bits >= 64 ? -1L : (1L << bits) - 1;
    }

    /** The last cell: distance to the whole list name. */
    private int lastCell(int row) {
        int value = first[row];
        for (int b = 0; b < blocks; b++) {
            value += Long.bitCount(up[row * blocks + b] & used(b)) - Long.bitCount(down[row * blocks + b] & used(b));
        }
        return value;
    }

    /** The lowest cell. It can only be the first one or one after a down bit. */
    private int lowestCell(int row) {
        int start = first[row];
        int lowest = start;
        for (int b = 0; b < blocks; b++) {
            long pv = up[row * blocks + b] & used(b);
            long mv = down[row * blocks + b] & used(b);
            for (long open = mv; open != 0; open &= open - 1) {
                long upTo = open ^ (open - 1);
                lowest = Math.min(lowest, start + Long.bitCount(pv & upTo) - Long.bitCount(mv & upTo));
            }
            start += Long.bitCount(pv) - Long.bitCount(mv);
        }
        return lowest;
    }

    // ============================================================================================================== search

    /** Spaces that every word order has and the list name does not. */
    private int missingSpaces() {
        int missing = customer.words.length - 1;
        for (int b = 0; b < blocks && missing > 0; b++) {
            missing -= Long.bitCount(positions[customer.symbolOf[' '] * blocks + b]);
        }
        return Math.max(0, missing);
    }

    /** The cheapest place of each word in the list name: together a lower limit for every order. Stops above the maximum. */
    private int sumOfWordCosts(int maximum) {
        int spare = customer.words.length + 1;
        int total = 0;
        for (int w = 0; w < customer.words.length && total <= maximum; w++) {
            startRow(spare, 0L);
            appendWord(spare, customer.words[w]);
            wordCosts[w] = lowestCell(spare);
            total += wordCosts[w];
        }
        return total;
    }

    /** Adds every unused word to the beginning in row {@code depth}. */
    private void extend(int depth, int used, int state, int costsLeft) {
        int words = customer.words.length;
        if (depth == words) {
            offer(lastCell(depth));
            return;
        }
        int length = order.length;
        for (int w = 0; w < words; w++) {
            // of two equal words only the first unused one: the other gives the same orders
            if ((used & 1 << w) != 0 || (customer.sameWordBefore[w] & ~used) != 0) {
                continue;
            }
            int nextState = customer.read(state, w);
            int nextUsed = used | 1 << w;
            if (depth + 1 == words ? nextState == 0 || customer.compared(nextState) != code
                    : !SoundexKeys.canBecome(nextState, code & 0x1FF)) {
                continue;
            }
            int row = depth + 1;
            System.arraycopy(up, depth * blocks, up, row * blocks, blocks);
            System.arraycopy(down, depth * blocks, down, row * blocks, blocks);
            first[row] = first[depth];
            if (depth > 0) {
                append(up, down, row * blocks, positions, (byte) ' ');
                first[row]++;
                order.bytes[order.length++] = ' ';
            }
            byte[] word = customer.words[w];
            appendWord(row, word);
            System.arraycopy(word, 0, order.bytes, order.length, word.length);
            order.length += word.length;
            if (canStillPass(row, nextUsed, costsLeft - wordCosts[w])) {
                extend(row, nextUsed, nextState, costsLeft - wordCosts[w]);
            }
            order.length = length;
        }
    }

    private void offer(int distance) {
        if (distance > limit) {
            return;
        }
        double jaro = FastSimilarity.oracleJaroWinkler(list, order);
        if (!customer.passesJaro(jaro)) {
            jaro = FastSimilarity.oracleJaroWinkler(order, list);           // the matching can depend on the argument order
        }
        if (customer.passesJaro(jaro)) {
            best.ensure(order.length);
            System.arraycopy(order.bytes, 0, best.bytes, 0, order.length);
            best.length = order.length;
            bestDistance = distance;
            bestJaro = jaro;
            limit = distance - 1;
        }
    }

    /** Cell j + the lowest cost of the remaining words against the list name from j on; is it within the limit for some j? */
    private boolean canStillPass(int row, int used, int costsLeft) {
        if (lowestCell(row) + costsLeft > limit) {
            return false;
        }
        int words = customer.words.length;
        int rest = -1;
        if (++steps > LONG_SEARCH && words <= MAXIMUM_REST_WORDS) {
            rest = rest((1 << words) - 1 & ~used) * blocks;
        }
        int remaining = customer.byteLength - order.length;
        int left = first[row];
        int right = rest < 0 ? 0 : lastRestCell(rest);
        for (int j = 0; ; j++) {
            int after = list.length - j;
            if (left + (rest < 0 ? Math.max(costsLeft, Math.abs(after - remaining)) : right) <= limit) {
                return true;
            }
            if (after == 0) {
                return false;
            }
            left += bit(up, row * blocks, j) - bit(down, row * blocks, j);
            if (rest >= 0) {
                right -= bit(restUp, rest, after - 1) - bit(restDown, rest, after - 1);
            }
        }
    }

    private static int bit(long[] bits, int row, int j) {
        return (int) (bits[row + (j >> 6)] >>> j & 1L);
    }

    // ================================================================================================= the remaining words

    /**
     * Row of a set of words: cell k = fewest edits between their best order (a space before each word) and the last k bytes of
     * the list name. Everything is read from the end. The lowest of several rows also has steps of -1, 0 or +1 only, so it
     * is stored in the same way.
     */
    private int rest(int set) {
        int sets = 1 << customer.words.length;
        if (restDone.length < sets || restUp.length < sets * blocks) {
            restUp = new long[sets * blocks];
            restDown = new long[sets * blocks];
            restFirst = new int[sets];
            restDone = new long[sets];
        }
        if (restDone[0] != search) {
            int size = customer.symbolCounts.length * blocks;
            Arrays.fill(reversedPositions, 0, size, 0L);
            for (int i = 0; i < list.length; i++) {
                int from = list.length - 1 - i;
                reversedPositions[customer.symbolOf[list.bytes[from] & 0xFF] * blocks + (i >> 6)] |= 1L << i;
            }
            Arrays.fill(restUp, 0, blocks, -1L);
            Arrays.fill(restDown, 0, blocks, 0L);
            restFirst[0] = 0;
            restDone[0] = search;
        }
        if (restDone[set] == search) {
            return set;
        }
        int spare = customer.words.length + 1;
        boolean empty = true;
        for (int w = 0; w < customer.words.length; w++) {
            if ((set & 1 << w) == 0 || (customer.sameWordBefore[w] & set) != 0) {
                continue;
            }
            int without = rest(set & ~(1 << w));
            System.arraycopy(restUp, without * blocks, up, spare * blocks, blocks);
            System.arraycopy(restDown, without * blocks, down, spare * blocks, blocks);
            byte[] word = customer.words[w];
            for (int i = word.length - 1; i >= 0; i--) {
                append(up, down, spare * blocks, reversedPositions, word[i]);
            }
            append(up, down, spare * blocks, reversedPositions, (byte) ' ');
            first[spare] = restFirst[without] + word.length + 1;
            if (empty) {
                System.arraycopy(up, spare * blocks, restUp, set * blocks, blocks);
                System.arraycopy(down, spare * blocks, restDown, set * blocks, blocks);
                restFirst[set] = first[spare];
                empty = false;
            } else {
                keepLower(set, spare);
            }
        }
        restDone[set] = search;
        return set;
    }

    /** Cell by cell the lower one of the two rows. */
    private void keepLower(int set, int spare) {
        int a = restFirst[set];
        int b = first[spare];
        int previous = Math.min(a, b);
        restFirst[set] = previous;
        for (int block = 0; block < blocks; block++) {
            long aUp = restUp[set * blocks + block];
            long aDown = restDown[set * blocks + block];
            long bUp = up[spare * blocks + block];
            long bDown = down[spare * blocks + block];
            long newUp = 0L;
            long newDown = 0L;
            for (int j = 0; j < Math.min(64, list.length - 64 * block); j++) {
                a += (int) (aUp >>> j & 1L) - (int) (aDown >>> j & 1L);
                b += (int) (bUp >>> j & 1L) - (int) (bDown >>> j & 1L);
                int lower = Math.min(a, b);
                newUp |= (long) (lower - previous + 1 >> 1) << j;               // +1 -> 1, 0 and -1 -> 0
                newDown |= (long) (previous - lower + 1 >> 1) << j;
                previous = lower;
            }
            restUp[set * blocks + block] = newUp;
            restDown[set * blocks + block] = newDown;
        }
    }

    private int lastRestCell(int rest) {
        int value = restFirst[rest / blocks];
        for (int b = 0; b < blocks; b++) {
            value += Long.bitCount(restUp[rest + b] & used(b)) - Long.bitCount(restDown[rest + b] & used(b));
        }
        return value;
    }
}
