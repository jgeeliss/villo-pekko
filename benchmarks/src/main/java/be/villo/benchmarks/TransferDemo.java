package be.villo.benchmarks;

import be.villo.domain.Numbers;
import be.villo.domain.Station;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Truck transfers (H4): rebalancing trucks move up to LOAD bikes from one station to another.
 * Unlike renting and returning, that is an operation on two stations at once.
 *
 *   mvn -pl benchmarks exec:java "-Dexec.args=transfers"
 *
 * With virtual threads, a truck has to hold the locks of both stations while it moves the bikes,
 * so that no bike is ever in between (in no station). The naive way: lock the origin, then the
 * destination. But two trucks going opposite ways (A to B and B to A) can each get their first
 * lock, and then wait forever for the other one's -> deadlock. A watchdog notices that no
 * transfer completes any more and stops the run.
 *
 * The fix: lock ordering. Every truck locks the station with the lower id first, whichever
 * way it drives. Then two trucks can never each hold the lock the other one waits for: the
 * one that gets the lower lock first also gets the higher one. A cycle of waiting trucks is
 * impossible, so no deadlock, and every transfer still holds both locks.
 *
 * Another fix, without a global order: tryLock. The truck holds the origin and only tries the
 * destination. If that one is taken, it lets go of the origin too, waits a random moment and
 * tries again. Nobody waits while holding a lock, so no deadlock, but it costs retries.
 *
 * Small on purpose: 10 stations and 50 trucks, so trucks often meet at the same stations.
 */
final class TransferDemo {

    private static final Logger log = LoggerFactory.getLogger(TransferDemo.class);

    private static final int STATIONS = 10;
    private static final int CAPACITY = 20;
    private static final int START_BIKES = 10;
    /** Bikes a truck moves per transfer, at most. */
    private static final int LOAD = 5;
    private static final int TRUCKS = 50;
    private static final int TRANSFERS_PER_TRUCK = 200;
    /** No transfer completed in this time: the trucks are deadlocked. */
    private static final Duration STALL = Duration.ofSeconds(1);
    private static final long SEED = 42;

    /** How a truck takes the two locks. */
    private enum Locking {
        /** Origin first, then destination: can deadlock. */
        NAIVE("vthreads-naive"),
        /** Lower station id first: cannot deadlock. */
        ORDERED("vthreads-ordered"),
        /** Origin, then only try the destination; if taken, let go of both and retry. */
        TRY_LOCK("vthreads-trylock");

        final String variant;

        Locking(String variant) {
            this.variant = variant;
        }
    }

    /** One transfer of a truck's plan: move bikes from station from to station to. */
    private record Transfer(String from, String to) {}

    /**
     * A station with its own lock, like LockedStation, but here the truck takes the lock itself:
     * it needs two at once. A ReentrantLock instead of synchronized, because a thread waiting
     * for synchronized cannot be interrupted, so the watchdog could never stop a deadlocked truck.
     * lockInterruptibly() can be interrupted.
     */
    private record GuardedStation(Station station, ReentrantLock lock) {
        GuardedStation(Station station) {
            this(station, new ReentrantLock());
        }
    }

    /**
     * What one run did.
     *   completed: transfers finished (one that found nothing to move counts too);
     *   bikesMoved: bikes docked at a destination;
     *   deadlocked: the watchdog saw no progress and stopped the run;
     *   stuckTrucks: trucks that never finished their plan;
     *   retries: tryLock only, times a truck let go of both stations and tried again;
     *   bikesBefore, bikesAfter: all bikes in all stations, at the start and the end (equal if
     *   no bike got lost).
     */
    private record Result(String variant, int completed, int bikesMoved, boolean deadlocked, int stuckTrucks,
                          int retries, int bikesBefore, int bikesAfter, long wallNanos) {}

    /** Only static methods: no instances. */
    private TransferDemo() {
    }

    static void run() throws InterruptedException {
        System.out.printf(Numbers.FORMAT, "Transfers: %d stations of %d docks, %d trucks x %d transfers of up to %d bikes%n",
                STATIONS, CAPACITY, TRUCKS, TRANSFERS_PER_TRUCK, LOAD);
        for (Locking locking : Locking.values()) {
            log(virtualThreads(locking));
        }
    }

    // ---- Virtual threads ----

