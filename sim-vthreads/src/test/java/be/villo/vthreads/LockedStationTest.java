package be.villo.vthreads;

import be.villo.domain.Station;
import org.junit.jupiter.api.Test;

import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LockedStationTest {

    /**
     * 10,000 virtual threads use one station at the same time: half try to rent, half try to
     * return. With the lock, no rent or return is lost: the final count matches exactly what
     * the threads report.
     *
     * Without the lock (try it: call the Station directly), two threads can read the same
     * count and both write back their own +1 or -1, so one change is lost. The test then
     * fails now and then, not every time: that is what makes race conditions hard to find.
     */
    @Test
    void concurrentRentsAndReturnsKeepTheCountConsistent() {
        LockedStation station = new LockedStation(new Station("s", "Hot spot", 0, 0, 50, 25));
        // AtomicInteger: the threads also share these counters, so they must be thread-safe too.
        AtomicInteger rented = new AtomicInteger();
        AtomicInteger returned = new AtomicInteger();

        // One new virtual thread per submitted task. Creating 10,000 of them is cheap. A platform
        // thread reserves about 1 MB for its stack, so 10,000 of those would reserve about 10 GB.
        // try-with-resources: close() waits until every task has finished.
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10_000; i++) {
                boolean rent = i % 2 == 0;
                executor.submit(() -> {
                    if (rent ? station.tryRent() : station.tryReturn()) {
                        (rent ? rented : returned).incrementAndGet();
                    }
                });
            }
        }

        // Started with 25 bikes; every successful rent took one, every successful return added one.
        assertEquals(25 - rented.get() + returned.get(), station.bikes());
    }
}
