package be.villo.live;

import be.villo.domain.CityMap;
import be.villo.domain.Scenario;
import be.villo.domain.ScheduledTrip;
import be.villo.domain.Station;
import be.villo.domain.TimeScale;
import be.villo.domain.TripOutcome;
import be.villo.domain.TripSchedule;
import be.villo.pekko.CyclistActor;
import be.villo.pekko.StationActor;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.BehaviorInterceptor;
import org.apache.pekko.actor.typed.SupervisorStrategy;
import org.apache.pekko.actor.typed.TypedActorContext;
import org.apache.pekko.actor.typed.javadsl.AbstractBehavior;
import org.apache.pekko.actor.typed.javadsl.ActorContext;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.javadsl.Receive;
import org.apache.pekko.actor.typed.javadsl.TimerScheduler;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The live city: the guardian of the live map's actor system. Like SimulationActor, but it never
 * ends: trips keep coming, until Ctrl+C.
 *   - At the start, spawns one StationActor per station (from sim-pekko, unchanged), each behind
 *     a crash switch.
 *   - Every tick, starts TRIPS_PER_TICK new trips (CyclistActors, also from sim-pekko) of the
 *     current scenario, and counts how they end.
 *   - SetScenario, from the web page, switches between uniform load and rush hour; Crash makes
 *     a station throw.
 *   - GetState answers with the latest bike counts and totals, for the web page.
 *
 * The bike counts are as old as the previous GetState: an actor cannot read the stations, it can
 * only ask them. So every GetState is answered with what came back from the last round of
 * questions, and starts the next round.
 */
public class LiveCity extends AbstractBehavior<LiveCity.Command> {

    // ---- Messages the actor can receive (protocol) ----

    public sealed interface Command permits Tick, TripFinished, StationAnswered, SetScenario, Crash, GetState {}

    /** Our own fixed-rate timer: one simulated tick has passed. */
    private record Tick() implements Command {}

    /** A cyclist's TripOutcome, wrapped by the message adapter. */
    private record TripFinished(TripOutcome outcome) implements Command {}

    /** A station's answer to GetStatus, with the id added by the ask (StationStatus has none). */
    private record StationAnswered(String stationId, int bikes) implements Command {}

    /** From the web page: start trips of this scenario from now on. */
    public record SetScenario(Scenario scenario) implements Command {}

    /** From the web page: make this station crash on its next message. */
    public record Crash(String stationId) implements Command {}

    /** From the web page's stream: what does the city look like now? */
    public record GetState(ActorRef<CityState> replyTo) implements Command {}

    // ---- Replies the actor can give ----

    /**
     * One picture of the city for the web page.
     * rerouted: completed trips that found their dock full and rode on to another station.
     */
    public record CityState(Duration simTime, Scenario scenario, int riding, int completed, int rerouted,
                            int noBike, int noDock, int crashes, Map<String, Integer> bikes) {}

    // ---- Actor state ----

    /** New trips per simulated minute: as many as the simulation (6.500 in 180 minutes). */
    private static final int TRIPS_PER_TICK = 36;

    /** How long a station may take to answer a GetStatus before we skip it this round. */
    private static final Duration STATUS_TIMEOUT = Duration.ofSeconds(1);

    private final CityMap map;
    /** The stations as the crash switch sees them: it takes any message, CrashNow too. */
    private final Map<String, ActorRef<Object>> stations;
    /** The same stations, narrowed to what a cyclist may send them: no CrashNow. */
    private final Map<String, ActorRef<StationActor.Command>> forCyclists;
    private final Duration tick;
    private final TimeScale timeScale;
    private final long seed;
    private final ActorRef<TripOutcome> outcomeAdapter;

    /** Changed by SetScenario; the trips already riding keep their destination. */
    private Scenario scenario;
    private Duration simNow = Duration.ZERO;
    private long tickNumber;
    private int started;
    private int completed;
    private int rerouted;
    private int noBike;
    private int noDock;
    private int crashes;
    /** The last answer of every station, sorted by id. */
    private final Map<String, Integer> bikes = new TreeMap<>();

    // ---- Creating the actor ----

    public static Behavior<Command> create(List<Station> stations, Scenario scenario, Duration tick,
                                           TimeScale timeScale, long seed) {
        return Behaviors.setup(context -> Behaviors.withTimers(timers ->
                new LiveCity(context, timers, stations, scenario, tick, timeScale, seed)));
    }

    private LiveCity(ActorContext<Command> context, TimerScheduler<Command> timers, List<Station> stationList,
                     Scenario scenario, Duration tick, TimeScale timeScale, long seed) {
        super(context);
        this.map = CityMap.of(stationList);
        this.scenario = scenario;
        this.tick = tick;
        this.timeScale = timeScale;
        this.seed = seed;
        this.outcomeAdapter = context.messageAdapter(TripOutcome.class, TripFinished::new);
        // Without this, getLog() lines show Pekko's internal ActorCell as the logger name.
        context.setLoggerName(LiveCity.class);

        Map<String, ActorRef<Object>> refs = new HashMap<>();
        Map<String, ActorRef<StationActor.Command>> narrowed = new HashMap<>();
        for (Station station : stationList) {
            ActorRef<Object> ref = context.spawn(crashable(station), "station-" + station.id());
            refs.put(station.id(), ref);
            // narrow: the same actor, seen through a smaller message type. Safe, because every
            // StationActor.Command is also an Object.
            narrowed.put(station.id(), ref.narrow());
            bikes.put(station.id(), station.bikes());
        }
        this.stations = Map.copyOf(refs);
        this.forCyclists = Map.copyOf(narrowed);

        // One Tick per simulated minute, scaled to real time: with 600x, every 100 ms.
        timers.startTimerAtFixedRate(new Tick(), timeScale.toReal(tick));
    }

