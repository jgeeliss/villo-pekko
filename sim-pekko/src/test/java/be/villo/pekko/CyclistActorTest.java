package be.villo.pekko;

import be.villo.domain.CityMap;
import be.villo.domain.Station;
import be.villo.domain.TimeScale;
import be.villo.domain.Trip;
import be.villo.domain.TripOutcome;
import be.villo.domain.TripOutcome.FailureReason;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.actor.testkit.typed.javadsl.TestProbe;
import org.apache.pekko.actor.typed.ActorRef;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests one CyclistActor from start to finish: rent, ride, dock (or re-route), report.
 *
 * The cyclist talks to real StationActors, not to fakes. So these tests also check that
 * both actors agree on the protocol: RentBike / ReturnBike going out, the replies coming
 * back through the cyclist's message adapters.
 *
 * Every test has the same shape:
 *   1. build a tiny city with exactly the bikes and free docks the scenario needs,
 *   2. let one cyclist ride and wait for the TripOutcome it reports,
 *   3. check the outcome, then ask the stations where the bikes ended up.
 * The same four scenarios will be used for the virtual-threads Cyclist, so both
 * versions are shown to follow the same rules.
 */
class CyclistActorTest {

    /**
     * Speeds time up a million times, so a 15-minute ride takes about one real millisecond.
     * The test then runs in milliseconds, but the cyclist still goes through the real timer:
     * it starts a timer and waits for its Arrived message like in a real run.
     * The simulated ride time in the outcome does not depend on this speedup.
     */
    private static final TimeScale FAST = new TimeScale(1_000_000);

    /** One actor system for all tests in this class (starting one takes about a second). */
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
     * A small city for one test: the CityMap (where the stations are) plus a running
     * StationActor for every station (how many bikes they have). That is exactly what
     * CyclistActor.create needs.
     *
     * A record keeps the two together; the helper methods below hide the message plumbing
     * so the tests themselves read like the scenario.
     */
    private record City(CityMap map, Map<String, ActorRef<StationActor.Command>> stations) {

        /**
         * Spawns one StationActor per station. From here on, the Station objects belong to
         * those actors: the test reads bike counts only by asking (see bikesAt), never by
         * calling station.bikes() directly, the same rule every other actor follows.
         */
        static City of(Station... stations) {
            Map<String, ActorRef<StationActor.Command>> refs = new HashMap<>();
            for (Station station : stations) {
                refs.put(station.id(), testKit.spawn(StationActor.create(station)));
            }
            return new City(CityMap.of(List.of(stations)), Map.copyOf(refs));
        }

        /**
         * Asks a station for its bike count and waits for the answer.
         * A fresh probe per question, so an old reply can never be mistaken for this one.
         * receiveMessage waits up to 3 seconds and fails the test if nothing arrives.
         */
        int bikesAt(String id) {
            TestProbe<StationActor.StationStatus> probe = testKit.createTestProbe();
            stations.get(id).tell(new StationActor.GetStatus(probe.ref()));
            return probe.receiveMessage().bikes();
        }

        /**
         * Lets one cyclist do the trip and returns how it ended.
         *
         * The probe plays the role of whoever receives trip outcomes (later: the
         * SimulationActor). Spawning the cyclist starts the trip at once: its constructor
         * already sends RentBike to the origin. receiveMessage then blocks the test until
         * the cyclist reports its outcome, which is the last thing it does before stopping.
         *
         * When the outcome arrives, the stations are already up to date: a station changes
         * its bike count before it replies, and the cyclist only reports after that reply.
         * So bikesAt right after ride gives the final counts, with no sleeping or polling.
         */
        TripOutcome ride(Trip trip) {
            TestProbe<TripOutcome> probe = testKit.createTestProbe();
            testKit.spawn(CyclistActor.create(trip, map, stations, FAST, probe.ref()));
            return probe.receiveMessage();
        }
    }

