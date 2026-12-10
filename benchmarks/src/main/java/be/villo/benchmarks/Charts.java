package be.villo.benchmarks;

import be.villo.domain.Numbers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.DoubleUnaryOperator;

/**
 * Turns the CSV files in results/ into SVG charts in results/charts/, for the report.
 *
 *   mvn -pl benchmarks exec:java "-Dexec.args=charts"
 *
 * No chart library: an SVG file is plain text (lines, rectangles and text with coordinates),
 * so a small builder (Svg, below) is enough. A chart whose CSV file is missing is skipped.
 * Every chart starts with the number of the run its CSV file comes from (see BenchmarkMain.RESULTS).
 *
 *   - 1-empty-stations.svg: empty stations per simulated minute, both models, uniform load and
 *     rush hour, from 1-simulation-snapshots.csv
 *   - 2-throughput.svg: median ops/s per model and scenario (H1, H2), from 2-throughput-summary.csv
 *   - 2-contention-throughput.svg: how much of its uniform-load throughput each model keeps at
 *     rush hour (H2), from the same file
 *   - 2-tail-latency.svg: p99 latency, uniform load and rush hour (H2), from the same file
 *   - 3-sweep-ratio.svg: how many times faster virtual threads are, per share of returns to the
 *     hot spots (H2), from 3-contention-sweep.csv
 *   - 4-scaling-memory.svg: heap per riding cyclist, 10.000 to 1.000.000 cyclists (H3), from
 *     4-scaling-summary.csv
 *
 * Pekko is always blue and solid, virtual threads always orange (and dashed in line charts, so
 * lines on top of each other stay visible). Coordinates in the SVG use a dot
 * (Locale.ROOT, or the file breaks); the text people read uses Numbers.FORMAT (9,9M; 1.000).
 */
final class Charts {

    static final Path OUT = BenchmarkMain.RESULTS.resolve("charts");

    // Colours: two distinct series colours; text and grid stay grey.
    static final String SURFACE = "#ffffff";
    static final String TEXT = "#191919";
    static final String TEXT_2 = "#666666";
    static final String GRID = "#e6e6e6";
    static final String AXIS = "#b3b3b3";
    static final String PEKKO = "#257de0";
    static final String VTHREADS = "#f47230";

    static final String FONT = "system-ui, -apple-system, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif";

    /** The model names as they appear in the CSV files, in the order of every legend. */
    static final List<String> MODELS = List.of("Pekko", "vthreads");

    /** Only static methods: no instances. */
    private Charts() {
    }

    /** Writes every chart whose CSV file is there, and says which ones. */
    static void run() {
        List<String> written = new ArrayList<>();
        Path snapshots = BenchmarkMain.RESULTS.resolve("1-simulation-snapshots.csv");
        if (Files.exists(snapshots)) {
            write(OUT.resolve("1-empty-stations.svg"), emptyStations(read(snapshots)));
            written.add("1-empty-stations.svg");
        }
        Path throughput = BenchmarkMain.RESULTS.resolve("2-throughput-summary.csv");
        if (Files.exists(throughput)) {
            List<Map<String, String>> rows = read(throughput);
            write(OUT.resolve("2-throughput.svg"), throughput(rows));
            write(OUT.resolve("2-contention-throughput.svg"), contentionThroughput(rows));
            write(OUT.resolve("2-tail-latency.svg"), tailLatency(rows));
            written.addAll(List.of("2-throughput.svg", "2-contention-throughput.svg", "2-tail-latency.svg"));
        }
        Path sweep = BenchmarkMain.RESULTS.resolve("3-contention-sweep.csv");
        if (Files.exists(sweep)) {
            write(OUT.resolve("3-sweep-ratio.svg"), sweepRatio(read(sweep)));
            written.add("3-sweep-ratio.svg");
        }
        Path scaling = BenchmarkMain.RESULTS.resolve("4-scaling-summary.csv");
        if (Files.exists(scaling)) {
            write(OUT.resolve("4-scaling-memory.svg"), scalingMemory(read(scaling)));
            written.add("4-scaling-memory.svg");
        }
        System.out.println(written.isEmpty()
                ? "No CSV files in " + BenchmarkMain.RESULTS + ": run the benchmarks first"
                : "Wrote " + String.join(", ", written) + " to " + OUT);
    }

