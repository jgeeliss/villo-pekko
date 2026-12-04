package be.villo.domain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StationTest {

    @Test
    void rentingFromEmptyStationFails() {
        Station station = new Station("x", "Empty", 10, 0);
        assertFalse(station.tryRent());
        assertEquals(0, station.bikes());
    }

    @Test
    void returningToFullStationFails() {
        Station station = new Station("x", "Full", 10, 10);
        assertFalse(station.tryReturn());
        assertEquals(10, station.bikes());
    }

    @Test
    void rentThenReturnRestoresBikes() {
        Station station = new Station("x", "Normal", 10, 5);
        assertTrue(station.tryRent());
        assertEquals(4, station.bikes());
        assertTrue(station.tryReturn());
        assertEquals(5, station.bikes());
    }
}
