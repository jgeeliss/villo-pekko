package be.villo.benchmarks;

import be.villo.domain.Numbers;
import be.villo.domain.Station;
import be.villo.domain.Trip;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Fault injection (H5): one station crashes on every CRASH_EVERY-th rent or return, like a
 * terminal that fails in the middle of a request. The crash comes before the station changes
 * anything, so the bike count itself stays right.
 *
 *   mvn -pl benchmarks exec:java "-Dexec.args=faults"
 *
 * Virtual threads, without any exception handling: the exception flies out of tryRent or
 * tryReturn, through the cyclist's code, and ends its virtual thread. That cyclist does none of
 * its remaining trips. If it crashed while returning, its bike is gone with it: in no station.
 *
 * Virtual threads with a try/catch around every station call: the cyclist catches the failure
 * and simply tries again, up to MAX_RETRIES times. The station has nothing that can "die": the
 * crash only ended one method call, and the lock was released. So the retry almost always works.
 * The catch is that every caller has to remember to write it.
 *
 * The stations are big (CAPACITY docks, half full), so they are never empty or full: the only
 * thing that can go wrong is the injected crash.
 */
final class FaultDemo {

    private static final Logger log = LoggerFactory.getLogger(FaultDemo.class);

    private static final int STATIONS = 10;
    private static final int CAPACITY = 10_000;
    private static final int CYCLISTS = 1_000;
    private static final int TRIPS_PER_CYCLIST = 100;
    /** The faulty station crashes on every this-many-th operation. */
    private static final int CRASH_EVERY = 100;
    private static final String FAULTY = "S01";
    /** Tries after a caught failure; then the cyclist gives up that rent or return. */
    private static final int MAX_RETRIES = 3;
    private static final long SEED = 42;

    /**
     * The injected crash. The extra constructor arguments switch off the stack trace: a few
     * hundred of them would only cost time, and nobody reads them.
     */
    private static final class StationFailure extends RuntimeException {
        StationFailure(String stationId) {
            super("injected failure in station " + stationId, null, false, false);
        }
    }

    /** Decides when the faulty station crashes. Thread-safe: every cyclist calls it. */
    private static final class Faults {
        final AtomicInteger operations = new AtomicInteger();
        final AtomicInteger crashes = new AtomicInteger();

        /** Throws on every CRASH_EVERY-th operation on the faulty station. */
        void maybeFail(String stationId) {
            if (stationId.equals(FAULTY) && operations.incrementAndGet() % CRASH_EVERY == 0) {
                crashes.incrementAndGet();
                throw new StationFailure(stationId);
            }
        }
    }

    /**
     * LockedStation with the fault injected inside the lock. synchronized releases the lock
     * when the method throws too, so a crash never leaves the station locked.
     */
    private static final class FaultyLockedStation {
        private final Station station;
        private final Faults faults;

        FaultyLockedStation(Station station, Faults faults) {
            this.station = station;
            this.faults = faults;
        }

        synchronized boolean tryRent() {
            faults.maybeFail(station.id());
            return station.tryRent();
        }

        synchronized boolean tryReturn() {
            faults.maybeFail(station.id());
            return station.tryReturn();
        }
    }

    /**
     * What one run did.
     *   completed: trips whose bike was docked at the destination;
     *   caught: failures caught by a cyclist (each one followed by a retry, unless it was the last);
     *   givenUp: trips given up after MAX_RETRIES retries (if at the return, the bike stays with
     *   the cyclist);
     *   deadCyclists: cyclists whose thread ended with an exception;
     *   bikesMissing: bikes in no station at the end.
     */
    private record Result(String variant, int crashes, int completed, int caught, int givenUp, int deadCyclists,
                          int bikesMissing, long wallNanos) {}

    /** Only static methods: no instances. */
    private FaultDemo() {
    }

    static void run() throws InterruptedException {
        System.out.printf(Numbers.FORMAT, "Faults: %d stations, %,d cyclists x %d trips, station %s crashes on every %d-th operation%n",
                STATIONS, CYCLISTS, TRIPS_PER_CYCLIST, FAULTY, CRASH_EVERY);
        log(virtualThreads(false));
        log(virtualThreads(true));
    }

    // ---- Virtual threads ----