    static String label(String model) {
        return model.equals("Pekko") ? "Pekko actors" : "Virtual threads";
    }

    static String color(String model) {
        return model.equals("Pekko") ? PEKKO : VTHREADS;
    }

    static String scenarioLabel(String scenario) {
        return scenario.equals("UNIFORM") ? "Uniform load" : "Rush hour";
    }

    // ---- 2-throughput.svg: grouped bars, one group per scenario ----

    static String throughput(List<Map<String, String>> rows) {
        int w = 640;
        int h = 380;
        Svg svg = new Svg(w, h);
        Map<String, String> first = rows.getFirst();
        svg.title("Throughput: rent and return operations per second",
                String.format(Numbers.FORMAT, "Median of %d runs, %,d workers × %,d trips (higher is better)",
                        (int) num(first, "runs"), (int) num(first, "workers"), (int) num(first, "trips_per_worker")));
        svg.legend(56, 74, false);

        // The plot area, and y: from millions of ops/s to a pixel row (0 at the bottom).
        double left = 56;
        double right = w - 24;
        double top = 104;
        double bottom = h - 48;
        double max = rows.stream().mapToDouble(r -> num(r, "median_ops_per_s")).max().orElse(1) / 1e6;
        double step = niceStep(max, 5);
        double yMax = Math.ceil(max / step) * step;
        DoubleUnaryOperator y = v -> bottom - (v / yMax) * (bottom - top);

        for (double t = 0; t <= yMax + 1e-9; t += step) {
            svg.gridY(left, right, y.applyAsDouble(t), t == 0 ? "0" : tick(t, step) + "M");
        }
        svg.text(left - 8, top - 12, "ops/s", TEXT_2, 12, "end");

        List<String> scenarios = List.of("UNIFORM", "RUSH_HOUR");
        double band = (right - left) / scenarios.size();
        double barW = 24;
        double gap = 2;
        double groupW = MODELS.size() * barW + (MODELS.size() - 1) * gap;
        for (int s = 0; s < scenarios.size(); s++) {
            String scenario = scenarios.get(s);
            double cx = left + band * (s + 0.5);
            for (int m = 0; m < MODELS.size(); m++) {
                String model = MODELS.get(m);
                double v = value(rows, model, scenario, "median_ops_per_s") / 1e6;
                double x = cx - groupW / 2 + m * (barW + gap);
                svg.bar(x, y.applyAsDouble(v), barW, bottom, color(model));
                svg.text(x + barW / 2, y.applyAsDouble(v) - 6, String.format(Numbers.FORMAT, "%.1fM", v), TEXT, 12, "middle");
            }
            svg.text(cx, bottom + 22, scenarioLabel(scenario), TEXT, 13, "middle");
        }
        svg.line(left, bottom, right, bottom, AXIS, 1);
        return svg.done();
    }

