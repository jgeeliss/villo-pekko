package be.villo.benchmarks;

import be.villo.domain.CityMap;
import be.villo.domain.Numbers;
import be.villo.domain.Station;
import be.villo.domain.TimeScale;
import be.villo.domain.Trip;
import be.villo.domain.TripOutcome;
import be.villo.pekko.CyclistActor;
import be.villo.pekko.StationActor;
import be.villo.vthreads.Cyclist;
import be.villo.vthreads.LockedStation;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.AskPattern;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToDoubleFunction;

/**
 * The scaling benchmark (H3): up to 1.000.000 cyclists are riding at the same moment. How much memory
 * does one riding cyclist cost?
 *
 *   mvn -pl benchmarks exec:java "-Dexec.args=scaling"
 *
 * Uses the real simulation code of both models, so the extra heap while everyone rides is
 * what a riding cyclist really costs:
 *   - Pekko: CyclistActor and StationActor. A riding cyclist is an actor waiting for its
 *     Arrived timer: the actor object, its mailbox and one scheduled message. No thread.
 *   - virtual threads: Cyclist and LockedStation. A riding cyclist is a virtual thread parked
 *     in Thread.sleep; its stack (the method calls it is in the middle of) is kept on the heap
 *     while it sleeps.
 *
 * One run:
 *   1. Set up the stations (huge capacity, so nobody fails or re-routes) and measure the heap
 *      after a garbage collection: the baseline.
 *   2. Start all cyclists at once. Each rides to the station farthest from its origin, and time
 *      runs just fast enough that even the shortest ride takes MIN_RIDE of real time.
 *   3. As soon as all bikes are out of the stations, everyone is riding: measure the heap again.
 *      (Riding heap - baseline) / cyclists = bytes per cyclist.
 *   4. Wait until every trip is done.
 */
final class Scaling {

    private static final Logger log = LoggerFactory.getLogger(Scaling.class);

    /** Riding cyclists per run: from 10.000 to the 1.000.000 of H3. */
    private static final List<Integer> SIZES = List.of(10_000, 100_000, 1_000_000);
    /** Measured runs per model and size, after one warm-up run. Odd, so the median is one run. */
    private static final int RUNS = 3;
    /**
     * Real time of the shortest ride. Long enough that starting every cyclist takes less: if a
     * ride ended before the last cyclist started, not everyone would be riding at the measurement.
     */
    private static final Duration MIN_RIDE = Duration.ofSeconds(15);

    /**
     * What one run measured, by one model ("Pekko" or "vthreads").
     *   baselineBytes: used heap after a GC, stations ready, no cyclists yet;
     *   ridingBytes: used heap after a GC, all cyclists riding;
     *   rampNanos: from starting the first cyclist until all bikes were out;
     *   wallNanos: from starting the first cyclist until the last trip was done;
     *   platformThreads: live OS threads while everyone was riding;
     *   finishedEarly: trips already done at the measurement (should be 0);
     *   completed: trips completed in the end (should be all of them).
     */
    record Result(String model, int cyclists, long baselineBytes, long ridingBytes, long rampNanos, long wallNanos,
                  int platformThreads, int finishedEarly, int completed) {

        double bytesPerCyclist() {
            return (ridingBytes - baselineBytes) / (double) cyclists;
        }
    }

    /** Only static methods: no instances. */
    private Scaling() {
    }

    /** One run of one model with this many cyclists: pekko or virtualThreads. */
    private interface Model {
        Result run(int cyclists) throws InterruptedException;
    }

