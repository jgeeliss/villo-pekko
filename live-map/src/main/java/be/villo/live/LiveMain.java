package be.villo.live;

import be.villo.domain.Numbers;
import be.villo.domain.SimulationConfig;
import be.villo.domain.Station;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.model.ContentTypes;
import org.apache.pekko.http.javadsl.model.HttpEntities;
import org.apache.pekko.http.javadsl.server.Route;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import static org.apache.pekko.http.javadsl.server.Directives.*;

/**
 * The live map: the real Villo stations (see VilloStations) on a map of Brussels in the browser.
 *
 *   mvn -pl live-map exec:java          then open http://localhost:8080
 *
 * A web server (Pekko HTTP) with two routes:
 *   GET  /            the page (resources/live/index.html), which draws the map with Leaflet
 *   GET  /stations    where the stations are, their names and how many bikes they have, as JSON
 *
 * Pekko HTTP runs inside an ActorSystem: it uses the system's threads and Pekko Streams for every
 * connection. Its guardian does nothing yet.
 */
public class LiveMain {

    private static final String HOST = "localhost";
    private static final int PORT = 8080;

    public static void main(String[] args) {
        SimulationConfig config = SimulationConfig.defaults();
        List<Station> stations = VilloStations.load(config.seed());
        String stationsJson = stationsJson(stations);

        LoggerFactory.getILoggerFactory(); // see sim-pekko's Main
        ActorSystem<Void> system = ActorSystem.create(Behaviors.empty(), "villo-live");

        // A Route decides, per request, what to answer. concat tries its routes in order and
        // takes the first that matches. getFromResource serves a file from the classpath; the
        // .html tells Pekko the content type.
        Route routes = concat(
                pathSingleSlash(() -> getFromResource("live/index.html")),
                path("stations", () -> get(() ->
                        complete(HttpEntities.create(ContentTypes.APPLICATION_JSON, stationsJson)))));

        // bind does not block: it returns a CompletionStage. The JVM keeps running because the
        // ActorSystem's threads do; Ctrl+C stops it.
        Http.get(system).newServerAt(HOST, PORT).bind(routes)
                .whenComplete((binding, failure) -> {
                    if (failure != null) {
                        System.err.println("Could not start the web server: " + failure.getMessage());
                        system.terminate();
                    } else {
                        System.out.printf(Numbers.FORMAT, "Live map of %d stations on http://%s:%d (Ctrl+C stops)%n",
                                stations.size(), HOST, PORT);
                    }
                });
    }

    /**
     * JSON by hand: one small, fixed shape does not need a library. A quote in a name would end
     * the JSON string, so it gets a backslash. Locale.ROOT, so a coordinate is written 50.84,
     * not 50,84.
     */
    private static String stationsJson(List<Station> stations) {
        return stations.stream()
                .map(s -> String.format(Locale.ROOT,
                        "{\"id\":\"%s\",\"name\":\"%s\",\"lat\":%.6f,\"lon\":%.6f,\"capacity\":%d,\"bikes\":%d}",
                        s.id(), s.name().replace("\"", "\\\""), s.location().latitude(), s.location().longitude(),
                        s.capacity(), s.bikes()))
                .collect(Collectors.joining(",", "[", "]"));
    }
}
