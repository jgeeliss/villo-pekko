package be.villo.jmh;

import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.AskPattern;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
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
import java.util.concurrent.TimeUnit;

/**
 * The cost of starting one entity and letting it finish, per entity:
 *
 *   - virtualThread: start a virtual thread that runs an empty task, and wait until it is done;
 *   - actor: a parent actor spawns a child that stops itself at once, and waits until it has.
 *
 * Both in batches of BATCH, so the time to start the batch and wait for its end is spread over
 * many entities. This isolates the start-up gap of the scaling run (H3): a million virtual
 * threads start in about half a second, a million actors take several seconds.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class StartBenchmark {

    static final int BATCH = 1_000;
    /** Far more than a batch takes: only there so a lost answer fails the run. */
    private static final Duration ASK_TIMEOUT = Duration.ofSeconds(10);

    private ActorSystem<Parent.Command> system;

    @Setup(Level.Trial)
    public void setUp() {
        // Start SLF4J first, as in RentBenchmark: no "replayed" notice from SLF4J.
        LoggerFactory.getILoggerFactory();
        system = ActorSystem.create(Parent.create(), "start-benchmark");
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        system.terminate();
        system.getWhenTerminated().toCompletableFuture().join();
    }

    /** OperationsPerInvocation: JMH divides the time by BATCH, so the result is per thread. */
    @Benchmark
    @OperationsPerInvocation(BATCH)
    public void virtualThread() throws InterruptedException {
        Thread[] threads = new Thread[BATCH];
        for (int i = 0; i < BATCH; i++) {
            threads[i] = Thread.ofVirtual().start(() -> { });
        }
        for (Thread thread : threads) {
            thread.join();
        }
    }

    /** Asks the parent to spawn BATCH children; it answers when all of them have stopped. */
    @Benchmark
    @OperationsPerInvocation(BATCH)
    public Parent.Done actor() {
        return AskPattern.<Parent.Command, Parent.Done>ask(system, replyTo -> new Parent.SpawnBatch(BATCH, replyTo),
                ASK_TIMEOUT, system.scheduler()).toCompletableFuture().join();
    }

    /**
     * Spawns a batch of children and watches them: when a watched actor stops, Pekko sends the
     * parent a message (watchWith picks which one). After the last ChildStopped it answers.
     */
    static final class Parent {

        sealed interface Command permits SpawnBatch, ChildStopped {}

        record SpawnBatch(int count, ActorRef<Done> replyTo) implements Command {}

        record ChildStopped() implements Command {}

        record Done() {}

        /** A child that stops as soon as it has started: only the cost of its life remains. */
        private static final Behavior<Void> CHILD = Behaviors.setup(context -> Behaviors.stopped());

        private Parent() {
        }

        /** Waiting for a batch. */
        static Behavior<Command> create() {
            return Behaviors.receive((context, message) -> {
                if (!(message instanceof SpawnBatch batch)) {
                    return Behaviors.unhandled();
                }
                for (int i = 0; i < batch.count(); i++) {
                    context.watchWith(context.spawnAnonymous(CHILD), new ChildStopped());
                }
                return waiting(batch.count(), batch.replyTo());
            });
        }

        /** Counting the children that have stopped; after the last one, answer and wait for the next batch. */
        private static Behavior<Command> waiting(int alive, ActorRef<Done> replyTo) {
            return Behaviors.receive((context, message) -> {
                if (!(message instanceof ChildStopped)) {
                    return Behaviors.unhandled(); // one batch at a time
                }
                if (alive == 1) {
                    replyTo.tell(new Done());
                    return create();
                }
                return waiting(alive - 1, replyTo);
            });
        }
    }
}
