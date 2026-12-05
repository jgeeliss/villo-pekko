package be.villo.domain;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CityGeneratorTest {

    @Test
    void sameSeedGivesSameCity() {
        List<Station> a = CityGenerator.brussels(50, 4_000, 7);
        List<Station> b = CityGenerator.brussels(50, 4_000, 7);
        // Station has no equals(); its toString shows name, id, bikes and capacity of each one.
        assertEquals(a.toString(), b.toString());
        assertEquals(a.get(0).location(), b.get(0).location());
    }

    @Test
    void stationsHaveUniqueIdsAndLieWithinTheRadius() {
        List<Station> stations = CityGenerator.brussels(200, 4_000, 1);
        assertEquals(200, stations.size());
        assertEquals(200, stations.stream().map(Station::id).distinct().count());
        for (Station s : stations) {
            // 10 m of slack: the meters-to-degrees conversion is an approximation.
            assertTrue(s.location().distanceMetersTo(CityGenerator.BRUSSELS_CENTRE) <= 4_010, s.toString());
            assertTrue(s.capacity() >= 15 && s.capacity() <= 35);
            assertTrue(s.bikes() >= 0 && s.bikes() <= s.capacity());
        }
    }

    @Test
    void rejectsZeroStations() {
        assertThrows(IllegalArgumentException.class, () -> CityGenerator.brussels(0, 4_000, 1));
    }
}
