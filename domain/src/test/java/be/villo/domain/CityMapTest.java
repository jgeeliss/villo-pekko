package be.villo.domain;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CityMapTest {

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
}
