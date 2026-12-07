package be.villo.benchmarks;

import be.villo.domain.Trip;
import be.villo.pekko.StationActor;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.AbstractBehavior;
import org.apache.pekko.actor.typed.javadsl.ActorContext;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.javadsl.Receive;

import java.util.List;
import java.util.Map;

/**
 * The Pekko worker of the throughput benchmark: does its trips back to back, against the real
 * StationActors. Per trip: send RentBike to the origin, wait for the reply, send ReturnBike to
 * the destination, wait for the reply, next trip. No riding time in between.
 *
 * Compared to the virtual-threads worker in BenchmarkMain: there, one operation is a method call
 * on a LockedStation (take the lock, change the count, release the lock). Here, one operation
 * is a message round trip: the request goes into the station's mailbox, the station handles
 * it when it gets its turn, and the reply goes into this worker's mailbox. That round trip is
 * what the benchmark measures, and also the latency the worker records per operation: from
 * sending the request until the reply arrives.
 *
 * Like CyclistActor, but without the clock: no timers, no re-routing (in the benchmark no
 * station ever runs empty or full).
 */
final class ThroughputWorker extends AbstractBehavior<ThroughputWorker.Command> {

    // ---- Messages the actor can receive (protocol) ----

    /** Only replies from stations, wrapped by the message adapters below. */
    sealed interface Command permits RentReply, ReturnReply {}

    private record RentReply(StationActor.RentResult result) implements Command {}

    private record ReturnReply(StationActor.ReturnResult result) implements Command {}

    // ---- Replies the actor can give ----

    /**
     * Sent to the coordinator when all trips are done; the worker stops right after.
     * failures: operations that did not succeed. Should always be 0: if not, a station ran
     * empty or full, and the run did not measure what it should.
     * latencies: one per operation. Handed over in the message: after Done the worker stops,
     * so the coordinator is the only one left using them.
     */
    record Done(int failures, Latencies latencies) {}

    // ---- Actor state ----

    private final List<Trip> plan;
    private final Map<String, ActorRef<StationActor.Command>> stations;
    private final ActorRef<Done> coordinator;
    private final ActorRef<StationActor.RentResult> rentAdapter;
    private final ActorRef<StationActor.ReturnResult> returnAdapter;

    /** Index in the plan of the current trip. */
    private int index;
    private int failures;
    private final Latencies latencies = new Latencies();
    /** When the request now waiting for a reply was sent (System.nanoTime). */
    private long sentAt;

    // ---- Creating the actor ----

    static Behavior<Command> create(List<Trip> plan, Map<String, ActorRef<StationActor.Command>> stations,
                                    ActorRef<Done> coordinator) {
        if (plan.isEmpty()) {
            throw new IllegalArgumentException("a worker needs at least one trip");
        }
        return Behaviors.setup(context -> new ThroughputWorker(context, plan, stations, coordinator));
    }

    private ThroughputWorker(ActorContext<Command> context, List<Trip> plan,
                             Map<String, ActorRef<StationActor.Command>> stations, ActorRef<Done> coordinator) {
        super(context);
        this.plan = plan;
        this.stations = stations;
        this.coordinator = coordinator;
        this.rentAdapter = context.messageAdapter(StationActor.RentResult.class, RentReply::new);
        this.returnAdapter = context.messageAdapter(StationActor.ReturnResult.class, ReturnReply::new);
        // Start right away: the first rent goes out as soon as the worker exists.
        sendRent();
    }

    // ---- Handling messages ----

    @Override
    public Receive<Command> createReceive() {
        return newReceiveBuilder()
                .onMessage(RentReply.class, this::onRentReply)
                .onMessage(ReturnReply.class, this::onReturnReply)
                .build();
    }

    private Behavior<Command> onRentReply(RentReply reply) {
        latencies.add(System.nanoTime() - sentAt);
        if (!(reply.result() instanceof StationActor.Rented)) {
            failures++;
        }
        // Go on with the return even after a failed rent: the failure is counted, and the
        // coordinator rejects the whole run at the end.
        sentAt = System.nanoTime();
        stations.get(plan.get(index).destinationId()).tell(new StationActor.ReturnBike(returnAdapter));
        return this;
    }

    private Behavior<Command> onReturnReply(ReturnReply reply) {
        latencies.add(System.nanoTime() - sentAt);
        if (!(reply.result() instanceof StationActor.Docked)) {
            failures++;
        }
        index++;
        if (index == plan.size()) {
            coordinator.tell(new Done(failures, latencies));
            return Behaviors.stopped();
        }
        sendRent();
        return this;
    }

    // ---- Helpers ----

    private void sendRent() {
        sentAt = System.nanoTime();
        stations.get(plan.get(index).originId()).tell(new StationActor.RentBike(rentAdapter));
    }
}
