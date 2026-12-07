package be.villo.benchmarks;

import be.villo.domain.CityGenerator;
import be.villo.domain.CityMap;
import be.villo.domain.GeoPoint;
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
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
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
 * operations. So the run measures only the concurrency mechanism, not the clock or the riding
 * time:
 *   - virtual threads: one thread per worker, one operation is a call on a LockedStation;
 *   - Pekko: one ThroughputWorker actor per worker, one operation is a message round trip
 *     to a StationActor.
 * Both use the same stations, the same trips and the same number of workers.
 *
 * Per scenario and model we run one warm-up run, then RUNS measured runs, all in the same JVM. The
 * table shows the median of the measured runs, and their range (lowest to highest).
 */
public final class BenchmarkMain {

    /** Progress while the benchmark runs; the totals are printed as a table at the end. */
    private static final Logger log = LoggerFactory.getLogger(BenchmarkMain.class);

    private static final long SEED = 42;
    private static final int STATIONS = 100;
    /** Concurrent workers: one virtual thread or one actor each. */
    private static final int WORKERS = 1_000;
    private static final int TRIPS_PER_WORKER = 1_000;
    /**
     * Docks per station: far more than the 1.000.000 trips, half full at the start. So no
     * station ever runs empty or full, every rent and every return succeeds, and both models
     * do exactly the same amount of work. (Empty and full stations are what the simulation
     * measures; here they would only add noise.)
     */
    private static final int CAPACITY = 10_000_000;
    /**
     * How every number is printed: the Belgian way, with periods between thousands and a
     * comma for decimals (1.000.000 and 0,54). Fixed, so the output looks the same on every
     * machine, whatever its own language settings.
     */
    private static final Locale NUMBERS = Locale.forLanguageTag("nl-BE");
    /** Measured runs per scenario and model, after the warm-up run. Odd, so the median is one run. */
    private static final int RUNS = 5;

    /** One run of one model: returns the operations per second. The label is for the log. */
    private interface Run {
        double run(String label) throws InterruptedException, ExecutionException;
    }

    private BenchmarkMain() {
    }

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        // Start SLF4J (and so Logback) now, on this thread. Otherwise Pekko's first log message
        // arrives from another thread while SLF4J is still starting up, and SLF4J prints a
        // warning that it had to hold that message back and "replay" it.
        LoggerFactory.getILoggerFactory();

        System.out.printf(NUMBERS, "Throughput: %d stations, %,d workers x %,d trips, 1 warm-up + %d runs, %d CPUs, Java %s%n",
                STATIONS, WORKERS, TRIPS_PER_WORKER, RUNS,
                Runtime.getRuntime().availableProcessors(), Runtime.version());

