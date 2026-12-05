package be.villo.domain;

import java.util.Objects;

/**
 * What one cyclist wants to do: rent a bike at the origin and ride to the destination.
 * cyclistId names the cyclist, e.g. "cyclist-000042"; the Pekko version uses it as the
 * actor's name, so it shows up in logs.
 */
public record Trip(String cyclistId, String originId, String destinationId) {

    public Trip {
        Objects.requireNonNull(cyclistId, "cyclistId");
        Objects.requireNonNull(originId, "originId");
        Objects.requireNonNull(destinationId, "destinationId");
    }
}
