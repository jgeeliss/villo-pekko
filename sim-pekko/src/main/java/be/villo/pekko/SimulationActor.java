package be.villo.pekko;

import be.villo.domain.CityMap;
import be.villo.domain.Numbers;
import be.villo.domain.ScheduledTrip;
import be.villo.domain.SimulationResult;
import be.villo.domain.SimulationStats;
import be.villo.domain.Station;
import be.villo.domain.StationSnapshot;
import be.villo.domain.TimeScale;
import be.villo.domain.TripOutcome;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.AbstractBehavior;
import org.apache.pekko.actor.typed.javadsl.ActorContext;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.javadsl.Receive;
import org.apache.pekko.actor.typed.javadsl.TimerScheduler;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs one simulation: it is the clock and the statistics collector.
 *   - At the start, spawns one StationActor per station (its children).
 *   - Every tick, advances simulated time, spawns a CyclistActor for each trip whose departure
 *     time has come, and starts a SnapshotCollector.
 *   - Records every TripOutcome and every snapshot in a SimulationStats that only this actor
 *     touches, so it needs no lock.
 *   - When all trips are done, replies a SimulationResult and stops. Its children (stations,
 *     cyclists, collectors) stop with it.
 *
 * Simulated time only moves on a tick: a trip that departs at 12:30 simulated is started on the
 * first tick after that (with one-minute ticks, at 13:00). That is accurate enough for the
 * statistics, and it means the clock needs just one timer, not one per trip.
 */
public class SimulationActor extends AbstractBehavior<SimulationActor.Command> {

    // ---- Messages the actor can receive (protocol) ----

    /**
     * Every message a SimulationActor can receive. Tick and TripFinished are private (sent by
     * its own timer and its own adapter); SnapshotTaken is package-private for SnapshotCollector.
     */
    public sealed interface Command permits Tick, TripFinished, SnapshotTaken {}

    /**
     * Sent by our own fixed-rate timer: one simulated tick has passed. Carries no data.
     *
     * No line in this class sends ticks explicitely. The constructor registers a Tick
     * once with startTimerAtFixedRate, and from then on Pekko's scheduler puts
     * a Tick in this actor's mailbox every tick (scaled to real time), until the timer is
     * cancelled in finishIfDone. Each one is handled by onTick.
     */
    private record Tick() implements Command {}

    /** A cyclist's TripOutcome, wrapped by the message adapter so it fits this protocol. */
    private record TripFinished(TripOutcome outcome) implements Command {}

    /**
     * Sent by a SnapshotCollector when it has heard back from every station.
     *
     * Package-private (no "private", unlike Tick and TripFinished): SnapshotCollector is a
     * separate class in the same package and has to be able to create this message.
     * The collector gets our own address (getContext().getSelf(), an ActorRef<Command>) when
     * it is spawned, so it can send this straight back without a message adapter.
     */
    record SnapshotTaken(StationSnapshot snapshot) implements Command {}

    // ---- Replies the actor can give ----
    // One SimulationResult (a domain type) to replyTo, when the last trip has finished.

    // ---- Actor state ----

    /** A progress line every this many ticks: with 1-minute ticks, every 10 simulated minutes. */
    private static final int LOG_EVERY_TICKS = 10;

    private final List<ScheduledTrip> schedule;
    private final CityMap map;
    private final Map<String, ActorRef<StationActor.Command>> stations;
    private final Duration tick;
    private final TimeScale timeScale;
    private final ActorRef<SimulationResult> replyTo;
    private final ActorRef<TripOutcome> outcomeAdapter;
    /** Our timers: they send messages to this actor itself later (here: the repeating Tick). */
    private final TimerScheduler<Command> timers;

    /** Owned by this actor alone: only its message handlers touch it, one at a time. */
    private final SimulationStats stats = new SimulationStats();
    /** The current simulated time: how far the clock has got. */
    private Duration simNow = Duration.ZERO;
    /** Index in the schedule of the next trip to start; the schedule is sorted by departure. */
    private int nextTrip;

    // ---- Creating the actor ----

    /**
     * stations: the Station objects; each is handed to its own StationActor.
     * schedule: all trips, sorted by departure time.
     * tick: simulated time per clock tick (e.g. one minute).
     * replyTo: receives the SimulationResult when the run is over.
     */
    public static Behavior<Command> create(List<Station> stations,
                                           List<ScheduledTrip> schedule,
                                           Duration tick,
                                           TimeScale timeScale,
                                           ActorRef<SimulationResult> replyTo) {
        // withTimers gives the actor a TimerScheduler. Its timers are tied to this actor:
        // when the actor stops, any timer still running is cancelled automatically.
        return Behaviors.setup(context -> Behaviors.withTimers(timers ->
                new SimulationActor(context, timers, stations, schedule, tick, timeScale, replyTo)));
    }

