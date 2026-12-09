package be.villo.jmh;

import be.villo.domain.Numbers;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Runs the JMH benchmarks and writes one summary: results/7-jmh-summary.csv.
 *
 *   mvn install -DskipTests                     (builds the jar)
 *   java --sun-misc-unsafe-memory-access=allow -jar microbenchmarks/target/microbenchmarks.jar
 *                                               (full run, from the project root)
 *   java --sun-misc-unsafe-memory-access=allow -jar microbenchmarks/target/microbenchmarks.jar quick
 *                                               (1 fork, fewer iterations: a check)
 *
 *
 * The throughput benchmark (H1, H2) measures a whole system: 1.000 workers, 100 stations. JMH
 * measures one operation, in isolation, so it can say why those numbers come out as they do.
 *
 * RentBenchmark runs with 1, 4 and 16 threads on one shared station; StartBenchmark (starting
 * one virtual thread vs. one actor) with 1. Every run has JMH's GC profiler attached, which
 * reports the bytes allocated per operation. Each benchmark runs in fresh JVMs (forks), so one
 * benchmark's JIT state cannot leak into the next.
 */
public final class JmhMain {

    static final List<Integer> THREADS = List.of(1, 4, 16);
    /** Lets JMH use sun.misc.Unsafe without a warning. */
    private static final String UNSAFE_ALLOWED = "--sun-misc-unsafe-memory-access=allow";
    /** Relative, so in the directory java was started from: the project root. 7: after the six benchmark runs. */
    private static final Path SUMMARY = Path.of("results", "7-jmh-summary.csv");

    /** One measured benchmark method at one thread count. */
    record Row(String benchmark, String method, int threads, double nsPerOp, double errorNs, double allocBytes) {
        /** Calls per second over all threads together. */
        double opsPerSecond() {
            return threads * 1e9 / nsPerOp;
        }
    }

    /** Only static methods: no instances. */
    private JmhMain() {
    }

    public static void main(String[] args) throws RunnerException {
        boolean quick = args.length > 0 && args[0].equalsIgnoreCase("quick");
        List<Row> rows = new ArrayList<>();
        for (int threads : THREADS) {
            rows.addAll(run(RentBenchmark.class, threads, quick));
        }
        // Starting entities: one thread is enough, the question is the cost of one start.
        rows.addAll(run(StartBenchmark.class, 1, quick));
        writeCsv(rows);
        printTable(rows);
    }

    /**
     * Every method of one benchmark class at one thread count. Full: 2 forks, 3 warm-up and 5
     * measured iterations of 1 second each; quick: 1 fork, 2 and 3.
     */
    private static List<Row> run(Class<?> benchmark, int threads, boolean quick) throws RunnerException {
        OptionsBuilder options = new OptionsBuilder();
        options.include(benchmark.getName() + "\\.")
                .threads(threads)
                .forks(quick ? 1 : 2)
                .warmupIterations(quick ? 2 : 3)
                .warmupTime(TimeValue.seconds(1))
                .measurementIterations(quick ? 3 : 5)
                .measurementTime(TimeValue.seconds(1))
                .addProfiler(GCProfiler.class)
                // The forks get the options of this JVM; add the flag in case it was started
                // without it, so at least the forks stay quiet (see the class comment).
                .jvmArgsAppend(UNSAFE_ALLOWED)
                .shouldFailOnError(true);
        List<Row> rows = new ArrayList<>();
        for (RunResult result : new Runner(options.build()).run()) {
            Result<?> primary = result.getPrimaryResult();
            String label = result.getParams().getBenchmark(); // be.villo.jmh.RentBenchmark.plain
            Result<?> alloc = result.getSecondaryResults().get("gc.alloc.rate.norm");
            rows.add(new Row(benchmark.getSimpleName(), label.substring(label.lastIndexOf('.') + 1), threads,
                    primary.getScore(), primary.getScoreError(), alloc == null ? Double.NaN : alloc.getScore()));
        }
        return rows;
    }

    /** Plain numbers (Locale.ROOT): a comma in a number would split it over two columns. */
    private static void writeCsv(List<Row> rows) {
        List<String> lines = new ArrayList<>();
        lines.add("benchmark,method,threads,ns_per_op,error_ns_99pct,ops_per_s_total,alloc_bytes_per_op");
        for (Row r : rows) {
            lines.add(String.format(Locale.ROOT, "%s,%s,%d,%.2f,%.2f,%.0f,%.1f", r.benchmark(), r.method(),
                    r.threads(), r.nsPerOp(), r.errorNs(), r.opsPerSecond(), r.allocBytes()));
        }
        try {
            Files.createDirectories(SUMMARY.getParent());
            Files.write(SUMMARY, lines);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The summary as a table, after JMH's own output. +/- is the 99% error margin JMH reports
     * (not the ± sign: the Windows console garbles it).
     */
    private static void printTable(List<Row> rows) {
        System.out.printf("%n%-14s %-20s %7s %22s %16s %12s%n",
                "benchmark", "method", "threads", "ns per call", "calls/s (all)", "bytes/call");
        for (Row r : rows) {
            System.out.printf(Numbers.FORMAT, "%-14s %-20s %7d %22s %,16.0f %12.1f%n", r.benchmark(), r.method(),
                    r.threads(), String.format(Numbers.FORMAT, "%,.1f +/- %,.1f", r.nsPerOp(), r.errorNs()),
                    r.opsPerSecond(), r.allocBytes());
        }
        System.out.println("\nWrote " + SUMMARY);
    }
}
