package be.villo.pekko;

import be.villo.domain.Scenario;
import be.villo.domain.SimulationConfig;
import be.villo.domain.SimulationResult;
import be.villo.domain.TimeScale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The blocking entry point: starts its own actor system, runs, shuts down and returns.
 * A small, very fast config, so the test takes about a second instead of half a minute.
 */
class PekkoSimulationTest {

    private static final SimulationConfig SMALL = new SimulationConfig(
            7, 20, 3_000, 200, Duration.ofMinutes(30), Duration.ofMinutes(1), new TimeScale(60_000));

    @Test
    @Timeout(30)
    void runReturnsTheResultOfEveryTrip() {
        SimulationResult result = PekkoSimulation.run(SMALL, Scenario.UNIFORM);

        var summary = result.summary();
        assertEquals(200, summary.trips());
        assertEquals(200, summary.completed() + summary.failedNoBike() + summary.failedNoDock());
    }
}
