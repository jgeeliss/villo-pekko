package be.villo.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Generates a city of stations around the centre of Brussels.
 * Same seed, same stations: both simulations and every benchmark run start from an identical city.
 * (Real Villo! locations from open data would be cool, maybe later if time allows)
 */
public final class CityGenerator {

    /** Grand-Place, the centre of the generated city. */
    public static final GeoPoint BRUSSELS_CENTRE = new GeoPoint(50.8467, 4.3525);

    /** One degree of latitude is about 111 km everywhere on Earth. */
    private static final double METERS_PER_DEGREE_LATITUDE = 111_320;
    private static final int MIN_CAPACITY = 15;
    private static final int MAX_CAPACITY = 35;

    /** Only static methods: no instances. */
    private CityGenerator() {
    }

    /**
     * count: number of stations.
     * radiusMeters: stations are spread uniformly over a disc of this radius.
     * seed: random seed; the same seed always gives the same city.
     */
    public static List<Station> brussels(int count, double radiusMeters, long seed) {
        if (count <= 0) {
            throw new IllegalArgumentException("count must be positive");
        }
        // java.util.Random with a fixed seed produces the same sequence of numbers every run.
        Random random = new Random(seed);
        // A degree of longitude gets shorter towards the poles: multiply by cos(latitude).
        // In Brussels it is about 70 km instead of 111 km.
        double metersPerDegreeLongitude =
                METERS_PER_DEGREE_LATITUDE * Math.cos(Math.toRadians(BRUSSELS_CENTRE.latitude()));

        List<Station> stations = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            // A random point on the disc: a random distance from the centre and a random angle.
            // sqrt makes the points uniform over the disc instead of crowding the centre
            // (there is more room in the outer rings than near the middle).
            double distance = radiusMeters * Math.sqrt(random.nextDouble());
            double angle = 2 * Math.PI * random.nextDouble();
            // Convert the offset in meters (north = sin, east = cos) to degrees.
            double latitude = BRUSSELS_CENTRE.latitude() + distance * Math.sin(angle) / METERS_PER_DEGREE_LATITUDE;
            double longitude = BRUSSELS_CENTRE.longitude() + distance * Math.cos(angle) / metersPerDegreeLongitude;

            // 15 to 35 docks, and anywhere from empty to full.
            int capacity = MIN_CAPACITY + random.nextInt(MAX_CAPACITY - MIN_CAPACITY + 1);
            int bikes = random.nextInt(capacity + 1);

            String id = "S%03d".formatted(i); // S001, S002, ...
            stations.add(new Station(id, "Station " + id, latitude, longitude, capacity, bikes));
        }
        // The list is unmodifiable; the Station objects inside it are not (they keep a bike count).
        return List.copyOf(stations);
    }
}
