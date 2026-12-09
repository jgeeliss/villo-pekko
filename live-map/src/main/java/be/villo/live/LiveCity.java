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
 *   - At the start, spawns one StationActor per station (from sim-pekko, unchanged).
 *   - Every tick, starts TRIPS_PER_TICK new trips (CyclistActors, also from sim-pekko) of the
 *     current scenario, and counts how they end.
 *   - SetScenario, from the web page, switches between uniform load and rush hour.
 *   - GetState answers with the latest bike counts and totals, for the web page.
 *
 * The bike counts are as old as the previous GetState: an actor cannot read the stations, it can
 * only ask them. So every GetState is answered with what came back from the last round of
 * questions, and starts the next round.
 */
public class LiveCity extends AbstractBehavior<LiveCity.Command> {

    // ---- Messages the actor can receive (protocol) ----

    public sealed interface Command permits Tick, TripFinished, StationAnswered, SetScenario, GetState {}

    /** Our own fixed-rate timer: one simulated tick has passed. */
    private record Tick() implements Command {}

    /** A cyclist's TripOutcome, wrapped by the message adapter. */
    private record TripFinished(TripOutcome outcome) implements Command {}

    /** A station's answer to GetStatus, with the id added by the ask (StationStatus has none). */
    private record StationAnswered(String stationId, int bikes) implements Command {}

    /** From the web page: start trips of this scenario from now on. */
    public record SetScenario(Scenario scenario) implements Command {}

    /** From the web page's stream: what does the city look like now? */
    public record GetState(ActorRef<CityState> replyTo) implements Command {}

    // ---- Replies the actor can give ----

    /**
     * One picture of the city for the web page.
     * rerouted: completed trips that found their dock full and rode on to another station.
     */
    public record CityState(Duration simTime, Scenario scenario, int riding, int completed, int rerouted,
                            int noBike, int noDock, Map<String, Integer> bikes) {}

    // ---- Actor state ----

    /** New trips per simulated minute: as many as the simulation (6.500 in 180 minutes). */
    private static final int TRIPS_PER_TICK = 36;

    /** How long a station may take to answer a GetStatus before we skip it this round. */
    private static final Duration STATUS_TIMEOUT = Duration.ofSeconds(1);

    private final CityMap map;
    private final Map<String, ActorRef<StationActor.Command>> stations;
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

        Map<String, ActorRef<StationActor.Command>> refs = new HashMap<>();
        for (Station station : stationList) {
            refs.put(station.id(), context.spawn(StationActor.create(station), "station-" + station.id()));
            bikes.put(station.id(), station.bikes());
        }
        this.stations = Map.copyOf(refs);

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
                    CyclistActor.create(scheduled.trip(), map, stations, timeScale, outcomeAdapter));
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
                Map.copyOf(bikes)));
        stations.forEach((id, station) -> getContext().ask(StationActor.StationStatus.class, station,
                STATUS_TIMEOUT, StationActor.GetStatus::new,
                (status, failure) -> new StationAnswered(id, status != null ? status.bikes() : bikes.get(id))));
        return this;
    }
}
