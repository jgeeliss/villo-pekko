package be.villo.domain;

import java.time.Duration;

/**
 * Converts simulated time to real (wall-clock) time.
 *
 * speedup: how many times faster than real time the simulation runs.
 * Example: a speedup of 600 means 10 simulated minutes pass in 1 real second.
 * Both simulations use the same TimeScale, so a ride takes equally long in each.
 */
public record TimeScale(double speedup) {

    public TimeScale {
        // !(speedup > 0) also rejects NaN, for which every comparison is false.
        if (!(speedup > 0) || Double.isInfinite(speedup)) {
            throw new IllegalArgumentException("speedup must be a positive, finite number");
        }
    }

    public Duration toReal(Duration simulated) {
        return Duration.ofNanos(Math.round(simulated.toNanos() / speedup));
    }
}
