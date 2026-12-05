package be.villo.pekko;

import be.villo.domain.CityMap;
import be.villo.domain.TimeScale;
import be.villo.domain.Trip;
import be.villo.domain.TripOutcome;
import be.villo.domain.TripOutcome.FailureReason;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.AbstractBehavior;
import org.apache.pekko.actor.typed.javadsl.ActorContext;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.javadsl.Receive;
import org.apache.pekko.actor.typed.javadsl.TimerScheduler;

import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * One actor per cyclist, living for exactly one trip:
 *   1. ask the origin station for a bike (stop with NO_BIKE if it is empty),
 *   2. ride: a timer message arrives after the scaled ride time,
 *   3. try to dock at the destination; if it is full, ride on to the nearest
 *      station not tried yet (the shared CityMap rule),
 *   4. report a TripOutcome and stop.
 *
 * A hop is one ride from one station to the next, without stopping. Most trips are a
 * single hop (origin to destination). If the destination is full, the cyclist makes another
 * hop to the nearest station not tried yet, and so on:
 *
 *   origin --hop 1--> destination (full) --hop 2--> nearest station (docks)
 *
 * Every hop ends with one attempt to dock, so dockAttempts equals the number of hops,
 * and rideTime is the sum of all hops.
 *
 * A riding cyclist costs no thread: it is just a scheduled timer message.
 *
 * The trip is spread over several message handlers, so the progress so far (target,
 * rideTime, dockAttempts, triedDocks) has to live in fields between messages.
 * The virtual-threads version will do the same trip in one method with a loop.
 */
public class CyclistActor extends AbstractBehavior<CyclistActor.Command> {

    // ---- Messages the actor can receive (protocol) ----

    /**
     * Every message a CyclistActor can receive. The interface is public (it is in the type
     * ActorRef<CyclistActor.Command>), but every message type is private: only the station
     * replies (through the adapters) and our own timer ever talk to a cyclist.
     */
    public sealed interface Command permits RentReply, ReturnReply, Arrived {}

    /**
     * A station's reply to RentBike, wrapped so it fits this actor's protocol.
     * A station answers with a StationActor.RentResult, but this actor only accepts Command.
     * The message adapter (see the constructor) wraps each RentResult in a RentReply.
     */
    private record RentReply(StationActor.RentResult result) implements Command {}

    /** A station's reply to ReturnBike, wrapped likewise. */
    private record ReturnReply(StationActor.ReturnResult result) implements Command {}

    /**
     * Sent by our own timer when the ride is over. It carries no data: the message itself
     * is the news. An empty record, so it is created and matched like every other message.
     * All Arrived() records are equal to each other.
     */
    private record Arrived() implements Command {}

    // ---- Replies the actor can give ----
    // None of its own: when the trip is over, the cyclist sends one TripOutcome (a domain
    // type, shared with the virtual-threads version) to reportTo.

    // ---- Actor state ----

    private final Trip trip;
    private final CityMap map;
    private final Map<String, ActorRef<StationActor.Command>> stations;
    private final TimeScale timeScale;
    private final ActorRef<TripOutcome> reportTo;
    private final TimerScheduler<Command> timers;

    private final ActorRef<StationActor.RentResult> rentAdapter;
    private final ActorRef<StationActor.ReturnResult> returnAdapter;

    // Progress of the trip, kept between messages.
    private final Set<String> triedDocks = new HashSet<>();
    private String target;
    private Duration rideTime = Duration.ZERO;
    private int dockAttempts;

    // ---- Creating the actor ----

    /**
     * stations: the address of every StationActor, by station id.
     * reportTo: receives the TripOutcome when the trip is over.
     *
     * Behaviors.withTimers gives the actor a TimerScheduler: timers that send a message
     * to the actor itself later. They are cancelled automatically when the actor stops.
     */
    public static Behavior<Command> create(Trip trip,
                                           CityMap map,
                                           Map<String, ActorRef<StationActor.Command>> stations,
                                           TimeScale timeScale,
                                           ActorRef<TripOutcome> reportTo) {
        return Behaviors.setup(context -> Behaviors.withTimers(timers ->
                new CyclistActor(context, timers, trip, map, stations, timeScale, reportTo)));
    }