    // ---- Handling messages ----

    @Override
    public Receive<Command> createReceive() {
        return newReceiveBuilder()
                .onMessage(Tick.class, this::onTick)
                .onMessage(TripFinished.class, this::onTripFinished)
                .onMessage(StationAnswered.class, this::onStationAnswered)
                .onMessage(SetScenario.class, this::onSetScenario)
                .onMessage(Crash.class, this::onCrash)
                .onMessage(GetState.class, this::onGetState)
                .build();
    }

    /**
     * Starts this minute's trips. TripSchedule makes them, with the same rules as the benchmark
     * runs (at rush hour 80% go to the 3 central hot spots); their departure times are ignored.
     * A new seed per tick, so every minute brings other trips.
     */
    private Behavior<Command> onTick(Tick tickMessage) {
        simNow = simNow.plus(tick);
        tickNumber++;
        for (ScheduledTrip scheduled : TripSchedule.generate(scenario, map, TRIPS_PER_TICK, tick, seed + tickNumber)) {
            // Anonymous: TripSchedule numbers its cyclists from 1 again on every call.
            getContext().spawnAnonymous(
                    CyclistActor.create(scheduled.trip(), map, forCyclists, timeScale, outcomeAdapter));
            started++;
        }
        return this;
    }

    private Behavior<Command> onTripFinished(TripFinished finished) {
        switch (finished.outcome()) {
            case TripOutcome.Completed c -> {
                completed++;
                if (c.dockAttempts() > 1) {
                    rerouted++;
                }
            }
            case TripOutcome.Failed f -> {
                if (f.reason() == TripOutcome.FailureReason.NO_BIKE) {
                    noBike++;
                } else {
                    noDock++;
                }
            }
        }
        return this;
    }

    private Behavior<Command> onStationAnswered(StationAnswered answer) {
        bikes.put(answer.stationId(), answer.bikes());
        return this;
    }

    private Behavior<Command> onSetScenario(SetScenario set) {
        scenario = set.scenario();
        getContext().getLog().info("live-map | scenario {}", scenario);
        return this;
    }

    private Behavior<Command> onCrash(Crash crash) {
        ActorRef<Object> station = stations.get(crash.stationId());
        if (station != null) {
            crashes++;
            getContext().getLog().info("live-map | crash station {}", crash.stationId());
            station.tell(new CrashNow());
        }
        return this;
    }

    /**
     * Answers with what we know, then asks every station again for the next GetState.
     *
     * getContext().ask: one question with a timeout, whose answer comes back to us as a message
     * of our own protocol. Its last argument turns the answer (or the failure) into that message;
     * that is where the station's id is added. Without an answer the station keeps its old count.
     */
    private Behavior<Command> onGetState(GetState get) {
        int finished = completed + noBike + noDock;
        get.replyTo().tell(new CityState(simNow, scenario, started - finished, completed, rerouted, noBike, noDock,
                crashes, Map.copyOf(bikes)));
        forCyclists.forEach((id, station) -> getContext().ask(StationActor.StationStatus.class, station,
                STATUS_TIMEOUT, StationActor.GetStatus::new,
                (status, failure) -> new StationAnswered(id, status != null ? status.bikes() : bikes.get(id))));
        return this;
    }

    // ---- The crash switch ----

    /** Sent to a station by onCrash. Not a StationActor.Command: only the crash switch knows it. */
    private record CrashNow() {}

    /** What the crash switch throws. No stack trace: it is not a bug, we asked for it. */
    private static final class CrashedOnPurpose extends RuntimeException {
        CrashedOnPurpose() {
            super("crashed on purpose", null, false, false);
        }
    }

    /**
     * A StationActor behind a crash switch, under a supervisor that restarts it.
     *
     * The switch is an interceptor that takes any message (Object). A CrashNow makes it throw;
     * everything else goes on to the StationActor. The supervisor then restarts the station.
     *
     * Restarting runs Behaviors.setup again, so the station starts over with a new Station with
     * its start count, the bikes it had when the city started: whatever happened since is gone.
     * On the map the station jumps back to its start count. That is H5 in one click: supervision
     * makes the actor run again, but not with the right state.
     */
    private static Behavior<Object> crashable(Station first) {
        // Read once, here: the station actor never gets this Station itself, only copies.
        String id = first.id();
        String name = first.name();
        double latitude = first.location().latitude();
        double longitude = first.location().longitude();
        int capacity = first.capacity();
        int startBikes = first.bikes();
        Behavior<StationActor.Command> fresh = Behaviors.setup(context -> StationActor.create(
                new Station(id, name, latitude, longitude, capacity, startBikes)));
        Behavior<Object> withSwitch = Behaviors.intercept(CrashSwitch::new, fresh);
        // Logging off: onCrash already logs every crash, without a stack trace.
        return Behaviors.supervise(withSwitch)
                .onFailure(CrashedOnPurpose.class, SupervisorStrategy.restart().withLoggingEnabled(false));
    }

    private static final class CrashSwitch extends BehaviorInterceptor<Object, StationActor.Command> {

        CrashSwitch() {
            super(Object.class);
        }

        @Override
        public Behavior<StationActor.Command> aroundReceive(TypedActorContext<Object> context, Object msg,
                                                            ReceiveTarget<StationActor.Command> target) {
            if (msg instanceof CrashNow) {
                throw new CrashedOnPurpose();
            }
            // Everything else came through a narrowed reference, so it is a StationActor.Command.
            return target.apply(context, (StationActor.Command) msg);
        }
    }
}