        // UNIFORM spreads the operations over all stations (H1). RUSH_HOUR sends 80% of the
        // returns to 3 central stations, so 40% of all operations hit 3 stations: the same
        // 3 mailboxes or the same 3 locks (H2: contention).
        // Every run logs a line when it is done; the table comes at the end.
        StringBuilder table = new StringBuilder("%n%-10s %-9s %14s %24s%n".formatted(
                "scenario", "model", "median ops/s", "range ops/s"));
        for (Scenario scenario : Scenario.values()) {
            // Generating a million trips takes a few seconds, so do it once per scenario.
            // Every run gets the same trips, but fresh stations (a run changes their counts).
            log.info(String.format(NUMBERS, "%s: generating %,d trips", scenario, WORKERS * TRIPS_PER_WORKER));
            List<Trip> trips = trips(scenario);

            table.append(row(scenario, "Pekko", measure(label -> pekko(scenario, trips, label))));
            table.append(row(scenario, "vthreads", measure(label -> virtualThreads(scenario, trips, label))));
        }
        System.out.print(table);
    }

    /**
     * One warm-up run, then RUNS measured runs; returns the measured ops/s, sorted.
     *
     * Why a warm-up: the JVM starts by interpreting the code and only compiles the parts that
     * run often (the JIT compiler). The first run is slower for that reason alone, so it is
     * logged but not counted.
     */
    private static List<Double> measure(Run run) throws InterruptedException, ExecutionException {
        System.gc(); // start from a similar heap, so garbage from the previous run does not count
        run.run("warm-up");
        List<Double> measured = new ArrayList<>(RUNS);
        for (int i = 1; i <= RUNS; i++) {
            System.gc();
            measured.add(run.run("run " + i + "/" + RUNS));
        }
        measured.sort(null); // natural order: lowest first
        return measured;
    }

    /**
     * One line of the table. The median (the middle run) is less sensitive to one unlucky run
     * than the average; the range shows how much the runs differ.
     */
    private static String row(Scenario scenario, String model, List<Double> sorted) {
        return String.format(NUMBERS, "%-10s %-9s %,14.0f %,11.0f - %,10.0f%n",
                scenario, model, sorted.get(sorted.size() / 2), sorted.getFirst(), sorted.getLast());
    }

    // ---- Pekko ----

    /** One run with actors: returns the number of operations per second. */
    private static double pekko(Scenario scenario, List<Trip> trips, String label) {
        List<Station> stationList = bigStations();

        // The same bridge as PekkoSimulation: the guardian completes the future with the
        // measured wall time, and this thread waits for it.
        CompletableFuture<Long> wallNanos = new CompletableFuture<>();
        ActorSystem<ThroughputWorker.Done> system =
                ActorSystem.create(coordinator(stationList, trips, wallNanos), "throughput");
        system.getWhenTerminated().toCompletableFuture().join();
        return opsPerSecond("Pekko", scenario, label, trips, wallNanos.join());
    }

    /**
     * The guardian: spawns a StationActor per station, then starts the clock and spawns the
     * workers, and stops the clock when the last worker reports Done.
     */
    private static Behavior<ThroughputWorker.Done> coordinator(List<Station> stationList, List<Trip> trips,
                                                               CompletableFuture<Long> wallNanos) {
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

            // The guardian's own counters. Arrays, because a lambda can only use local variables
            // that never change; only this actor's message handling touches them.
            int[] done = {0};
            int[] failures = {0};
            return Behaviors.receive((ctx, finished) -> {
                failures[0] += finished.failures();
                if (++done[0] < WORKERS) {
                    return Behaviors.same();
                }
                long wall = System.nanoTime() - start;
                if (failures[0] > 0) {
                    wallNanos.completeExceptionally(
                            new IllegalStateException(failures[0] + " operations failed: a station ran empty or full"));
                } else {
                    wallNanos.complete(wall);
                }
                ctx.getSystem().terminate();
                return Behaviors.stopped();
            });
        });
    }

    // ---- Virtual threads ----

    /** One run with virtual threads: returns the number of operations per second. */
    private static double virtualThreads(Scenario scenario, List<Trip> trips, String label)
            throws InterruptedException, ExecutionException {
        List<Station> stationList = bigStations();
        Map<String, LockedStation> stations = new HashMap<>();
        for (Station station : stationList) {
            stations.put(station.id(), new LockedStation(station));
        }

        List<Future<?>> workers = new ArrayList<>(WORKERS);
        long start = System.nanoTime();
        // One virtual thread per worker; close() waits until every worker is done.
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int w = 0; w < WORKERS; w++) {
                List<Trip> plan = plan(trips, w);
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

        return opsPerSecond("vthreads", scenario, label, trips, wallNanos);
    }

    // ---- Shared by both Pekko & VT ----

    /**
     * The same origins and destinations as a simulation of this scenario would use; only the
     * departure times are ignored.
     */
    private static List<Trip> trips(Scenario scenario) {
        return TripSchedule.generate(scenario, CityMap.of(bigStations()), WORKERS * TRIPS_PER_WORKER,
                        Duration.ofHours(1), SEED)
                .stream().map(ScheduledTrip::trip).toList();
    }

    /** Worker w gets its own slice of the trips. */
    private static List<Trip> plan(List<Trip> trips, int w) {
        return trips.subList(w * TRIPS_PER_WORKER, (w + 1) * TRIPS_PER_WORKER);
    }

    /** Operations per second of one run, and a log line with how it went. */
    private static double opsPerSecond(String model, Scenario scenario, String label, List<Trip> trips,
                                       long wallNanos) {
        long operations = 2L * trips.size(); // one rent and one return per trip
        double opsPerSecond = operations / (wallNanos / 1e9);
        log.info(String.format(NUMBERS, "%s, %s, %s: %,d operations in %.2f s = %,.0f ops/s",
                model, scenario, label, operations, wallNanos / 1e9, opsPerSecond));
        return opsPerSecond;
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
