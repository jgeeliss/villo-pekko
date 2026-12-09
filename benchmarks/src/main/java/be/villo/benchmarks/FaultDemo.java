package be.villo.benchmarks;

import be.villo.domain.Numbers;
import be.villo.domain.Station;
import be.villo.domain.Trip;
import be.villo.pekko.PersistentStationActor;
import be.villo.pekko.StationActor;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.apache.pekko.persistence.testkit.PersistenceTestKitSnapshotPlugin;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.BehaviorInterceptor;
import org.apache.pekko.actor.typed.SupervisorStrategy;
import org.apache.pekko.actor.typed.Terminated;
import org.apache.pekko.actor.typed.TypedActorContext;
import org.apache.pekko.actor.typed.javadsl.AbstractBehavior;
import org.apache.pekko.actor.typed.javadsl.ActorContext;
import org.apache.pekko.actor.typed.javadsl.AskPattern;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.javadsl.Receive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Fault injection (H5): one station crashes on every CRASH_EVERY-th rent or return, like a
 * terminal that fails in the middle of a request.
 *
 * With virtual threads the crash comes halfway, after the station changed: like a bug between
 * bikes-- and the answer. The Station object keeps that change, and stays in use.
 *
 *   mvn -pl benchmarks exec:java "-Dexec.args=faults"   (also writes results/6-fault-demo.csv)
 *
 * Virtual threads, without any exception handling: the exception flies out of tryRent or
 * tryReturn, through the cyclist's code, and ends its virtual thread. That cyclist does none of
 * its remaining trips. If it crashed while renting, the station had already given it a bike:
 * that bike is gone with it, in no station.
 *
 * Virtual threads with a try/catch around every station call: the cyclist catches the failure
 * and simply tries again, up to MAX_RETRIES times. The station has nothing that can "die": the
 * crash only ended one method call, and the lock was released. So the retry almost always works.
 * The catch is that every caller has to remember to write it.
 *
 * But the cyclist only sees the exception, so it cannot know the change was already made, and
 * its retry does it a second time: a crashed rent takes two bikes, a crashed return docks two.
 * The Station keeps that wrong count; nothing throws it away.
 *
 * Virtual threads, durable: the same idea as pekko-persistent, without actors. Under its lock the
 * station changes its Station, then appends the event (rented, returned) to its log; the crash
 * comes in between. On a crash the station rebuilds itself from the log: a fresh Station with the
 * start count, every logged event applied again. The half-done change never reached the log, so
 * it is gone, and the cyclist's retry does it once. The log is a plain list in memory: far
 * cheaper than Pekko's journal (an actor that every event travels through), so the speed
 * difference says more about the log than about the model. With a database both would pay a
 * write per change.
 *
 * With Pekko the crash comes in front of the actor, before the change. Halfway would make no
 * difference there: a stopped station is gone anyway, a restart throws its state away, and a
 * persistent station never stored the half-done change as an event.
 *
 * Pekko, without supervision: the real StationActor, with the crash injected in front of it.
 * An actor that throws is stopped: that is Pekko Typed's default. So after its first crash S01
 * is gone for good, and every later message to it ends up in the dead letters. The cyclists are
 * actors too and notice nothing of the crash itself, so they ask with a timeout: without one, a
 * cyclist would wait forever for an answer that never comes. After a timeout they retry, like
 * vthreads-retry, but a stopped station never answers again: every rent there is given up, and
 * every bike for S01 goes to the fallback station instead.
 *
 * Pekko, with supervision: the same actor, but its supervisor restarts it after a crash instead
 * of stopping it. The mailbox stays, so later messages still arrive; only the message that was
 * being handled is lost, and the cyclist's timeout and retry cover that. But the state is lost
 * too: the station's Station object lives inside the actor, and a restart starts the actor with a
 * fresh one, back to its first bike count. Every rent and return since the start is forgotten.
 *
 * Pekko, persistent: restarted the same way, but the station is a PersistentStationActor. Its
 * count lives in no object outside the actor: after every restart Pekko replays the station's
 * stored events (BikeRented, BikeReturned) and the count is back. The price: every rent and
 * return first goes to the journal (here in memory) before the answer goes out.
 *
 * Fallback, in every variant: when a return still fails after the retries, the cyclist rides on
 * to the next station by id and tries there. Only if that fails too, the bike stays with it.
 *
 * The stations are big (CAPACITY docks, half full), so they are never empty or full: the only
 * thing that can go wrong is the injected crash.
 */
