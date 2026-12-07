package be.villo.benchmarks;

import be.villo.domain.CityGenerator;
import be.villo.domain.CityMap;
import be.villo.domain.GeoPoint;
import be.villo.domain.Numbers;
import be.villo.domain.Scenario;
import be.villo.domain.ScheduledTrip;
import be.villo.domain.Station;
import be.villo.domain.Trip;
import be.villo.domain.TripSchedule;
import be.villo.pekko.StationActor;
import be.villo.vthreads.LockedStation;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * One throughput run of one model: WORKERS workers do their trips back to back, against fresh
 * stations, and the run returns how long it took and how long each operation took.
 *
 * BenchmarkMain decides which trips and how many runs; this class only does one run. So the
 * same runs can be reused with other trips (the contention sweep, next).
 *   - pekko: one ThroughputWorker actor per worker, against StationActors;
 *   - virtualThreads: one virtual thread per worker, against LockedStations.
 */
final class ThroughputRun {

    private static final Logger log = LoggerFactory.getLogger(ThroughputRun.class);

    static final long SEED = 42;
    static final int STATIONS = 100;
    /** Concurrent workers: one virtual thread or one actor each. */
    static final int WORKERS = 1_000;
    static final int TRIPS_PER_WORKER = 1_000;
    /**
     * Docks per station: far more than the 1.000.000 trips, half full at the start. So no
     * station ever runs empty or full, every rent and every return succeeds, and both models
     * do exactly the same amount of work. (Empty and full stations are what the simulation
     * measures; here they would only add noise.)
     */
    private static final int CAPACITY = 10_000_000;

    /** What one run measured: how many operations in how much time, and the p50 and p99 latency. */
    record Result(long operations, long wallNanos, long p50Nanos, long p99Nanos) {
        double opsPerSecond() {
            return operations / (wallNanos / 1e9);
        }
    }

    /** Only static methods: no instances. */
    private ThroughputRun() {
    }

    // ---- Pekko ----

    /** One run with actors. The label is for the log, like "UNIFORM, run 1/5". */
    static Result pekko(List<Trip> trips, String label) {
        List<Station> stationList = bigStations();

        // The same bridge as PekkoSimulation: the guardian completes the future with what it
        // measured, and this thread waits for it.
        CompletableFuture<Measured> measured = new CompletableFuture<>();
        ActorSystem<ThroughputWorker.Done> system =
                ActorSystem.create(coordinator(stationList, trips, measured), "throughput");
        system.getWhenTerminated().toCompletableFuture().join();
        return result("Pekko", label, trips, measured.join().wallNanos(), measured.join().latencies());
    }

    /** What the Pekko coordinator hands back: the wall time and every worker's latencies. */
    private record Measured(long wallNanos, List<Latencies> latencies) {
    }

    /**
     * The guardian: spawns a StationActor per station, then starts the clock and spawns the
     * workers, and stops the clock when the last worker reports Done.
     */
    private static Behavior<ThroughputWorker.Done> coordinator(List<Station> stationList, List<Trip> trips,
                                                               CompletableFuture<Measured> measured) {
        return Behaviors.setup(context -> {
            Map<String, ActorRef<StationActor.Command>> refs = new HashMap<>();
            for (Station station : stationList) {
                refs.put(station.id(), context.spawn(StationActor.create(station), "station-" + station.id()));
            }
            Map<String, ActorRef<StationActor.Command>> stations = Map.copyOf(refs);

            // Like the virtual-threads run, the time includes creating the workers.
            long start = System.nanoTime();
            for (int w = 0; w < WORKERS; w++) {
                context.spawn(ThroughputWorker.create(plan(trips, w), stations, context.getSelf()), "worker-" + w);
            }

            // The guardian's own state, only touched by its own message handling. The counter is
            // an array because a lambda can only use local variables that never change.
            List<Latencies> latencies = new ArrayList<>(WORKERS);
            int[] failures = {0};
            return Behaviors.receive((ctx, finished) -> {
                failures[0] += finished.failures();
                latencies.add(finished.latencies());
                if (latencies.size() < WORKERS) {
                    return Behaviors.same();
                }
                long wall = System.nanoTime() - start;
                if (failures[0] > 0) {
                    measured.completeExceptionally(
                            new IllegalStateException(failures[0] + " operations failed: a station ran empty or full"));
                } else {
                    measured.complete(new Measured(wall, latencies));
                }
                ctx.getSystem().terminate();
                return Behaviors.stopped();
            });
        });
    }

    // ---- Virtual threads ----

    /** One run with virtual threads. The label is for the log, like "UNIFORM, run 1/5". */
    static Result virtualThreads(List<Trip> trips, String label) throws InterruptedException, ExecutionException {
        List<Station> stationList = bigStations();
        Map<String, LockedStation> stations = new HashMap<>();
        for (Station station : stationList) {
            stations.put(station.id(), new LockedStation(station));
        }

        List<Future<?>> workers = new ArrayList<>(WORKERS);
        // One recorder per worker, so recording needs no lock (see Latencies).
        List<Latencies> latencies = new ArrayList<>(WORKERS);
        long start = System.nanoTime();
        // One virtual thread per worker; close() waits until every worker is done.
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int w = 0; w < WORKERS; w++) {
                List<Trip> plan = plan(trips, w);
                Latencies recorder = new Latencies();
                latencies.add(recorder);
                workers.add(executor.submit(() -> {
                    for (Trip trip : plan) {
                        // Each call is timed on its own, including any time spent waiting for
                        // the station's lock. With CAPACITY it never fails; if it does, the
                        // numbers would be wrong.
                        long t0 = System.nanoTime();
                        boolean rented = stations.get(trip.originId()).tryRent();
                        long t1 = System.nanoTime();
                        boolean returned = stations.get(trip.destinationId()).tryReturn();
                        recorder.add(t1 - t0);
                        recorder.add(System.nanoTime() - t1);
                        if (!rented || !returned) {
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

        return result("vthreads", label, trips, wallNanos, latencies);
    }

    // ---- Shared by both Pekko & VT ----

    /**
     * The same origins and destinations as a simulation of this scenario would use; only the
     * departure times are ignored.
     */
    static List<Trip> trips(Scenario scenario) {
        return TripSchedule.generate(scenario, CityMap.of(bigStations()), WORKERS * TRIPS_PER_WORKER,
                        Duration.ofHours(1), SEED)
                .stream().map(ScheduledTrip::trip).toList();
    }

    /** Worker w gets its own slice of the trips. */
    private static List<Trip> plan(List<Trip> trips, int w) {
        return trips.subList(w * TRIPS_PER_WORKER, (w + 1) * TRIPS_PER_WORKER);
    }

    /** The result of one run, and a log line with how it went. */
    private static Result result(String model, String label, List<Trip> trips,
                                 long wallNanos, List<Latencies> latencies) {
        long operations = 2L * trips.size(); // one rent and one return per trip
        long[] sorted = Latencies.mergeSorted(latencies);
        Result result = new Result(operations, wallNanos,
                Latencies.percentile(sorted, 0.50), Latencies.percentile(sorted, 0.99));
        log.info(String.format(Numbers.FORMAT, "%s, %s: %,d operations in %.2f s = %,.0f ops/s, p50 %,.1f us, p99 %,.1f us",
                model, label, operations, wallNanos / 1e9, result.opsPerSecond(),
                result.p50Nanos() / 1e3, result.p99Nanos() / 1e3));
        return result;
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
