package be.villo.vthreads;

import be.villo.domain.CityMap;
import be.villo.domain.Numbers;
import be.villo.domain.Scenario;
import be.villo.domain.ScheduledTrip;
import be.villo.domain.SimulationConfig;
import be.villo.domain.SimulationResult;
import be.villo.domain.SimulationStats;
import be.villo.domain.Station;
import be.villo.domain.StationSnapshot;
import be.villo.domain.TripOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Plain blocking entry point, like PekkoSimulation: runs one simulation and returns the result.
 * Code outside (Main, later the benchmarks) just calls run(...) like a normal method.
 *
 * Unlike PekkoSimulation, no bridge is needed: there is no separate actor world. The clock
 * loop runs on the calling thread itself, so when the loop ends, the result is simply the
 * return value. Compare the CompletableFuture that PekkoSimulation needs.
 *
 * The clock loop does what SimulationActor does, with plain threads:
 *   - SimulationActor's fixed-rate Tick timer VS a loop on the calling thread that waits until
 *     the next tick is due;
 *   - spawning a CyclistActor VS starting a virtual thread that calls Cyclist.ride();
 *   - a TripFinished message VS the cyclist's thread recording its outcome itself, under a
 *     lock, because many cyclist threads share the same SimulationStats;
 *   - a SnapshotCollector actor VS the clock thread reading every station itself
 */
public final class VirtualThreadSimulation {

    /** The same kind of logger SimulationActor gets from Pekko: SLF4J, printed by Logback. */
    private static final Logger log = LoggerFactory.getLogger(VirtualThreadSimulation.class);

    /** A progress line every this many ticks: with 1-minute ticks, every 10 simulated minutes. */
    private static final int LOG_EVERY_TICKS = 10;

    /** Only static methods: no instances. */
    private VirtualThreadSimulation() {
    }

    /**
     * Runs the whole simulation and returns its result. Blocks the calling thread until the
     * last trip has finished.
     *
     * Throws InterruptedException if the calling thread is interrupted while waiting for a tick.
     */
    public static SimulationResult run(SimulationConfig config, Scenario scenario) throws InterruptedException {
        List<Station> stationList = config.createStations();
        List<ScheduledTrip> schedule = config.createSchedule(scenario, stationList);

        // Shared by every cyclist thread: the map is immutable, each station has its own lock.
        CityMap map = CityMap.of(stationList);
        Map<String, LockedStation> stations = new HashMap<>();
        for (Station station : stationList) {
            stations.put(station.id(), new LockedStation(station));
        }

        // SimulationStats is not thread-safe, and every cyclist thread records into it, so
        // every use is wrapped in synchronized (stats). In the Pekko version only
        // SimulationActor touches it, so it needs no lock there.
        SimulationStats stats = new SimulationStats();
        // Counts down once per finished trip; the clock waits on it to know when to stop.
        CountDownLatch tripsDone = new CountDownLatch(schedule.size());

        long start = System.nanoTime();
        long tickRealNanos = config.timeScale().toReal(config.tick()).toNanos();
        Duration simNow = Duration.ZERO;
        int nextTrip = 0;

        // One new virtual thread per submitted task. try-with-resources: close() at the end
        // of the block waits until every cyclist thread has finished.
        try (ExecutorService cyclists = Executors.newVirtualThreadPerTaskExecutor()) {
            for (long k = 1; ; k++) {
                // Fixed rate, like startTimerAtFixedRate: tick k is due k ticks after the start,
                // however long the work of the previous tick took. So no drift builds up.
                long untilTick = start + k * tickRealNanos - System.nanoTime();
                // Wait for the next tick, but wake up early if the last trip finishes first.
                // await returns true as soon as the count reaches 0: then the run is over.
                if (tripsDone.await(Math.max(untilTick, 0), TimeUnit.NANOSECONDS)) {
                    break;
                }
                simNow = simNow.plus(config.tick());

                // Start every trip whose departure has come: one virtual thread per cyclist.
                while (nextTrip < schedule.size() && schedule.get(nextTrip).departure().compareTo(simNow) < 0) {
                    Cyclist cyclist = new Cyclist(schedule.get(nextTrip++).trip(), map, stations, config.timeScale());
                    // The lambda returns a value (null), so it is a Callable instead of a
                    // Runnable. Only a Callable may throw the InterruptedException of ride().
                    cyclists.submit(() -> {
                        try {
                            TripOutcome outcome = cyclist.ride();
                            synchronized (stats) {
                                stats.record(outcome);
                            }
                        } finally {
                            // Also when ride() throws: otherwise the clock would wait forever.
                            tripsDone.countDown();
                        }
                        return null;
                    });
                }

                // Count the empty and full stations at this tick.
                StationSnapshot snapshot = snapshot(simNow, stations.values());
                synchronized (stats) {
                    stats.record(snapshot);
                }

                // Progress, the same line as SimulationActor logs, but starting with vthreads-sim.
                // started: cyclist threads started so far; riding: started but not finished.
                // getCount() is what the latch still waits for, so finished = trips - getCount().
                if (k % LOG_EVERY_TICKS == 0) {
                    long finished = schedule.size() - tripsDone.getCount();
                    log.info(String.format(Numbers.FORMAT,
                            "vthreads-sim %s | started %,d/%,d, riding %,d, finished %,d | empty %d, full %d",
                            format(simNow), nextTrip, schedule.size(), nextTrip - finished, finished,
                            snapshot.emptyStations(), snapshot.fullStations()));
                }
            }
        }
        log.info(String.format(Numbers.FORMAT, "vthreads-sim %s | all %,d trips finished", format(simNow), schedule.size()));

        synchronized (stats) {
            // A cyclist that crashed counted down without recording an outcome. Its exception
            // is kept in a Future nobody reads, so check here instead of hiding the problem.
            if (stats.tripsRecorded() != schedule.size()) {
                throw new IllegalStateException("%d of %d cyclists crashed".formatted(
                        schedule.size() - stats.tripsRecorded(), schedule.size()));
            }
            return stats.result();
        }
    }

    /**
     * Reads every station, each under its own lock, one after the other, and counts the empty
     * and full ones. The clock thread can simply call the stations.
     *
     * This is not one exact moment, because while it reads station 50,
     * cyclists may already have changed station 1. Making it exact we would need holding all 100
     * locks at once, which stops every cyclist. An approximation is enough.
     */
    private static StationSnapshot snapshot(Duration simTime, Collection<LockedStation> stations) {
        int empty = 0;
        int full = 0;
        for (LockedStation station : stations) {
            int bikes = station.bikes();
            if (bikes == 0) {
                empty++;
            } else if (bikes == station.capacity()) {
                full++;
            }
        }
        return new StationSnapshot(simTime, stations.size(), empty, full);
    }

    /** 80 simulated minutes becomes "1h20m". */
    private static String format(Duration d) {
        return "%dh%02dm".formatted(d.toHours(), d.toMinutesPart());
    }
}
