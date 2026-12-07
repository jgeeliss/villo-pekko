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

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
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
 *   mvn -pl benchmarks exec:java                               (throughput is the default)
 *   mvn -pl benchmarks exec:java "-Dexec.args=throughput"
 *   mvn -pl benchmarks exec:java "-Dexec.args=simulation"      (see SimulationBenchmark)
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
 *
 * Besides throughput, every operation's latency is measured: how long one rent or return
 * takes, including waiting (for the lock, or in the station's mailbox). The table shows
 * p50 (half of the operations are faster) and p99 (the slowest 1% take at least this long).
 *
 * Besides the table, the numbers go to two CSV files in results/, for spreadsheets and charts:
 *   - throughput-runs.csv: every run, the warm-up included (marked as such);
 *   - throughput-summary.csv: one line per scenario and model, the same numbers as the table.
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
    /** Measured runs per scenario and model, after the warm-up run. Odd, so the median is one run. */
    private static final int RUNS = 5;
    /** Where the CSV files go: relative, so in the directory Maven was started from. */
    static final Path RESULTS = Path.of("results");

    /** One run of one model. The label is for the log. */
    private interface Run {
        RunResult run(String label) throws InterruptedException, ExecutionException;
    }

    /** What one run measured: how many operations in how much time, and the p50 and p99 latency. */
    private record RunResult(long operations, long wallNanos, long p50Nanos, long p99Nanos) {
        double opsPerSecond() {
            return operations / (wallNanos / 1e9);
        }
    }

    /** All runs of one scenario and model: the warm-up run, and the RUNS measured runs. */
    private record Measurement(RunResult warmUp, List<RunResult> runs) {}

    /**
     * The medians and range of the measured runs: one line of the table and of the summary CSV.
     * The median (the middle run) is less sensitive to one unlucky run than the average; the
     * range shows how much the runs differ. Each column takes its own median: the run with the
     * median ops/s need not be the run with the median p99.
     */
    private record Summary(double medianOps, double minOps, double maxOps, double p50Micros, double p99Micros) {
        static Summary of(List<RunResult> runs) {
            List<Double> ops = runs.stream().map(RunResult::opsPerSecond).sorted().toList();
            return new Summary(median(ops), ops.getFirst(), ops.getLast(),
                    median(runs.stream().map(r -> r.p50Nanos() / 1e3).sorted().toList()),
                    median(runs.stream().map(r -> r.p99Nanos() / 1e3).sorted().toList()));
        }
    }

    private BenchmarkMain() {
    }

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        // Start SLF4J (and so Logback) now, on this thread. Otherwise Pekko's first log message
        // arrives from another thread while SLF4J is still starting up, and SLF4J prints a
        // warning that it had to hold that message back and "replay" it.
        LoggerFactory.getILoggerFactory();

        // Which benchmark: the first argument, "-Dexec.args=throughput".
        String benchmark = args.length > 0 ? args[0] : "throughput";
        switch (benchmark) {
            case "throughput" -> throughput();
            case "simulation" -> SimulationBenchmark.run();
            default -> {
                System.err.println("unknown benchmark '" + benchmark + "', expected: throughput or simulation");
                System.exit(2);
            }
        }
    }

    /**
     * Every scenario, both models: warm-up and RUNS measured runs each. Logs every run, prints
     * the table at the end and writes the CSV files.
     */
    private static void throughput() throws InterruptedException, ExecutionException {
        System.out.printf(Numbers.FORMAT, "Throughput: %d stations, %,d workers x %,d trips, 1 warm-up + %d runs, %d CPUs, Java %s%n",
                STATIONS, WORKERS, TRIPS_PER_WORKER, RUNS,
                Runtime.getRuntime().availableProcessors(), Runtime.version());

        // UNIFORM spreads the operations over all stations (H1). RUSH_HOUR sends 80% of the
        // returns to 3 central stations, so 40% of all operations hit 3 stations: the same
        // 3 mailboxes or the same 3 locks (H2: contention).
        // Every run logs a line when it is done; the table comes at the end.
        StringBuilder table = new StringBuilder("%n%-10s %-9s %14s %24s %10s %10s%n".formatted(
                "scenario", "model", "median ops/s", "range ops/s", "p50 (us)", "p99 (us)"));
        List<List<Object>> runRows = new ArrayList<>();
        List<List<Object>> summaryRows = new ArrayList<>();
        for (Scenario scenario : Scenario.values()) {
            // Generating a million trips takes a few seconds, so do it once per scenario.
            // Every run gets the same trips, but fresh stations (a run changes their counts).
            log.info(String.format(Numbers.FORMAT, "%s: generating %,d trips", scenario, WORKERS * TRIPS_PER_WORKER));
            List<Trip> trips = trips(scenario);

            Map<String, Measurement> byModel = new LinkedHashMap<>(); // keeps Pekko first
            byModel.put("Pekko", measure(label -> pekko(scenario, trips, label)));
            byModel.put("vthreads", measure(label -> virtualThreads(scenario, trips, label)));

            byModel.forEach((model, measurement) -> {
                Summary summary = Summary.of(measurement.runs());
                table.append(String.format(Numbers.FORMAT, "%-10s %-9s %,14.0f %,11.0f - %,10.0f %,10.1f %,10.1f%n",
                        scenario, model, summary.medianOps(), summary.minOps(), summary.maxOps(),
                        summary.p50Micros(), summary.p99Micros()));
                // Run 0 is the warm-up.
                runRows.add(runRow(model, scenario, 0, true, measurement.warmUp()));
                for (int i = 0; i < measurement.runs().size(); i++) {
                    runRows.add(runRow(model, scenario, i + 1, false, measurement.runs().get(i)));
                }
                summaryRows.add(List.of(model, scenario, WORKERS, TRIPS_PER_WORKER, RUNS,
                        summary.medianOps(), summary.minOps(), summary.maxOps(),
                        summary.p50Micros(), summary.p99Micros()));
            });
        }
        System.out.print(table);

        Path runsFile = RESULTS.resolve("throughput-runs.csv");
        Path summaryFile = RESULTS.resolve("throughput-summary.csv");
        Csv.write(runsFile,
                List.of("model", "scenario", "run", "warmup", "workers", "trips_per_worker", "operations",
                        "wall_ms", "ops_per_s", "p50_us", "p99_us"),
                runRows);
        Csv.write(summaryFile,
                List.of("model", "scenario", "workers", "trips_per_worker", "runs", "median_ops_per_s",
                        "min_ops_per_s", "max_ops_per_s", "median_p50_us", "median_p99_us"),
                summaryRows);
        System.out.printf("%nWrote %s%n  and %s%n", runsFile, summaryFile);
    }

    /**
     * One warm-up run, then RUNS measured runs.
     *
     * Why a warm-up: the JVM starts by interpreting the code and only compiles the parts that
     * run often (the JIT compiler). The first run is slower for that reason alone, so it is
     * kept apart: only in the runs CSV, not in the table or the summary.
     */
    private static Measurement measure(Run run) throws InterruptedException, ExecutionException {
        System.gc(); // start from a similar heap, so garbage from the previous run does not count
        RunResult warmUp = run.run("warm-up");
        List<RunResult> measured = new ArrayList<>(RUNS);
        for (int i = 1; i <= RUNS; i++) {
            System.gc();
            measured.add(run.run("run " + i + "/" + RUNS));
        }
        return new Measurement(warmUp, measured);
    }

    /** One line of throughput-runs.csv: plain numbers, wall time in ms, latencies in us. */
    private static List<Object> runRow(String model, Scenario scenario, int run, boolean warmUp, RunResult r) {
        return List.of(model, scenario, run, warmUp, WORKERS, TRIPS_PER_WORKER, r.operations(),
                r.wallNanos() / 1e6, r.opsPerSecond(), r.p50Nanos() / 1e3, r.p99Nanos() / 1e3);
    }

    /** The middle value of a sorted list (RUNS is odd, so there is exactly one). */
    private static double median(List<Double> sorted) {
        return sorted.get(sorted.size() / 2);
    }

    // ---- Pekko ----

    /** One run with actors. */
    private static RunResult pekko(Scenario scenario, List<Trip> trips, String label) {
        List<Station> stationList = bigStations();

        // The same bridge as PekkoSimulation: the guardian completes the future with what it
        // measured, and this thread waits for it.
        CompletableFuture<Measured> measured = new CompletableFuture<>();
        ActorSystem<ThroughputWorker.Done> system =
                ActorSystem.create(coordinator(stationList, trips, measured), "throughput");
        system.getWhenTerminated().toCompletableFuture().join();
        return result("Pekko", scenario, label, trips, measured.join().wallNanos(), measured.join().latencies());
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

    /** One run with virtual threads. */
    private static RunResult virtualThreads(Scenario scenario, List<Trip> trips, String label)
            throws InterruptedException, ExecutionException {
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

        return result("vthreads", scenario, label, trips, wallNanos, latencies);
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

    /** The result of one run, and a log line with how it went. */
    private static RunResult result(String model, Scenario scenario, String label, List<Trip> trips,
                                    long wallNanos, List<Latencies> latencies) {
        long operations = 2L * trips.size(); // one rent and one return per trip
        long[] sorted = Latencies.mergeSorted(latencies);
        RunResult result = new RunResult(operations, wallNanos,
                Latencies.percentile(sorted, 0.50), Latencies.percentile(sorted, 0.99));
        log.info(String.format(Numbers.FORMAT, "%s, %s, %s: %,d operations in %.2f s = %,.0f ops/s, p50 %,.1f us, p99 %,.1f us",
                model, scenario, label, operations, wallNanos / 1e9, result.opsPerSecond(),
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
