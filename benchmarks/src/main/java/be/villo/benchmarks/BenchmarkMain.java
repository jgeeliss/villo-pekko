package be.villo.benchmarks;

import be.villo.domain.CityGenerator;
import be.villo.domain.CityMap;
import be.villo.domain.GeoPoint;
import be.villo.domain.Scenario;
import be.villo.domain.ScheduledTrip;
import be.villo.domain.Station;
import be.villo.domain.Trip;
import be.villo.domain.TripSchedule;
import be.villo.vthreads.LockedStation;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * The throughput benchmark (H1 and H2): how many rent and return operations per second can
 * each concurrency model handle?
 *
 *   mvn -pl benchmarks exec:java
 *
 * Unlike the simulation, nobody rides: every worker does its trips back to back, as fast as
 * it can. Per trip it rents a bike at the origin and returns it at the destination: two
 * operations. So the run measures only the concurrency mechanism (here: a lock per station),
 * not the clock or the riding time.
 *
 * For now only the virtual-threads version is measured.
 */
public final class BenchmarkMain {

    private static final long SEED = 42;
    private static final int STATIONS = 100;
    /** Concurrent workers: one virtual thread each. */
    private static final int WORKERS = 1_000;
    private static final int TRIPS_PER_WORKER = 1_000;
    /**
     * Docks per station: far more than the 1.000.000 trips, half full at the start. So no
     * station ever runs empty or full, every rent and every return succeeds, and both models
     * do exactly the same amount of work. (Empty and full stations are what the simulation
     * measures; here they would only add noise.)
     */
    private static final int CAPACITY = 10_000_000;

    private BenchmarkMain() {
    }

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        System.out.printf("Throughput (virtual threads): %d stations, %d workers x %d trips, %d CPUs, Java %s%n",
                STATIONS, WORKERS, TRIPS_PER_WORKER, Runtime.getRuntime().availableProcessors(), Runtime.version());
        // UNIFORM spreads the operations over all stations (H1). RUSH_HOUR sends 80% of the
        // returns to 3 central stations, so 40% of all operations hit 3 locks (H2: contention).
        for (Scenario scenario : Scenario.values()) {
            System.out.printf(Locale.ROOT, "%-10s %,14.0f ops/s%n", scenario, virtualThreads(scenario));
        }
    }

    /** One run: returns the number of operations per second. */
    private static double virtualThreads(Scenario scenario) throws InterruptedException, ExecutionException {
        List<Station> stationList = bigStations();
        CityMap map = CityMap.of(stationList);
        // The same origins and destinations as a simulation of this scenario would use; only
        // the departure times are ignored.
        List<Trip> trips = TripSchedule.generate(scenario, map, WORKERS * TRIPS_PER_WORKER, Duration.ofHours(1), SEED)
                .stream().map(ScheduledTrip::trip).toList();
        Map<String, LockedStation> stations = new HashMap<>();
        for (Station station : stationList) {
            stations.put(station.id(), new LockedStation(station));
        }

        List<Future<?>> workers = new ArrayList<>(WORKERS);
        long start = System.nanoTime();
        // One virtual thread per worker; close() waits until every worker is done.
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int w = 0; w < WORKERS; w++) {
                // Each worker gets its own slice of the trips.
                List<Trip> plan = trips.subList(w * TRIPS_PER_WORKER, (w + 1) * TRIPS_PER_WORKER);
                workers.add(executor.submit(() -> {
                    for (Trip trip : plan) {
                        // With CAPACITY this never fails; if it does, the numbers would be wrong.
                        if (!stations.get(trip.originId()).tryRent() || !stations.get(trip.destinationId()).tryReturn()) {
                            throw new IllegalStateException("a station ran empty or full");
                        }
                    }
                }));
            }
        }
        long wallNanos = System.nanoTime() - start;
        // A worker's exception is kept in its Future; get() throws it here, so it is not lost.
        for (Future<?> worker : workers) {
            worker.get();
        }

        long operations = 2L * trips.size(); // one rent and one return per trip
        return operations / (wallNanos / 1e9);
    }

    /**
     * The simulation's 100 stations (same seed, same locations), but with CAPACITY docks,
     * half full. The name is not used here, so the id serves as the name.
     */
    private static List<Station> bigStations() {
        return CityGenerator.brussels(STATIONS, 4_000, SEED).stream()
                .map(s -> {
                    GeoPoint location = s.location();
                    return new Station(s.id(), s.id(), location.latitude(), location.longitude(),
                            CAPACITY, CAPACITY / 2);
                })
                .toList();
    }
}
