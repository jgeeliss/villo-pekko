package be.villo.domain;

import java.time.Duration;

/**
 * A trip and the simulated time at which it begins.
 * departure is measured from the start of the simulation (0 = the first moment).
 */
public record ScheduledTrip(Duration departure, Trip trip) {
}