    /**
     * Every truck on its own virtual thread, taking both locks the given way. The calling thread
     * is the watchdog: every STALL it checks whether any transfer completed. If not, it
     * interrupts the trucks (shutdownNow), which makes their lockInterruptibly() throw.
     */
    private static Result virtualThreads(Locking locking) throws InterruptedException {
        List<Station> stationList = stations();
        Map<String, GuardedStation> stations = new HashMap<>();
        stationList.forEach(s -> stations.put(s.id(), new GuardedStation(s)));
        int bikesBefore = bikesIn(stationList);

        // Written by the trucks, read by the watchdog.
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger bikesMoved = new AtomicInteger();
        AtomicInteger retries = new AtomicInteger();
        CountDownLatch trucksDone = new CountDownLatch(TRUCKS);
        boolean deadlocked = false;

        long start = System.nanoTime();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (List<Transfer> plan : plans(stationList)) {
                executor.submit(() -> {
                    try {
                        for (Transfer t : plan) {
                            transfer(locking, stations.get(t.from()), stations.get(t.to()), bikesMoved, retries);
                            completed.incrementAndGet();
                        }
                        trucksDone.countDown();
                    } catch (InterruptedException e) {
                        // Stopped by the watchdog: this truck was stuck.
                    }
                });
            }

            // The watchdog. await returns true when every truck is done.
            int lastCompleted = -1;
            while (!trucksDone.await(STALL.toMillis(), TimeUnit.MILLISECONDS)) {
                int now = completed.get();
                if (now == lastCompleted) {
                    deadlocked = true;
                    executor.shutdownNow(); // interrupts the stuck trucks; their finally blocks unlock
                    break;
                }
                lastCompleted = now;
            }
        }
        long wall = System.nanoTime() - start;
        return new Result(locking.variant, completed.get(), bikesMoved.get(), deadlocked,
                (int) trucksDone.getCount(), retries.get(), bikesBefore, bikesIn(stationList), wall);
    }

    /** One transfer: takes both locks the given way, then moves the bikes holding both. */
    private static void transfer(Locking locking, GuardedStation from, GuardedStation to, AtomicInteger bikesMoved,
                                 AtomicInteger retries) throws InterruptedException {
        switch (locking) {
            case NAIVE -> lockBoth(from, to, from, to, bikesMoved);
            case ORDERED -> {
                // The same order for every truck: by station id, not by driving direction.
                boolean fromFirst = from.station().id().compareTo(to.station().id()) < 0;
                lockBoth(fromFirst ? from : to, fromFirst ? to : from, from, to, bikesMoved);
            }
            case TRY_LOCK -> tryLockBoth(from, to, bikesMoved, retries);
        }
    }

    /**
     * Holds the origin and only tries the destination. If that one is taken, lets go of the
     * origin too, waits a random moment and starts over. So a truck never waits while holding
     * a lock: the cycle of the naive version cannot form.
     */
    private static void tryLockBoth(GuardedStation from, GuardedStation to, AtomicInteger bikesMoved,
                                    AtomicInteger retries) throws InterruptedException {
        while (true) {
            from.lock().lockInterruptibly();
            try {
                Thread.yield(); // the drive, as in lockBoth
                // tryLock does not wait: it takes the lock if it is free, and returns false if not.
                if (to.lock().tryLock()) {
                    try {
                        move(from.station(), to.station(), bikesMoved);
                        return;
                    } finally {
                        to.lock().unlock();
                    }
                }
            } finally {
                from.lock().unlock();
            }
            retries.incrementAndGet();
            // A random wait: two trucks that keep colliding would otherwise retry at the same
            // moments again and again, and both never get through (a livelock).
            Thread.sleep(Duration.ofNanos(ThreadLocalRandom.current().nextLong(1_000, 50_000)));
        }
    }

    /** Locks first, then second, and moves the bikes from from to to while holding both. */
    private static void lockBoth(GuardedStation first, GuardedStation second, GuardedStation from, GuardedStation to,
                                 AtomicInteger bikesMoved) throws InterruptedException {
        first.lock().lockInterruptibly();
        try {
            // The drive to the second station: another truck may lock it meanwhile.
            Thread.yield();
            second.lock().lockInterruptibly();
            try {
                move(from.station(), to.station(), bikesMoved);
            } finally {
                second.lock().unlock();
            }
        } finally {
            first.lock().unlock();
        }
    }

    /**
     * Both stations are locked: take only what the destination can dock, so no bike is ever
     * left on the truck.
     */
    private static void move(Station from, Station to, AtomicInteger bikesMoved) {
        int bikes = Math.min(LOAD, Math.min(from.bikes(), to.capacity() - to.bikes()));
        from.takeUpTo(bikes);
        to.dockUpTo(bikes);
        bikesMoved.addAndGet(bikes);
    }

    // ---- Shared ----

    /** STATIONS stations of CAPACITY docks, START_BIKES bikes each. No location needed. */
    private static List<Station> stations() {
        List<Station> stations = new ArrayList<>(STATIONS);
        for (int i = 1; i <= STATIONS; i++) {
            stations.add(new Station("T%02d".formatted(i), "Truck stop " + i, 0, 0, CAPACITY, START_BIKES));
        }
        return stations;
    }

    /**
     * One plan per truck: TRANSFERS_PER_TRUCK transfers between two different random stations.
     * From a seed, so every variant gets the same plans.
     */
    private static List<List<Transfer>> plans(List<Station> stations) {
        List<String> ids = stations.stream().map(Station::id).sorted().toList();
        Random random = new Random(SEED);
        List<List<Transfer>> plans = new ArrayList<>(TRUCKS);
        for (int t = 0; t < TRUCKS; t++) {
            List<Transfer> plan = new ArrayList<>(TRANSFERS_PER_TRUCK);
            for (int i = 0; i < TRANSFERS_PER_TRUCK; i++) {
                int from = random.nextInt(ids.size());
                // Any other station: skip from by adding 1 to ids.size() - 1, around the circle.
                int to = (from + 1 + random.nextInt(ids.size() - 1)) % ids.size();
                plan.add(new Transfer(ids.get(from), ids.get(to)));
            }
            plans.add(plan);
        }
        return plans;
    }

    private static int bikesIn(List<Station> stations) {
        return stations.stream().mapToInt(Station::bikes).sum();
    }

    private static void log(Result r) {
        log.info(String.format(Numbers.FORMAT, "%s: %,d of %,d transfers, %,d bikes moved in %,.0f ms, %s, %,d retries, bikes %,d -> %,d",
                r.variant(), r.completed(), TRUCKS * TRANSFERS_PER_TRUCK, r.bikesMoved(), r.wallNanos() / 1e6,
                r.deadlocked() ? "DEADLOCK: " + r.stuckTrucks() + " trucks stuck" : "no deadlock",
                r.retries(), r.bikesBefore(), r.bikesAfter()));
    }
}