    // Coordinates used below: all stations lie on the same latitude (50.84), so only the
    // longitude differs. At this latitude 0.01 degree of longitude is about 700 m.

    /** The normal case: a bike at the origin, a free dock at the destination. */
    @Test
    void completesTripAndMovesBike() {
        City city = City.of(
                new Station("o", "Origin", 50.84, 4.35, 5, 1),        // 1 bike to rent
                new Station("d", "Destination", 50.84, 4.36, 5, 0));  // ~700 m east, empty
        Trip trip = new Trip("c1", "o", "d");

        TripOutcome outcome = city.ride(trip);

        // Docked at "d" on the first attempt; the ride time is exactly the CityMap rule.
        // Records compare by value, so one assertEquals checks every field of the outcome.
        assertEquals(new TripOutcome.Completed(trip, "d", 1, city.map().rideTime("o", "d")), outcome);
        // The bike really moved: one less at the origin, one more at the destination.
        assertEquals(0, city.bikesAt("o"));
        assertEquals(1, city.bikesAt("d"));
    }

    /** No bike at the origin: the trip fails before it starts. */
    @Test
    void failsWhenOriginIsEmpty() {
        City city = City.of(
                new Station("o", "Origin", 50.84, 4.35, 5, 0),        // no bikes
                new Station("d", "Destination", 50.84, 4.36, 5, 0));
        Trip trip = new Trip("c2", "o", "d");

        assertEquals(new TripOutcome.Failed(trip, FailureReason.NO_BIKE), city.ride(trip));
        // Nothing was docked anywhere: the cyclist never rode.
        assertEquals(0, city.bikesAt("d"));
    }

    /**
     * The destination is full: the cyclist rides on to the nearest station not tried yet.
     * "n" is 70 m from "d", "f" about 2.8 km. The cyclist must pick "n", not "f".
     */
    @Test
    void reroutesToNearestStationWhenDestinationIsFull() {
        City city = City.of(
                new Station("o", "Origin", 50.84, 4.35, 5, 1),
                new Station("d", "Full destination", 50.84, 4.36, 2, 2),   // 2 bikes in 2 docks
                new Station("n", "Near destination", 50.84, 4.361, 5, 0),  // right next to "d"
                new Station("f", "Far away", 50.84, 4.40, 5, 0));          // a decoy, much farther
        Trip trip = new Trip("c3", "o", "d");

        TripOutcome outcome = city.ride(trip);

        // Two legs: o -> d (full), then d -> n. The ride time adds up both legs,
        // and dockAttempts is 2 because the first attempt at "d" failed.
        var expectedRide = city.map().rideTime("o", "d").plus(city.map().rideTime("d", "n"));
        assertEquals(new TripOutcome.Completed(trip, "n", 2, expectedRide), outcome);
        assertEquals(2, city.bikesAt("d")); // still full, unchanged
        assertEquals(1, city.bikesAt("n")); // got the bike
        assertEquals(0, city.bikesAt("f")); // never visited
    }

    /**
     * An edge case of the re-routing rule: the origin itself counts as "not tried yet".
     * The origin has 1 dock and 1 bike. Renting that bike frees its dock. The destination
     * is full, and the only other station with a free dock is the origin, so the cyclist
     * rides back and docks where it started. The trip still counts as Completed.
     */
    @Test
    void canEndUpBackAtOriginWhenThatIsTheOnlyFreeDock() {
        City city = City.of(
                new Station("o", "Origin", 50.84, 4.35, 1, 1),
                new Station("d", "Full destination", 50.84, 4.36, 1, 1));
        Trip trip = new Trip("c4", "o", "d");

        TripOutcome outcome = city.ride(trip);

        // The cast is safe only if the outcome is Completed; if not, the test fails with a
        // ClassCastException, which is also a clear failure.
        assertEquals("o", ((TripOutcome.Completed) outcome).dockedAt());
        assertEquals(1, city.bikesAt("o")); // the bike is back home
        assertEquals(1, city.bikesAt("d")); // still full
    }
}
