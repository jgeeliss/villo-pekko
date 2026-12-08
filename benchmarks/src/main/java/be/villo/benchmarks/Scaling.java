package be.villo.benchmarks;

import be.villo.domain.CityMap;
import be.villo.domain.Numbers;
import be.villo.domain.Station;
import be.villo.domain.TimeScale;
import be.villo.domain.Trip;
import be.villo.domain.TripOutcome;
import be.villo.vthreads.Cyclist;
import be.villo.vthreads.LockedStation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The scaling benchmark (H3): CYCLISTS cyclists are riding at the same moment. How much memory
 * does one riding cyclist cost?
 *
 *   mvn -pl benchmarks exec:java "-Dexec.args=scaling"
 *
 * Uses the real simulation code: Cyclist and LockedStation. A riding cyclist is a virtual
 * thread parked in Thread.sleep; its stack (the method calls it is in the middle of) is kept
 * on the heap while it sleeps. So the extra heap while everyone rides is what the riding costs.
 *
 * One run:
 *   1. Set up the stations (huge capacity, so nobody fails or re-routes) and measure the heap
 *      after a garbage collection: the baseline.
 *   2. Start all cyclists at once. Each rides to the station farthest from its origin, and time
 *      runs just fast enough that even the shortest ride takes MIN_RIDE of real time.
 *   3. As soon as all bikes are out of the stations, everyone is riding: measure the heap again.
 *      (Riding heap - baseline) / cyclists = bytes per cyclist.
 *   4. Wait until every trip is done.
 *
 * For now only virtual threads and one size; Pekko and more sizes follow.
 */
final class Scaling {

    private static final Logger log = LoggerFactory.getLogger(Scaling.class);

    private static final int CYCLISTS = 100_000;
    /**
     * Real time of the shortest ride. Long enough that starting every cyclist takes less: if a
     * ride ended before the last cyclist started, not everyone would be riding at the measurement.
     */
    private static final Duration MIN_RIDE = Duration.ofSeconds(15);

    /**
     * What one run measured.
     *   baselineBytes: used heap after a GC, stations ready, no cyclists yet;
     *   ridingBytes: used heap after a GC, all cyclists riding;
     *   rampNanos: from starting the first cyclist until all bikes were out;
     *   wallNanos: from starting the first cyclist until the last trip was done;
     *   platformThreads: live OS threads while everyone was riding;
     *   finishedEarly: trips already done at the measurement (should be 0);
     *   completed: trips completed in the end (should be all of them).
     */
    record Result(int cyclists, long baselineBytes, long ridingBytes, long rampNanos, long wallNanos,
                  int platformThreads, int finishedEarly, int completed) {

        double bytesPerCyclist() {
            return (ridingBytes - baselineBytes) / (double) cyclists;
        }
    }

    /** Only static methods: no instances. */
    private Scaling() {
    }

    static void run() throws InterruptedException {
        System.out.printf(Numbers.FORMAT, "Scaling: %d stations, %,d riding cyclists, shortest ride %d s, %d CPUs,"
                        + " max heap %,d MB, Java %s%n",
                ThroughputRun.STATIONS, CYCLISTS, MIN_RIDE.toSeconds(), Runtime.getRuntime().availableProcessors(),
                Runtime.getRuntime().maxMemory() >> 20, Runtime.version());
        log(virtualThreads(CYCLISTS));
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
        }
        long wall = System.nanoTime() - start;
        return new Result(cyclists, baseline, riding, ramp, wall, threads, early, completed.get());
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

    /** One log line per run; fails the run if not every trip completed. */
    private static void log(Result r) {
        log.info(String.format(Numbers.FORMAT,
                "vthreads, %,d cyclists: heap +%,.1f MB = %,.0f bytes/cyclist, ramp %,.0f ms, wall %,.0f ms, %d OS threads%s",
                r.cyclists(), (r.ridingBytes() - r.baselineBytes()) / 1048576.0, r.bytesPerCyclist(),
                r.rampNanos() / 1e6, r.wallNanos() / 1e6, r.platformThreads(),
                r.finishedEarly() > 0 ? ", WARNING: " + r.finishedEarly() + " finished before the measurement" : ""));
        if (r.completed() != r.cyclists()) {
            throw new IllegalStateException("only %d of %d trips completed".formatted(r.completed(), r.cyclists()));
        }
    }
}
