package be.villo.domain;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CityMapTest {

    // Two kinds of tests in this class:
    //   - tests with known values use the four real SampleStations (or hand-made stations),
    //     so the expected answer can be written down;
    //   - property tests at the bottom use a generated city of 100 stations and check rules
    //     that must hold for any city, whatever the exact positions are.

    private final CityMap map = CityMap.of(SampleStations.create());

    @Test
    void distanceBetweenGrandPlaceAndCentralStationIsAboutThreeHundredFiftyMeters() {
        double meters = map.distanceMeters("001", "002");
        assertTrue(meters > 300 && meters < 400, "was " + meters);
    }

    @Test
    void distanceIsSymmetricAndZeroToItself() {
        assertEquals(map.distanceMeters("001", "003"), map.distanceMeters("003", "001"), 1e-6);
        assertEquals(0, map.distanceMeters("001", "001"), 1e-6);
    }

    @Test
    void rideTimeUsesSpeedAndDetourFactor() {
        double meters = map.distanceMeters("001", "003");
        double expectedSeconds = meters * CityMap.DETOUR_FACTOR / CityMap.CYCLING_SPEED_METERS_PER_SECOND;
        assertEquals(expectedSeconds, map.rideTime("001", "003").toMillis() / 1000.0, 0.001);
    }

    @Test
    void nearestStationSkipsExcludedStations() {
        // Grand-Place (001) is closest to Central Station (002).
        assertEquals(Optional.of("001"), map.nearestStation("002", Set.of("002")));
        assertEquals(Optional.of("004"), map.nearestStation("002", Set.of("002", "001")));
    }

    @Test
    void nearestStationIsEmptyWhenEverythingIsExcluded() {
        assertEquals(Optional.empty(), map.nearestStation("001", map.stationIds()));
    }

    @Test
    void nearestStationBreaksTiesById() {
        CityMap tie = CityMap.of(List.of(
                new Station("b", "B", 0, 1, 10, 0),
                new Station("a", "A", 0, -1, 10, 0),
                new Station("o", "Origin", 0, 0, 10, 0)));
        assertEquals(Optional.of("a"), tie.nearestStation("o", Set.of("o")));
    }

    @Test
    void duplicateIdsAreRejected() {
        assertThrows(IllegalStateException.class, () -> CityMap.of(List.of(
                new Station("x", "One", 0, 0, 10, 0),
                new Station("x", "Two", 1, 1, 10, 0))));
    }

    // ---- Properties that must hold for any city ----

    private final List<Station> generatedCity = CityGenerator.brussels(100, 4_000, 42);
    private final CityMap generatedMap = CityMap.of(generatedCity);

    @Test
    void everyGeneratedStationIsOnTheMap() {
        Set<String> ids = new HashSet<>();
        generatedCity.forEach(station -> ids.add(station.id()));
        assertEquals(ids, generatedMap.stationIds());
    }

    @Test
    void distanceIsSymmetricForEveryPair() {
        for (String a : generatedMap.stationIds()) {
            for (String b : generatedMap.stationIds()) {
                assertEquals(generatedMap.distanceMeters(a, b), generatedMap.distanceMeters(b, a), 1e-6);
            }
        }
    }

    /**
     * For every station, with a random set of stations already tried, nearestStation must
     * give the same answer as checking every candidate one by one (a simple loop, written
     * independently of the stream in CityMap), and never a station that was already tried.
     */
    @Test
    void nearestStationIsTheClosestStationNotTriedYet() {
        Random random = new Random(7);
        for (String from : generatedMap.stationIds()) {
            Set<String> tried = new HashSet<>(Set.of(from));
            for (String id : generatedMap.stationIds()) {
                if (random.nextInt(4) == 0) { // about a quarter of the stations
                    tried.add(id);
                }
            }

            String expected = null;
            double best = Double.MAX_VALUE;
            for (String candidate : generatedMap.stationIds()) {
                double distance = generatedMap.distanceMeters(from, candidate);
                if (!tried.contains(candidate) && distance < best) {
                    best = distance;
                    expected = candidate;
                }
            }

            Optional<String> nearest = generatedMap.nearestStation(from, tried);
            assertEquals(Optional.ofNullable(expected), nearest, "from " + from);
            assertFalse(tried.contains(nearest.orElseThrow()), "returned a station already tried");
        }
    }
}
