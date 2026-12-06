package be.villo.domain;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SimulationConfigTest {

    private final SimulationConfig config = SimulationConfig.defaults();

    /**
     * Every run needs its own Station objects (they keep a bike count), but the same city:
     * two calls must give equal stations that are not the same objects.
     */
    @Test
    void createStationsGivesAFreshCopyOfTheSameCity() {
        List<Station> first = config.createStations();
        List<Station> second = config.createStations();

        assertEquals(first.toString(), second.toString());
        assertNotSame(first.get(0), second.get(0));
        // Renting from one copy leaves the other untouched.
        first.get(0).tryRent();
        assertNotEquals(first.get(0).bikes(), second.get(0).bikes());
    }

    /** Both simulations call createSchedule separately; they must get exactly the same trips. */
    @Test
    void createScheduleIsTheSameEveryTime() {
        assertEquals(
                config.createSchedule(Scenario.RUSH_HOUR, config.createStations()),
                config.createSchedule(Scenario.RUSH_HOUR, config.createStations()));
        assertEquals(config.trips(), config.createSchedule(Scenario.UNIFORM, config.createStations()).size());
    }
}
