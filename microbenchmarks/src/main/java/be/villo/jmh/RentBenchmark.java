package be.villo.jmh;

import be.villo.domain.Station;
import be.villo.vthreads.LockedStation;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The cost of one rent plus one return, as the caller sees it, on ONE shared station.
 *
 * With 1 thread this is the cost without contention (H1). With 4 or 16 threads every thread hits
 * the same station, so it is the cost under contention (H2). JmhMain runs it at 1, 4 and 16.
 *
 *   - plain: the bare Station, no protection. The floor, only there for reference: with more
 *     than one thread its count goes wrong.
 *   - synchronizedMethods: LockedStation, exactly what the virtual-threads version calls.
 *   - reentrantLock: the same with a ReentrantLock instead of synchronized, the other lock Java
 *     offers.
 *
 * A rent followed by a return keeps the bike count where it was, and the station is far from
 * empty or full, so every call succeeds.
 *
 * JMH calls a benchmark method over and over, for a fixed time, and reports the average time per
 * call. The methods return their result: JMH then uses it, so the JIT cannot throw the work away.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class RentBenchmark {

    private static final int CAPACITY = 1_000_000;

    private Station plain;
    private LockedStation locked;
    private ReentrantLockStation reentrant;

    /** Fresh stations for every trial: one benchmark method at one thread count. */
    @Setup(Level.Trial)
    public void setUp() {
        plain = station();
        locked = new LockedStation(station());
        reentrant = new ReentrantLockStation(station());
    }

    /** Half full: a million docks, so even 16 threads never empty or fill it. */
    static Station station() {
        return new Station("S001", "Benchmark", 50.85, 4.35, CAPACITY, CAPACITY / 2);
    }

    @Benchmark
    public boolean plain() {
        return plain.tryRent() & plain.tryReturn();
    }

    @Benchmark
    public boolean synchronizedMethods() {
        return locked.tryRent() & locked.tryReturn();
    }

    @Benchmark
    public boolean reentrantLock() {
        return reentrant.tryRent() & reentrant.tryReturn();
    }

    /**
     * LockedStation's twin with a ReentrantLock. It does the same, but waiting threads queue up
     * differently: a ReentrantLock parks them in its own queue, synchronized first spins and
     * then inflates to a monitor.
     */
    static final class ReentrantLockStation {
        private final Station station;
        private final ReentrantLock lock = new ReentrantLock();

        ReentrantLockStation(Station station) {
            this.station = station;
        }

        boolean tryRent() {
            lock.lock();
            try {
                return station.tryRent();
            } finally {
                lock.unlock();
            }
        }

        boolean tryReturn() {
            lock.lock();
            try {
                return station.tryReturn();
            } finally {
                lock.unlock();
            }
        }
    }
}