    /**
     * Per model: one warm-up run at the largest size, then RUNS runs per size. Logs every run,
     * then prints the table (medians) and writes the CSV files. About 10 minutes.
     */
    static void run() throws InterruptedException {
        System.out.printf(Numbers.FORMAT, "Scaling: %d stations, %s riding cyclists, 1 warm-up + %d runs,"
                        + " shortest ride %d s, %d CPUs, max heap %,d MB, Java %s%n",
                ThroughputRun.STATIONS, SIZES.stream().map(n -> String.format(Numbers.FORMAT, "%,d", n)).toList(),
                RUNS, MIN_RIDE.toSeconds(), Runtime.getRuntime().availableProcessors(),
                Runtime.getRuntime().maxMemory() >> 20, Runtime.version());

        Map<String, Model> models = new LinkedHashMap<>(); // keeps Pekko first
        models.put("Pekko", Scaling::pekko);
        models.put("vthreads", Scaling::virtualThreads);

        List<List<Object>> runRows = new ArrayList<>();
        StringBuilder table = new StringBuilder("%n%-9s %10s %14s %16s %10s %10s%n".formatted(
                "model", "cyclists", "bytes/cyclist", "extra heap (MB)", "ramp (ms)", "OS threads"));
        List<List<Object>> summaryRows = new ArrayList<>();
        for (Map.Entry<String, Model> model : models.entrySet()) {
            // Warm up at the largest size: enough calls for the JIT to compile the cyclist code.
            // Interpreted code keeps bigger frames on a stack, so a cold first run would make the
            // virtual threads look more expensive than they are.
            Result warmUp = model.getValue().run(SIZES.getLast());
            log(warmUp, "warm-up");
            runRows.add(runRow(warmUp, 0, true));

            for (int size : SIZES) {
                List<Result> measured = new ArrayList<>(RUNS);
                for (int run = 1; run <= RUNS; run++) {
                    Result result = model.getValue().run(size);
                    log(result, "run " + run + "/" + RUNS);
                    runRows.add(runRow(result, run, false));
                    measured.add(result);
                }

                // The median per column, like the throughput benchmark.
                double perCyclist = median(measured, Result::bytesPerCyclist);
                double extraMb = perCyclist * size / 1048576.0;
                double ramp = median(measured, r -> r.rampNanos() / 1e6);
                double wall = median(measured, r -> r.wallNanos() / 1e6);
                double threads = median(measured, r -> (double) r.platformThreads());
                table.append(String.format(Numbers.FORMAT, "%-9s %,10d %,14.0f %,16.1f %,10.0f %10.0f%n",
                        model.getKey(), size, perCyclist, extraMb, ramp, threads));
                summaryRows.add(List.of(model.getKey(), size, RUNS, perCyclist, extraMb, ramp, wall, threads));
            }
        }
        System.out.print(table);

        Path runsFile = BenchmarkMain.RESULTS.resolve("scaling-runs.csv");
        Path summaryFile = BenchmarkMain.RESULTS.resolve("scaling-summary.csv");
        Csv.write(runsFile,
                List.of("model", "cyclists", "run", "warmup", "baseline_mb", "riding_mb", "bytes_per_cyclist",
                        "ramp_ms", "wall_ms", "platform_threads", "finished_early", "completed"),
                runRows);
        Csv.write(summaryFile,
                List.of("model", "cyclists", "runs", "median_bytes_per_cyclist", "median_extra_heap_mb",
                        "median_ramp_ms", "median_wall_ms", "median_platform_threads"),
                summaryRows);
        System.out.printf("%nWrote %s%n  and %s%n", runsFile, summaryFile);
    }

    /** One line of scaling-runs.csv: heap in MB, times in ms. */
    private static List<Object> runRow(Result r, int run, boolean warmUp) {
        return List.of(r.model(), r.cyclists(), run, warmUp, r.baselineBytes() / 1048576.0,
                r.ridingBytes() / 1048576.0, r.bytesPerCyclist(), r.rampNanos() / 1e6, r.wallNanos() / 1e6,
                r.platformThreads(), r.finishedEarly(), r.completed());
    }

    /** The median of one value over the runs (RUNS is odd, so the middle one). */
    private static double median(List<Result> runs, ToDoubleFunction<Result> value) {
        return BenchmarkMain.median(runs.stream().map(value::applyAsDouble).sorted().toList());
    }

    // ---- Pekko ----

    /** One run with actors: one CyclistActor per cyclist, against StationActors. */
    private static Result pekko(int cyclists) throws InterruptedException {
        List<Station> stationList = ThroughputRun.bigStations();
        CityMap map = CityMap.of(stationList);
        List<Trip> trips = trips(map, cyclists);
        TimeScale timeScale = timeScale(map, trips);
        int bikesBefore = stationList.stream().mapToInt(Station::bikes).sum();

        // The guardian completes ready once the stations exist, and allDone when the last trip
        // has reported. The counters are written by the outcomes actor and read by this thread.
        CompletableFuture<Map<String, ActorRef<StationActor.Command>>> ready = new CompletableFuture<>();
        CompletableFuture<Void> allDone = new CompletableFuture<>();
        AtomicInteger finished = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();

        ActorSystem<Start> system = ActorSystem.create(
                guardian(stationList, trips, map, timeScale, ready, finished, completed, allDone), "scaling");
        try {
            Map<String, ActorRef<StationActor.Command>> stations = ready.join();
            long baseline = usedHeapAfterGc();
            logBaseline("Pekko", cyclists, baseline);

            long start = System.nanoTime();
            system.tell(Start.START);
            // Same check as the virtual-threads run, but the bike counts have to be asked.
            while (bikesBefore - bikes(system, stations) + finished.get() < cyclists) {
                Thread.sleep(5);
            }
            long ramp = System.nanoTime() - start;
            int early = finished.get();
            int threads = ManagementFactory.getThreadMXBean().getThreadCount();
            long riding = usedHeapAfterGc();
            logRiding("Pekko", ramp, riding);

            waitForTrips("Pekko", finished, cyclists);
            allDone.join();
            long wall = System.nanoTime() - start;
            return new Result("Pekko", cyclists, baseline, riding, ramp, wall, threads, early, completed.get());
        } finally {
            system.terminate();
            system.getWhenTerminated().toCompletableFuture().join();
        }
    }

