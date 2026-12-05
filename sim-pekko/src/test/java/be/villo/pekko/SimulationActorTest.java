package be.villo.pekko;

import be.villo.domain.CityGenerator;
import be.villo.domain.CityMap;
import be.villo.domain.SampleStations;
import be.villo.domain.Scenario;
import be.villo.domain.ScheduledTrip;
import be.villo.domain.SimulationResult;
import be.villo.domain.Station;
import be.villo.domain.StationSnapshot;
import be.villo.domain.TimeScale;
import be.villo.domain.TripSchedule;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.actor.testkit.typed.javadsl.TestProbe;
import org.apache.pekko.actor.typed.ActorRef;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs whole (small, fast) simulations inside a test actor system, plus the snapshot helper.
 */
class SimulationActorTest {

    /** One simulated minute per real millisecond. */
    private static final TimeScale FAST = new TimeScale(60_000);
    private static final Duration TICK = Duration.ofMinutes(1);

    private static ActorTestKit testKit;

    @BeforeAll
    static void setUp() {
        testKit = ActorTestKit.create();
    }

    @AfterAll
    static void tearDown() {
        testKit.shutdownTestKit();
    }

    /**
     * 20 stations, 300 rush-hour trips in 30 simulated minutes. At 60,000x that is about 30 ms
     * of real time; the test allows 20 s before failing.
     */
    @Test
    void runsEveryScheduledTripAndReportsOnce() {
        List<Station> stations = CityGenerator.brussels(20, 3_000, 11);
        List<ScheduledTrip> schedule = TripSchedule.generate(
                Scenario.RUSH_HOUR, CityMap.of(stations), 300, Duration.ofMinutes(30), 11);
        TestProbe<SimulationResult> probe = testKit.createTestProbe();

        testKit.spawn(SimulationActor.create(stations, schedule, TICK, FAST, probe.ref()));

        SimulationResult finished = probe.receiveMessage(Duration.ofSeconds(20));
        var summary = finished.summary();
        assertEquals(300, summary.trips());
        assertEquals(300, summary.completed() + summary.failedNoBike() + summary.failedNoDock());
        assertFalse(finished.snapshots().isEmpty());
        finished.snapshots().forEach(s -> assertEquals(20, s.stations()));
        // Exactly one result: after replying, the actor must have stopped (no late ticks).
        probe.expectNoMessage(Duration.ofMillis(200));
    }

    /** No trips at all: the run must still end (on the first tick), not wait forever. */
    @Test
    void finishesImmediatelyWithAnEmptySchedule() {
        TestProbe<SimulationResult> probe = testKit.createTestProbe();
        testKit.spawn(SimulationActor.create(SampleStations.create(), List.of(), TICK, FAST, probe.ref()));

        assertEquals(0, probe.receiveMessage(Duration.ofSeconds(5)).summary().trips());
    }

    /** One empty, one full, one in between: the collector must count 1 empty and 1 full. */
    @Test
    void snapshotCountsEmptyAndFullStations() {
        List<ActorRef<StationActor.Command>> stations = List.of(
                testKit.spawn(StationActor.create(new Station("e", "Empty", 0, 0, 10, 0))),
                testKit.spawn(StationActor.create(new Station("f", "Full", 0, 0, 10, 10))),
                testKit.spawn(StationActor.create(new Station("m", "Middle", 0, 0, 10, 5))));
        TestProbe<SimulationActor.Command> probe = testKit.createTestProbe();

        testKit.spawn(SnapshotCollector.create(Duration.ofMinutes(7), stations, probe.ref()));

        probe.expectMessage(new SimulationActor.SnapshotTaken(
                new StationSnapshot(Duration.ofMinutes(7), 3, 1, 1)));
    }
}
