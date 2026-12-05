package be.villo.domain;

import java.util.List;

/**
 * What one simulation run produces: the summary numbers plus every snapshot.
 * Both the Pekko and the virtual-threads version return this same type, so whatever
 * prints or exports results treats them identically.
 *
 * A record, so it is immutable and safe to hand from the actor system to the calling thread.
 */
public record SimulationResult(SimulationStats.Summary summary, List<StationSnapshot> snapshots) {

    public SimulationResult {
        // Copy, so the result cannot change if someone keeps the original list.
        snapshots = List.copyOf(snapshots);
    }
}
