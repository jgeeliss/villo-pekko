package be.villo.domain;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the bookkeeping of one simulation run: counting outcomes, ride-time percentiles
 * and the empty/full station numbers.
 *
 * SimulationStats is not thread-safe, but these tests use it from one thread only, the way
 * its owner (the SimulationActor, or code holding a lock) will. So no concurrency is tested
 * here; protecting it is the job of each simulation.
 *
 * Each test makes a new SimulationStats, so tests never see each other's numbers.
 */
class SimulationStatsTest {

    /**
     * The stats never look at which trip an outcome belongs to, so every outcome in these
     * tests can share one trip.
     */
    private static final Trip TRIP = new Trip("c", "a", "b");

    /** Every kind of outcome lands in its own counter, and the counters add up to the total. */
    @Test
    void countsOutcomesByKind() {
        SimulationStats stats = new SimulationStats();
        // 2 completed: one docked at the destination on the first attempt,
        // one that needed 3 attempts (re-routed twice) and docked elsewhere ("x").
        stats.record(new TripOutcome.Completed(TRIP, "b", 1, Duration.ofMinutes(5)));
        stats.record(new TripOutcome.Completed(TRIP, "x", 3, Duration.ofMinutes(9)));
        // 3 failed: two found no bike at the origin, one found no free dock anywhere.
        stats.record(new TripOutcome.Failed(TRIP, TripOutcome.FailureReason.NO_BIKE));
        stats.record(new TripOutcome.Failed(TRIP, TripOutcome.FailureReason.NO_BIKE));
        stats.record(new TripOutcome.Failed(TRIP, TripOutcome.FailureReason.NO_FREE_DOCK));

        SimulationStats.Summary s = stats.summary();
        assertEquals(5, s.trips());        // 2 completed + 2 no bike + 1 no dock
        assertEquals(2, s.completed());
        assertEquals(1, s.rerouted());     // only the 3-attempt trip
        assertEquals(2, s.failedNoBike());
        assertEquals(1, s.failedNoDock());
        // tripsRecorded() is what the clock checks to know the run is over.
        assertEquals(5, stats.tripsRecorded());
    }

    /**
     * Nearest rank on the ride times 1, 2, ..., 100 minutes, so the expected answers are easy
     * to see: the rank is ceil(p * 100), and the value at rank n is n minutes.
     */
    @Test
    void rideTimePercentilesUseNearestRank() {
        List<Duration> minutes = IntStream.rangeClosed(1, 100).mapToObj(Duration::ofMinutes).toList();
        // p50: rank ceil(0.50 * 100) = 50, the 50th value.
        assertEquals(Duration.ofMinutes(50), SimulationStats.percentile(minutes, 0.50));
        // p99: rank 99. Only 1 ride in 100 takes longer: this is the long tail.
        assertEquals(Duration.ofMinutes(99), SimulationStats.percentile(minutes, 0.99));
        // p0 would be rank 0, which does not exist; the method falls back to the first value.
        assertEquals(Duration.ofMinutes(1), SimulationStats.percentile(minutes, 0.0));
        // No completed rides at all (e.g. every trip failed): zero instead of an exception.
        assertEquals(Duration.ZERO, SimulationStats.percentile(List.of(), 0.5));
    }

    /** Max and average of the empty/full counts over all snapshots. */
    @Test
    void summarisesSnapshots() {
        SimulationStats stats = new SimulationStats();
        // Two ticks of a 10-station city: (empty, full) = (1, 4), then (3, 2).
        stats.record(new StationSnapshot(Duration.ofMinutes(1), 10, 1, 4));
        stats.record(new StationSnapshot(Duration.ofMinutes(2), 10, 3, 2));

        SimulationStats.Summary s = stats.summary();
        assertEquals(3, s.maxEmpty());          // worst moment for renting
        assertEquals(4, s.maxFull());           // worst moment for returning
        // Averages are doubles, so compare with a tiny tolerance (1e-9) instead of exactly.
        assertEquals(2.0, s.avgEmpty(), 1e-9);  // (1 + 3) / 2
        assertEquals(3.0, s.avgFull(), 1e-9);   // (4 + 2) / 2
        // The raw snapshots are kept too (later: exported per simulated minute).
        assertEquals(2, stats.snapshots().size());
    }

    /**
     * "Re-routed" means: completed, but not at the first station tried.
     * A trip that docked on attempt 1 does not count, and neither does a failed trip,
     * even though a NO_FREE_DOCK cyclist did ride on from station to station.
     */
    @Test
    void reroutedCountsOnlyCompletedTripsWithMoreThanOneAttempt() {
        SimulationStats stats = new SimulationStats();
        stats.record(new TripOutcome.Completed(TRIP, "b", 1, Duration.ofMinutes(5)));      // not re-routed
        stats.record(new TripOutcome.Completed(TRIP, "x", 2, Duration.ofMinutes(7)));      // re-routed once
        stats.record(new TripOutcome.Failed(TRIP, TripOutcome.FailureReason.NO_FREE_DOCK)); // failed, not counted
        assertEquals(1, stats.summary().rerouted());
    }

    /**
     * A run with nothing recorded (e.g. an empty schedule) must still give a summary:
     * zeroes everywhere, no exception from an empty list or a division by zero.
     */
    @Test
    void emptyStatsGiveZeroes() {
        SimulationStats.Summary s = new SimulationStats().summary();
        assertEquals(0, s.trips());
        assertEquals(Duration.ZERO, s.medianRideTime());
        assertEquals(0, s.maxEmpty());
    }
}
