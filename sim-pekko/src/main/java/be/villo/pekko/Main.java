package be.villo.pekko;

import be.villo.domain.Numbers;
import be.villo.domain.Scenario;
import be.villo.domain.SimulationConfig;
import be.villo.domain.SimulationResult;
import org.slf4j.LoggerFactory;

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

        // Start SLF4J (and so Logback) now, on this thread. Otherwise Pekko's first log message
        // arrives from another thread while SLF4J is still starting up, and SLF4J prints a
        // warning that it had to hold that message back and "replay" it.
        LoggerFactory.getILoggerFactory();

        System.out.printf("Pekko, scenario %s: %s%n", scenario, config);
        long start = System.nanoTime();
        SimulationResult result = PekkoSimulation.run(config, scenario);
        System.out.println(result.summary());
        System.out.printf(Numbers.FORMAT, "Real time: %.1f s%n", (System.nanoTime() - start) / 1e9);
    }
}
