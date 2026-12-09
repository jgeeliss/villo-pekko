package be.villo.benchmarks;

import be.villo.benchmarks.BenchmarkMain.Measurement;
import be.villo.benchmarks.BenchmarkMain.Summary;
import be.villo.benchmarks.ThroughputRun.Result;
import be.villo.domain.CityMap;
import be.villo.domain.Numbers;
import be.villo.domain.Trip;
import be.villo.domain.TripSchedule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutionException;

/**
 * The contention sweep (H2): the throughput benchmark again, but with the contention turned up
 * step by step.
 *
 *   mvn -pl benchmarks exec:java "-Dexec.args=sweep"
 *
 * The throughput benchmark has two points: UNIFORM and RUSH_HOUR (80% of the returns to 3 hot
 * spots). Here 0% to 100% of the returns go to the hot spots, first 3, then only 1; the rents
 * stay random. At 100% and 1 hot spot, half of all operations hit one station.
 *
 * Contention (many workers wanting the same station at once) per model:
 *   - Pekko: requests queue up in the mailbox, nobody blocks, but one actor handles them one
 *     at a time: a hot station never goes faster than one thread.
 *   - virtual threads: threads queue up for the lock, parked while they wait. The lock is held
 *     only very briefly (bikes++).
 * With 3 hot spots 3 threads can still work at once; with 1, everything passes one point.
 *
 * Per point and model: one warm-up and RUNS measured runs. The table and 3-contention-sweep.csv
 * show the medians, 3-contention-sweep-runs.csv every run. The 0% rows are the same for 3 and 1
 * hot spot, so their difference shows how much runs vary by themselves.
 *
 * Drift: a laptop CPU runs fast for a while, then slows down when it gets hot. So
 * absolute numbers drift during a sweep. To keep that out of the comparison, the two models
 * run in pairs, back to back, and take turns going first (Pekko first, then vthreads first,
 * ...). Both runs of a pair see about the same CPU speed, so their ratios are fair even when
 * the absolute numbers are not: vthreads ops/s divided by Pekko ops/s, and Pekko p99 divided
 * by vthreads p99. Above 1 means vthreads did better. The table shows the median per point.
 *
 * The points also run in a shuffled order (the same order every time, from the seed). Run in
 * order 0% to 100%, the high shares would always come last, when the CPU is hottest, and drift
 * would look like contention. The table and the CSV files are in the normal order again.
 */
final class ContentionSweep {

    private static final Logger log = LoggerFactory.getLogger(ContentionSweep.class);

    /** Number of hot-spot stations: 3 like RUSH_HOUR, then the extreme of 1. */
    private static final List<Integer> HOT_SPOTS = List.of(3, 1);
    /** Share of the returns to a hot spot (0.8 = 80%); more points near 100%, where it gets steep. */
    private static final List<Double> SHARES = List.of(0.0, 0.2, 0.4, 0.6, 0.8, 0.9, 0.95, 1.0);

    /** One point of the sweep: this many hot spots get this share of the returns. */
    private record Point(int hotSpots, double share) {
        /** "3 hot spot(s), 80%": the start of every log line of this point. */
        String name() {
            return String.format(Numbers.FORMAT, "%d hot spot(s), %.0f%%", hotSpots, share * 100);
        }
    }

    /** All runs of one point: index 0 is the warm-up, then RUNS measured runs, per model. */
    private record Pairs(Result[] pekko, Result[] vthreads) {}

    /** Only static methods: no instances. */
    private ContentionSweep() {
    }