    /** The one message the guardian gets: start all cyclists. Sent after the baseline. */
    private enum Start { START }

    /**
     * The guardian: spawns the stations and an actor that counts the outcomes, then waits for
     * Start to spawn every cyclist. Two steps, so the baseline is measured with the stations
     * there but no cyclists yet.
     */
    private static Behavior<Start> guardian(List<Station> stationList, List<Trip> trips, CityMap map,
                                            TimeScale timeScale,
                                            CompletableFuture<Map<String, ActorRef<StationActor.Command>>> ready,
                                            AtomicInteger finished, AtomicInteger completed,
                                            CompletableFuture<Void> allDone) {
        return Behaviors.setup(context -> {
            Map<String, ActorRef<StationActor.Command>> refs = new HashMap<>();
            stationList.forEach(s -> refs.put(s.id(), context.spawn(StationActor.create(s), "station-" + s.id())));
            Map<String, ActorRef<StationActor.Command>> stations = Map.copyOf(refs);

            // Every CyclistActor reports its TripOutcome here.
            ActorRef<TripOutcome> outcomes = context.spawn(Behaviors.receiveMessage(outcome -> {
                if (outcome instanceof TripOutcome.Completed) {
                    completed.incrementAndGet();
                }
                if (finished.incrementAndGet() == trips.size()) {
                    allDone.complete(null);
                }
                return Behaviors.same();
            }), "outcomes");

            ready.complete(stations);
            return Behaviors.receive((ctx, start) -> {
                for (Trip trip : trips) {
                    ctx.spawn(CyclistActor.create(trip, map, stations, timeScale, outcomes), trip.cyclistId());
                }
                return Behaviors.same();
            });
        });
    }

    /**
     * Bikes still docked, over all stations. This thread cannot read an actor's state, so it
     * asks every StationActor (GetStatus) and waits for the replies.
     */
    private static int bikes(ActorSystem<?> system, Map<String, ActorRef<StationActor.Command>> stations) {
        List<CompletableFuture<StationActor.StationStatus>> replies = stations.values().stream()
                .map(ref -> AskPattern.<StationActor.Command, StationActor.StationStatus>ask(
                                ref, StationActor.GetStatus::new, Duration.ofSeconds(30), system.scheduler())
                        .toCompletableFuture())
                .toList();
        return replies.stream().mapToInt(r -> r.join().bikes()).sum();
    }

    // ---- Virtual threads ----

    /** One run with virtual threads: one thread per cyclist, running Cyclist.ride(). */
    private static Result virtualThreads(int cyclists) throws InterruptedException {
        List<Station> stationList = ThroughputRun.bigStations();
        CityMap map = CityMap.of(stationList);
        List<Trip> trips = trips(map, cyclists);
        TimeScale timeScale = timeScale(map, trips);
        Map<String, LockedStation> stations = new HashMap<>();
        stationList.forEach(s -> stations.put(s.id(), new LockedStation(s)));
        int bikesBefore = bikes(stations);

        // Counted by the cyclist threads, read by this thread: atomic, so no lock is needed.
        AtomicInteger finished = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        long baseline = usedHeapAfterGc();
        logBaseline("vthreads", cyclists, baseline);

        long start = System.nanoTime();
        long ramp;
        int early;
        int threads;
        long riding;
        // close() at the end of the block waits until every cyclist is done.
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Trip trip : trips) {
                Cyclist cyclist = new Cyclist(trip, map, stations, timeScale);
                executor.submit(() -> {
                    try {
                        if (cyclist.ride() instanceof TripOutcome.Completed) {
                            completed.incrementAndGet();
                        }
                    } finally {
                        finished.incrementAndGet();
                    }
                    return null;
                });
            }
            // Everyone is riding when every bike is out. Trips that already ended count too:
            // otherwise a slow start would make this wait forever.
            while (bikesBefore - bikes(stations) + finished.get() < cyclists) {
                Thread.sleep(5);
            }
            ramp = System.nanoTime() - start;
            early = finished.get();
            threads = ManagementFactory.getThreadMXBean().getThreadCount();
            riding = usedHeapAfterGc();
            logRiding("vthreads", ramp, riding);

