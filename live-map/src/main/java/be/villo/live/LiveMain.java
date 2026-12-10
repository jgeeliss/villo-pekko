package be.villo.live;

import be.villo.domain.Numbers;
import be.villo.domain.Scenario;
import be.villo.domain.SimulationConfig;
import be.villo.domain.Station;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.model.ContentTypes;
import org.apache.pekko.http.javadsl.model.HttpEntities;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.model.ws.Message;
import org.apache.pekko.http.javadsl.model.ws.TextMessage;
import org.apache.pekko.http.javadsl.server.Route;
import org.apache.pekko.stream.javadsl.BroadcastHub;
import org.apache.pekko.stream.javadsl.Flow;
import org.apache.pekko.stream.javadsl.Keep;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.stream.typed.javadsl.ActorFlow;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import static org.apache.pekko.http.javadsl.server.Directives.*;
import static org.apache.pekko.http.javadsl.server.PathMatchers.segment;

/**
 * The live map: the Pekko simulation without end, on a map of Brussels in the browser.
 *
 *   mvn -pl live-map exec:java                              then open http://localhost:8080
 *   mvn -pl live-map exec:java "-Dexec.args=RUSH_HOUR"      the same, starting with rush hour
 *
 * Three parts:
 *   - LiveCity, an actor: the stations and cyclists (see there).
 *   - A stream (Pekko Streams) that asks LiveCity for its state 4 times a second and hands every
 *     answer, as JSON, to all open browser pages.
 *   - The web server (Pekko HTTP), with these routes:
 *       GET  /                     the page (resources/live/index.html), which draws the map with Leaflet
 *       GET  /stations             where the stations are, their names and first bike counts, as JSON
 *       GET  /live                 the WebSocket with the state, as JSON, 4 times a second
 *       POST /scenario/UNIFORM     start uniform trips from now on; RUSH_HOUR: rush-hour trips
 *       POST /stations/1/crash     make station 1 crash once
 *
 * A POST only tells the actor (tell) and answers 202 Accepted at once: the change shows on the
 * map a moment later, with the next state.
 */
public class LiveMain {

    private static final String HOST = "localhost";
    private static final int PORT = 8080;
    /** How often the page gets a new state. */
    private static final Duration REFRESH = Duration.ofMillis(250);

