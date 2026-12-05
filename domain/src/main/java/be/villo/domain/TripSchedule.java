package be.villo.domain;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * Generates the workload: which trips happen and when.
 *
 * The schedule is computed up front from a seed, so both simulations replay exactly the
 * same trips at the same simulated times. Any difference in results then comes from the
 * concurrency model, not from the workload.
 */
public final class TripSchedule {

    /** Number of central stations that attract most trips during rush hour. */
    public static final int HOT_SPOT_COUNT = 3;

    /** Share of rush-hour trips that head for a hot spot. */
    public static final double HOT_SPOT_SHARE = 0.8;

    /** Only static methods: no instances. */
    private TripSchedule() {
    }

    /**
     * trips: number of trips.
     * departureTimeWindow: the stretch of simulated time in which trips can start, e.g. a
     *   3-hour morning. Every departure falls in [0, departureTimeWindow): from the first moment
     *   of the simulation up to, but not including, the end of the window.
     *   It is not the length of the whole run: a trip that departs just before the window
     *   closes still has to ride, so the simulation ends a little after the window does.
     *   It is simulated time: at a 600x speedup, a 3-hour window passes in 18 real seconds.
     * seed: random seed; the same seed always gives the same schedule.
     * Returns the trips sorted by departure time.
     */
    public static List<ScheduledTrip> generate(Scenario scenario, CityMap map, int trips, Duration departureTimeWindow, long seed) {
        // Sorted, so the result does not depend on the (unspecified) order of the map's ids.
        List<String> ids = map.stationIds().stream().sorted().toList();
        if (ids.size() < 2) {
            throw new IllegalArgumentException("need at least two stations");
        }
        // At most ids.size() - 1 hot spots, so a trip to a hot spot can always find
        // a different station to start from
        List<String> hotSpots = hotSpots(map, Math.min(HOT_SPOT_COUNT, ids.size() - 1));
        Random random = new Random(seed);
        long departureTimeWindowNanos = departureTimeWindow.toNanos();

        List<ScheduledTrip> schedule = new ArrayList<>(trips);
        for (int i = 0; i < trips; i++) {
            // when: a fraction of the departure time window, from 0.0 (start) to just under 1.0 (end).
            double when;
            String destination;
            if (scenario == Scenario.UNIFORM) {
                when = random.nextDouble();
                destination = pick(ids, random);
            } else {
                // Rush hour: the average of two uniform numbers gives a triangular distribution.
                // Each nextDouble() is uniform (every value from 0 to 1 equally likely), but
                // their average is not. Like rolling two dice, where 7 is the most common total:
                //   - an average near 0.5 can come from many pairs (0.1 + 0.9, 0.4 + 0.6, ...),
                //   - an average near 0 or 1 needs both numbers to be very small or very large.
                // So departures are rare at the start and end of the window and most common in
                // the middle; the chance rises and falls in straight lines, a triangle:
                //
                //     likely    /\
                //              /  \
                //             /    \
                //            0  .5  1   (fraction of the departure time window)
                //
                // 2/9 of the departures fall in the first third, 2/9 in the last third, so 5/9
                // (about 56%) in the middle third, against 1/3 for UNIFORM (see TripScheduleTest).
                // A real morning peaks around 8:30, not exactly mid-window, but for testing
                // contention only "a clear peak" matters.
                when = (random.nextDouble() + random.nextDouble()) / 2;
                // 80% of the time pick one of the hot spots, otherwise any station.
                destination = random.nextDouble() < HOT_SPOT_SHARE ? pick(hotSpots, random) : pick(ids, random);
            }
            // Draw origins until one differs from the destination: no trip goes nowhere.
            String origin;
            do {
                origin = pick(ids, random);
            } while (origin.equals(destination));

            Duration departure = Duration.ofNanos((long) (when * departureTimeWindowNanos));
            // Ids follow the drawing order, not the departure order: after sorting below,
            // the first cyclist to leave can be any number. They only need to be unique.
            Trip trip = new Trip("cyclist-%06d".formatted(i + 1), origin, destination);
            schedule.add(new ScheduledTrip(departure, trip));
        }

        // List.sort is stable: trips with the same departure keep the order they were drawn in,
        // so the result is the same on every run.
        schedule.sort(Comparator.comparing(ScheduledTrip::departure));
        return List.copyOf(schedule);
    }

    /**
     * The count stations nearest to the geographic centre of all stations (ties by id).
     * The centre is the average latitude and longitude of the stations, not Grand-Place:
     * this works for any set of stations.
     */
    public static List<String> hotSpots(CityMap map, int count) {
        List<String> ids = map.stationIds().stream().sorted().toList();
        double latitude = ids.stream().mapToDouble(id -> map.location(id).latitude()).average().orElseThrow();
        double longitude = ids.stream().mapToDouble(id -> map.location(id).longitude()).average().orElseThrow();
        GeoPoint centre = new GeoPoint(latitude, longitude);
        return ids.stream()
                .sorted(Comparator.<String>comparingDouble(id -> centre.distanceMetersTo(map.location(id)))
                        .thenComparing(Comparator.naturalOrder()))
                .limit(count)
                .toList();
    }

    private static String pick(List<String> ids, Random random) {
        return ids.get(random.nextInt(ids.size()));
    }
}
