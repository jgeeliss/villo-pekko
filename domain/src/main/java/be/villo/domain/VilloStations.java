package be.villo.domain;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;

/**
 * The city: the real Villo stations of Brussels, from resources/villo-stations.csv.
 *
 * Source: the dataset stations-villo-bruxelles-rbc on opendata.brussels.be, published by JCDecaux
 * under CC BY 4.0, downloaded on 9 December 2026. Only the open stations (338 of 344), and only the
 * columns we use: id, name (French / Dutch when they differ), latitude, longitude and capacity
 * (bike_stands).
 *
 * The file is part of the project instead of downloaded at start-up: every run, test and benchmark
 * then uses the same city, also offline.
 *
 * The dataset has no bike counts: every station starts with a random number of bikes between 0
 * and its capacity. Same seed, same counts, so both simulations start from an identical city.
 */
public final class VilloStations {

    private static final String RESOURCE = "/villo-stations.csv";

    /**
     * One line of the file, read once. Not a Station: a Station keeps a bike count that changes,
     * so every run gets new Station objects made from these.
     */
    private record Row(String id, String name, double latitude, double longitude, int capacity) {}

    private static final List<Row> ROWS = read();

    /** Only static methods: no instances. */
    private VilloStations() {
    }

    /** How many stations the city has. */
    public static int count() {
        return ROWS.size();
    }

    /**
     * Fresh, mutable stations, sorted by id number. The list is unmodifiable; the Station objects
     * inside it are not (they keep a bike count).
     */
    public static List<Station> load(long seed) {
        // java.util.Random with a fixed seed produces the same sequence of numbers every run.
        Random random = new Random(seed);
        return ROWS.stream()
                .map(r -> new Station(r.id(), r.name(), r.latitude(), r.longitude(), r.capacity(),
                        random.nextInt(r.capacity() + 1)))
                .toList();
    }

    private static List<Row> read() {
        InputStream in = VilloStations.class.getResourceAsStream(RESOURCE);
        if (in == null) {
            throw new IllegalStateException(RESOURCE + " is not on the classpath");
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            return reader.lines()
                    .skip(1) // the header: id;name;latitude;longitude;capacity
                    .map(line -> line.split(";"))
                    .map(f -> new Row(f[0], f[1], Double.parseDouble(f[2]), Double.parseDouble(f[3]),
                            Integer.parseInt(f[4])))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