    public static void main(String[] args) {
        // The first scenario: "UNIFORM" (the default) or "RUSH_HOUR". The page can switch later.
        Scenario scenario = args.length > 0 ? Scenario.valueOf(args[0]) : Scenario.UNIFORM;
        SimulationConfig config = SimulationConfig.defaults();
        List<Station> stations = config.createStations();
        // Made now, before LiveCity hands the Stations to their actors: from then on only the
        // actors may read them.
        String stationsJson = stationsJson(stations);
        Set<String> stationIds = stations.stream().map(Station::id).collect(Collectors.toSet());

        LoggerFactory.getILoggerFactory(); // see sim-pekko's Main
        // The ActorSystem is also the ActorRef of its guardian: system.tell(...) goes to LiveCity.
        ActorSystem<LiveCity.Command> system = ActorSystem.create(
                LiveCity.create(stations, scenario, config.tick(), config.timeScale(), config.seed()),
                "villo-live");

        // The stream: a tick, ask LiveCity, turn the answer into JSON, and into a BroadcastHub.
        //   - Source.tick sends "tick" every REFRESH. If nothing downstream is ready for it, the
        //     tick is dropped instead of queued, so a slow page never builds up a backlog.
        //   - ActorFlow.ask sends GetState with a reply address of its own and waits (without
        //     blocking a thread) for the CityState.
        //   - BroadcastHub: running the stream once gives a Source that every WebSocket can
        //     attach to; they all get the same states. With no page open, the hub keeps the
        //     last 16 states and then waits, so no more questions are asked.
        Source<String, NotUsed> states = Source.tick(Duration.ZERO, REFRESH, "tick")
                .via(ActorFlow.<String, LiveCity.Command, LiveCity.CityState>ask(system, Duration.ofSeconds(2),
                        (tick, replyTo) -> new LiveCity.GetState(replyTo)))
                .map(LiveMain::stateJson)
                .toMat(BroadcastHub.of(String.class, 16), Keep.right())
                .run(system);

        // A Route decides, per request, what to answer. concat tries its routes in order and
        // takes the first that matches. getFromResource serves a file from the classpath; the
        // .html tells Pekko the content type.
        Route routes = concat(
                pathSingleSlash(() -> getFromResource("live/index.html")),
                path("stations", () -> get(() ->
                        complete(HttpEntities.create(ContentTypes.APPLICATION_JSON, stationsJson)))),
                // A WebSocket is a Flow: messages from the browser in, messages to it out. We
                // ignore what comes in, and send the states.
                path("live", () -> handleWebSocketMessages(Flow.fromSinkAndSource(Sink.ignore(),
                        states.map(json -> (Message) TextMessage.create(json))))),
                // segment() matches one part of the path and hands it to the lambda as a String.
                path(segment("scenario").slash(segment()), name -> post(() -> {
                    if (Arrays.stream(Scenario.values()).noneMatch(s -> s.name().equals(name))) {
                        return complete(StatusCodes.NOT_FOUND);
                    }
                    system.tell(new LiveCity.SetScenario(Scenario.valueOf(name)));
                    return complete(StatusCodes.ACCEPTED);
                })),
                path(segment("stations").slash(segment()).slash("crash"), id -> post(() -> {
                    if (!stationIds.contains(id)) {
                        return complete(StatusCodes.NOT_FOUND);
                    }
                    system.tell(new LiveCity.Crash(id));
                    return complete(StatusCodes.ACCEPTED);
                })));

        // bind does not block: it returns a CompletionStage. The JVM keeps running because the
        // ActorSystem's threads do; Ctrl+C stops it.
        Http.get(system).newServerAt(HOST, PORT).bind(routes)
                .whenComplete((binding, failure) -> {
                    if (failure != null) {
                        System.err.println("Could not start the web server: " + failure.getMessage());
                        system.terminate();
                    } else {
                        System.out.printf(Numbers.FORMAT, "Live map of %d stations, %s, on http://%s:%d (Ctrl+C stops)%n",
                                stations.size(), scenario, HOST, PORT);
                    }
                });
    }

    // ---- JSON by hand: two small, fixed shapes do not need a library. Locale.ROOT: 50.84, not 50,84. ----

    /** A quote in a name would end the JSON string, so it gets a backslash. */
    private static String stationsJson(List<Station> stations) {
        return stations.stream()
                .map(s -> String.format(Locale.ROOT,
                        "{\"id\":\"%s\",\"name\":\"%s\",\"lat\":%.6f,\"lon\":%.6f,\"capacity\":%d,\"bikes\":%d}",
                        s.id(), s.name().replace("\"", "\\\""), s.location().latitude(), s.location().longitude(),
                        s.capacity(), s.bikes()))
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String stateJson(LiveCity.CityState s) {
        String bikes = s.bikes().entrySet().stream()
                .map(e -> "\"%s\":%d".formatted(e.getKey(), e.getValue()))
                .collect(Collectors.joining(",", "{", "}"));
        return String.format(Locale.ROOT,
                "{\"time\":\"%dh%02dm\",\"scenario\":\"%s\",\"riding\":%d,\"completed\":%d,\"rerouted\":%d,"
                        + "\"noBike\":%d,\"noDock\":%d,\"crashes\":%d,\"bikes\":%s}",
                s.simTime().toHours(), s.simTime().toMinutesPart(), s.scenario(), s.riding(), s.completed(),
                s.rerouted(), s.noBike(), s.noDock(), s.crashes(), bikes);
    }
}
