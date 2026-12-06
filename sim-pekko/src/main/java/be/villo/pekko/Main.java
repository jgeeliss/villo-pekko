package be.villo.pekko;

import be.villo.domain.CityGenerator;
import be.villo.domain.CityMap;
import be.villo.domain.Scenario;
import be.villo.domain.ScheduledTrip;
import be.villo.domain.SimulationResult;
import be.villo.domain.Station;
import be.villo.domain.TimeScale;
import be.villo.domain.TripSchedule;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.Behaviors;

import java.time.Duration;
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

        // 100 stations within 4 km of Grand-Place, 2,000 trips over a 3-hour morning,
        // 1-minute ticks, 10 simulated minutes per real second. Seed 42 for both the city
        // and the trips, so every run replays the same morning.
        List<Station> stations = CityGenerator.brussels(100, 4_000, 42);
        List<ScheduledTrip> schedule = TripSchedule.generate(
                scenario, CityMap.of(stations), 2_000, Duration.ofHours(3), 42);
        Duration tick = Duration.ofMinutes(1);
        TimeScale timeScale = new TimeScale(600);

        System.out.printf("Pekko, scenario %s%n", scenario);
        long start = System.nanoTime();
        // An ActorSystem is started with one top-level actor: the guardian. Every other actor
        // in this run is a child (or grandchild) of it. "villo" is the system's name in logs.
        ActorSystem<SimulationResult> system =
                ActorSystem.create(guardian(stations, schedule, tick, timeScale), "villo");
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
    private static Behavior<SimulationResult> guardian(List<Station> stations, List<ScheduledTrip> schedule,
                                                       Duration tick, TimeScale timeScale) {
        return Behaviors.setup(context -> {
            context.spawn(SimulationActor.create(stations, schedule, tick, timeScale, context.getSelf()),
                    "simulation");
            return Behaviors.receive((ctx, finished) -> {
                System.out.println(finished.summary());
                ctx.getSystem().terminate(); // stop every actor and the system's threads
                return Behaviors.stopped();
            });
        });
    }
}
