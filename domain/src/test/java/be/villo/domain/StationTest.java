package be.villo.domain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StationTest {

    @Test
    void rentingFromEmptyStationFails() {
        Station station = new Station("x", "Empty", 0, 0, 10, 0);
        assertFalse(station.tryRent());
        assertEquals(0, station.bikes());
    }

    @Test
    void returningToFullStationFails() {
        Station station = new Station("x", "Full", 0, 0, 10, 10);
        assertFalse(station.tryReturn());
        assertEquals(10, station.bikes());
    }

    @Test
    void rentThenReturnRestoresBikes() {
        Station station = new Station("x", "Normal", 0, 0, 10, 5);
        assertTrue(station.tryRent());
        assertEquals(4, station.bikes());
        assertTrue(station.tryReturn());
        assertEquals(5, station.bikes());
    }

    @Test
    void truckTakesAtMostTheBikesThatAreThere() {
        Station station = new Station("x", "Normal", 0, 0, 10, 3);
        assertEquals(3, station.takeUpTo(5), "only 3 bikes there");
        assertEquals(0, station.bikes());
        assertEquals(0, station.takeUpTo(5), "empty: nothing to take");
    }

    @Test
    void truckDocksAtMostTheFreeDocks() {
        Station station = new Station("x", "Normal", 0, 0, 10, 0);
        assertEquals(4, station.dockUpTo(4));
        assertEquals(6, station.dockUpTo(8), "only 6 free docks left");
        assertEquals(10, station.bikes());
    }

    @Test
    void truckCannotMoveANegativeNumberOfBikes() {
        Station station = new Station("x", "Normal", 0, 0, 10, 5);
        assertThrows(IllegalArgumentException.class, () -> station.takeUpTo(-1));
        assertThrows(IllegalArgumentException.class, () -> station.dockUpTo(-1));
    }
}
