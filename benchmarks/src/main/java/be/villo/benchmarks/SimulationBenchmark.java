package be.villo.benchmarks;

import be.villo.domain.Numbers;
import be.villo.domain.Scenario;
import be.villo.domain.SimulationConfig;
import be.villo.domain.SimulationResult;
import be.villo.domain.SimulationStats;
import be.villo.domain.StationSnapshot;
import be.villo.pekko.PekkoSimulation;
import be.villo.vthreads.VirtualThreadSimulation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The simulation benchmark: the full simulation (SimulationConfig.defaults(), with riding
 * time and the clock), once per scenario and model, timed. The same runs as
 *
 *   mvn -pl sim-pekko exec:java      and      mvn -pl sim-vthreads exec:java
 *
 * but all four in one go, with the results in two CSV files in results/:
 *   - 1-simulation-summary.csv: per scenario and model, the trip outcomes, ride times,
 *     empty and full stations, and how long the run took in real time;
 *   - 1-simulation-snapshots.csv: per simulated minute, the number of empty and full stations
 *     (for a chart of how the stations run empty during rush hour).
 *
 * Unlike the throughput benchmark this does not measure speed: the simulation runs at a fixed
 * speedup, so both models take about the same real time. What it shows is that both models
 * produce the same outcome, from the same rules and the same trips.
 */
final class SimulationBenchmark {

    private static final Logger log = LoggerFactory.getLogger(SimulationBenchmark.class);

    /** Only static methods: no instances. */
    private SimulationBenchmark() {
    }

    static void run() throws InterruptedException {
        SimulationConfig config = SimulationConfig.defaults();
        System.out.println("Simulation: " + config);

        List<List<Object>> summaries = new ArrayList<>();
        List<List<Object>> snapshots = new ArrayList<>();
        for (Scenario scenario : Scenario.values()) {
            for (String model : List.of("Pekko", "vthreads")) {
                // While it runs, the simulation logs its own progress lines.
                log.info("{}, {}: started", model, scenario);
                long start = System.nanoTime();
                SimulationResult result = model.equals("Pekko")
                        ? PekkoSimulation.run(config, scenario)
                        : VirtualThreadSimulation.run(config, scenario);
                double seconds = (System.nanoTime() - start) / 1e9;
                log.info(String.format(Numbers.FORMAT, "%s, %s: done in %.1f s%n%s",
                        model, scenario, seconds, result.summary()));

                SimulationStats.Summary s = result.summary();
                summaries.add(List.of(model, scenario, s.trips(), s.completed(), s.rerouted(),
                        s.failedNoBike(), s.failedNoDock(),
                        s.medianRideTime().toMillis() / 1e3, s.p99RideTime().toMillis() / 1e3,
                        s.maxEmpty(), s.avgEmpty(), s.maxFull(), s.avgFull(), seconds));
                // In the Pekko version the snapshots can arrive out of order (each one is
                // collected by its own actor), so sort them by simulated time.
                result.snapshots().stream()
                        .sorted(Comparator.comparing(StationSnapshot::simTime))
                        .forEach(snap -> snapshots.add(List.of(model, scenario, snap.simTime().toMinutes(),
                                snap.stations(), snap.emptyStations(), snap.fullStations())));
            }
        }

        Path summaryFile = BenchmarkMain.RESULTS.resolve("1-simulation-summary.csv");
        Path snapshotsFile = BenchmarkMain.RESULTS.resolve("1-simulation-snapshots.csv");
        Csv.write(summaryFile,
                List.of("model", "scenario", "trips", "completed", "rerouted", "failed_no_bike", "failed_no_dock",
                        "median_ride_s", "p99_ride_s", "max_empty", "avg_empty", "max_full", "avg_full",
                        "real_seconds"),
                summaries);
        Csv.write(snapshotsFile,
                List.of("model", "scenario", "sim_minute", "stations", "empty", "full"),
                snapshots);
        System.out.printf("%nWrote %s%n  and %s%n", summaryFile, snapshotsFile);
    }
}
