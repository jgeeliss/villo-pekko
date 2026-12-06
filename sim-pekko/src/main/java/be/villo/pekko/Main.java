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

/**
 * Runs one scenario on the Pekko simulation and prints a summary.
 *
 *   mvn -pl sim-pekko exec:java                          (rush hour, the default)
 *   mvn -pl sim-pekko exec:java "-Dexec.args=UNIFORM"
 */
public class Main {

    public static void main(String[] args) {
        // "UNIFORM" or "RUSH_HOUR"
        Scenario scenario = args.length > 0
                ? Scenario.valueOf(args[0])
                : Scenario.RUSH_HOUR;
        SimulationConfig config = SimulationConfig.defaults();
        List<Station> stations = config.createStations();
        List<ScheduledTrip> schedule = config.createSchedule(scenario, stations);

        System.out.printf("Pekko, scenario %s: %s%n", scenario, config);
        long start = System.nanoTime();
        // An ActorSystem is started with one top-level actor: the guardian. Every other actor
        // in this run is a child (or grandchild) of it. "villo" is the system's name in logs.
        ActorSystem<SimulationResult> system =
                ActorSystem.create(guardian(config, stations, schedule), "villo");
        // create() returns at once; the actors run on Pekko's own threads. Block the main
        // thread until the guardian has terminated the system, or main would end right away.
        system.getWhenTerminated().toCompletableFuture().join();
        System.out.printf("Real time: %.1f s%n", (System.nanoTime() - start) / 1e9);
    }

    /**
     * The guardian: spawns the SimulationActor with itself as the reply address, waits for
     * the one SimulationResult, prints its summary and shuts the system down.
     *
     * Its message type is SimulationResult, exactly what SimulationActor replies, so
     * context.getSelf() can be passed as replyTo directly.
     */
    private static Behavior<SimulationResult> guardian(SimulationConfig config, List<Station> stations,
                                                       List<ScheduledTrip> schedule) {
        return Behaviors.setup(context -> {
            context.spawn(SimulationActor.create(stations, schedule, config.tick(), config.timeScale(),
                    context.getSelf()), "simulation");
            return Behaviors.receive((ctx, finished) -> {
                System.out.println(finished.summary());
                ctx.getSystem().terminate(); // stop every actor and the system's threads
                return Behaviors.stopped();
            });
        });
    }
}
