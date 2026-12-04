package be.villo.domain;

import java.util.List;

/**
 * A few hard-coded stations to get started
 * Coordinates are approximate; later, load real stations from a CSV/JSON file or somewhere else?
 */
public final class SampleStations {

    private SampleStations() {
    }

    public static List<Station> create() {
        return List.of(
                new Station("001", "Grand-Place / Grote Markt", 50.8467, 4.3525, 20, 12),
                new Station("002", "Gare Centrale / Centraal Station", 50.8455, 4.3570, 30, 5),
                new Station("003", "Flagey", 50.8275, 4.3725, 25, 25),
                new Station("004", "Schuman", 50.8430, 4.3810, 20, 0)
        );
    }
}
