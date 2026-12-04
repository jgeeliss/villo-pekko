package be.villo.domain;

import java.time.Duration;
import java.util.Collection;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Immutable view of where the stations are, plus the travel rules that depend on it.
 * Unlike Station, this class IS thread-safe: it never changes after construction,
 * so both simulations can share one instance (both cyclist actors and virtual threads).
 */
public final class CityMap {

    /** Average cycling speed: 15 km/h. */
    public static final double CYCLING_SPEED_METERS_PER_SECOND = 15_000.0 / 3_600;

    /** Streets are not straight lines; real routes are roughly 30% longer. */
    public static final double DETOUR_FACTOR = 1.3;

    private final Map<String, GeoPoint> locations;

    // private: the only way in is of(), which validates and copies
    private CityMap(Map<String, GeoPoint> locations) {
        this.locations = locations;
    }

    /**
     * Reads only the immutable id and coordinates of each station.
     * toUnmodifiableMap builds a map that cannot be changed, and throws
     * IllegalStateException if two stations share an id.
     */
    public static CityMap of(Collection<Station> stations) {
        return new CityMap(stations.stream()
                .collect(Collectors.toUnmodifiableMap(Station::id, Station::location)));
    }

    public Set<String> stationIds() {
        return locations.keySet();
    }

    public GeoPoint location(String stationId) {
        GeoPoint point = locations.get(stationId);
        if (point == null) {
            throw new IllegalArgumentException("unknown station " + stationId);
        }
        return point;
    }

    public double distanceMeters(String fromId, String toId) {
        return location(fromId).distanceMetersTo(location(toId));
    }

    /** Estimated simulated riding time between two stations. */
    public Duration rideTime(String fromId, String toId) {
        double seconds = distanceMeters(fromId, toId) * DETOUR_FACTOR / CYCLING_SPEED_METERS_PER_SECOND;
        return Duration.ofMillis(Math.round(seconds * 1_000));
    }

    /**
     * The re-routing rule when a station is full: the station nearest to fromId
     * that has not been tried yet. Ties are broken by id, so the result is always the same
     *
     * @return empty if every station is in excluded
     */
    public Optional<String> nearestStation(String fromId, Set<String> excluded) {
        GeoPoint from = location(fromId);
        return locations.entrySet().stream()
                .filter(e -> !excluded.contains(e.getKey()))
                .min(Comparator.<Map.Entry<String, GeoPoint>>comparingDouble(e -> from.distanceMetersTo(e.getValue()))
                        .thenComparing(Map.Entry::getKey))
                .map(Map.Entry::getKey);
    }
}
