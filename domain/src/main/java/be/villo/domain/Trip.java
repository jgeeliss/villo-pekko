package be.villo.domain;

import java.util.Objects;

/**
 * What one cyclist wants to do: rent a bike at the origin and ride to the destination.
 */
public record Trip(String originId, String destinationId) {

    public Trip {
        Objects.requireNonNull(originId, "originId");
        Objects.requireNonNull(destinationId, "destinationId");
    }
}
