package be.villo.vthreads;

import be.villo.domain.CityMap;
import be.villo.domain.TimeScale;
import be.villo.domain.Trip;
import be.villo.domain.TripOutcome;
import be.villo.domain.TripOutcome.FailureReason;

import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * One cyclist doing one trip, meant to run on its own virtual thread. Same rules as
 * CyclistActor in sim-pekko: rent at the origin, ride, dock at the destination, and if that
 * is full, ride on to the nearest station not tried yet.
 *
 * A hop is one ride from one station to the next. A trip has one hop if the destination has
 * a free dock, and one more hop for every full station he encounters.
 *
 * Compare the shape of the code with CyclistActor:
 *   - Here the whole trip is one method, read from top to bottom: a loop with a sleep in it.
 *     The progress (where am I, where to next, how long have I ridden) lives in local
 *     variables, on the thread's stack.
 *   - The actor splits the same steps over message handlers (onRentReply, onArrived,
 *     onReturnReply) and keeps the progress in fields, because it has no stack of its own
 *     between two messages.
 * While riding, this cyclist is a sleeping virtual thread, with its stack kept in memory.
 * The actor is just a timer message waiting to be delivered.
 */
public final class Cyclist {

    private final Trip trip;
    private final CityMap map;
    /** Shared with every other cyclist: that is why each station has its own lock. */
    private final Map<String, LockedStation> stations;
    private final TimeScale timeScale;

    public Cyclist(Trip trip, CityMap map, Map<String, LockedStation> stations, TimeScale timeScale) {
        this.trip = trip;
        this.map = map;
        this.stations = stations;
        this.timeScale = timeScale;
    }

    /**
     * Does the whole trip and returns how it ended. Blocks the calling thread for as long
     * as the ride takes (scaled to real time), so call it on its own virtual thread.
     *
     * Throws InterruptedException if the thread is interrupted while riding, for example
     * when the simulation is shut down early.
     */
    public TripOutcome ride() throws InterruptedException {
        if (!station(trip.originId()).tryRent()) {
            return new TripOutcome.Failed(trip, FailureReason.NO_BIKE);
        }

        Set<String> triedDocks = new HashSet<>();
        String from = trip.originId();
        String target = trip.destinationId();
        Duration rideTime = Duration.ZERO;
        int dockAttempts = 0;

        while (true) {
            Duration hop = map.rideTime(from, target);
            rideTime = rideTime.plus(hop);
            // The ride itself. On a virtual thread, sleep does not block a platform thread:
            // the virtual thread is "parked" (set aside, stack and all) and its carrier
            // thread is free to run other virtual threads until the time is up.
            // This plays the role of the Arrived timer in CyclistActor.
            Thread.sleep(timeScale.toReal(hop));

            dockAttempts++;
            if (station(target).tryReturn()) {
                return new TripOutcome.Completed(trip, target, dockAttempts, rideTime);
            }
            // Full: remember it, and ride on to the nearest station not tried yet.
            triedDocks.add(target);
            Optional<String> next = map.nearestStation(target, triedDocks);
            if (next.isEmpty()) {
                return new TripOutcome.Failed(trip, FailureReason.NO_FREE_DOCK);
            }
            from = target;
            target = next.get();
        }
    }

    /** The station with this id; fail on unknown id. */
    private LockedStation station(String id) {
        LockedStation station = stations.get(id);
        if (station == null) {
            throw new IllegalArgumentException("no station " + id);
        }
        return station;
    }
}