            waitForTrips("vthreads", finished, cyclists);
        }
        long wall = System.nanoTime() - start;
        return new Result("vthreads", cyclists, baseline, riding, ramp, wall, threads, early, completed.get());
    }

    /** Bikes still docked, over all stations. */
    private static int bikes(Map<String, LockedStation> stations) {
        return stations.values().stream().mapToInt(LockedStation::bikes).sum();
    }

    // ---- Shared ----

    /**
     * cyclists trips: cyclist k starts at station k mod 100 and rides to the station farthest
     * from there. Farthest, so the rides are as long as possible: plenty of time to measure.
     */
    private static List<Trip> trips(CityMap map, int cyclists) {
        List<String> ids = map.stationIds().stream().sorted().toList();
        Map<String, String> farthest = new HashMap<>();
        for (String from : ids) {
            farthest.put(from, ids.stream()
                    .max(Comparator.comparingDouble(to -> map.distanceMeters(from, to)))
                    .orElseThrow());
        }
        List<Trip> trips = new ArrayList<>(cyclists);
        for (int k = 0; k < cyclists; k++) {
            String origin = ids.get(k % ids.size());
            trips.add(new Trip("cyclist-" + k, origin, farthest.get(origin)));
        }
        return trips;
    }

    /** Speeds time up just so much that the shortest of the trips takes MIN_RIDE of real time. */
    private static TimeScale timeScale(CityMap map, List<Trip> trips) {
        long shortest = trips.stream()
                .mapToLong(t -> map.rideTime(t.originId(), t.destinationId()).toNanos())
                .min().orElseThrow();
        return new TimeScale((double) shortest / MIN_RIDE.toNanos());
    }

    /**
     * Used heap after garbage collection, so only what is still in use counts. A few times,
     * because one System.gc() does not always clean up everything. Virtual-thread stacks live
     * on the heap, so they are included.
     */
    private static long usedHeapAfterGc() {
        for (int i = 0; i < 3; i++) {
            System.gc();
        }
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    // ---- Progress ----

    /** Step 1 done: stations ready, no cyclists yet. */
    private static void logBaseline(String model, int cyclists, long baseline) {
        log.info(String.format(Numbers.FORMAT, "%s, %,d cyclists: baseline heap %,.1f MB, starting the cyclists",
                model, cyclists, baseline / 1048576.0));
    }

    /** Steps 2 and 3 done: everyone is riding and the heap is measured. */
    private static void logRiding(String model, long rampNanos, long riding) {
        log.info(String.format(Numbers.FORMAT, "%s: all riding after %,.0f ms, heap %,.1f MB, waiting for the trips",
                model, rampNanos / 1e6, riding / 1048576.0));
    }

    /**
     * Step 4: waits until every trip is done, with a progress line every 5 seconds. The rides
     * take 15 seconds or more, so otherwise nothing would happen on the screen for a while.
     */
    private static void waitForTrips(String model, AtomicInteger finished, int cyclists) throws InterruptedException {
        long nextLog = System.nanoTime() + 5_000_000_000L;
        while (finished.get() < cyclists) {
            Thread.sleep(100);
            if (System.nanoTime() >= nextLog) {
                log.info(String.format(Numbers.FORMAT, "%s: %,d of %,d trips done", model, finished.get(), cyclists));
                nextLog += 5_000_000_000L;
            }
        }
    }

    /** One log line per run; fails the run if not every trip completed. */
    private static void log(Result r, String label) {
        log.info(String.format(Numbers.FORMAT,
                "%s, %,d cyclists, " + label + ": heap +%,.1f MB = %,.0f bytes/cyclist, ramp %,.0f ms, wall %,.0f ms, %d OS threads%s",
                r.model(), r.cyclists(), (r.ridingBytes() - r.baselineBytes()) / 1048576.0, r.bytesPerCyclist(),
                r.rampNanos() / 1e6, r.wallNanos() / 1e6, r.platformThreads(),
                r.finishedEarly() > 0 ? ", WARNING: " + r.finishedEarly() + " finished before the measurement" : ""));
        if (r.completed() != r.cyclists()) {
            throw new IllegalStateException("only %d of %d trips completed".formatted(r.completed(), r.cyclists()));
        }
    }
}
