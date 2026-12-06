package be.villo.pekko;

import be.villo.domain.Scenario;
import be.villo.domain.SimulationConfig;
import be.villo.domain.SimulationResult;

/**
 * Runs one scenario on the Pekko simulation and prints a summary.
 *
 *   mvn -pl sim-pekko exec:java                          (rush hour, the default)
 *   mvn -pl sim-pekko exec:java "-Dexec.args=UNIFORM"
 */
public class Main {

    public static void main(String[] args) {
        // "UNIFORM" or "RUSH_HOUR"
        Scenario scenario = args.length > 0
                ? Scenario.valueOf(args[0])
                : Scenario.RUSH_HOUR;
        SimulationConfig config = SimulationConfig.defaults();

        System.out.printf("Pekko, scenario %s: %s%n", scenario, config);
        long start = System.nanoTime();
        SimulationResult result = PekkoSimulation.run(config, scenario);
        System.out.println(result.summary());
        System.out.printf("Real time: %.1f s%n", (System.nanoTime() - start) / 1e9);
    }
}
