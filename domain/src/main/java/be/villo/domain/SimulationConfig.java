package be.villo.domain;

import java.time.Duration;
import java.util.List;

/**
 * All the parameters of one simulation run. Both versions are started from the same config,
 * so they simulate the same city and replay the same trips.
 *
 * seed: random seed for the city and the trip schedule.
 * stationCount: number of generated stations.
 * cityRadiusMeters: stations are spread over a disc of this radius around Grand-Place.
 * trips: number of trips in the schedule.
 * departureTimeWindow: trips depart during this stretch of simulated time (e.g. a 3-hour morning).
 * tick: simulated time per clock tick; the clock starts trips and takes a snapshot every tick.
 * timeScale: how much faster than real time the simulation runs.
 */
public record SimulationConfig(long seed, int stationCount, double cityRadiusMeters, int trips,
                               Duration departureTimeWindow, Duration tick, TimeScale timeScale) {

    /**
     * 100 stations within 4 km, 2.000 trips over a 3-hour morning, 1-minute ticks,
     * 10 simulated minutes per real second (so a run takes about 20-35 real seconds).
     */
    public static SimulationConfig defaults() {
        return new SimulationConfig(42, 100, 4_000, 2_000,
                Duration.ofHours(3), Duration.ofMinutes(1), new TimeScale(600));
    }

    /**
     * Fresh, mutable stations. Call this once per run: a Station keeps its bike count,
     * so two runs must never share the same objects.
     */
    public List<Station> createStations() {
        return CityGenerator.brussels(stationCount, cityRadiusMeters, seed);
    }

    /** The trips for one run; the same config and scenario always give the same schedule. */
    public List<ScheduledTrip> createSchedule(Scenario scenario, List<Station> stations) {
        return TripSchedule.generate(scenario, CityMap.of(stations), trips, departureTimeWindow, seed);
    }

    /** One line for the console, printed before a run. */
    @Override
    public String toString() {
        return String.format(Numbers.FORMAT, "%d stations, %,d trips over %s (simulated), tick %s, speedup %,.0fx",
                stationCount, trips, departureTimeWindow, tick, timeScale.speedup());
    }
}