    /** 16 points x 2 models x 6 runs, about 1,5 minutes. Logs every run, then table and CSV. */
    static void run() throws InterruptedException, ExecutionException {
        System.out.printf(Numbers.FORMAT, "Contention sweep: %d stations, %,d workers x %,d trips, hot spots %s,"
                        + " %d shares from 0%% to 100%%, 1 warm-up + %d runs, %d CPUs, Java %s%n",
                ThroughputRun.STATIONS, ThroughputRun.WORKERS, ThroughputRun.TRIPS_PER_WORKER, HOT_SPOTS,
                SHARES.size(), BenchmarkMain.RUNS, Runtime.getRuntime().availableProcessors(), Runtime.version());

        List<Point> points = new ArrayList<>();
        for (int hotSpots : HOT_SPOTS) {
            for (double share : SHARES) {
                points.add(new Point(hotSpots, share));
            }
        }

        // Run every point, in a shuffled order.
        List<Point> order = new ArrayList<>(points);
        Collections.shuffle(order, new Random(ThroughputRun.SEED));
        Map<Point, Pairs> measured = new HashMap<>();
        for (int i = 0; i < order.size(); i++) {
            Point point = order.get(i);
            log.info("[{}/{}] {}", i + 1, order.size(), point.name());
            measured.put(point, runPairs(point));
        }

        // Report in the normal order: the table and the rows of both CSV files.
        StringBuilder table = new StringBuilder("%n%-9s %-6s %-9s %14s %10s %10s %10s %10s%n".formatted(
                "hot spots", "share", "model", "median ops/s", "p50 (us)", "p99 (us)", "vt/pk ops", "pk/vt p99"));
        List<List<Object>> runRows = new ArrayList<>();
        List<List<Object>> summaryRows = new ArrayList<>();
        for (Point point : points) {
            int hotSpots = point.hotSpots();
            double share = point.share();
            Result[] pekko = measured.get(point).pekko();
            Result[] vthreads = measured.get(point).vthreads();

            // Per pair: how many times more ops/s vthreads did, and how many times higher
            // Pekko's p99 was. The median over the measured pairs.
            List<Double> opsRatios = new ArrayList<>();
            List<Double> p99Ratios = new ArrayList<>();
            for (int run = 1; run <= BenchmarkMain.RUNS; run++) {
                opsRatios.add(vthreads[run].opsPerSecond() / pekko[run].opsPerSecond());
                p99Ratios.add((double) pekko[run].p99Nanos() / Math.max(1, vthreads[run].p99Nanos()));
            }
            double opsRatio = BenchmarkMain.median(opsRatios.stream().sorted().toList());
            double p99Ratio = BenchmarkMain.median(p99Ratios.stream().sorted().toList());

            Map<String, Measurement> byModel = new LinkedHashMap<>(); // keeps Pekko first
            byModel.put("Pekko", measurement(pekko));
            byModel.put("vthreads", measurement(vthreads));

            byModel.forEach((model, measurement) -> {
                Summary summary = Summary.of(measurement.runs());
                // The ratios are per point, so only on the vthreads line.
                String ratios = model.equals("vthreads")
                        ? String.format(Numbers.FORMAT, " %9.1fx %,9.0fx", opsRatio, p99Ratio) : "";
                table.append(String.format(Numbers.FORMAT, "%-9d %-6s %-9s %,14.0f %,10.1f %,10.1f%s%n",
                        hotSpots, String.format(Numbers.FORMAT, "%.0f%%", share * 100), model,
                        summary.medianOps(), summary.p50Micros(), summary.p99Micros(), ratios));
                // Run 0 is the warm-up.
                runRows.add(runRow(hotSpots, share, model, 0, true, measurement.warmUp()));
                for (int i = 0; i < measurement.runs().size(); i++) {
                    runRows.add(runRow(hotSpots, share, model, i + 1, false, measurement.runs().get(i)));
                }
                summaryRows.add(List.of(hotSpots, share, model, BenchmarkMain.RUNS,
                        summary.medianOps(), summary.minOps(), summary.maxOps(),
                        summary.p50Micros(), summary.p99Micros(), opsRatio, p99Ratio));
            });
        }
        System.out.print(table);

        Path runsFile = BenchmarkMain.RESULTS.resolve("3-contention-sweep-runs.csv");
        Path summaryFile = BenchmarkMain.RESULTS.resolve("3-contention-sweep.csv");
        Csv.write(runsFile,
                List.of("hot_spots", "hot_share", "model", "run", "warmup", "operations", "wall_ms", "ops_per_s",
                        "p50_us", "p99_us"),
                runRows);
        Csv.write(summaryFile,
                List.of("hot_spots", "hot_share", "model", "runs", "median_ops_per_s", "min_ops_per_s",
                        "max_ops_per_s", "median_p50_us", "median_p99_us",
                        "median_vthreads_to_pekko_ops_ratio", "median_pekko_to_vthreads_p99_ratio"),
                summaryRows);
        System.out.printf("%nWrote %s%n  and %s%n", runsFile, summaryFile);
    }