final class FaultDemo {

    private static final Logger log = LoggerFactory.getLogger(FaultDemo.class);

    private static final int STATIONS = 10;
    /** Big enough for S02, the fallback of S01, to take all the bikes meant for a stopped S01 too. */
    private static final int CAPACITY = 100_000;
    private static final int CYCLISTS = 1_000;
    private static final int TRIPS_PER_CYCLIST = 100;
    /** The faulty station crashes on every this-many-th operation. */
    private static final int CRASH_EVERY = 100;
    private static final String FAULTY_STATION = "S01";
    /** Tries after a caught failure; then the cyclist gives up that rent or return. */
    private static final int MAX_RETRIES = 3;
    /**
     * How long a Pekko cyclist waits for a station's answer. Far more than a normal answer takes
     * (microseconds), and short, because a cyclist waits it out MAX_RETRIES + 1 times per
     * request to a stopped station.
     */
    private static final Duration ASK_TIMEOUT = Duration.ofMillis(50);
    private static final long SEED = 42;

    /** What a Pekko station does after a crash, and how it keeps its bike count. */
    private enum Recovery {
        /** Stopped for good (Pekko's default). */
        STOP("pekko-stop"),
        /** Restarted with a fresh Station: the count starts over. */
        RESTART("pekko-restart"),
        /** Restarted; the count is rebuilt from stored events. */
        PERSISTENT("pekko-persistent");

        final String variant;

        Recovery(String variant) {
            this.variant = variant;
        }
    }

    /**
     * The journal and snapshot store for PersistentStationActor, both in memory: they live as long
     * as the actor system, so they survive a restarted actor; that is all this demo needs. The
     * snapshot store is the persistence test kit's (Pekko's own one writes files); serialize = off
     * keeps the snapshots as State objects, so they need no serializer.
     */
    private static final Config PERSISTENCE = ConfigFactory.parseString("""
                    pekko.persistence.journal.plugin = "pekko.persistence.journal.inmem"
                    pekko.persistence.testkit.snapshots.serialize = off
                    """)
            .withFallback(PersistenceTestKitSnapshotPlugin.config())
            .withFallback(ConfigFactory.load());

    /**
     * The injected crash. The extra constructor arguments switch off the stack trace: a few
     * hundred of them would only cost time, and nobody reads them.
     */
    private static final class StationFailure extends RuntimeException {
        StationFailure(String stationId) {
            super("injected failure in station " + stationId, null, false, false);
        }
    }

    /** Decides when the faulty station crashes. Thread-safe: every cyclist calls it. */
    private static final class Faults {
        final AtomicInteger operations = new AtomicInteger();
        final AtomicInteger crashes = new AtomicInteger();

        /** Throws on every CRASH_EVERY-th operation on the faulty station. */
        void maybeFail(String stationId) {
            if (stationId.equals(FAULTY_STATION) && operations.incrementAndGet() % CRASH_EVERY == 0) {
                crashes.incrementAndGet();
                throw new StationFailure(stationId);
            }
        }
    }

    /** How the virtual-thread cyclists handle a crash, and what kind of station they use. */
    private enum Handling {
        /** No try/catch: a crash ends the cyclist. */
        UNCAUGHT("vthreads-uncaught"),
        /** try/catch and retry. */
        RETRY("vthreads-retry"),
        /** try/catch and retry, with a DurableLockedStation. */
        DURABLE("vthreads-durable");

        final String variant;

        Handling(String variant) {
            this.variant = variant;
        }
    }

    /** What a cyclist can do with a virtual-thread station, whichever kind it is. */
    private interface LockedStationWithFault {
        boolean tryRent();
        boolean tryReturn();
        int bikes();
    }

    /**
     * LockedStation with the fault injected inside the lock, after the change. synchronized
     * releases the lock when the method throws too, so a crash never leaves the station locked;
     * it does leave the change made.
     */
    private static final class FaultyLockedStation implements LockedStationWithFault {
        private final Station station;
        private final Faults faults;

