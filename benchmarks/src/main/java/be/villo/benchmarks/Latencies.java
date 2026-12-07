package be.villo.benchmarks;

import java.util.Arrays;
import java.util.List;

/**
 * The latencies of one worker, in nanoseconds: how long each of its operations took.
 *
 * Each worker owns one, so recording needs no lock and no shared counter: anything shared
 * would itself become a point of contention and change what is being measured. When the run
 * is over, all workers' lists are merged once.
 *
 * A plain growable long array instead of a List of Long: a million boxed Longs per run would
 * mean a million small objects
 */
final class Latencies {

    private long[] values = new long[256];
    private int size;

    void add(long nanos) {
        if (size == values.length) {
            values = Arrays.copyOf(values, size * 2); // full: double the space
        }
        values[size++] = nanos;
    }

    /** All workers' latencies in one sorted array, ready for percentile. */
    static long[] mergeSorted(List<Latencies> all) {
        long[] merged = new long[all.stream().mapToInt(l -> l.size).sum()];
        int offset = 0;
        for (Latencies l : all) {
            System.arraycopy(l.values, 0, merged, offset, l.size);
            offset += l.size;
        }
        Arrays.sort(merged);
        return merged;
    }

    /**
     * Nearest-rank percentile of a sorted array, the same rule as SimulationStats.percentile:
     * p = 0.99 gives the value that 99% of the operations stay under. 0 when empty.
     */
    static long percentile(long[] sorted, double p) {
        if (sorted.length == 0) {
            return 0;
        }
        int rank = (int) Math.ceil(p * sorted.length);
        return sorted[Math.max(rank, 1) - 1];
    }
}
