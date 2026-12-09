package be.villo.jmh;

import be.villo.domain.Station;
import be.villo.pekko.StationActor;
import be.villo.vthreads.LockedStation;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.Props;
import org.apache.pekko.actor.typed.javadsl.AbstractBehavior;
import org.apache.pekko.actor.typed.javadsl.ActorContext;
import org.apache.pekko.actor.typed.javadsl.AskPattern;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.javadsl.Receive;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The cost of one rent plus one return, as the caller sees it, on ONE shared station.
 *
 * With 1 thread this is the cost without contention (H1). With 4 or 16 threads every thread hits
 * the same station, so it is the cost under contention (H2). JmhMain runs it at 1, 4 and 16.
 *
 *   - plain: the bare Station, no protection. The floor, only there for reference: with more
 *     than one thread its count goes wrong.
 *   - synchronizedMethods: LockedStation, exactly what the virtual-threads version calls.
 *   - reentrantLock: the same with a ReentrantLock instead of synchronized, the other lock Java
 *     offers.
 *   - pekkoActorClient: a client actor and the real StationActor exchange the messages, as in
 *     the throughput benchmark: the cost of a message round trip between two actors.
 *   - pekkoAsk: ordinary blocking code asks the station actor and waits for each answer: what a
 *     caller outside the actor system pays, waking a dispatcher thread and then itself included.
 *
 * A rent followed by a return keeps the bike count where it was, and the station is far from
 * empty or full, so every call succeeds.
 *
 * JMH calls a benchmark method over and over, for a fixed time, and reports the average time per
 * call. The methods return their result: JMH then uses it, so the JIT cannot throw the work away.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class RentBenchmark {

    private static final int CAPACITY = 1_000_000;
    /** Far more than an answer takes (microseconds): only there so a lost answer fails the run. */
    private static final Duration ASK_TIMEOUT = Duration.ofSeconds(5);
    /** Rent + return pairs per call of pekkoActorClient. */
    static final int BATCH = 10_000;

    private Station plain;
    private LockedStation locked;
    private ReentrantLockStation reentrant;
    /** The actor system, with a StationActor as its guardian: the system is the station's address. */
    private ActorSystem<StationActor.Command> system;

    /** Fresh stations for every trial: one benchmark method at one thread count. */
    @Setup(Level.Trial)
    public void setUp() {
        plain = station();
        locked = new LockedStation(station());
        reentrant = new ReentrantLockStation(station());
        // Start SLF4J (and so Logback) now, on this thread. Otherwise Pekko's first log message
        // arrives from another thread while SLF4J is still starting up, and SLF4J prints a
        // notice that it held that message back and "replayed" it.
        LoggerFactory.getILoggerFactory();
        system = ActorSystem.create(StationActor.create(station()), "rent-benchmark");
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        system.terminate();
        system.getWhenTerminated().toCompletableFuture().join();
    }

    /** Half full: a million docks, so even 16 threads never empty or fill it. */
    static Station station() {
        return new Station("S001", "Benchmark", 50.85, 4.35, CAPACITY, CAPACITY / 2);
    }

    @Benchmark
    public boolean plain() {
        return plain.tryRent() & plain.tryReturn();
    }

    @Benchmark
    public boolean synchronizedMethods() {
        return locked.tryRent() & locked.tryReturn();
    }

    @Benchmark
    public boolean reentrantLock() {
        return reentrant.tryRent() & reentrant.tryReturn();
    }

    /** One client actor per benchmark thread, as in the throughput benchmark: actors talking to actors. */
    @State(Scope.Thread)
    public static class Client {
        ActorRef<ClientActor.Command> actor;

        @Setup(Level.Trial)
        public void setUp(RentBenchmark benchmark) {
            // systemActorOf: spawn next to the guardian, from outside the actor system.
            actor = benchmark.system.systemActorOf(ClientActor.create(benchmark.system),
                    "client-" + Thread.currentThread().threadId(), Props.empty());
        }
    }

    /**
     * BATCH rent + return pairs between a client actor and the station actor. The benchmark
     * thread only waits for the end of the batch, so this is the cost of a message inside the
     * actor system, without the wake-up of a blocked caller that pekkoAsk pays on every call.
     * OperationsPerInvocation: JMH divides the time by BATCH, so the result is per pair.
     */
    @Benchmark
    @OperationsPerInvocation(BATCH)
    public void pekkoActorClient(Client client) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        client.actor.tell(new ClientActor.Batch(BATCH, done));
        done.join();
    }

    /** A rent, then a return, each a blocking ask: send the message, wait for the answer. */
    @Benchmark
    public boolean pekkoAsk() {
        StationActor.RentResult rent = AskPattern.<StationActor.Command, StationActor.RentResult>ask(
                system, StationActor.RentBike::new, ASK_TIMEOUT, system.scheduler()).toCompletableFuture().join();
        StationActor.ReturnResult ret = AskPattern.<StationActor.Command, StationActor.ReturnResult>ask(
                system, StationActor.ReturnBike::new, ASK_TIMEOUT, system.scheduler()).toCompletableFuture().join();
        return rent instanceof StationActor.Rented && ret instanceof StationActor.Docked;
    }

    /**
     * Rents and returns at the station, one message at a time, until its batch is done: the
     * same ping-pong as ThroughputWorker in the throughput benchmark.
     */
    static final class ClientActor extends AbstractBehavior<ClientActor.Command> {

        sealed interface Command permits Batch, RentAnswer, ReturnAnswer {}

        /** Do this many pairs, then complete done: the only message from outside. */
        record Batch(int pairs, CompletableFuture<Void> done) implements Command {}

        /** The station's answers, wrapped by the message adapters below. */
        record RentAnswer(StationActor.RentResult result) implements Command {}

        record ReturnAnswer(StationActor.ReturnResult result) implements Command {}

        private final ActorRef<StationActor.Command> station;
        private final ActorRef<StationActor.RentResult> rentAnswers;
        private final ActorRef<StationActor.ReturnResult> returnAnswers;
        private Batch batch;
        private int left;

        static Behavior<Command> create(ActorRef<StationActor.Command> station) {
            return Behaviors.setup(context -> new ClientActor(context, station));
        }

        private ClientActor(ActorContext<Command> context, ActorRef<StationActor.Command> station) {
            super(context);
            this.station = station;
            rentAnswers = context.messageAdapter(StationActor.RentResult.class, RentAnswer::new);
            returnAnswers = context.messageAdapter(StationActor.ReturnResult.class, ReturnAnswer::new);
        }

        @Override
        public Receive<Command> createReceive() {
            return newReceiveBuilder()
                    .onMessage(Batch.class, this::onBatch)
                    .onMessage(RentAnswer.class, answer -> {
                        station.tell(new StationActor.ReturnBike(returnAnswers));
                        return this;
                    })
                    .onMessage(ReturnAnswer.class, this::onReturned)
                    .build();
        }

        private Behavior<Command> onBatch(Batch batch) {
            this.batch = batch;
            left = batch.pairs();
            station.tell(new StationActor.RentBike(rentAnswers));
            return this;
        }

        /** One pair done: the next rent, or the end of the batch. */
        private Behavior<Command> onReturned(ReturnAnswer answer) {
            if (--left == 0) {
                batch.done().complete(null);
            } else {
                station.tell(new StationActor.RentBike(rentAnswers));
            }
            return this;
        }
    }

    /**
     * LockedStation's twin with a ReentrantLock. It does the same, but waiting threads queue up
     * differently: a ReentrantLock parks them in its own queue, synchronized first spins and
     * then inflates to a monitor.
     */
    static final class ReentrantLockStation {
        private final Station station;
        private final ReentrantLock lock = new ReentrantLock();

        ReentrantLockStation(Station station) {
            this.station = station;
        }

        boolean tryRent() {
            lock.lock();
            try {
                return station.tryRent();
            } finally {
                lock.unlock();
            }
        }

        boolean tryReturn() {
            lock.lock();
            try {
                return station.tryReturn();
            } finally {
                lock.unlock();
            }
        }
    }
}
