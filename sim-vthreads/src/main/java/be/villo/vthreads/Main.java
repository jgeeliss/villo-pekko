package be.villo.vthreads;

import be.villo.domain.Numbers;
import be.villo.domain.Scenario;
import be.villo.domain.SimulationConfig;
import be.villo.domain.SimulationResult;

/**
 * Runs one scenario on the virtual-threads simulation and prints a summary.
 *
 *   mvn -pl sim-vthreads exec:java                          (rush hour, the default)
 *   mvn -pl sim-vthreads exec:java "-Dexec.args=UNIFORM"
 */
public class Main {

    public static void main(String[] args) throws InterruptedException {
        // "UNIFORM" or "RUSH_HOUR"
        Scenario scenario = args.length > 0
                ? Scenario.valueOf(args[0])
                : Scenario.RUSH_HOUR;
        SimulationConfig config = SimulationConfig.defaults();

        System.out.printf("Virtual threads, scenario %s: %s%n", scenario, config);
        long start = System.nanoTime();
        SimulationResult result = VirtualThreadSimulation.run(config, scenario);
        System.out.println(result.summary());
        System.out.printf(Numbers.FORMAT, "Real time: %.1f s%n", (System.nanoTime() - start) / 1e9);
    }
}