        FaultyLockedStation(Station station, Faults faults) {
            this.station = station;
            this.faults = faults;
        }

        @Override
        public synchronized boolean tryRent() {
            boolean rented = station.tryRent();
            faults.maybeFail(station.id());
            return rented;
        }

        @Override
        public synchronized boolean tryReturn() {
            boolean docked = station.tryReturn();
            faults.maybeFail(station.id());
            return docked;
        }

        @Override
        public synchronized int bikes() {
            return station.bikes();
        }
    }

    /**
     * A station that logs every change, and rebuilds itself from that log after a crash: event
     * sourcing with a lock instead of an actor. The crash comes after the change, before the log.
     */
    private static final class DurableLockedStation implements LockedStationWithFault {
        private enum Event { RENTED, RETURNED }

        private final String id;
        private final int capacity;
        private final int startBikes;
        private final Faults faults;
        private final List<Event> log = new ArrayList<>();
        private Station station;

        DurableLockedStation(Station start, Faults faults) {
            this.id = start.id();
            this.capacity = start.capacity();
            this.startBikes = start.bikes();
            this.faults = faults;
            this.station = fresh();
        }

        @Override
        public synchronized boolean tryRent() {
            boolean rented = station.tryRent();
            crashOrLog(rented, Event.RENTED);
            return rented;
        }

        @Override
        public synchronized boolean tryReturn() {
            boolean docked = station.tryReturn();
            crashOrLog(docked, Event.RETURNED);
            return docked;
        }

        @Override
        public synchronized int bikes() {
            return station.bikes();
        }

        /**
         * The crash comes between the change and the log. Then the station rebuilds itself before
         * the exception goes on to the cyclist: a fresh Station, with every logged event applied
         * again. Only a change that really happened (changed true) is logged.
         */
        private void crashOrLog(boolean changed, Event event) {
            try {
                faults.maybeFail(id);
            } catch (StationFailure e) {
                station = fresh();
                for (Event logged : log) {
                    if (logged == Event.RENTED) {
                        station.tryRent();
                    } else {
                        station.tryReturn();
                    }
                }
                throw e;
            }
            if (changed) {
                log.add(event);
            }
        }

        /** The station as it was at the start, before any event. */
        private Station fresh() {
            return new Station(id, id, 0, 0, capacity, startBikes);
        }
    }

    /**
     * What one run did.
     *   completed: trips whose bike was docked, at the destination or the fallback;
     *   returnedElsewhere: of those, docked at the fallback station;
     *   caught: failures caught by a cyclist (each one followed by a retry, unless it was the last);
     *   doubled: vthreads-retry only, changes made twice: every caught crash came after the
     *   change, so the retry repeated it. Rents and returns hit about equally often, so in
     *   bikesMissing they mostly cancel out: this is the real number of wrong changes;
     *   givenUp: trips given up after MAX_RETRIES retries, at the origin, or at the destination
     *   and the fallback (then the bike stays with the cyclist);
     *   deadCyclists: cyclists whose thread ended with an exception;
     *   timeouts: Pekko only, requests that got no answer in ASK_TIMEOUT;
     *   stationStopped: Pekko only, the faulty station actor was stopped;
     *   bikesMissing: bikes in no station at the end.
     */
    private record Result(String variant, int crashes, int completed, int returnedElsewhere, int caught, int doubled,
                          int givenUp, int deadCyclists, int timeouts, boolean stationStopped, int bikesMissing,
                          long wallNanos) {}

    /** Only static methods: no instances. */
    private FaultDemo() {
    }

    static void run() throws InterruptedException {
        System.out.printf(Numbers.FORMAT, "Faults: %d stations, %,d cyclists x %d trips, station %s crashes on every %d-th operation%n",
                STATIONS, CYCLISTS, TRIPS_PER_CYCLIST, FAULTY_STATION, CRASH_EVERY);
        List<Result> results = new ArrayList<>();
        for (Handling handling : Handling.values()) {
            results.add(virtualThreads(handling));
            log(results.getLast());
        }
        for (Recovery recovery : Recovery.values()) {
            results.add(pekko(recovery));
            log(results.getLast());
        }

        Path file = BenchmarkMain.RESULTS.resolve("6-fault-demo.csv");
        Csv.write(file,
                List.of("variant", "trips", "crashes", "completed", "returned_elsewhere", "caught", "done_twice",
                        "given_up", "dead_cyclists", "timeouts", "station_stopped", "bikes_missing", "wall_ms"),
                results.stream().map(FaultDemo::csvRow).toList());
        System.out.printf("%nWrote %s%n", file);
    }

