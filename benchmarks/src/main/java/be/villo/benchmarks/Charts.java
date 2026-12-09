package be.villo.benchmarks;

import be.villo.domain.Numbers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
 *
 *   - throughput.svg: median ops/s per model and scenario (H1, H2), from throughput-summary.csv
 *
 * Pekko is always blue, virtual threads always orange. Coordinates in the SVG use a dot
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
        Path throughput = BenchmarkMain.RESULTS.resolve("throughput-summary.csv");
        if (Files.exists(throughput)) {
            write(OUT.resolve("throughput.svg"), throughput(read(throughput)));
            written.add("throughput.svg");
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

    // ---- throughput.svg: grouped bars, one group per scenario ----

    static String throughput(List<Map<String, String>> rows) {
        int w = 640;
        int h = 380;
        Svg svg = new Svg(w, h);
        Map<String, String> first = rows.getFirst();
        svg.title("Throughput: rent and return operations per second",
                String.format(Numbers.FORMAT, "Median of %d runs, %,d workers × %,d trips (higher is better)",
                        (int) num(first, "runs"), (int) num(first, "workers"), (int) num(first, "trips_per_worker")));
        svg.legend(56, 74);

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

        /** A coloured square and the name of each model, side by side. */
        void legend(double x, double y) {
            double cx = x;
            for (String model : MODELS) {
                sb.append(String.format(Locale.ROOT,
                        "<rect x=\"%.1f\" y=\"%.1f\" width=\"12\" height=\"12\" rx=\"2\" fill=\"%s\"/>\n",
                        cx + 4, y - 10, color(model)));
                text(cx + 26, y, label(model), TEXT, 13, "start");
                cx += 26 + label(model).length() * 7.5 + 24; // about 7,5 px per character
            }
        }

        /** A horizontal grid line, with its value to the left of the plot. */
        void gridY(double left, double right, double y, String label) {
            line(left, y, right, y, GRID, 1);
            text(left - 8, y + 4, label, TEXT_2, 12, "end");
        }

        /** A bar from the baseline up to top: square at the baseline, rounded at the top. */
        void bar(double x, double top, double w, double baseline, String fill) {
            double r = Math.min(4, Math.max(0, baseline - top));
            sb.append(String.format(Locale.ROOT,
                    "<path d=\"M%.1f %.1f V%.1f Q%.1f %.1f %.1f %.1f H%.1f Q%.1f %.1f %.1f %.1f V%.1f Z\" fill=\"%s\"/>\n",
                    x, baseline, top + r, x, top, x + r, top, x + w - r, x + w, top, x + w, top + r, baseline, fill));
        }

        void line(double x1, double y1, double x2, double y2, String stroke, double width) {
            sb.append(String.format(Locale.ROOT,
                    "<line x1=\"%.1f\" y1=\"%.1f\" x2=\"%.1f\" y2=\"%.1f\" stroke=\"%s\" stroke-width=\"%.1f\"/>\n",
                    x1, y1, x2, y2, stroke, width));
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
