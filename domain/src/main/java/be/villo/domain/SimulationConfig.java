package be.villo.domain;

import java.time.Duration;
import java.util.List;

/**
 * All the parameters of one simulation run. Both versions are started from the same config,
 * so they simulate the same city and replay the same trips.
 *
 * The city is always the same: the real Villo stations (VilloStations).
 *
 * seed: random seed for the stations' starting bike counts and the trip schedule.
 * trips: number of trips in the schedule.
 * departureTimeWindow: trips depart during this stretch of simulated time (e.g. a 3-hour morning).
 * tick: simulated time per clock tick; the clock starts trips and takes a snapshot every tick.
 * timeScale: how much faster than real time the simulation runs.
 */
public record SimulationConfig(long seed, int trips, Duration departureTimeWindow, Duration tick,
                               TimeScale timeScale) {

    /**
     * 6.500 trips over a 3-hour morning, 1-minute ticks, 10 simulated minutes per real second
     * (so a run takes about 25-45 real seconds). 6.500 trips for 8.130 docks: busy enough that
     * rush hour runs about a third of the trips into an empty station.
     */
    public static SimulationConfig defaults() {
        return new SimulationConfig(42, 6_500, Duration.ofHours(3), Duration.ofMinutes(1), new TimeScale(600));
    }

    /**
     * Fresh, mutable stations. Call this once per run: a Station keeps its bike count,
     * so two runs must never share the same objects.
     */
    public List<Station> createStations() {
        return VilloStations.load(seed);
    }

    /** The trips for one run; the same config and scenario always give the same schedule. */
    public List<ScheduledTrip> createSchedule(Scenario scenario, List<Station> stations) {
        return TripSchedule.generate(scenario, CityMap.of(stations), trips, departureTimeWindow, seed);
    }

    /** One line for the console, printed before a run. */
    @Override
    public String toString() {
        return String.format(Numbers.FORMAT, "%d stations, %,d trips over %s (simulated), tick %s, speedup %,.0fx",
                VilloStations.count(), trips, departureTimeWindow, tick, timeScale.speedup());
    }
}