    /**
     * Every cyclist on its own virtual thread, doing its trips one by one. With retry, every
     * station call is wrapped in a try/catch; without, a crash ends the cyclist.
     */
    private static Result virtualThreads(boolean retry) throws InterruptedException {
        List<Station> stationList = stations();
        Faults faults = new Faults();
        Map<String, FaultyLockedStation> stations = new HashMap<>();
        stationList.forEach(s -> stations.put(s.id(), new FaultyLockedStation(s, faults)));
        int bikesBefore = bikesIn(stationList);

        AtomicInteger completed = new AtomicInteger();
        AtomicInteger caught = new AtomicInteger();
        AtomicInteger givenUp = new AtomicInteger();
        AtomicInteger deadCyclists = new AtomicInteger();

        long start = System.nanoTime();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (List<Trip> plan : plans(stationList)) {
                executor.submit(() -> {
                    try {
                        for (Trip trip : plan) {
                            FaultyLockedStation origin = stations.get(trip.originId());
                            FaultyLockedStation destination = stations.get(trip.destinationId());
                            // && stops at the first false: no bike, no return.
                            if (call(origin::tryRent, retry, caught) && call(destination::tryReturn, retry, caught)) {
                                completed.incrementAndGet();
                            } else {
                                givenUp.incrementAndGet();
                            }
                        }
                    } catch (StationFailure e) {
                        // Nobody handled the crash: this cyclist's thread ends here. (Only
                        // counted; without this catch the executor would swallow it silently.)
                        deadCyclists.incrementAndGet();
                    }
                });
            }
        }
        long wall = System.nanoTime() - start;
        return new Result(retry ? "vthreads-retry" : "vthreads-uncaught", faults.crashes.get(), completed.get(),
                caught.get(), givenUp.get(), deadCyclists.get(), bikesBefore - bikesIn(stationList), wall);
    }

    /**
     * One station call (a rent or a return; no riding time: only the stations matter here).
     * Returns true if it worked, false if the cyclist gave up after MAX_RETRIES retries.
     * Without retry, a StationFailure is not caught and flies on to the caller.
     */
    private static boolean call(BooleanSupplier request, boolean retry, AtomicInteger caught) {
        for (int attempt = 0; ; attempt++) {
            try {
                if (!request.getAsBoolean()) {
                    throw new IllegalStateException("a station was empty or full: CAPACITY is too small");
                }
                return true;
            } catch (StationFailure e) {
                if (!retry) {
                    throw e;
                }
                caught.incrementAndGet();
                if (attempt == MAX_RETRIES) {
                    return false;
                }
            }
        }
    }

    // ---- Shared ----

    /** STATIONS stations of CAPACITY docks, half full. No location needed. */
    private static List<Station> stations() {
        List<Station> stations = new ArrayList<>(STATIONS);
        for (int i = 1; i <= STATIONS; i++) {
            stations.add(new Station("S%02d".formatted(i), "Station " + i, 0, 0, CAPACITY, CAPACITY / 2));
        }
        return stations;
    }

    /**
     * One plan per cyclist: TRIPS_PER_CYCLIST trips between two different random stations.
     * From a seed, so every variant gets the same plans.
     */
    private static List<List<Trip>> plans(List<Station> stations) {
        List<String> ids = stations.stream().map(Station::id).sorted().toList();
        Random random = new Random(SEED);
        List<List<Trip>> plans = new ArrayList<>(CYCLISTS);
        for (int c = 0; c < CYCLISTS; c++) {
            List<Trip> plan = new ArrayList<>(TRIPS_PER_CYCLIST);
            for (int i = 0; i < TRIPS_PER_CYCLIST; i++) {
                int from = random.nextInt(ids.size());
                // Any other station: skip from by adding 1 to ids.size() - 1, around the circle.
                int to = (from + 1 + random.nextInt(ids.size() - 1)) % ids.size();
                plan.add(new Trip("c" + c, ids.get(from), ids.get(to)));
            }
            plans.add(plan);
        }
        return plans;
    }

    private static int bikesIn(List<Station> stations) {
        return stations.stream().mapToInt(Station::bikes).sum();
    }

    /** One line per variant; caught and given up only where they apply. */
    private static void log(Result r) {
        StringBuilder line = new StringBuilder(String.format(Numbers.FORMAT, "%s: %,d of %,d trips done in %,.0f ms, %,d crashes",
                r.variant(), r.completed(), CYCLISTS * TRIPS_PER_CYCLIST, r.wallNanos() / 1e6, r.crashes()));
        if (r.caught() > 0) {
            line.append(String.format(Numbers.FORMAT, ", %,d caught", r.caught()));
        }
        if (r.givenUp() > 0) {
            line.append(String.format(Numbers.FORMAT, ", %,d given up", r.givenUp()));
        }
        line.append(String.format(Numbers.FORMAT, ", %,d cyclists dead, %,d bikes missing",
                r.deadCyclists(), r.bikesMissing()));
        log.info(line.toString());
    }
}
