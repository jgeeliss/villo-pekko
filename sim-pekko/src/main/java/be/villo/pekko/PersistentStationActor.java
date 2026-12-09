package be.villo.pekko;

import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.Effect;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;

/**
 * A station that survives a crash: the same messages as StationActor, but its state is rebuilt
 * from stored events instead of living in a Station object.
 *
 * Event sourcing in three steps:
 *   1. A command arrives (RentBike). The command handler checks it against the current state
 *      and decides: refuse (nothing changes), or persist an event (BikeRented): a fact that
 *      happened.
 *   2. Pekko writes the event to the journal, and only then applies it to the state with the
 *      event handler, and runs the reply.
 *   3. After a restart (or a new actor with the same persistence id), Pekko first replays every
 *      stored event through the event handler, starting from emptyState(). The count is back
 *      before the first new message is handled.
 *
 * Snapshots make step 3 shorter: every SNAPSHOT_EVERY events Pekko also stores the state
 * itself. A restart then loads the last snapshot and only replays the events after it, instead
 * of every event since the start. Without them, a busy station's replay grows with every rent.
 *
 * So the state is never stored, only the changes (and now and then a snapshot). Which journal
 * and snapshot store keep them is configured by whoever starts the actor system. The tests use
 * in-memory ones: they survive a restarted actor, not a restarted JVM. A real system would use a
 * database; the code stays the same.
 *
 * TakeBikes and DockBikes (the trucks) are not handled: nobody sends them to this actor.
 *
 * beforeChange runs at the start of every rent and return, so a test or demo can make the
 * station fail there (FaultDemo does). It runs only for messages the actor really handles: not
 * for messages that arrive while it is still replaying its events (Pekko stashes those and hands
 * them over afterwards). A failure in front of the actor would also hit those, and crash the
 * station again in the middle of every replay.
 */
public final class PersistentStationActor
        extends EventSourcedBehavior<StationActor.Command, PersistentStationActor.Event, PersistentStationActor.State> {

    // ---- Events: what happened, stored in the journal ----

    public sealed interface Event permits BikeRented, BikeReturned {}
    public record BikeRented() implements Event {}
    public record BikeReturned() implements Event {}

    // ---- State ----

    /**
     * Immutable: the event handler returns a new State instead of changing this one. Station
     * cannot be used here, because it changes itself (bikes--). The rules are the same as in
     * Station.tryRent and tryReturn: the command handler checks them before persisting.
     */
    public record State(int bikes, int capacity) {
        State rented() {
            return new State(bikes - 1, capacity);
        }

        State returned() {
            return new State(bikes + 1, capacity);
        }
    }

    /** A snapshot after every this many events. */
    public static final int SNAPSHOT_EVERY = 100;

    private final String stationId;
    /** The state before the first event: only used when the journal has no events yet. */
    private final State initial;
    private final Runnable beforeChange;

    /**
     * The persistence id names this station's events in the journal: a new actor with the same
     * id gets the same events back, so it is the same station again.
     */
    public static PersistentStationActor create(String stationId, int capacity, int bikes) {
        return create(stationId, capacity, bikes, () -> {});
    }

    /** The same, with beforeChange run at the start of every rent and return (see above). */
    public static PersistentStationActor create(String stationId, int capacity, int bikes, Runnable beforeChange) {
        return new PersistentStationActor(stationId, new State(bikes, capacity), beforeChange);
    }

    private PersistentStationActor(String stationId, State initial, Runnable beforeChange) {
        super(PersistenceId.ofUniqueId("station-" + stationId));
        this.stationId = stationId;
        this.initial = initial;
        this.beforeChange = beforeChange;
    }

    /**
     * Called after every stored event: true means "take a snapshot now". Old snapshots are kept.
     * (Pekko's retentionCriteria could also delete them, but the confirmation of a deletion can
     * arrive after a restart, and Pekko then warns about an unexpected message.)
     */
    @Override
    public boolean shouldSnapshot(State state, Event event, long sequenceNr) {
        return sequenceNr % SNAPSHOT_EVERY == 0;
    }

    @Override
    public State emptyState() {
        return initial;
    }

    // ---- Step 1: commands ----

    @Override
    public CommandHandler<StationActor.Command, Event, State> commandHandler() {
        return newCommandHandlerBuilder()
                .forAnyState()
                .onCommand(StationActor.RentBike.class, this::onRentBike)
                .onCommand(StationActor.ReturnBike.class, this::onReturnBike)
                .onCommand(StationActor.GetStatus.class, this::onGetStatus)
                .build();
    }

    /**
     * Effect() describes what should happen; Pekko does it after the handler returns. persist
     * stores the event and applies it; thenRun runs after that, with the new state. So the reply
     * goes out only once the event is safely in the journal.
     */
    private Effect<Event, State> onRentBike(State state, StationActor.RentBike msg) {
        beforeChange.run();
        if (state.bikes() == 0) {
            return Effect().none().thenRun(s -> msg.replyTo().tell(new StationActor.NoBikeAvailable(stationId)));
        }
        return Effect().persist(new BikeRented())
                .thenRun(s -> msg.replyTo().tell(new StationActor.Rented(stationId)));
    }

    private Effect<Event, State> onReturnBike(State state, StationActor.ReturnBike msg) {
        beforeChange.run();
        if (state.bikes() == state.capacity()) {
            return Effect().none().thenRun(s -> msg.replyTo().tell(new StationActor.StationFull(stationId)));
        }
        return Effect().persist(new BikeReturned())
                .thenRun(s -> msg.replyTo().tell(new StationActor.Docked(stationId)));
    }

    /** Reports the current state. Changes nothing, so no event. */
    private Effect<Event, State> onGetStatus(State state, StationActor.GetStatus msg) {
        return Effect().none().thenRun(s -> msg.replyTo().tell(new StationActor.StationStatus(s.bikes(), s.capacity())));
    }

    // ---- Steps 2 and 3: events ----

    /**
     * The only place the state changes. Used for new events and for replaying stored ones, so it
     * must not do anything else (no replies, no side effects): during a replay those would happen
     * a second time.
     */
    @Override
    public EventHandler<State, Event> eventHandler() {
        return newEventHandlerBuilder()
                .forAnyState()
                .onEvent(BikeRented.class, (state, event) -> state.rented())
                .onEvent(BikeReturned.class, (state, event) -> state.returned())
                .build();
    }
}
