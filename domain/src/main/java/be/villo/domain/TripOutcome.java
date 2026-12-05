package be.villo.domain;

import java.time.Duration;

/**
 * How a trip ended. Both simulations report exactly these outcomes,
 * so the statistics are the same for both.
 *
 * sealed: a TripOutcome is either Completed or Failed, nothing else. A switch over it
 * then needs no default branch, and the compiler warns if a case is missing.
 */
public sealed interface TripOutcome permits TripOutcome.Completed, TripOutcome.Failed {

    enum FailureReason {
        /** The origin station was empty, so the trip never started. */
        NO_BIKE,
        /** Every station was full when the cyclist tried it. */
        NO_FREE_DOCK
    }

    /**
     * The trip ended with the bike in a dock.
     *
     * dockedAt: where the bike was finally returned (may differ from the destination).
     * dockAttempts: 1 if the destination had a free dock, more if the cyclist had to re-route.
     * rideTime: total simulated riding time over all hops (one hop per station tried).
     */
    record Completed(Trip trip, String dockedAt, int dockAttempts, Duration rideTime) implements TripOutcome {
    }

    record Failed(Trip trip, FailureReason reason) implements TripOutcome {
    }
}