    /** The one row of this model and scenario, and its column as a number. */
    static double value(List<Map<String, String>> rows, String model, String scenario, String column) {
        return rows.stream()
                .filter(r -> r.get("model").equals(model) && r.get("scenario").equals(scenario))
                .mapToDouble(r -> num(r, column)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no " + model + "/" + scenario + " row"));
    }

    // ---- 2-contention-throughput.svg: one bar per model, rush hour as a share of uniform load ----

    /**
     * Each model compared with itself: what share of its uniform-load throughput is left at rush
     * hour. That shows which model suffers more from contention, apart from which one is faster.
     */
    static String contentionThroughput(List<Map<String, String>> rows) {
        int w = 640;
        int h = 380;
        Svg svg = new Svg(w, h);
        svg.title("Throughput kept at rush hour",
                "Rush-hour throughput as a share of the same model's uniform-load throughput (higher is better)");

        double[] kept = MODELS.stream()
                .mapToDouble(model -> 100 * value(rows, model, "RUSH_HOUR", "median_ops_per_s")
                        / value(rows, model, "UNIFORM", "median_ops_per_s"))
                .toArray();
        // The axis goes up to at least 100%. A model that is faster at rush hour than at uniform
        // load (Pekko can be) raises it to the next 25%, so no bar is cut off.
        double max = Math.max(100, Math.ceil(Arrays.stream(kept).max().orElse(100) / 25) * 25);

        double left = 56;
        double right = w - 24;
        double top = 96;
        double bottom = h - 48;
        DoubleUnaryOperator y = v -> bottom - (v / max) * (bottom - top);
        for (int t = 0; t <= max; t += 25) {
            svg.gridY(left, right, y.applyAsDouble(t), t + "%");
        }

        double band = (right - left) / MODELS.size();
        double barW = 24;
        for (int m = 0; m < MODELS.size(); m++) {
            String model = MODELS.get(m);
            double cx = left + band * (m + 0.5);
            double barTop = y.applyAsDouble(kept[m]);
            svg.bar(cx - barW / 2, barTop, barW, bottom, color(model));
            svg.text(cx, barTop - 6, String.format(Numbers.FORMAT, "%.0f%%", kept[m]), TEXT, 12, "middle");
            svg.text(cx, bottom + 22, label(model), TEXT, 13, "middle");
        }
        svg.line(left, y.applyAsDouble(100), right, y.applyAsDouble(100), AXIS, 1, "4 4");
        svg.text(right, y.applyAsDouble(100) - 6, "100% = no slowdown", TEXT_2, 12, "end");
        svg.line(left, bottom, right, bottom, AXIS, 1);
        return svg.done();
    }

    // ---- 2-tail-latency.svg: p99 from uniform load to rush hour, one line per model, log scale ----

    /**
     * A slope chart: two points per model, uniform load on the left, rush hour on the right. The
     * y axis is logarithmic (every grid line ten times the one below), because the two models
     * are hundreds of times apart.
     */
    static String tailLatency(List<Map<String, String>> rows) {
        int w = 640;
        int h = 430;
        Svg svg = new Svg(w, h);
        svg.title("Tail latency (p99) of one rent or return",
                "Median of the measured runs, log scale (lower is better)");
        svg.legend(56, 74, true);

        double left = 72;
        double right = w - 190; // room for the labels on the right
        double top = 104;
        double bottom = h - 82;
        List<String> scenarios = List.of("UNIFORM", "RUSH_HOUR");

        // From the power of ten below the smallest value to the one above the largest.
        double min = Double.MAX_VALUE;
        double max = 0;
        for (String model : MODELS) {
            for (String scenario : scenarios) {
                double v = value(rows, model, scenario, "median_p99_us");
                min = Math.min(min, v);
                max = Math.max(max, v);
            }
        }
        double lo = Math.floor(Math.log10(Math.max(min, 0.1)));
        double hi = Math.ceil(Math.log10(max));
        DoubleUnaryOperator y = v -> bottom - (Math.log10(Math.max(v, 0.1)) - lo) / (hi - lo) * (bottom - top);
        for (double p = lo; p <= hi + 1e-9; p++) {
            svg.gridY(left, right, y.applyAsDouble(Math.pow(10, p)), micros(Math.pow(10, p)));
        }

        double x0 = left + 40;
        double x1 = right - 40;
        svg.text(x0, bottom + 22, scenarioLabel(scenarios.get(0)), TEXT, 13, "middle");
        svg.text(x1, bottom + 22, scenarioLabel(scenarios.get(1)), TEXT, 13, "middle");
        svg.line(left, bottom, right, bottom, AXIS, 1);

        for (String model : MODELS) {
            double a = value(rows, model, scenarios.get(0), "median_p99_us");
            double b = value(rows, model, scenarios.get(1), "median_p99_us");
            List<double[]> points = List.of(new double[]{x0, y.applyAsDouble(a)}, new double[]{x1, y.applyAsDouble(b)});
            svg.polyline(points, color(model), dashed(model));
            points.forEach(p -> svg.marker(p[0], p[1], color(model)));
            svg.text(x0 - 12, y.applyAsDouble(a) + 4, micros(a), TEXT, 12, "end");
            svg.text(x1 + 12, y.applyAsDouble(b) + 4, label(model) + " " + micros(b), TEXT, 12, "start");
        }
        svg.text(24, h - 34, "Pekko: the full request and reply, through the mailbox.", TEXT_2, 12, "start");
        svg.text(24, h - 16, "Virtual threads: the method call, waiting for the lock included.", TEXT_2, 12, "start");
        return svg.done();
    }

    // ---- 3-sweep-ratio.svg: virtual threads ÷ Pekko per hot-spot share, one panel per hot-spot count ----

    /** One series per panel, no model: neutral ink rather than a model colour. */
    static final String RATIO = "#4d4d4d";

    /**
     * How many times faster virtual threads are than Pekko, as more and more returns go to the
     * hot spots. The ratio comes from back-to-back run pairs (see ContentionSweep), so a CPU that
     * speeds up or slows down shifts both runs of a pair and cancels out. Below the 1x line,
     * actors would be faster.
     */
    static String sweepRatio(List<Map<String, String>> rows) {
        int w = 720;
        int h = 380;
        Svg svg = new Svg(w, h);
        svg.title("How much faster virtual threads are, as contention grows",
                "Virtual-thread throughput ÷ Pekko throughput, median of back-to-back run pairs");

        double top = 112;
        double bottom = h - 60;
        // The ratio is on both rows of a point; take it from the Pekko rows, once per point.
        List<Map<String, String>> points = rows.stream().filter(r -> r.get("model").equals("Pekko")).toList();
        double max = points.stream().mapToDouble(r -> num(r, "median_vthreads_to_pekko_ops_ratio")).max().orElse(1);
        double step = niceStep(max, 6);
        double yMax = Math.max(2, Math.ceil(max / step) * step);
        DoubleUnaryOperator y = v -> bottom - (v / yMax) * (bottom - top);

        // Most hot spots first: 3 on the left, then 1.
        List<Integer> hotSpotCounts = points.stream().map(r -> (int) num(r, "hot_spots")).distinct()
                .sorted(Comparator.reverseOrder()).toList();
        double outerLeft = 56;
        double outerRight = w - 24;
        double panelGap = 40;
        double panelW = (outerRight - outerLeft - panelGap * (hotSpotCounts.size() - 1)) / hotSpotCounts.size();
        for (int i = 0; i < hotSpotCounts.size(); i++) {
            int hotSpots = hotSpotCounts.get(i);
            double left = outerLeft + i * (panelW + panelGap);
            double right = left + panelW;
            DoubleUnaryOperator x = share -> left + share * (right - left);
            svg.text(left, top - 16, hotSpots == 1 ? "1 hot-spot station" : hotSpots + " hot-spot stations",
                    TEXT, 13, "start");
            for (double t = 0; t <= yMax + 1e-9; t += step) {
                svg.gridY(left, right, y.applyAsDouble(t), i == 0 ? tick(t, step) + "x" : null);
            }
            svg.line(left, y.applyAsDouble(1), right, y.applyAsDouble(1), AXIS, 1.5, "4 4");
            svg.text(right, y.applyAsDouble(1) + 16, "below 1x: actors faster", TEXT_2, 12, "end");
            for (int pct = 0; pct <= 100; pct += 25) {
                svg.text(x.applyAsDouble(pct / 100.0), bottom + 20, pct + "%", TEXT_2, 12, "middle");
            }
            svg.line(left, bottom, right, bottom, AXIS, 1);

            // (share, ratio), from 0% to 100%, and the same as pixels.
            List<double[]> raw = points.stream().filter(r -> (int) num(r, "hot_spots") == hotSpots)
                    .map(r -> new double[]{num(r, "hot_share"), num(r, "median_vthreads_to_pekko_ops_ratio")})
                    .sorted(Comparator.comparingDouble(p -> p[0])).toList();
            List<double[]> pixels = raw.stream()
                    .map(p -> new double[]{x.applyAsDouble(p[0]), y.applyAsDouble(p[1])}).toList();
            svg.polyline(pixels, RATIO, false);
            pixels.forEach(p -> svg.marker(p[0], p[1], RATIO));
            // Only the first and last point get a label; the last one on the side the line
            // does not come from.
            svg.text(pixels.getFirst()[0] + 8, pixels.getFirst()[1] - 10,
                    String.format(Numbers.FORMAT, "%.1fx", raw.getFirst()[1]), TEXT, 12, "start");
            boolean rising = pixels.size() > 1 && pixels.get(pixels.size() - 2)[1] > pixels.getLast()[1];
            svg.text(pixels.getLast()[0] - 4, pixels.getLast()[1] + (rising ? -12 : 20),
                    String.format(Numbers.FORMAT, "%.1fx", raw.getLast()[1]), TEXT, 12, "end");
        }
        svg.text((outerLeft + outerRight) / 2, bottom + 42, "Share of returns that go to the hot-spot stations",
                TEXT_2, 12, "middle");
        return svg.done();
    }

    // ---- 4-scaling-memory.svg: bytes per riding cyclist, one line per model, log x ----

    /**
     * The extra heap while all cyclists ride, divided by the number of cyclists. The x axis is
     * logarithmic: 10.000, 100.000 and 1.000.000 are equally far apart.
     */
    static String scalingMemory(List<Map<String, String>> rows) {
        int w = 640;
        int h = 380;
        Svg svg = new Svg(w, h);
        svg.title("Memory per riding cyclist",
                "Extra heap while all cyclists ride at once, divided by the number of cyclists (lower is better)");
        svg.legend(56, 74, true);

        double left = 56;
        double right = w - 170; // room for the labels on the right
        double top = 104;
        double bottom = h - 56;
        List<Integer> sizes = rows.stream().map(r -> (int) num(r, "cyclists")).distinct().sorted().toList();
        double max = rows.stream().mapToDouble(r -> num(r, "median_bytes_per_cyclist")).max().orElse(1);
        double step = niceStep(max, 4);
        double yMax = Math.ceil(max * 1.1 / step) * step; // some room above the highest point
        DoubleUnaryOperator y = v -> bottom - (v / yMax) * (bottom - top);
        double minLog = Math.log10(sizes.getFirst());
        double maxLog = Math.log10(sizes.getLast());
        DoubleUnaryOperator x = n -> left + (maxLog == minLog ? 0.5
                : (Math.log10(n) - minLog) / (maxLog - minLog)) * (right - left);

        for (double t = 0; t <= yMax + 1e-9; t += step) {
            svg.gridY(left, right, y.applyAsDouble(t), tick(t, step) + (t == 0 ? "" : " B"));
        }
        for (int n : sizes) {
            svg.text(x.applyAsDouble(n), bottom + 20, String.format(Numbers.FORMAT, "%,d", n), TEXT_2, 12, "middle");
        }
        svg.text((left + right) / 2, bottom + 40, "Cyclists riding at the same time (log scale)", TEXT_2, 12, "middle");
        svg.line(left, bottom, right, bottom, AXIS, 1);

        for (String model : MODELS) {
            List<double[]> raw = rows.stream().filter(r -> r.get("model").equals(model))
                    .map(r -> new double[]{num(r, "cyclists"), num(r, "median_bytes_per_cyclist")})
                    .sorted(Comparator.comparingDouble(p -> p[0])).toList();
            if (raw.isEmpty()) {
                continue;
            }
            List<double[]> pixels = raw.stream()
                    .map(p -> new double[]{x.applyAsDouble(p[0]), y.applyAsDouble(p[1])}).toList();
            svg.polyline(pixels, color(model), dashed(model));
            pixels.forEach(p -> svg.marker(p[0], p[1], color(model)));
            svg.text(pixels.getLast()[0] + 12, pixels.getLast()[1] + 4,
                    label(model) + String.format(Numbers.FORMAT, " %,.0f B", raw.getLast()[1]), TEXT, 12, "start");
        }
        return svg.done();
    }

    // ---- 1-empty-stations.svg: empty stations per simulated minute, one panel per scenario ----

    /**
     * Both simulations replay the same trips with the same rules, so their lines should lie on
     * top of each other: a check that the two versions really do the same thing.
     */
    static String emptyStations(List<Map<String, String>> rows) {
        int w = 720;
        int h = 380;
        Svg svg = new Svg(w, h);
        svg.title("Empty stations during the simulated morning",
                "Both versions replay the same trips with the same rules, so their lines should overlap");
        svg.legend(56, 74, true);

        double top = 120;
        double bottom = h - 56;
        double max = rows.stream().mapToDouble(r -> num(r, "empty")).max().orElse(1);
        double step = niceStep(max, 5);
        double yMax = Math.ceil(max / step) * step;
        double maxMinute = rows.stream().mapToDouble(r -> num(r, "sim_minute")).max().orElse(1);
        DoubleUnaryOperator y = v -> bottom - (v / yMax) * (bottom - top);

        // Both panels share the y axis and the time axis, so they can be compared directly.
        List<String> scenarios = List.of("UNIFORM", "RUSH_HOUR");
        double panelGap = 40;
        double outerLeft = 56;
        double outerRight = w - 24;
        double panelW = (outerRight - outerLeft - panelGap) / 2;
        for (int s = 0; s < scenarios.size(); s++) {
            String scenario = scenarios.get(s);
            double left = outerLeft + s * (panelW + panelGap);
            double right = left + panelW;
            DoubleUnaryOperator x = m -> left + (m / maxMinute) * (right - left);
            svg.text(left, top - 14, scenarioLabel(scenario), TEXT, 13, "start");
            for (double t = 0; t <= yMax + 1e-9; t += step) {
                svg.gridY(left, right, y.applyAsDouble(t), s == 0 ? tick(t, step) : null);
            }
            for (int minute = 0; minute <= maxMinute; minute += 60) {
                svg.text(x.applyAsDouble(minute), bottom + 20, minute / 60 + " h", TEXT_2, 12, "middle");
            }
            svg.line(left, bottom, right, bottom, AXIS, 1);
            for (String model : MODELS) {
                List<double[]> pixels = rows.stream()
                        .filter(r -> r.get("scenario").equals(scenario) && r.get("model").equals(model))
                        .map(r -> new double[]{x.applyAsDouble(num(r, "sim_minute")), y.applyAsDouble(num(r, "empty"))})
                        .sorted(Comparator.comparingDouble(p -> p[0])).toList();
                if (!pixels.isEmpty()) {
                    svg.polyline(pixels, color(model), dashed(model));
                }
            }
        }
        svg.text((outerLeft + outerRight) / 2, bottom + 40, "Simulated time since the start of the morning",
                TEXT_2, 12, "middle");
        return svg.done();
    }

    /** Microseconds as "0,6 µs", "504 µs" or "1,3 ms"; a whole number without ",0" (10 ms, not 10,0 ms). */
    static String micros(double us) {
        String text;
        if (us >= 1000) {
            text = String.format(Numbers.FORMAT, "%,.1f ms", us / 1000);
        } else if (us >= 10) {
            text = String.format(Numbers.FORMAT, "%,.0f µs", us);
        } else {
            text = String.format(Numbers.FORMAT, "%.1f µs", us);
        }
        return text.replace(",0 ", " ");
    }

    /** Virtual threads are dashed in line charts, so they stay visible on top of Pekko. */
    static boolean dashed(String model) {
        return !model.equals("Pekko");
    }

    // ---- Helpers ----

    /** A tiny SVG builder: only what these charts need. Every element on its own line. */
    static final class Svg {
        private final StringBuilder sb = new StringBuilder();

        Svg(int width, int height) {
            sb.append(String.format(Locale.ROOT,
                    "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"%d\" height=\"%d\" viewBox=\"0 0 %d %d\" font-family=\"%s\">\n",
                    width, height, width, height, FONT));
            sb.append(String.format(Locale.ROOT, "<rect width=\"%d\" height=\"%d\" fill=\"%s\"/>\n", width, height, SURFACE));
        }

        void title(String title, String subtitle) {
            text(24, 32, title, TEXT, 17, "start", "600");
            text(24, 54, subtitle, TEXT_2, 13, "start", null);
        }

        /**
         * The name of each model, side by side, after a coloured square (for bar charts) or a
         * short line, dashed for virtual threads (for line charts).
         */
        void legend(double x, double y, boolean lines) {
            double cx = x;
            for (String model : MODELS) {
                if (lines) {
                    line(cx, y - 4, cx + 20, y - 4, color(model), 2, dashed(model) ? "6 4" : null);
                } else {
                    sb.append(String.format(Locale.ROOT,
                            "<rect x=\"%.1f\" y=\"%.1f\" width=\"12\" height=\"12\" rx=\"2\" fill=\"%s\"/>\n",
                            cx + 4, y - 10, color(model)));
                }
                text(cx + 26, y, label(model), TEXT, 13, "start");
                cx += 26 + label(model).length() * 7.5 + 24; // about 7,5 px per character
            }
        }

        /** A horizontal grid line, with its value to the left of the plot (none if label is null). */
        void gridY(double left, double right, double y, String label) {
            line(left, y, right, y, GRID, 1);
            if (label != null) {
                text(left - 8, y + 4, label, TEXT_2, 12, "end");
            }
        }

        /** A bar from the baseline up to top: square at the baseline, rounded at the top. */
        void bar(double x, double top, double w, double baseline, String fill) {
            double r = Math.min(4, Math.max(0, baseline - top));
            sb.append(String.format(Locale.ROOT,
                    "<path d=\"M%.1f %.1f V%.1f Q%.1f %.1f %.1f %.1f H%.1f Q%.1f %.1f %.1f %.1f V%.1f Z\" fill=\"%s\"/>\n",
                    x, baseline, top + r, x, top, x + r, top, x + w - r, x + w, top, x + w, top + r, baseline, fill));
        }

        /** Connected points, each an {x, y} pair in pixels. */
        void polyline(List<double[]> points, String stroke, boolean dashed) {
            StringBuilder p = new StringBuilder();
            for (double[] pt : points) {
                p.append(String.format(Locale.ROOT, "%.1f,%.1f ", pt[0], pt[1]));
            }
            sb.append(String.format(Locale.ROOT,
                    "<polyline points=\"%s\" fill=\"none\" stroke=\"%s\" stroke-width=\"2\" stroke-linejoin=\"round\"%s/>\n",
                    p.toString().trim(), stroke, dashed ? " stroke-dasharray=\"6 4\"" : ""));
        }

        /** A dot of 8 px with a white ring, so dots on top of each other stay apart. */
        void marker(double x, double y, String fill) {
            sb.append(String.format(Locale.ROOT,
                    "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"4\" fill=\"%s\" stroke=\"%s\" stroke-width=\"2\"/>\n",
                    x, y, fill, SURFACE));
        }

        void line(double x1, double y1, double x2, double y2, String stroke, double width) {
            line(x1, y1, x2, y2, stroke, width, null);
        }

        /** A line; dash is an SVG dash pattern such as "4 4" (4 px line, 4 px gap), or null for solid. */
        void line(double x1, double y1, double x2, double y2, String stroke, double width, String dash) {
            sb.append(String.format(Locale.ROOT,
                    "<line x1=\"%.1f\" y1=\"%.1f\" x2=\"%.1f\" y2=\"%.1f\" stroke=\"%s\" stroke-width=\"%.1f\"%s/>\n",
                    x1, y1, x2, y2, stroke, width, dash == null ? "" : " stroke-dasharray=\"" + dash + "\""));
        }

        void text(double x, double y, String text, String fill, int size, String anchor) {
            text(x, y, text, fill, size, anchor, null);
        }

        /** Text at (x, y); anchor is start, middle or end; weight is null for normal. */
        void text(double x, double y, String text, String fill, int size, String anchor, String weight) {
            sb.append(String.format(Locale.ROOT,
                    "<text x=\"%.1f\" y=\"%.1f\" fill=\"%s\" font-size=\"%d\" text-anchor=\"%s\"%s>%s</text>\n",
                    x, y, fill, size, anchor, weight == null ? "" : " font-weight=\"" + weight + "\"", escape(text)));
        }

        String done() {
            return sb + "</svg>\n";
        }
    }

    /**
     * Reads a CSV file written by Csv: one map per row, from column name to cell. The result
     * files have no quoted cells, so splitting on commas is enough.
     */
    static List<Map<String, String>> read(Path file) {
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            String[] header = lines.getFirst().split(",");
            List<Map<String, String>> rows = new ArrayList<>();
            for (String line : lines.subList(1, lines.size())) {
                if (line.isBlank()) {
                    continue;
                }
                String[] cells = line.split(",", -1);
                Map<String, String> row = new HashMap<>();
                for (int i = 0; i < header.length; i++) {
                    row.put(header[i], i < cells.length ? cells[i] : "");
                }
                rows.add(row);
            }
            return rows;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void write(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A CSV cell as a number: the files use a dot for decimals. */
    static double num(Map<String, String> row, String column) {
        return Double.parseDouble(row.get(column));
    }

    /** 1, 2 or 5 times a power of ten: a round step that gives at most about ticks ticks up to max. */
    static double niceStep(double max, int ticks) {
        if (max <= 0) {
            return 1;
        }
        double raw = max / ticks;
        double magnitude = Math.pow(10, Math.floor(Math.log10(raw)));
        double f = raw / magnitude;
        return (f <= 1 ? 1 : f <= 2 ? 2 : f <= 5 ? 5 : 10) * magnitude;
    }

    /** A tick label: whole numbers when the step is, otherwise one decimal. */
    static String tick(double value, double step) {
        return String.format(Numbers.FORMAT, step >= 1 ? "%,.0f" : "%.1f", value);
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
