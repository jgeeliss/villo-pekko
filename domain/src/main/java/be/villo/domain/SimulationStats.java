package be.villo.domain;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Collects trip outcomes and station snapshots during one simulation run.
 *
 * Like Station, deliberately NOT thread-safe: in the Pekko version one actor owns it,
 * in the virtual-threads version callers must protect it with a lock.
 */
public final class SimulationStats {

    private int completed;
    private int failedNoBike;
    private int failedNoDock;
    private int rerouted;
    private final List<Duration> rideTimes = new ArrayList<>();
    private final List<StationSnapshot> snapshots = new ArrayList<>();

    /** Counts one finished trip. */
    public void record(TripOutcome outcome) {
        // TripOutcome is sealed, so this switch covers every case without a default branch.
        switch (outcome) {
            case TripOutcome.Completed c -> {
                completed++;
                // More than one dock attempt means the destination was full.
                if (c.dockAttempts() > 1) {
                    rerouted++;
                }
                rideTimes.add(c.rideTime());
            }
            case TripOutcome.Failed f -> {
                switch (f.reason()) {
                    case NO_BIKE -> failedNoBike++;
                    case NO_FREE_DOCK -> failedNoDock++;
                }
            }
        }
    }

    /** Keeps one snapshot; the clock records one per tick. */
    public void record(StationSnapshot snapshot) {
        snapshots.add(snapshot);
    }

    /** How many trips have finished so far. The run is over when this equals the schedule size. */
    public int tripsRecorded() {
        return completed + failedNoBike + failedNoDock;
    }

    /** A copy, so the caller cannot change the stats through it. */
    public List<StationSnapshot> snapshots() {
        return List.copyOf(snapshots);
    }

    /** The finished run: the summary plus all snapshots, as one immutable value. */
    public SimulationResult result() {
        return new SimulationResult(summary(), snapshots);
    }

    /** The numbers that describe the whole run, computed from everything recorded so far. */
    public Summary summary() {
        List<Duration> sorted = rideTimes.stream().sorted().toList();
        return new Summary(
                tripsRecorded(), completed, failedNoBike, failedNoDock, rerouted,
                percentile(sorted, 0.50), percentile(sorted, 0.99),
                snapshots.stream().mapToInt(StationSnapshot::emptyStations).max().orElse(0),
                snapshots.stream().mapToInt(StationSnapshot::fullStations).max().orElse(0),
                snapshots.stream().mapToInt(StationSnapshot::emptyStations).average().orElse(0),
                snapshots.stream().mapToInt(StationSnapshot::fullStations).average().orElse(0));
    }

    /**
     * Nearest-rank percentile: the smallest value that at least p of all values are less than
     * or equal to. Example: with 100 sorted values, p = 0.99 gives the 99th value.
     * Always returns one of the actual values (no interpolation).
     * Returns Duration.ZERO when there is no data.
     * Package-private so the test can check it directly.
     */
    static Duration percentile(List<Duration> sorted, double p) {
        if (sorted.isEmpty()) {
            return Duration.ZERO;
        }
        int rank = (int) Math.ceil(p * sorted.size());
        // rank is 1-based; Math.max keeps p = 0 at the first value instead of index -1.
        return sorted.get(Math.max(rank, 1) - 1);
    }

    /**
     * The result of one run, as plain numbers.
     *
     * rerouted: completed trips whose destination was full, so the cyclist rode on.
     * medianRideTime, p99RideTime: simulated riding time, completed trips only.
     *   p99 is the time that 99% of the rides stay under: the long tail, e.g. many re-routes.
     * maxEmpty, maxFull: most stations empty (or full) at once, over all snapshots.
     * avgEmpty, avgFull: average number of empty (or full) stations per snapshot.
     */
    public record Summary(int trips, int completed, int failedNoBike, int failedNoDock, int rerouted,
                          Duration medianRideTime, Duration p99RideTime,
                          int maxEmpty, int maxFull, double avgEmpty, double avgFull) {

        /** a small table for the console, printed by Main after a run. */
        @Override
        public String toString() {
            return String.format(Numbers.FORMAT, """
                    trips:              %,d
                      completed:        %,d (of which re-routed: %,d)
                      failed, no bike:  %,d
                      failed, no dock:  %,d
                    ride time (sim):    median %s, p99 %s
                    empty stations:     max %d, avg %.1f
                    full stations:      max %d, avg %.1f""",
                    trips, completed, rerouted, failedNoBike, failedNoDock,
                    format(medianRideTime), format(p99RideTime),
                    maxEmpty, avgEmpty, maxFull, avgFull);
        }

        /** 754 seconds becomes "12m34s". */
        private static String format(Duration d) {
            return "%dm%02ds".formatted(d.toMinutes(), d.toSecondsPart());
        }
    }
}
