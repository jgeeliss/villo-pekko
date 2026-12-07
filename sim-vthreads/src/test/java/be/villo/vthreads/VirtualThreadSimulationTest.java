package be.villo.vthreads;

import be.villo.domain.Scenario;
import be.villo.domain.SimulationConfig;
import be.villo.domain.SimulationResult;
import be.villo.domain.TimeScale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The blocking entry point: starts a thread per cyclist, runs the clock, returns the result.
 * The same small, very fast config as PekkoSimulationTest, so the test takes about a second.
 */
class VirtualThreadSimulationTest {

    private static final SimulationConfig SMALL = new SimulationConfig(
            7, 20, 3_000, 200, Duration.ofMinutes(30), Duration.ofMinutes(1), new TimeScale(60_000));

    @Test
    @Timeout(30)
    void runReturnsTheResultOfEveryTrip() throws InterruptedException {
        SimulationResult result = VirtualThreadSimulation.run(SMALL, Scenario.UNIFORM);

        var summary = result.summary();
        assertEquals(200, summary.trips());
        assertEquals(200, summary.completed() + summary.failedNoBike() + summary.failedNoDock());
    }
}