    private SimulationActor(ActorContext<Command> context,
                            TimerScheduler<Command> timers,
                            List<Station> stationList,
                            List<ScheduledTrip> schedule,
                            Duration tick,
                            TimeScale timeScale,
                            ActorRef<SimulationResult> replyTo) {
        super(context);
        this.schedule = schedule;
        this.map = CityMap.of(stationList);
        this.tick = tick;
        this.timeScale = timeScale;
        this.replyTo = replyTo;
        this.timers = timers;
        this.outcomeAdapter = context.messageAdapter(TripOutcome.class, TripFinished::new);
        // Without this, getLog() lines show Pekko's internal ActorCell as the logger name.
        context.setLoggerName(SimulationActor.class);

        // One child actor per station. From here on, each Station object belongs to its actor;
        // everyone else only gets the ActorRef.
        Map<String, ActorRef<StationActor.Command>> refs = new HashMap<>();
        for (Station station : stationList) {
            refs.put(station.id(), context.spawn(StationActor.create(station), "station-" + station.id()));
        }
        this.stations = Map.copyOf(refs);

        // Start the clock. This is the only place a Tick is created: one call, and Pekko's
        // scheduler then sends a Tick to this actor's mailbox again and again, on its own thread.
        //
        // The interval is one tick of simulated time converted to real time: with a 1-minute
        // tick at 600x speedup, a Tick arrives every 100 ms.
        //
        // Fixed rate: tick k is due k * tick (scaled) after the start, even if handling one tick
        // takes a while. (A fixed delay would wait a full tick after each one and drift.)
        //
        // Compare CyclistActor: startSingleTimer sends its message once, this one repeats.
        timers.startTimerAtFixedRate(new Tick(), timeScale.toReal(tick));
    }

    // ---- Handling messages ----

    @Override
    public Receive<Command> createReceive() {
        return newReceiveBuilder()
                .onMessage(Tick.class, this::onTick)   // every Tick from the fixed-rate timer
                .onMessage(TripFinished.class, this::onTripFinished)
                .onMessage(SnapshotTaken.class, this::onSnapshot)   // one per tick, from that tick's collector
                .build();
    }

    /**
     * Called for every Tick the timer puts in the mailbox (see the constructor).
     * One tick: move the clock, start every trip whose departure is now in the past, and ask
     * for a snapshot. Each cyclist actor is named after its cyclist id, so it shows up in logs.
     */
    private Behavior<Command> onTick(Tick tickMessage) {
        simNow = simNow.plus(tick);
        while (nextTrip < schedule.size() && schedule.get(nextTrip).departure().compareTo(simNow) < 0) {
            ScheduledTrip scheduled = schedule.get(nextTrip++);
            getContext().spawn(
                    CyclistActor.create(scheduled.trip(), map, stations, timeScale, outcomeAdapter),
                    scheduled.trip().cyclistId());
        }
        // Count the empty and full stations at this moment. We cannot read the stations
        // ourselves (only their actors may touch them), and waiting for 100 replies here would
        // mean keeping a half-finished count between our other messages. So a short-lived
        // helper does it: it asks every station, counts, sends one SnapshotTaken back to us
        // (getContext().getSelf() is the reply address) and stops.
        //
        // spawnAnonymous: a child actor without a name. Nobody needs to find it.
        //
        // This does not wait: the snapshot arrives later as its own message (see onSnapshot),
        // and meanwhile this actor keeps handling ticks and trip outcomes. Collectors of
        // different ticks can even overlap; each reports the simTime it was started with.
        getContext().spawnAnonymous(SnapshotCollector.create(simNow, stations.values(), getContext().getSelf()));
        // Also checked here, so an empty schedule ends on the first tick.
        return finishIfDone();
    }

    private Behavior<Command> onTripFinished(TripFinished finished) {
        stats.record(finished.outcome());
        return finishIfDone();
    }

    /**
     * A collector has finished counting: keep its snapshot. Snapshots may arrive slightly out
     * of order (a later collector can finish first); each carries its own simTime, so the
     * order does not matter for the statistics.
     *
     * A collector still busy when the run ends is stopped together with this actor, so the
     * snapshot of the very last tick can be missing. That makes no difference to the summary,
     * which only uses the maximum and average over all snapshots.
     */
    private Behavior<Command> onSnapshot(SnapshotTaken taken) {
        stats.record(taken.snapshot());
        logProgress(taken.snapshot());
        return this;
    }

    // ---- Helpers ----

    /**
     * Logs one line every LOG_EVERY_TICKS ticks, so you can watch the run instead of only
     * seeing the summary at the end.
     *
     * started: trips whose cyclist has been spawned; riding: started but not yet finished.
     * The station counts come from the snapshot, so they are as old as the snapshot's tick
     * (snapshots can arrive a little late); the trip counts are from right now.
     *
     * Logged here, not in onTick, because only a snapshot knows the empty and full stations.
     *
     * getContext().getLog() is an SLF4J logger that Pekko gives every actor; Logback prints it
     * (see logback.xml).
     */
    private void logProgress(StationSnapshot snapshot) {
        long tickNumber = snapshot.simTime().dividedBy(tick);
        if (tickNumber % LOG_EVERY_TICKS != 0) {
            return;
        }
        int finished = stats.tripsRecorded();
        getContext().getLog().info(String.format(Numbers.FORMAT,
                "pekko-sim %s | started %,d/%,d, riding %,d, finished %,d | empty %d, full %d",
                format(snapshot.simTime()), nextTrip, schedule.size(), nextTrip - finished, finished,
                snapshot.emptyStations(), snapshot.fullStations()));
    }

    /** 80 simulated minutes becomes "1h20m". */
    private static String format(Duration d) {
        return "%dh%02dm".formatted(d.toHours(), d.toMinutesPart());
    }

    /**
     * The run is over when every scheduled trip has reported an outcome. Then cancel the clock,
     * send the result and stop. Stopping an actor also stops all its children.
     */
    private Behavior<Command> finishIfDone() {
        if (stats.tripsRecorded() < schedule.size()) {
            return this;
        }
        // Stop the clock: no Tick may arrive after we stop. Pekko would also cancel the timer when
        // the actor stops, but cancelling here makes the intent clear.
        timers.cancelAll();
        getContext().getLog().info(String.format(Numbers.FORMAT,
                "pekko-sim %s | all %,d trips finished", format(simNow), schedule.size()));
        replyTo.tell(stats.result());
        return Behaviors.stopped();
    }
}
