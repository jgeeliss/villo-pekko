package be.villo.domain;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VilloStationsTest {

    /** Grand-Place: every Villo station is within 10 km of it. */
    private static final GeoPoint GRAND_PLACE = new GeoPoint(50.8467, 4.3525);

    @Test
    void sameSeedGivesSameCity() {
        // Station has no equals(); its toString shows name, id, bikes and capacity of each one.
        assertEquals(VilloStations.load(7).toString(), VilloStations.load(7).toString());
    }

    @Test
    void anotherSeedOnlyChangesTheBikes() {
        List<Station> a = VilloStations.load(1);
        List<Station> b = VilloStations.load(2);
        assertEquals(a.size(), b.size());
        for (int i = 0; i < a.size(); i++) {
            assertEquals(a.get(i).id(), b.get(i).id());
            assertEquals(a.get(i).location(), b.get(i).location());
            assertEquals(a.get(i).capacity(), b.get(i).capacity());
        }
        assertNotEquals(a.stream().map(Station::bikes).toList(), b.stream().map(Station::bikes).toList());
    }

    @Test
    void everyOpenStationIsInBrusselsWithUniqueIdAndValidCounts() {
        List<Station> stations = VilloStations.load(1);
        assertEquals(338, stations.size());
        assertEquals(338, VilloStations.count());
        assertEquals(338, stations.stream().map(Station::id).distinct().count());
        for (Station s : stations) {
            assertTrue(s.location().distanceMetersTo(GRAND_PLACE) < 10_000, s.toString());
            assertTrue(s.bikes() >= 0 && s.bikes() <= s.capacity(), s.toString());
        }
    }
}
