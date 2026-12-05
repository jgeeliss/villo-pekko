package be.villo.pekko;

import be.villo.domain.StationSnapshot;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.Behaviors;

import java.time.Duration;
import java.util.Collection;

/**
 * A short-lived "aggregator" actor: asks every station for its status, counts the empty and
 * full ones, sends one StationSnapshot back and stops. The SimulationActor starts a new one
 * every tick.
 *
 * Why a separate actor? With actors there is no way to read all stations at once: the only
 * way to learn a station's bike count is to ask it and wait for the reply. The clock should not
 * wait for a hundred replies itself (it would have to keep a half-finished count between its
 * other messages), so it hands the job to this helper.
 *
 * The snapshot is therefore not one atomic moment: stations may change while the replies come
 * in. That is the price of having no shared state. (The locked version has the same trade-off
 * unless it takes every lock at once.)
 *
 * Written in the functional style instead of AbstractBehavior: the actor's state (how many
 * replies so far, how many empty, how many full) is not kept in fields but passed as
 * parameters. Each message returns a new behavior with the updated counts.
 */
final class SnapshotCollector {

    // ---- Messages the actor can receive (protocol) ----
    // Only StationActor.StationStatus: the replies to the GetStatus it sends out.
    // That is why every behavior below has the type Behavior<StationActor.StationStatus>:
    // the type parameter of a Behavior is the type of message the actor accepts.
    // The collector borrows the station's reply type as its whole protocol, so it needs no
    // Command interface of its own and no message adapter.

    // ---- Replies the actor can give ----
    // One SimulationActor.SnapshotTaken, then it stops.

    /** Only static methods: the actor is made of behaviors, not of an object of this class. */
    private SnapshotCollector() {
    }

    // ---- Creating the actor ----

    /**
     * When the actor starts (Behaviors.setup), it sends GetStatus to every station, with
     * itself as the reply address. Then it waits for the replies with all counts at zero.
     *
     * Package-private (no "public"): only SimulationActor, in the same package, starts one.
     * It returns a recipe; the SimulationActor turns it into a running actor with
     * spawnAnonymous (no name needed: there is a new one every tick, and nobody looks it up).
     */
    static Behavior<StationActor.StationStatus> create(Duration simTime,
                                                       Collection<ActorRef<StationActor.Command>> stations,
                                                       ActorRef<SimulationActor.Command> replyTo) {
        return Behaviors.setup(context -> {
            // context.getSelf() is this collector's own address. Its type is
            // ActorRef<StationActor.StationStatus>, exactly what GetStatus expects as replyTo,
            // so every station can answer us directly.
            // All requests go out at once; the replies come back in any order.
            stations.forEach(station -> station.tell(new StationActor.GetStatus(context.getSelf())));
            // The first behavior: nothing received yet, nothing counted.
            // (With zero stations no reply would ever come and the collector would wait forever;
            // a city always has stations, so that case does not occur.)
            return collect(simTime, stations.size(), 0, 0, 0, replyTo);
        });
    }

    // ---- Handling messages ----

    /**
     * The behavior while replies come in. Each reply updates the counts; the next reply is
     * handled by a new behavior made with those counts. After the last expected reply, the
     * snapshot goes to replyTo and the actor stops.
     *
     * private: only create() and collect() itself use it.
     * static: there is no SnapshotCollector object; all state is in the parameters.
     *
     * The state as parameters, instead of fields:
     *   simTime   the simulated moment this snapshot belongs to (fixed for this collector)
     *   expected  how many replies to wait for: one per station (fixed)
     *   received  how many replies have arrived so far
     *   empty     how many of those stations had no bikes
     *   full      how many of those stations had no free dock
     *   replyTo   where the finished snapshot goes (the SimulationActor)
     *
     * Example with 3 stations:
     *   create()                         -> collect(received=0, empty=0, full=0)
     *   StationStatus(bikes=0,  cap=10)  -> collect(received=1, empty=1, full=0)
     *   StationStatus(bikes=10, cap=10)  -> collect(received=2, empty=1, full=1)
     *   StationStatus(bikes=5,  cap=10)  -> last reply: send SnapshotTaken(1 empty, 1 full), stop
     *
     * It looks recursive, but the stack never grows: collect returns at once with a recipe,
     * and the next call only happens later, inside the lambda, when the next message arrives.
     */
    private static Behavior<StationActor.StationStatus> collect(Duration simTime, int expected,
                                                                int received, int empty, int full,
                                                                ActorRef<SimulationActor.Command> replyTo) {
        // receiveMessage: "for the next message, run this lambda". Whatever the lambda returns
        // becomes the behavior for the message after that.
        return Behaviors.receiveMessage(status -> {
            // Count this station; the old counts are never changed, new ones are made.
            int newEmpty = empty + (status.bikes() == 0 ? 1 : 0);
            int newFull = full + (status.bikes() == status.capacity() ? 1 : 0);
            // Was this the last reply we were waiting for?
            if (received + 1 == expected) {
                replyTo.tell(new SimulationActor.SnapshotTaken(
                        new StationSnapshot(simTime, expected, newEmpty, newFull)));
                // Done: one snapshot sent, nothing left to do.
                return Behaviors.stopped();
            }
            // Not done: the next reply is handled by a new behavior with the updated counts.
            return collect(simTime, expected, received + 1, newEmpty, newFull, replyTo);
        });
    }
}