    /**
     * The warm-up pair and RUNS measured pairs of one point. The models take turns going first:
     * Pekko on even runs, vthreads on odd runs.
     */
    private static Pairs runPairs(Point point) throws InterruptedException, ExecutionException {
        // New trips per point; both models and all their runs get the same ones.
        List<Trip> trips = trips(point.hotSpots(), point.share());
        Result[] pekko = new Result[BenchmarkMain.RUNS + 1];
        Result[] vthreads = new Result[BenchmarkMain.RUNS + 1];
        for (int run = 0; run <= BenchmarkMain.RUNS; run++) {
            String label = point.name() + ", " + (run == 0 ? "warm-up" : "run " + run + "/" + BenchmarkMain.RUNS);
            if (run % 2 == 0) {
                pekko[run] = pekko(trips, label);
                vthreads[run] = virtualThreads(trips, label);
            } else {
                vthreads[run] = virtualThreads(trips, label);
                pekko[run] = pekko(trips, label);
            }
        }
        return new Pairs(pekko, vthreads);
    }

    /** One Pekko run, after a garbage collection, so garbage of the previous run does not count. */
    private static Result pekko(List<Trip> trips, String label) {
        System.gc();
        return ThroughputRun.pekko(trips, label);
    }

    /** One virtual-threads run, after a garbage collection. */
    private static Result virtualThreads(List<Trip> trips, String label)
            throws InterruptedException, ExecutionException {
        System.gc();
        return ThroughputRun.virtualThreads(trips, label);
    }

    /** The runs of one model: run 0 is the warm-up, the rest are measured. */
    private static Measurement measurement(Result[] runs) {
        return new Measurement(runs[0], List.of(runs).subList(1, runs.length));
    }

    /**
     * share of the trips return to one of the hotSpots stations nearest the centre (as in
     * RUSH_HOUR), the rest to any station; the origin is any other station. Same seed, same
     * trips. Not TripSchedule.generate: that has the share fixed at 80%.
     */
    private static List<Trip> trips(int hotSpots, double share) {
        CityMap map = CityMap.of(ThroughputRun.bigStations());
        // Sorted: stationIds() is a Set without a fixed order.
        List<String> ids = map.stationIds().stream().sorted().toList();
        List<String> hot = TripSchedule.hotSpots(map, hotSpots);
        Random random = new Random(ThroughputRun.SEED);
        int count = ThroughputRun.WORKERS * ThroughputRun.TRIPS_PER_WORKER;
        List<Trip> trips = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            // nextDouble() is between 0 and 1: below 0.8 in 80% of the cases.
            String destination = random.nextDouble() < share
                    ? hot.get(random.nextInt(hot.size()))
                    : ids.get(random.nextInt(ids.size()));
            // Pick again until the origin differs from the destination.
            String origin;
            do {
                origin = ids.get(random.nextInt(ids.size()));
            } while (origin.equals(destination));
            trips.add(new Trip("cyclist-%07d".formatted(i + 1), origin, destination));
        }
        return trips;
    }

    /** One line of 3-contention-sweep-runs.csv: wall time (real time of the run) in ms, latencies in us. */
    private static List<Object> runRow(int hotSpots, double share, String model, int run, boolean warmUp,
                                       ThroughputRun.Result r) {
        return List.of(hotSpots, share, model, run, warmUp, r.operations(),
                r.wallNanos() / 1e6, r.opsPerSecond(), r.p50Nanos() / 1e3, r.p99Nanos() / 1e3);
    }
}
