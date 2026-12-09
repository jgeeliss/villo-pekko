package be.villo.live;

import be.villo.domain.Station;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;

/**
 * The real Villo stations of Brussels, from resources/live/villo-stations.csv.
 *
 * Source: the dataset stations-villo-bruxelles-rbc on opendata.brussels.be, published by JCDecaux
 * under CC BY 4.0, downloaded on 9 December 2026. Only the open stations (338 of 344), and only the
 * columns we use: id, name (French / Dutch when they differ), latitude, longitude and capacity
 * (bike_stands).
 *
 * The file is part of the project instead of downloaded at start-up: the map then also works
 * offline, and shows the same city every time.
 *
 * The dataset has no bike counts. Like CityGenerator, every station starts with a random number
 * of bikes between 0 and its capacity, from a fixed seed.
 *
 * Only the live map uses these stations. The benchmarks keep CityGenerator's 100 stations: their
 * results in the README were measured with those.
 */
final class VilloStations {

    private static final String RESOURCE = "/live/villo-stations.csv";

    /** Only static methods: no instances. */
    private VilloStations() {
    }

    static List<Station> load(long seed) {
        InputStream in = VilloStations.class.getResourceAsStream(RESOURCE);
        if (in == null) {
            throw new IllegalStateException(RESOURCE + " is not on the classpath");
        }
        Random random = new Random(seed);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            return reader.lines()
                    .skip(1) // the header
                    .map(line -> line.split(";"))
                    .map(f -> {
                        int capacity = Integer.parseInt(f[4]);
                        return new Station(f[0], f[1], Double.parseDouble(f[2]), Double.parseDouble(f[3]),
                                capacity, random.nextInt(capacity + 1));
                    })
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