    private CyclistActor(ActorContext<Command> context,
                         TimerScheduler<Command> timers,
                         Trip trip,
                         CityMap map,
                         Map<String, ActorRef<StationActor.Command>> stations,
                         TimeScale timeScale,
                         ActorRef<TripOutcome> reportTo) {
        super(context);
        this.timers = timers;
        this.trip = trip;
        this.map = map;
        this.stations = stations;
        this.timeScale = timeScale;
        this.reportTo = reportTo;
        // A message adapter is a small extra address of this actor that accepts another type:
        // whatever arrives there is converted (here: wrapped) into one of our own Commands.
        this.rentAdapter = context.messageAdapter(StationActor.RentResult.class, RentReply::new);
        this.returnAdapter = context.messageAdapter(StationActor.ReturnResult.class, ReturnReply::new);

        // The trip starts immediately: ask the origin for a bike.
        station(trip.originId()).tell(new StationActor.RentBike(rentAdapter));
    }

    // ---- Handling messages ----

    /**
     * Called once by Pekko to learn which handler belongs to which message class.
     */
    @Override
    public Receive<Command> createReceive() {
        return newReceiveBuilder()
                .onMessage(RentReply.class, this::onRentReply)
                .onMessage(Arrived.class, this::onArrived)
                .onMessage(ReturnReply.class, this::onReturnReply)
                .build();
    }

    private Behavior<Command> onRentReply(RentReply reply) {
        return switch (reply.result()) {
            case StationActor.Rented rented -> rideTo(trip.destinationId(), trip.originId());
            case StationActor.NoBikeAvailable empty -> finish(new TripOutcome.Failed(trip, FailureReason.NO_BIKE));
        };
    }

    private Behavior<Command> onArrived(Arrived arrived) {
        dockAttempts++;
        station(target).tell(new StationActor.ReturnBike(returnAdapter));
        return this;
    }

    private Behavior<Command> onReturnReply(ReturnReply reply) {
        return switch (reply.result()) {
            case StationActor.Docked docked ->
                    finish(new TripOutcome.Completed(trip, target, dockAttempts, rideTime));
            case StationActor.StationFull full -> {
                triedDocks.add(target);
                yield map.nearestStation(target, triedDocks)
                        .map(next -> rideTo(next, target))
                        .orElseGet(() -> finish(new TripOutcome.Failed(trip, FailureReason.NO_FREE_DOCK)));
            }
        };
    }

    // ---- Helpers ----

    /**
     * Starts one hop: from the current station to the next one. Nothing waits here: the timer sends Arrived to this actor
     * after the (scaled) ride time, and meanwhile the actor uses no thread at all.
     */
    private Behavior<Command> rideTo(String destination, String from) {
        Duration hop = map.rideTime(from, destination);
        rideTime = rideTime.plus(hop);
        target = destination;
        // The message is also the timer's key: starting a timer with an equal message
        // replaces a pending one. A cyclist only ever rides one hop at a time anyway.
        timers.startSingleTimer(new Arrived(), timeScale.toReal(hop));
        return this;
    }

    /** Reports the outcome and stops this actor: one actor, one trip. */
    private Behavior<Command> finish(TripOutcome outcome) {
        reportTo.tell(outcome);
        return Behaviors.stopped();
    }

    /** The address of a station; fails loudly if the trip names a station that does not exist. */
    private ActorRef<StationActor.Command> station(String id) {
        ActorRef<StationActor.Command> ref = stations.get(id);
        if (ref == null) {
            throw new IllegalArgumentException("no actor for station " + id);
        }
        return ref;
    }
}
