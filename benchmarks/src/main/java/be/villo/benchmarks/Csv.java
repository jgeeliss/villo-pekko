package be.villo.benchmarks;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Minimal CSV writer, for the files in results/ that spreadsheets and chart tools read.
 *
 * Unlike the console output (Numbers.FORMAT, 1.000.000 and 0,54), numbers here are plain:
 * no thousands separator and a dot for decimals (Locale.ROOT), whatever the machine's
 * locale. A comma in a number would split it over two columns.
 */
final class Csv {

    /** Only static methods: no instances. */
    private Csv() {
    }

    /** Writes the header and the rows to file, creating its directory if needed. */
    static void write(Path file, List<String> header, List<List<Object>> rows) {
        List<String> lines = new ArrayList<>(rows.size() + 1);
        lines.add(String.join(",", header));
        for (List<Object> row : rows) {
            lines.add(row.stream().map(Csv::format).collect(Collectors.joining(",")));
        }
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.write(file, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * One cell. A double gets 3 decimals with a dot; text with a comma or a quote is put
     * between quotes (and a quote inside is doubled), so it stays one cell.
     */
    private static String format(Object value) {
        if (value instanceof Double d) {
            return String.format(Locale.ROOT, "%.3f", d);
        }
        String text = String.valueOf(value);
        if (text.contains(",") || text.contains("\"")) {
            return '"' + text.replace("\"", "\"\"") + '"';
        }
        return text;
    }
}