    /** One line of 6-fault-demo.csv: every field of the result, time in ms. bikes_missing < 0: extra bikes. */
    private static List<Object> csvRow(Result r) {
        return List.of(r.variant(), CYCLISTS * TRIPS_PER_CYCLIST, r.crashes(), r.completed(), r.returnedElsewhere(),
                r.caught(), r.doubled(), r.givenUp(), r.deadCyclists(), r.timeouts(), r.stationStopped(),
                r.bikesMissing(), r.wallNanos() / 1e6);
    }

    // ---- Virtual threads ----

    /**
     * Every cyclist on its own virtual thread, doing its trips one by one. With retry, every
     * station call is wrapped in a try/catch; without, a crash ends the cyclist.
     */
    private static Result virtualThreads(Handling handling) throws InterruptedException {
        List<Station> stationList = stations();
        Faults faults = new Faults();
        boolean retry = handling != Handling.UNCAUGHT;
        Map<String, LockedStationWithFault> stations = new HashMap<>();
        stationList.forEach(s -> stations.put(s.id(), handling == Handling.DURABLE
                ? new DurableLockedStation(s, faults)
                : new FaultyLockedStation(s, faults)));
        int bikesBefore = bikesIn(stationList);

        AtomicInteger completed = new AtomicInteger();
        AtomicInteger returnedElsewhere = new AtomicInteger();
        AtomicInteger caught = new AtomicInteger();
        AtomicInteger givenUp = new AtomicInteger();
        AtomicInteger deadCyclists = new AtomicInteger();

        long start = System.nanoTime();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (List<Trip> plan : plans(stationList)) {
                executor.submit(() -> {
                    try {
                        for (Trip trip : plan) {
                            LockedStationWithFault origin = stations.get(trip.originId());
                            LockedStationWithFault destination = stations.get(trip.destinationId());
                            LockedStationWithFault other = stations.get(fallback(trip.destinationId()));
                            if (!call(origin::tryRent, retry, caught)) {
                                givenUp.incrementAndGet(); // no bike, so nothing to return
                            } else if (call(destination::tryReturn, retry, caught)) {
                                completed.incrementAndGet();
                            } else if (call(other::tryReturn, retry, caught)) {
                                completed.incrementAndGet();
                                returnedElsewhere.incrementAndGet();
                            } else {
                                givenUp.incrementAndGet(); // the bike stays with the cyclist
                            }
                        }
                    } catch (StationFailure e) {
                        // Nobody handled the crash: this cyclist's thread ends here. (Only
                        // counted; without this catch the executor would swallow it silently.)
                        deadCyclists.incrementAndGet();
                    }
                });
            }
        }
        long wall = System.nanoTime() - start;
        // A durable station replaces its Station when it rebuilds, so ask the stations, not stationList.
        int bikesAfter = stations.values().stream().mapToInt(LockedStationWithFault::bikes).sum();
        // Only RETRY repeats changes: a durable station threw the half-done one away first.
        int doubled = handling == Handling.RETRY ? caught.get() : 0;
        return new Result(handling.variant, faults.crashes.get(), completed.get(), returnedElsewhere.get(),
                caught.get(), doubled, givenUp.get(), deadCyclists.get(), 0, false, bikesBefore - bikesAfter, wall);
    }

    /**
     * One station call (a rent or a return; no riding time: only the stations matter here).
     * Returns true if it worked, false if the cyclist gave up after MAX_RETRIES retries.
     * Without retry, a StationFailure is not caught and flies on to the caller.
     */
    private static boolean call(BooleanSupplier request, boolean retry, AtomicInteger caught) {
        for (int attempt = 0; ; attempt++) {
            try {
                if (!request.getAsBoolean()) {
                    throw new IllegalStateException("a station was empty or full: CAPACITY is too small");
                }
                return true;
            } catch (StationFailure e) {
                if (!retry) {
                    throw e;
                }
                caught.incrementAndGet();
                if (attempt == MAX_RETRIES) {
                    return false;
                }
            }
        }
    }

    // ---- Pekko ----

    /**
     * One StationActor per station (each with the fault in front of it, stopped or restarted on
     * a crash) and one Cyclist actor per plan, under a guardian that adds up the cyclists' Done
     * reports and watches S01.
     */
    private static Result pekko(Recovery recovery) {
        List<Station> stationList = stations();
        Faults faults = new Faults();
        List<List<Trip>> plans = plans(stationList);
        int bikesBefore = bikesIn(stationList);
        CompletableFuture<Totals> totals = new CompletableFuture<>();
        CompletableFuture<Map<String, ActorRef<StationActor.Command>>> stationRefs = new CompletableFuture<>();

        // Set by the starter when the cyclists start: the stopwatch does not count the start-up.
        CompletableFuture<Long> startedAt = new CompletableFuture<>();

        ActorSystem<Cyclist.Done> system = ActorSystem.create(Behaviors.setup(context -> {
            Map<String, ActorRef<StationActor.Command>> stations = new HashMap<>();
            for (Station s : stationList) {
                stations.put(s.id(), context.spawn(faulty(s, faults, recovery), "station-" + s.id()));
            }
            stationRefs.complete(stations);
            // watch: when S01 stops, the guardian gets a Terminated signal.
            context.watch(stations.get(FAULTY_STATION));
            context.spawn(starter(stations, plans, context.getSelf(), startedAt), "starter");
            return collecting(CYCLISTS, new Cyclist.Done(0, 0, 0, 0), false, startedAt, totals);
        }), "faults", PERSISTENCE);
        Totals result = totals.join();

        // Count the bikes. Restarted and persistent stations keep their count inside the actor:
        // ask every station, while the system still runs. Stopped ones use the shared Station
        // objects: read those after the system has stopped (a stopped S01 would never answer).
        int bikesAfter = recovery == Recovery.STOP ? -1 : bikes(system, stationRefs.join());
        system.terminate();
        system.getWhenTerminated().toCompletableFuture().join();
        if (recovery == Recovery.STOP) {
            bikesAfter = bikesIn(stationList);
        }

        Cyclist.Done sum = result.sum();
        return new Result(recovery.variant, faults.crashes.get(), sum.completed(), sum.returnedElsewhere(), 0, 0,
                sum.givenUp(), 0, sum.timeouts(), result.stationStopped(), bikesBefore - bikesAfter,
                result.wallNanos());
    }

    /** All bikes in all stations, by asking each one (GetStatus) and adding up the answers. */
    private static int bikes(ActorSystem<?> system, Map<String, ActorRef<StationActor.Command>> stations) {
        return stations.values().stream()
                .map(station -> AskPattern.<StationActor.Command, StationActor.StationStatus>ask(
                        station, StationActor.GetStatus::new, Duration.ofSeconds(5), system.scheduler())
                        .toCompletableFuture())
                .toList() // first send every question, then wait for the answers
                .stream()
                .mapToInt(reply -> reply.join().bikes())
                .sum();
    }

    /**
     * Starts the cyclists only when every station has answered a GetStatus, so every station is
     * ready. A PersistentStationActor first has to load its snapshot and replay its journal; the
     * cyclists' first requests would otherwise wait for that, time out, and be sent again. The
     * cyclists are the starter's children: it stays alive (ignore) so they do too.
     */
    private static Behavior<StationActor.StationStatus> starter(Map<String, ActorRef<StationActor.Command>> stations,
                                                                List<List<Trip>> plans, ActorRef<Cyclist.Done> guardian,
                                                                CompletableFuture<Long> startedAt) {
        return Behaviors.setup(context -> {
            stations.values().forEach(s -> s.tell(new StationActor.GetStatus(context.getSelf())));
            return waitingForStations(context, stations.size(), stations, plans, guardian, startedAt);
        });
    }

    /** Counts down the answers; at the last one, starts every cyclist. */
    private static Behavior<StationActor.StationStatus> waitingForStations(
            ActorContext<StationActor.StationStatus> context, int answersLeft,
            Map<String, ActorRef<StationActor.Command>> stations, List<List<Trip>> plans,
            ActorRef<Cyclist.Done> guardian, CompletableFuture<Long> startedAt) {
        return Behaviors.receiveMessage(status -> {
            if (answersLeft > 1) {
                return waitingForStations(context, answersLeft - 1, stations, plans, guardian, startedAt);
            }
            startedAt.complete(System.nanoTime());
            for (int c = 0; c < plans.size(); c++) {
                context.spawn(Cyclist.create(plans.get(c), stations, guardian), "cyclist-" + c);
            }
            return Behaviors.ignore();
        });
    }

    /** What the guardian hands back: the sum of all Done reports, whether S01 stopped, and the time. */
    private record Totals(Cyclist.Done sum, boolean stationStopped, long wallNanos) {}

    /**
     * The guardian after start-up: waits for cyclistsLeft Done reports, keeping their sum, and
     * notes when S01 has stopped. Every message returns a new behavior with the new values.
     */
    private static Behavior<Cyclist.Done> collecting(int cyclistsLeft, Cyclist.Done sum, boolean stationStopped,
                                                    CompletableFuture<Long> startedAt,
                                                    CompletableFuture<Totals> totals) {
        return Behaviors.receive(Cyclist.Done.class)
                .onMessage(Cyclist.Done.class, done -> {
                    Cyclist.Done newSum = sum.plus(done);
                    if (cyclistsLeft == 1) {
                        // startedAt is surely set: no cyclist reports before the starter started it.
                        totals.complete(new Totals(newSum, stationStopped, System.nanoTime() - startedAt.join()));
                        return Behaviors.same(); // pekko() still counts the bikes, then terminates
                    }
                    return collecting(cyclistsLeft - 1, newSum, stationStopped, startedAt, totals);
                })
                .onSignal(Terminated.class, signal -> collecting(cyclistsLeft, sum, true, startedAt, totals))
                .build();
    }

    /**
     * The real StationActor, with an interceptor in front of it: Pekko passes every message
     * through the interceptor first.
     *
     * supervise says what happens when the actor throws a StationFailure: stop (Pekko's default
     * anyway) or restart. Logging is switched off: Pekko would print every crash in two lines (the
     * message and the exception), and the summary line already counts them.
     *
     * RESTART makes its Station inside Behaviors.setup, a copy of the given one. Pekko runs setup
     * again on every restart, so the restarted actor gets a fresh copy: the count starts over,
     * as it would for any actor that keeps its state in itself.
     *
     * PERSISTENT uses a PersistentStationActor instead, with the same start: CAPACITY docks, half
     * full. That start only counts before the first event; after a restart the events decide.
     * Its fault goes inside, not in front: an interceptor would also crash it on messages that
     * arrive while it replays its events, and then it restarts in the middle of every replay.
     */
    private static Behavior<StationActor.Command> faulty(Station station, Faults faults, Recovery recovery) {
        Behavior<StationActor.Command> withFault = switch (recovery) {
            case STOP -> Behaviors.intercept(() -> new FaultInterceptor(station.id(), faults),
                    StationActor.create(station));
            case RESTART -> Behaviors.intercept(() -> new FaultInterceptor(station.id(), faults),
                    Behaviors.setup(context -> StationActor.create(new Station(station.id(), station.id(), 0, 0,
                            station.capacity(), station.bikes()))));
            case PERSISTENT -> PersistentStationActor.create(station.id(), station.capacity(), station.bikes(),
                    () -> faults.maybeFail(station.id()));
        };
        SupervisorStrategy strategy = recovery == Recovery.STOP ? SupervisorStrategy.stop() : SupervisorStrategy.restart();
        return Behaviors.supervise(withFault).onFailure(StationFailure.class, strategy.withLoggingEnabled(false));
    }

    /**
     * Throws before the StationActor sees a rent or return, so it changes nothing. GetStatus is
     * let through: it is how the starter and the bike count check on a station, not a cyclist.
     */
    private static final class FaultInterceptor extends BehaviorInterceptor<StationActor.Command, StationActor.Command> {
        private final String stationId;
        private final Faults faults;

        FaultInterceptor(String stationId, Faults faults) {
            super(StationActor.Command.class);
            this.stationId = stationId;
            this.faults = faults;
        }

        @Override
        public Behavior<StationActor.Command> aroundReceive(TypedActorContext<StationActor.Command> context,
                                                            StationActor.Command msg,
                                                            ReceiveTarget<StationActor.Command> target) {
            if (!(msg instanceof StationActor.GetStatus)) {
                faults.maybeFail(stationId);
            }
            return target.apply(context, msg); // on to the StationActor
        }
    }

    /**
     * A cyclist that does its trips one by one: rent, then return, every request with a timeout
     * and up to MAX_RETRIES retries. Like Truck in TransferDemo, it keeps its progress in fields.
     */
    private static final class Cyclist extends AbstractBehavior<Cyclist.Event> {

        /** What came back from a request: an answer, or nothing within ASK_TIMEOUT. */
        sealed interface Event permits Answered, NoAnswer {}
        /** yes: Rented or Docked. */
        record Answered(boolean yes) implements Event {}
        record NoAnswer() implements Event {}

        /** The cyclist's report when its plan is done. */
        record Done(int completed, int returnedElsewhere, int givenUp, int timeouts) {
            Done plus(Done other) {
                return new Done(completed + other.completed, returnedElsewhere + other.returnedElsewhere,
                        givenUp + other.givenUp, timeouts + other.timeouts);
            }
        }

        private final List<Trip> plan;
        private final Map<String, ActorRef<StationActor.Command>> stations;
        private final ActorRef<Done> done;

        /**
         * The trip in progress, whether the cyclist is renting or returning, the station it is
         * talking to, whether that is the fallback, and the retries so far.
         */
        private int index;
        private boolean renting = true;
        private String target;
        private boolean atFallback;
        private int retries;

        private int completed;
        private int returnedElsewhere;
        private int givenUp;
        private int timeouts;

        static Behavior<Event> create(List<Trip> plan, Map<String, ActorRef<StationActor.Command>> stations,
                                      ActorRef<Done> done) {
            return Behaviors.setup(context -> new Cyclist(context, plan, stations, done));
        }

        private Cyclist(ActorContext<Event> context, List<Trip> plan,
                        Map<String, ActorRef<StationActor.Command>> stations, ActorRef<Done> done) {
            super(context);
            this.plan = plan;
            this.stations = stations;
            this.done = done;
            this.target = plan.getFirst().originId();
            send();
        }

        @Override
        public Receive<Event> createReceive() {
            return newReceiveBuilder()
                    .onMessage(Answered.class, this::onAnswered)
                    .onMessage(NoAnswer.class, this::onNoAnswer)
                    .build();
        }

        /**
         * Sends the rent or the return with ask: Pekko makes a temporary reply address, and if no
         * reply arrives within ASK_TIMEOUT, the last lambda gets a failure instead. Either way it
         * turns the outcome into an Event for this cyclist's mailbox.
         */
        private void send() {
            if (renting) {
                getContext().ask(StationActor.RentResult.class, stations.get(target), ASK_TIMEOUT,
                        StationActor.RentBike::new,
                        (reply, failure) -> failure != null ? new NoAnswer() : new Answered(reply instanceof StationActor.Rented));
            } else {
                getContext().ask(StationActor.ReturnResult.class, stations.get(target), ASK_TIMEOUT,
                        StationActor.ReturnBike::new,
                        (reply, failure) -> failure != null ? new NoAnswer() : new Answered(reply instanceof StationActor.Docked));
            }
        }

        private Behavior<Event> onAnswered(Answered msg) {
            if (!msg.yes()) {
                throw new IllegalStateException("a station was empty or full: CAPACITY is too small");
            }
            if (renting) {
                renting = false; // got the bike: now return it
                target = plan.get(index).destinationId();
                retries = 0;
                send();
                return this;
            }
            completed++;
            if (atFallback) {
                returnedElsewhere++;
            }
            return nextTrip();
        }

        /**
         * No answer in time: try again. After MAX_RETRIES retries: give up the rent, or ride on
         * to the fallback with the bike; if the fallback does not answer either, the bike stays
         * with the cyclist.
         */
        private Behavior<Event> onNoAnswer(NoAnswer msg) {
            timeouts++;
            if (retries < MAX_RETRIES) {
                retries++;
                send();
                return this;
            }
            if (!renting && !atFallback) {
                atFallback = true;
                target = fallback(target);
                retries = 0;
                send();
                return this;
            }
            givenUp++;
            return nextTrip();
        }

        /** Starts the next trip, or reports Done and stops when the plan is finished. */
        private Behavior<Event> nextTrip() {
            index++;
            renting = true;
            atFallback = false;
            retries = 0;
            if (index == plan.size()) {
                done.tell(new Done(completed, returnedElsewhere, givenUp, timeouts));
                return Behaviors.stopped();
            }
            target = plan.get(index).originId();
            send();
            return this;
        }
    }

    // ---- Shared ----

    /** STATIONS stations of CAPACITY docks, half full. No location needed. */
    private static List<Station> stations() {
        List<Station> stations = new ArrayList<>(STATIONS);
        for (int i = 1; i <= STATIONS; i++) {
            stations.add(new Station("S%02d".formatted(i), "Station " + i, 0, 0, CAPACITY, CAPACITY / 2));
        }
        return stations;
    }

    /**
     * One plan per cyclist: TRIPS_PER_CYCLIST trips between two different random stations.
     * From a seed, so every variant gets the same plans.
     */
    private static List<List<Trip>> plans(List<Station> stations) {
        List<String> ids = stations.stream().map(Station::id).sorted().toList();
        Random random = new Random(SEED);
        List<List<Trip>> plans = new ArrayList<>(CYCLISTS);
        for (int c = 0; c < CYCLISTS; c++) {
            List<Trip> plan = new ArrayList<>(TRIPS_PER_CYCLIST);
            for (int i = 0; i < TRIPS_PER_CYCLIST; i++) {
                int from = random.nextInt(ids.size());
                // Any other station: skip from by adding 1 to ids.size() - 1, around the circle.
                int to = (from + 1 + random.nextInt(ids.size() - 1)) % ids.size();
                plan.add(new Trip("c" + c, ids.get(from), ids.get(to)));
            }
            plans.add(plan);
        }
        return plans;
    }

    /**
     * Where a cyclist takes its bike when the destination does not answer: the next station by
     * id, S01 to S02, ..., S10 back to S01.
     */
    private static String fallback(String stationId) {
        return "S%02d".formatted(Integer.parseInt(stationId.substring(1)) % STATIONS + 1);
    }

    private static int bikesIn(List<Station> stations) {
        return stations.stream().mapToInt(Station::bikes).sum();
    }

    /** One line per variant; elsewhere, caught, given up, timeouts and stopped only where they apply. */
    private static void log(Result r) {
        StringBuilder line = new StringBuilder(String.format(Numbers.FORMAT, "%s: %,d of %,d trips done in %,.0f ms, %,d crashes",
                r.variant(), r.completed(), CYCLISTS * TRIPS_PER_CYCLIST, r.wallNanos() / 1e6, r.crashes()));
        if (r.returnedElsewhere() > 0) {
            line.append(String.format(Numbers.FORMAT, ", %,d rerouted", r.returnedElsewhere()));
        }
        if (r.caught() > 0) {
            line.append(String.format(Numbers.FORMAT, ", %,d caught", r.caught()));
        }
        if (r.doubled() > 0) {
            line.append(String.format(Numbers.FORMAT, ", %,d done twice", r.doubled()));
        }
        if (r.givenUp() > 0) {
            line.append(String.format(Numbers.FORMAT, ", %,d gave up", r.givenUp()));
        }
        if (r.timeouts() > 0) {
            line.append(String.format(Numbers.FORMAT, ", %,d timeouts", r.timeouts()));
        }
        if (r.stationStopped()) {
            line.append(", station ").append(FAULTY_STATION).append(" stopped");
        }
        line.append(String.format(Numbers.FORMAT, ", %,d dead", r.deadCyclists()));
        // Negative missing: more bikes in the stations than at the start.
        line.append(r.bikesMissing() < 0
                ? String.format(Numbers.FORMAT, ", %,d extra bikes", -r.bikesMissing())
                : String.format(Numbers.FORMAT, ", %,d bikes missing", r.bikesMissing()));
        log.info(line.toString());
    }
}
