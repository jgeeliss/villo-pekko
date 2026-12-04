package be.villo.domain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GeoPointTest {

    private static final GeoPoint GRAND_PLACE = new GeoPoint(50.8467, 4.3525);
    private static final GeoPoint CENTRAL_STATION = new GeoPoint(50.8455, 4.3570);

    @Test
    void distanceBetweenGrandPlaceAndCentralStationIsAboutThreeHundredFiftyMeters() {
        double meters = GRAND_PLACE.distanceMetersTo(CENTRAL_STATION);
        assertTrue(meters > 300 && meters < 400, "was " + meters);
    }

    @Test
    void distanceIsSymmetricAndZeroToItself() {
        assertEquals(GRAND_PLACE.distanceMetersTo(CENTRAL_STATION),
                CENTRAL_STATION.distanceMetersTo(GRAND_PLACE), 1e-6);
        assertEquals(0, GRAND_PLACE.distanceMetersTo(GRAND_PLACE), 1e-6);
    }

    @Test
    void oneDegreeOfLatitudeIsAboutOneHundredElevenKilometers() {
        double meters = new GeoPoint(0, 0).distanceMetersTo(new GeoPoint(1, 0));
        assertEquals(111_195, meters, 10);
    }
}
