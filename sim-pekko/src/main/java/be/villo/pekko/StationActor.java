package be.villo.pekko;

import be.villo.domain.Station;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.AbstractBehavior;
import org.apache.pekko.actor.typed.javadsl.ActorContext;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.javadsl.Receive;

/**
 * One actor per station. It owns its Station object; nobody else touches it.
 * Because an actor processes one message at a time, no locks are needed.
 *
 * How that works: every actor has a mailbox (a queue). Anyone can drop messages into it
 * at the same time, from any thread. Pekko then takes the messages out one by one and calls
 * the matching handler below. Two handlers of the same actor never run at the same time,
 * so the non-thread-safe bikes-- / bikes++ inside Station are safe.
 * The handler may run on a different thread each time, but Pekko guarantees that any state
 * changes made while processing one message are visible when the actor processes the next message.
 *
 * Compare with the virtual-threads version, where a lock around every Station call
 * gives the same guarantee.
 */

 /**
 * AbstractBehavior<Command> is Pekko's object-oriented style: the actor is a class
 * with fields (here: the station) and one method per message. The type parameter says which
 * messages this actor accepts; sending anything else does not compile.
 */
public class StationActor extends AbstractBehavior<StationActor.Command> {

    // ---- Messages the actor can receive (protocol) ----

    /**
     * Every message a StationActor can receive are all sealed lists, so the
     * compiler knows the full protocol and nobody can add a message type elsewhere.
     */
    public sealed interface Command permits RentBike, ReturnBike, GetStatus, TakeBikes, DockBikes {}

    /**
     * "Give me a bike." An actor cannot return a value like a method does, so the sender
     * includes replyTo: the address the answer must be sent to. Its type,
     * ActorRef<RentResult>, means only a RentResult can be sent there.
     * Messages are records: immutable, so they are safe to pass between threads.
     */
    public record RentBike(ActorRef<RentResult> replyTo) implements Command {}

    /** "Take my bike back." The answer is a ReturnResult, sent to replyTo. */
    public record ReturnBike(ActorRef<ReturnResult> replyTo) implements Command {}

    /** "How many bikes do you have?" Read-only: the answer is a StationStatus. */
    public record GetStatus(ActorRef<StationStatus> replyTo) implements Command {}

    /**
     * A rebalancing truck: "give me up to wanted bikes." The answer, BikesTaken, says how many
     * it got (fewer if the station has fewer, 0 if empty).
     */
    public record TakeBikes(int wanted, ActorRef<BikesTaken> replyTo) implements Command {}

    /**
     * A rebalancing truck: "dock up to offered bikes." The answer, BikesDocked, says how many
     * fitted; the rest stays on the truck.
     */
    public record DockBikes(int offered, ActorRef<BikesDocked> replyTo) implements Command {}

    // ---- Replies the actor can give ----
    // Each request has its own sealed reply type with exactly two outcomes. The receiver can
    // then switch over them, and the compiler checks that both cases are handled.
    // The station id is included so the receiver knows which station answered.

    public sealed interface RentResult {}
    public record Rented(String stationId) implements RentResult {}
    public record NoBikeAvailable(String stationId) implements RentResult {}

    public sealed interface ReturnResult {}
    public record Docked(String stationId) implements ReturnResult {}
    public record StationFull(String stationId) implements ReturnResult {}

    /**
     * The only way to see a station's state from outside: ask, and wait for this reply.
     * capacity is included so the receiver can tell whether the station is full.
     */
    public record StationStatus(int bikes, int capacity) {}

    /**
     * Truck replies: not success or failure, but a count, because a truck moves several bikes
     * and can get part of what it asked for.
     */
    public record BikesTaken(String stationId, int count) {}
    public record BikesDocked(String stationId, int count) {}

    // ---- Actor state ----

    /** The actor's private state. Only this actor holds a reference to it. */
    private final Station station;

    // ---- Creating the actor ----

