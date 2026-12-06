package be.villo.pekko;

import be.villo.domain.Scenario;
import be.villo.domain.ScheduledTrip;
import be.villo.domain.SimulationConfig;
import be.villo.domain.SimulationResult;
import be.villo.domain.Station;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.Behaviors;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Plain blocking entry point: starts an actor system, runs one simulation in it, shuts the
 * system down and returns the result. Code outside the actor world (Main) just calls
 * run(...) and gets a SimulationResult back, like a normal method.
 *
 * The bridge between the two 'worlds' is a CompletableFuture: the guardian actor completes it
 * with the result, and the calling thread waits for it with join().
 *
 * A bridge is needed coz the two worlds work differently:
 *   - Normal code (Main, a test, later the benchmarks) runs on its own thread, calls a method
 *     and expects a return value.
 *   - Actors never return values. They run on Pekko's dispatcher threads and only answer by
 *     sending a message to an ActorRef.
 * The calling thread is not an actor: it has no mailbox and no ActorRef, so SimulationActor
 * cannot send the result to it directly. Something has to receive the result in the actor
 * world and hand it over to the waiting thread.
 *
 * The CompletableFuture does this like an empty box that can be filled once:
 *   1. run() creates the empty 'result'-box and passes it to the guardian.
 *   2. run() continues on its own thread; the actors start running on Pekko's threads.
 *   3. The guardian is an actor, so it can receive the SimulationResult as a message.
 *      It puts the result in the 'result'-box with complete(...).
 *   4. join() blocks the calling thread until the box is filled, then returns what is in it.
 * complete and join are thread-safe: the value is handed over correctly from one thread to
 * the other, and everything written before complete is visible after join.
 *
 * Blocking with join() is fine here because the calling thread is not an actor thread.
 * Inside an actor we never block, it would hold up one of the few dispatcher threads
 * that all actors share.
 */
public final class PekkoSimulation {

    /** Only static methods: no instances. */
    private PekkoSimulation() {
    }

    public static SimulationResult run(SimulationConfig config, Scenario scenario) {
        List<Station> stations = config.createStations();
        List<ScheduledTrip> schedule = config.createSchedule(scenario, stations);

        CompletableFuture<SimulationResult> result = new CompletableFuture<>();
        // An ActorSystem is started with one top-level actor: the guardian. Every other actor
        // in this run is a child (or grandchild) of it. "villo" is the system's name in logs.
        ActorSystem<SimulationResult> system = ActorSystem.create(guardian(config, stations, schedule, result), "villo");
        // Wait until the system has fully shut down (the guardian terminates it), so no actor
        // threads are left running when run() returns.
        // getWhenTerminated is a second future, completed by Pekko itself, but it carries no
        // result (only "done"). That is why the result needs its own future.
        system.getWhenTerminated().toCompletableFuture().join();
        // The guardian completed the result before it terminated the system, so this returns at once.
        return result.join();
    }

    /**
     * The guardian: spawns the SimulationActor with itself as the reply address, waits for
     * the one SimulationResult, hands it to the waiting thread and shuts the system down.
     *
     * Its message type is SimulationResult, exactly what SimulationActor replies, so
     * context.getSelf() can be passed as replyTo directly.
     */
    private static Behavior<SimulationResult> guardian(SimulationConfig config, List<Station> stations,
                                                       List<ScheduledTrip> schedule,
                                                       CompletableFuture<SimulationResult> result) {
        return Behaviors.setup(context -> {
            context.spawn(SimulationActor.create(stations, schedule, config.tick(), config.timeScale(),
                    context.getSelf()), "simulation");
            return Behaviors.receive((ctx, finished) -> {
                result.complete(finished);   // wakes up the thread waiting in run()
                ctx.getSystem().terminate(); // stop every actor and the system's threads
                return Behaviors.stopped();
            });
        });
    }
}
