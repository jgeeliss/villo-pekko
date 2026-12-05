package be.villo.domain;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class TimeScaleTest {

    @Test
    void dividesBySpeedup() {
        TimeScale scale = new TimeScale(600);
        assertEquals(Duration.ofSeconds(1), scale.toReal(Duration.ofMinutes(10)));
    }

    @Test
    void rejectsSpeedupThatIsNotPositiveAndFinite() {
        assertThrows(IllegalArgumentException.class, () -> new TimeScale(0));
        assertThrows(IllegalArgumentException.class, () -> new TimeScale(-1));
        assertThrows(IllegalArgumentException.class, () -> new TimeScale(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> new TimeScale(Double.POSITIVE_INFINITY));
    }
}
