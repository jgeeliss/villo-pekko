package be.villo.vthreads;

import be.villo.domain.Station;

/**
 * A Station that many threads can use at the same time: every call takes the lock first.
 *
 * Station itself is deliberately not thread-safe. tryRent() does "check bikes > 0, then
 * bikes--", and two threads doing that at once can both see the last bike and both take it.
 * The lock makes each call happen as one step: while one thread is inside, the others wait.
 *
 * The lock is the one built into every Java object: a synchronized method locks "this", so
 * there is one lock per LockedStation, and cyclists at different stations never wait for
 * each other. The JVM releases it when the method ends, also when it throws.
 *
 * Why synchronized is fine for virtual threads: up to JDK 23, a virtual thread waiting inside
 * a synchronized block stayed "pinned" to its carrier (the platform thread it runs on), so
 * that carrier could not run other virtual threads in the meantime. The advice then was to use
 * ReentrantLock instead. JDK 24 fixed this (JEP 491), which is why the project requires JDK 25.
 *
 * And now synchronized is also the faster choice. A try with a ReentrantLock in this class gave
 * 25 to 50% less throughput in the contention sweep, and a p99 of about 1,8 ms instead of about
 * 2 us. A waiting ReentrantLock parks a virtual thread almost at once, and getting back on a
 * busy carrier takes long; synchronized first spins briefly, and bikes-- is over by then.
 */
public final class LockedStation {

    private final Station station;

    public LockedStation(Station station) {
        this.station = station;
    }

    /** Takes a bike if there is one; false if the station is empty. */
    public synchronized boolean tryRent() {
        return station.tryRent();
    }

    /** Docks a bike if there is a free dock; false if the station is full. */
    public synchronized boolean tryReturn() {
        return station.tryReturn();
    }

    /**
     * The current number of bikes. Also under the lock: without it, a thread might read a
     * stale value that another thread has already changed.
     */
    public synchronized int bikes() {
        return station.bikes();
    }

    /** The number of docks. Never changes, so it needs no lock. */
    public int capacity() {
        return station.capacity();
    }
}