    /**
     * Returns a Behavior: a recipe for the actor, not the actor itself. Nothing runs yet.
     * The actor is created when someone spawns it
     * That call returns an ActorRef<Command>: the only way to talk to the actor.
     *
     * Behaviors.setup runs the lambda once, when the actor starts, and hands it the
     * ActorContext (the actor's access to Pekko: its own ref, spawning children, logging, timers).
     */
    public static Behavior<Command> create(Station station) {
        return Behaviors.setup(context -> new StationActor(context, station));
    }

    /**
     * Private: the only way to make a StationActor is create() + spawn.
     *
     * Why not just "new StationActor(...)"? Because that would give you a plain Java object,
     * not a running actor:
     *   - it would have no mailbox, so nothing would line its messages up one at a time;
     *   - you could call onRentBike directly, from several threads at once, and then
     *     bikes-- / bikes++ inside Station would race again: the exact problem actors solve;
     *   - it needs an ActorContext, and only Pekko can make one.
     *
     * What happens instead:
     *   1. StationActor.create(station) returns a Behavior: only a recipe, nothing runs.
     *   2. Someone hands that recipe to Pekko:
     *        ActorRef<Command> ref = context.spawn(StationActor.create(station), "station-S001");
     *      (in tests: testKit.spawn(...)).
     *   3. Pekko creates the mailbox, then runs the lambda inside Behaviors.setup, which calls
     *      this constructor with a fresh ActorContext. This is the only place it is ever called.
     *   4. spawn() returns an ActorRef<Command>: an address, not the object. Everyone else only
     *      ever gets that ref, so the only thing they can do is send it a Command.
     *
     * So the StationActor object (and the Station inside it) stays hidden behind its mailbox.
     * Making the constructor private lets the compiler enforce that.
     */
    private StationActor(ActorContext<Command> context, Station station) {
        super(context);
        this.station = station;
    }

    // ---- Handling messages ----

    /**
     * Called once by Pekko to learn which handler belongs to which message class.
     * Pekko then calls the matching handler for each message taken from the mailbox.
     */
    @Override
    public Receive<Command> createReceive() {
        return newReceiveBuilder()
                .onMessage(RentBike.class, this::onRentBike)
                .onMessage(ReturnBike.class, this::onReturnBike)
                .onMessage(GetStatus.class, this::onGetStatus)
                .onMessage(TakeBikes.class, this::onTakeBikes)
                .onMessage(DockBikes.class, this::onDockBikes)
                .build();
    }

    /**
     * Applies the shared domain rule (Station.tryRent) and sends the outcome to the requester.
     * tell is fire-and-forget: it drops the reply in the requester's mailbox and returns
     * immediately; it never waits.
     *
     * @Returns the behavior for the next message: this means "stay the same actor".
     * (Returning Behaviors.stopped() would stop the actor instead.)
     */
    private Behavior<Command> onRentBike(RentBike msg) {
        if (station.tryRent()) {
            msg.replyTo().tell(new Rented(station.id()));
        } else {
            msg.replyTo().tell(new NoBikeAvailable(station.id()));
        }
        return this;
    }

    /** Same pattern as onRentBike, with the Station.tryReturn rule. */
    private Behavior<Command> onReturnBike(ReturnBike msg) {
        if (station.tryReturn()) {
            msg.replyTo().tell(new Docked(station.id()));
        } else {
            msg.replyTo().tell(new StationFull(station.id()));
        }
        return this;
    }

    /** Reports the current bike count and capacity. Changes nothing. */
    private Behavior<Command> onGetStatus(GetStatus msg) {
        msg.replyTo().tell(new StationStatus(station.bikes(), station.capacity()));
        return this;
    }

    /** Applies Station.takeUpTo and reports how many bikes the truck got. */
    private Behavior<Command> onTakeBikes(TakeBikes msg) {
        msg.replyTo().tell(new BikesTaken(station.id(), station.takeUpTo(msg.wanted())));
        return this;
    }

    /** Applies Station.dockUpTo and reports how many bikes fitted. */
    private Behavior<Command> onDockBikes(DockBikes msg) {
        msg.replyTo().tell(new BikesDocked(station.id(), station.dockUpTo(msg.offered())));
        return this;
    }
}
