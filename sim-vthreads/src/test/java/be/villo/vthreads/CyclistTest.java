package be.villo.vthreads;

import be.villo.domain.CityMap;
import be.villo.domain.Station;
import be.villo.domain.TimeScale;
import be.villo.domain.Trip;
import be.villo.domain.TripOutcome;
import be.villo.domain.TripOutcome.FailureReason;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests one Cyclist from start to finish: rent, ride, dock (or re-route), report.
 *
 * The same four scenarios as CyclistActorTest in sim-pekko, with the same stations and the
 * same expected outcomes. If both pass, both versions follow the same rules, so any
 * difference in the benchmarks comes from the concurrency model, not from the rules.
 *
 * Compare how much simpler the plumbing is here: no actor system, no probes, no messages.
 * ride() is a plain method call that returns the outcome, and bikesAt reads the station
 * directly (under its lock).
 *
 * The rides run on the test's own thread, not a virtual thread: one cyclist alone needs no
 * concurrency. Running many at once is tested with the whole simulation.
 */
class CyclistTest {

    /**
     * Speeds time up a million times, so a 15-minute ride sleeps about one real millisecond.
     * The simulated ride time in the outcome does not depend on this speedup.
     */
    private static final TimeScale FAST = new TimeScale(1_000_000);

    /**
     * A small city for one test: the CityMap (where the stations are) plus a LockedStation
     * for every station (how many bikes they have). That is exactly what a Cyclist needs.
     */
    private record City(CityMap map, Map<String, LockedStation> stations) {

        static City of(Station... stations) {
            Map<String, LockedStation> locked = new HashMap<>();
            for (Station station : stations) {
                locked.put(station.id(), new LockedStation(station));
            }
            return new City(CityMap.of(List.of(stations)), Map.copyOf(locked));
        }

        int bikesAt(String id) {
            return stations.get(id).bikes();
        }

        /** Lets one cyclist do the trip; returns when the trip is over. */
        TripOutcome ride(Trip trip) throws InterruptedException {
            return new Cyclist(trip, map, stations, FAST).ride();
        }
    }

    // Coordinates used below: all stations lie on the same latitude (50.84), so only the
    // longitude differs. At this latitude 0.01 degree of longitude is about 700 m.

    /** The normal case: a bike at the origin, a free dock at the destination. */
    @Test
    void completesTripAndMovesBike() throws InterruptedException {
        City city = City.of(
                new Station("o", "Origin", 50.84, 4.35, 5, 1),        // 1 bike to rent
                new Station("d", "Destination", 50.84, 4.36, 5, 0));  // ~700 m east, empty
        Trip trip = new Trip("c1", "o", "d");

        TripOutcome outcome = city.ride(trip);

        // Docked at "d" on the first attempt; the ride time is exactly the CityMap rule.
        assertEquals(new TripOutcome.Completed(trip, "d", 1, city.map().rideTime("o", "d")), outcome);
        assertEquals(0, city.bikesAt("o"));
        assertEquals(1, city.bikesAt("d"));
    }

    /** No bike at the origin: the trip fails before it starts. */
    @Test
    void failsWhenOriginIsEmpty() throws InterruptedException {
        City city = City.of(
                new Station("o", "Origin", 50.84, 4.35, 5, 0),        // no bikes
                new Station("d", "Destination", 50.84, 4.36, 5, 0));
        Trip trip = new Trip("c2", "o", "d");

        assertEquals(new TripOutcome.Failed(trip, FailureReason.NO_BIKE), city.ride(trip));
        assertEquals(0, city.bikesAt("d"));
    }

    /**
     * The destination is full: the cyclist rides on to the nearest station not tried yet.
     * "n" is 70 m from "d", "f" about 2.8 km. The cyclist must pick "n", not "f".
     */
    @Test
    void reroutesToNearestStationWhenDestinationIsFull() throws InterruptedException {
        City city = City.of(
                new Station("o", "Origin", 50.84, 4.35, 5, 1),
                new Station("d", "Full destination", 50.84, 4.36, 2, 2),   // 2 bikes in 2 docks
                new Station("n", "Near destination", 50.84, 4.361, 5, 0),  // right next to "d"
                new Station("f", "Far away", 50.84, 4.40, 5, 0));          // a decoy, much farther
        Trip trip = new Trip("c3", "o", "d");

        TripOutcome outcome = city.ride(trip);

        // Two hops: o -> d (full), then d -> n.
        var expectedRide = city.map().rideTime("o", "d").plus(city.map().rideTime("d", "n"));
        assertEquals(new TripOutcome.Completed(trip, "n", 2, expectedRide), outcome);
        assertEquals(2, city.bikesAt("d")); // still full, unchanged
        assertEquals(1, city.bikesAt("n")); // got the bike
        assertEquals(0, city.bikesAt("f")); // never visited
    }

    /**
     * The origin itself counts as "not tried yet": renting its only bike frees its only dock,
     * the destination is full, so the cyclist rides back and docks where it started.
     */
    @Test
    void canEndUpBackAtOriginWhenThatIsTheOnlyFreeDock() throws InterruptedException {
        City city = City.of(
                new Station("o", "Origin", 50.84, 4.35, 1, 1),
                new Station("d", "Full destination", 50.84, 4.36, 1, 1));
        Trip trip = new Trip("c4", "o", "d");

        TripOutcome outcome = city.ride(trip);

        assertEquals("o", ((TripOutcome.Completed) outcome).dockedAt());
        assertEquals(1, city.bikesAt("o")); // the bike is back home
        assertEquals(1, city.bikesAt("d")); // still full
    }
}
