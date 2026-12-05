package be.villo.domain;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TripScheduleTest {

    /** Trips depart during the first 3 simulated hours. */
    private static final Duration DEPARTURE_TIME_WINDOW = Duration.ofHours(3);
    private final CityMap map = CityMap.of(CityGenerator.brussels(100, 4_000, 42));

    @Test
    void sameSeedGivesSameSchedule() {
        // Records compare by value, so two lists of ScheduledTrip can be compared directly.
        assertEquals(
                TripSchedule.generate(Scenario.RUSH_HOUR, map, 500, DEPARTURE_TIME_WINDOW, 1),
                TripSchedule.generate(Scenario.RUSH_HOUR, map, 500, DEPARTURE_TIME_WINDOW, 1));
    }

    @Test
    void tripsAreSortedWithinTheDepartureTimeWindowAndNeverToTheirOrigin() {
        for (Scenario scenario : Scenario.values()) {
            List<ScheduledTrip> schedule = TripSchedule.generate(scenario, map, 1_000, DEPARTURE_TIME_WINDOW, 3);
            assertEquals(1_000, schedule.size());
            for (int i = 0; i < schedule.size(); i++) {
                ScheduledTrip s = schedule.get(i);
                assertTrue(!s.departure().isNegative() && s.departure().compareTo(DEPARTURE_TIME_WINDOW) < 0);
                assertNotEquals(s.trip().originId(), s.trip().destinationId());
                if (i > 0) {
                    assertTrue(schedule.get(i - 1).departure().compareTo(s.departure()) <= 0);
                }
            }
            // Every cyclist has their own id.
            assertEquals(1_000, schedule.stream().map(s -> s.trip().cyclistId()).distinct().count());
        }
    }

    @Test
    void rushHourSendsMostTripsToHotSpots() {
        List<String> hot = TripSchedule.hotSpots(map, TripSchedule.HOT_SPOT_COUNT);
        double rushShare = shareTo(hot, TripSchedule.generate(Scenario.RUSH_HOUR, map, 5_000, DEPARTURE_TIME_WINDOW, 5));
        double uniformShare = shareTo(hot, TripSchedule.generate(Scenario.UNIFORM, map, 5_000, DEPARTURE_TIME_WINDOW, 5));

        // 80% straight to a hot spot, plus the few random picks that happen to be one.
        assertTrue(rushShare > 0.75, "rush hour share was " + rushShare);
        // 3 of 100 stations: about 3% by chance.
        assertTrue(uniformShare < 0.10, "uniform share was " + uniformShare);
    }

    @Test
    void rushHourPeaksInTheMiddleOfTheDepartureTimeWindow() {
        double rushMiddle = middleThirdShare(TripSchedule.generate(Scenario.RUSH_HOUR, map, 5_000, DEPARTURE_TIME_WINDOW, 9));
        double uniformMiddle = middleThirdShare(TripSchedule.generate(Scenario.UNIFORM, map, 5_000, DEPARTURE_TIME_WINDOW, 9));

        assertEquals(1.0 / 3, uniformMiddle, 0.03);
        assertEquals(5.0 / 9, rushMiddle, 0.03); // triangular distribution: 5/9 in the middle third
    }

    @Test
    void hotSpotsAreTheStationsNearestTheCentre() {
        CityMap sample = CityMap.of(SampleStations.create());
        // Centroid of the four sample stations: Central Station (~0.8 km) then Schuman (~1.1 km).
        assertEquals(List.of("002", "004"), TripSchedule.hotSpots(sample, 2));
    }

    private static double shareTo(List<String> stations, List<ScheduledTrip> schedule) {
        return schedule.stream().filter(s -> stations.contains(s.trip().destinationId())).count()
                / (double) schedule.size();
    }

    private static double middleThirdShare(List<ScheduledTrip> schedule) {
        Duration from = DEPARTURE_TIME_WINDOW.dividedBy(3);
        Duration to = from.multipliedBy(2);
        return schedule.stream()
                .filter(s -> s.departure().compareTo(from) >= 0 && s.departure().compareTo(to) < 0)
                .count() / (double) schedule.size();
    }
}
