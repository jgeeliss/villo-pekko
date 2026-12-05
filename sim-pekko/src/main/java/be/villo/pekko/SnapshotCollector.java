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

    // ---- Replies the actor can give ----
    // One SimulationActor.SnapshotTaken, then it stops.

    /** Only static methods: the actor is made of behaviors, not of an object of this class. */
    private SnapshotCollector() {
    }

    // ---- Creating the actor ----

    /**
     * When the actor starts (Behaviors.setup), it sends GetStatus to every station, with
     * itself as the reply address. Then it waits for the replies with all counts at zero.
     */
    static Behavior<StationActor.StationStatus> create(Duration simTime,
                                                       Collection<ActorRef<StationActor.Command>> stations,
                                                       ActorRef<SimulationActor.Command> replyTo) {
        return Behaviors.setup(context -> {
            stations.forEach(station -> station.tell(new StationActor.GetStatus(context.getSelf())));
            return collect(simTime, stations.size(), 0, 0, 0, replyTo);
        });
    }

    // ---- Handling messages ----

    /**
     * The behavior while replies come in. Each reply updates the counts; the next reply is
     * handled by a new behavior made with those counts. After the last expected reply, the
     * snapshot goes to replyTo and the actor stops.
     */
    private static Behavior<StationActor.StationStatus> collect(Duration simTime, int expected,
                                                                int received, int empty, int full,
                                                                ActorRef<SimulationActor.Command> replyTo) {
        return Behaviors.receiveMessage(status -> {
            int newEmpty = empty + (status.bikes() == 0 ? 1 : 0);
            int newFull = full + (status.bikes() == status.capacity() ? 1 : 0);
            if (received + 1 == expected) {
                replyTo.tell(new SimulationActor.SnapshotTaken(
                        new StationSnapshot(simTime, expected, newEmpty, newFull)));
                return Behaviors.stopped();
            }
            return collect(simTime, expected, received + 1, newEmpty, newFull, replyTo);
        });
    }
}
