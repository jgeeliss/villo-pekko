package be.villo.benchmarks;

import be.villo.domain.Numbers;
import be.villo.domain.Station;
import be.villo.pekko.StationActor;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.AbstractBehavior;
import org.apache.pekko.actor.typed.javadsl.ActorContext;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.javadsl.Receive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Truck transfers (H4): rebalancing trucks move up to LOAD bikes from one station to another.
 * Unlike renting and returning, that is an operation on two stations at once.
 *
 *   mvn -pl benchmarks exec:java "-Dexec.args=transfers"   (also writes results/5-transfer-demo.csv)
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
 * Pekko has no locks to take: a truck is an actor that does the transfer in two steps. It sends
 * TakeBikes to the origin's StationActor, and when the reply comes, DockBikes to the
 * destination's. No actor ever waits while holding something, so a deadlock is impossible. The
 * price: the transfer is not atomic. Between the two messages the bikes are on the truck, in no
 * station, and the destination may have filled up meanwhile. Then the truck brings the rest back
 * to the origin (a compensation), and whatever does not fit there either stays on the truck for
 * its next transfer.
 *
 * Meanwhile an auditor keeps counting all bikes in the stations. With locks it takes every
 * station's lock (in id order) before counting, and the count is always right: no bike is ever
 * in between. The Pekko auditor can only ask each station with GetStatus; the replies come from
 * different moments, and bikes on a truck are in no station, so its count can be off.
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
     * The auditors' results, written by the auditor and read when the run is over, so they are
     * thread-safe. An audit is off when its count is not the number of bikes at the start.
     */
    private static final class Audits {
        final AtomicInteger audits = new AtomicInteger();
        final AtomicInteger off = new AtomicInteger();
        final AtomicInteger maxDeviation = new AtomicInteger();

        void record(int expected, int counted) {
            audits.incrementAndGet();
            int deviation = Math.abs(expected - counted);
            if (deviation > 0) {
                off.incrementAndGet();
                maxDeviation.accumulateAndGet(deviation, Math::max);
            }
        }
    }

    /**
     * What one run did.
     *   completed: transfers finished (one that found nothing to move counts too);
     *   bikesMoved: bikes docked at a destination;
     *   deadlocked: the watchdog saw no progress and stopped the run;
     *   stuckTrucks: trucks that never finished their plan;
     *   retries: tryLock only, times a truck let go of both stations and tried again;
     *   broughtBack: Pekko only, transfers where the destination was full and the truck brought
     *   the rest back to the origin;
     *   onTrucks: Pekko only, bikes still on a truck at the end;
     *   audits, auditsOff, maxDeviation: from Audits;
     *   bikesBefore, bikesAfter: all bikes in all stations, at the start and the end. No bike got
     *   lost if bikesBefore = bikesAfter + onTrucks.
     */
    private record Result(String variant, int completed, int bikesMoved, boolean deadlocked, int stuckTrucks,
                          int retries, int broughtBack, int onTrucks, int audits, int auditsOff,
                          int maxDeviation, int bikesBefore, int bikesAfter, long wallNanos) {
        Result(String variant, int completed, int bikesMoved, boolean deadlocked, int stuckTrucks, int retries,
               int broughtBack, int onTrucks, Audits a, int bikesBefore, int bikesAfter, long wallNanos) {
            this(variant, completed, bikesMoved, deadlocked, stuckTrucks, retries, broughtBack, onTrucks,
                    a.audits.get(), a.off.get(), a.maxDeviation.get(), bikesBefore, bikesAfter, wallNanos);
        }
    }

    /** Only static methods: no instances. */
    private TransferDemo() {
    }

    static void run() throws InterruptedException {
        System.out.printf(Numbers.FORMAT, "Transfers: %d stations of %d docks, %d trucks x %d transfers of up to %d bikes%n",
                STATIONS, CAPACITY, TRUCKS, TRANSFERS_PER_TRUCK, LOAD);
        List<Result> results = new ArrayList<>();
        for (Locking locking : Locking.values()) {
            results.add(virtualThreads(locking));
            log(results.getLast());
        }
        results.add(pekko());
        log(results.getLast());

        Path file = BenchmarkMain.RESULTS.resolve("5-transfer-demo.csv");
        Csv.write(file,
                List.of("variant", "trucks", "transfers", "completed", "bikes_moved", "deadlocked", "stuck_trucks",
                        "retries", "brought_back", "bikes_on_trucks", "audits", "audits_off", "max_deviation",
                        "bikes_before", "bikes_after", "wall_ms"),
                results.stream().map(TransferDemo::csvRow).toList());
        System.out.printf("%nWrote %s%n", file);
    }

    /** One line of 5-transfer-demo.csv: every field of the result, time in ms. */
    private static List<Object> csvRow(Result r) {
        return List.of(r.variant(), TRUCKS, TRUCKS * TRANSFERS_PER_TRUCK, r.completed(), r.bikesMoved(),
                r.deadlocked(), r.stuckTrucks(), r.retries(), r.broughtBack(), r.onTrucks(), r.audits(),
                r.auditsOff(), r.maxDeviation(), r.bikesBefore(), r.bikesAfter(), r.wallNanos() / 1e6);
    }

    // ---- Virtual threads ----

    /**
     * Every truck on its own virtual thread, taking both locks the given way, and one more
     * virtual thread for the auditor. The calling thread is the watchdog: every STALL it checks whether any transfer completed. If not, it
     * interrupts the trucks (shutdownNow), which makes their lockInterruptibly() throw.
     */
    private static Result virtualThreads(Locking locking) throws InterruptedException {
        List<Station> stationList = stations();
        Map<String, GuardedStation> stations = new HashMap<>();
        stationList.forEach(s -> stations.put(s.id(), new GuardedStation(s)));
        List<GuardedStation> inIdOrder = stationList.stream().map(Station::id).sorted().map(stations::get).toList();
        int bikesBefore = bikesIn(stationList);

        // Written by the trucks, read by the watchdog.
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger bikesMoved = new AtomicInteger();
        AtomicInteger retries = new AtomicInteger();
        CountDownLatch trucksDone = new CountDownLatch(TRUCKS);
        Audits audits = new Audits();
        AtomicBoolean auditing = new AtomicBoolean(true);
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
            executor.submit(() -> {
                try {
                    while (auditing.get()) {
                        audit(inIdOrder, bikesBefore, audits);
                        Thread.sleep(1);
                    }
                } catch (InterruptedException e) {
                    // Stopped by the watchdog.
                }
            });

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
            auditing.set(false); // or the executor would wait for the auditor forever when closing
        }
        long wall = System.nanoTime() - start;
        return new Result(locking.variant, completed.get(), bikesMoved.get(), deadlocked,
                (int) trucksDone.getCount(), retries.get(), 0, 0, audits, bikesBefore, bikesIn(stationList), wall);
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

    /**
     * Locks every station, in id order (the same order as ORDERED, so it cannot deadlock with
     * it), counts all bikes, then unlocks. While it holds all locks no truck can be halfway.
     */
    private static void audit(List<GuardedStation> inIdOrder, int expected, Audits audits)
            throws InterruptedException {
        int locked = 0;
        try {
            for (GuardedStation s : inIdOrder) {
                s.lock().lockInterruptibly();
                locked++;
            }
            audits.record(expected, inIdOrder.stream().mapToInt(s -> s.station().bikes()).sum());
        } finally {
            for (int i = 0; i < locked; i++) {
                inIdOrder.get(i).lock().unlock();
            }
        }
    }

    // ---- Pekko ----

    /**
     * One StationActor per station, one Truck actor per plan and one Auditor, under a guardian that adds up
     * the trucks' Done reports. After the last one it stops, which terminates the actor system.
     * No watchdog needed: nothing can deadlock.
     */
    private static Result pekko() {
        List<Station> stationList = stations();
        int bikesBefore = bikesIn(stationList);
        List<List<Transfer>> plans = plans(stationList);
        CompletableFuture<Totals> totals = new CompletableFuture<>();
        Audits audits = new Audits();

        ActorSystem<Truck.Done> system = ActorSystem.create(Behaviors.setup(context -> {
            // The clock starts here, not before ActorSystem.create: starting the system itself
            // takes a few hundred ms, and the virtual threads do not pay for that either.
            long start = System.nanoTime();
            Map<String, ActorRef<StationActor.Command>> stations = new HashMap<>();
            stationList.forEach(s -> stations.put(s.id(), context.spawn(StationActor.create(s), "station-" + s.id())));
            // A child of the guardian: it stops when the guardian stops.
            context.spawn(Auditor.create(List.copyOf(stations.values()), bikesBefore, audits), "auditor");
            for (int t = 0; t < plans.size(); t++) {
                context.spawn(Truck.create(plans.get(t), stations, context.getSelf()), "truck-" + t);
            }
            return collecting(TRUCKS, new Truck.Done(0, 0, 0, 0), start, totals);
        }), "transfers");
        Totals result = totals.join();
        Truck.Done sum = result.sum();
        system.getWhenTerminated().toCompletableFuture().join();

        // The system has terminated, so no actor touches the stations any more: safe to read
        // them directly. (Termination completes only after every actor has stopped, so their
        // last changes are visible here.)
        return new Result("pekko-two-step", sum.completed(), sum.bikesMoved(), false, 0, 0,
                sum.broughtBack(), sum.onTruck(), audits, bikesBefore, bikesIn(stationList), result.wallNanos());
    }

    /** What the guardian hands back: the sum of all Done reports, and the time until the last one. */
    private record Totals(Truck.Done sum, long wallNanos) {}

    /**
     * The guardian after start-up: waits for trucksLeft Done reports, keeping their sum. No
     * mutable field: every report returns a new behavior with the new sum and count.
     */
    private static Behavior<Truck.Done> collecting(int trucksLeft, Truck.Done sum, long start,
                                                  CompletableFuture<Totals> totals) {
        return Behaviors.receiveMessage(done -> {
            Truck.Done newSum = sum.plus(done);
            if (trucksLeft == 1) {
                totals.complete(new Totals(newSum, System.nanoTime() - start));
                return Behaviors.stopped(); // the guardian stops: the whole system terminates
            }
            return collecting(trucksLeft - 1, newSum, start, totals);
        });
    }

    /**
     * A truck that drives its plan, one transfer at a time, in two steps: take bikes at the
     * origin, then dock them at the destination. Its state (where it is in its plan, how many
     * bikes it carries) lives in fields, like CyclistActor's.
     */
    private static final class Truck extends AbstractBehavior<Truck.Event> {

        /** The replies a truck gets, translated from the StationActor reply types. */
        sealed interface Event permits Taken, Docked {}
        record Taken(int count) implements Event {}
        record Docked(int count) implements Event {}

        /** The truck's report when its plan is done. */
        record Done(int completed, int bikesMoved, int broughtBack, int onTruck) {
            Done plus(Done other) {
                return new Done(completed + other.completed, bikesMoved + other.bikesMoved,
                        broughtBack + other.broughtBack, onTruck + other.onTruck);
            }
        }

        private final List<Transfer> plan;
        private final Map<String, ActorRef<StationActor.Command>> stations;
        private final ActorRef<Done> done;
        /**
         * A StationActor replies with BikesTaken or BikesDocked, but this actor only accepts
         * Events. A message adapter is an extra address that converts the reply into an Event
         * and drops it in this truck's mailbox.
         */
        private final ActorRef<StationActor.BikesTaken> takenAdapter;
        private final ActorRef<StationActor.BikesDocked> dockedAdapter;

        /** The transfer in progress: an index into plan. */
        private int index;
        /** Bikes on the truck right now. */
        private int load;
        /** True while docking the rest back at the origin, because the destination was full. */
        private boolean bringingBack;

        private int completed;
        private int bikesMoved;
        private int broughtBack;

        static Behavior<Event> create(List<Transfer> plan, Map<String, ActorRef<StationActor.Command>> stations,
                                      ActorRef<Done> done) {
            return Behaviors.setup(context -> new Truck(context, plan, stations, done));
        }

        private Truck(ActorContext<Event> context, List<Transfer> plan,
                      Map<String, ActorRef<StationActor.Command>> stations, ActorRef<Done> done) {
            super(context);
            this.plan = plan;
            this.stations = stations;
            this.done = done;
            this.takenAdapter = context.messageAdapter(StationActor.BikesTaken.class, r -> new Taken(r.count()));
            this.dockedAdapter = context.messageAdapter(StationActor.BikesDocked.class, r -> new Docked(r.count()));
            take(); // the first step of the first transfer
        }

        @Override
        public Receive<Event> createReceive() {
            return newReceiveBuilder()
                    .onMessage(Taken.class, this::onTaken)
                    .onMessage(Docked.class, this::onDocked)
                    .build();
        }

        /** Step 1: ask the origin for bikes, up to a full truck (bikes left from before count). */
        private void take() {
            stations.get(plan.get(index).from()).tell(new StationActor.TakeBikes(LOAD - load, takenAdapter));
        }

        /**
         * Step 2: dock everything at the destination. From here until the reply, the bikes just
         * taken are in no station.
         */
        private Behavior<Event> onTaken(Taken msg) {
            load += msg.count();
            if (load == 0) {
                return nextTransfer(); // empty origin, nothing on the truck: nothing to move
            }
            stations.get(plan.get(index).to()).tell(new StationActor.DockBikes(load, dockedAdapter));
            return this;
        }

        /**
         * The reply from the destination, or from the origin when bringing bikes back. If the
         * destination was full, bring the rest back to the origin: what does not fit there
         * either stays on the truck.
         */
        private Behavior<Event> onDocked(Docked msg) {
            load -= msg.count();
            if (bringingBack) {
                bringingBack = false;
                return nextTransfer();
            }
            bikesMoved += msg.count();
            if (load > 0) {
                broughtBack++;
                bringingBack = true;
                stations.get(plan.get(index).from()).tell(new StationActor.DockBikes(load, dockedAdapter));
                return this;
            }
            return nextTransfer();
        }

        /** Starts the next transfer, or reports Done and stops when the plan is finished. */
        private Behavior<Event> nextTransfer() {
            completed++;
            index++;
            if (index == plan.size()) {
                done.tell(new Done(completed, bikesMoved, broughtBack, load));
                return Behaviors.stopped();
            }
            take();
            return this;
        }
    }

    /**
     * Asks every station how many bikes it has, adds the answers up, and starts again. The
     * stations answer at different moments, and bikes on a truck are in no station, so the
     * count is rarely a picture of one moment. There is no way to get one: no actor can hold
     * all stations still.
     */
    private static final class Auditor extends AbstractBehavior<Auditor.Event> {

        sealed interface Event permits Status {}
        /** A StationStatus reply, through the message adapter. */
        record Status(StationActor.StationStatus status) implements Event {}

        private final List<ActorRef<StationActor.Command>> stations;
        private final int expected;
        private final Audits audits;
        private final ActorRef<StationActor.StationStatus> statusAdapter;

        /** Replies still to come in this round, and the bikes counted so far. */
        private int pending;
        private int counted;

        static Behavior<Event> create(List<ActorRef<StationActor.Command>> stations, int expected, Audits audits) {
            return Behaviors.setup(context -> new Auditor(context, stations, expected, audits));
        }

        private Auditor(ActorContext<Event> context, List<ActorRef<StationActor.Command>> stations, int expected,
                        Audits audits) {
            super(context);
            this.stations = stations;
            this.expected = expected;
            this.audits = audits;
            this.statusAdapter = context.messageAdapter(StationActor.StationStatus.class, Status::new);
            startRound();
        }

        @Override
        public Receive<Event> createReceive() {
            return newReceiveBuilder()
                    .onMessage(Status.class, this::onStatus)
                    .build();
        }

        /** Asks all stations at once; the replies come back one by one. */
        private void startRound() {
            pending = stations.size();
            counted = 0;
            stations.forEach(s -> s.tell(new StationActor.GetStatus(statusAdapter)));
        }

        private Behavior<Event> onStatus(Status msg) {
            counted += msg.status().bikes();
            if (--pending == 0) {
                audits.record(expected, counted);
                startRound();
            }
            return this;
        }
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

    /** One line per variant; retries, brought back, on trucks and deviation only where they apply. */
    private static void log(Result r) {
        StringBuilder line = new StringBuilder(String.format(Numbers.FORMAT, "%s: %,d of %,d transfers, %,d bikes moved in %,.0f ms, %s",
                r.variant(), r.completed(), TRUCKS * TRANSFERS_PER_TRUCK, r.bikesMoved(), r.wallNanos() / 1e6,
                r.deadlocked() ? "DEADLOCK: " + r.stuckTrucks() + " trucks stuck" : "no deadlock"));
        if (r.retries() > 0) {
            line.append(String.format(Numbers.FORMAT, ", %,d retries", r.retries()));
        }
        if (r.broughtBack() > 0) {
            line.append(String.format(Numbers.FORMAT, ", %,d brought back", r.broughtBack()));
        }
        line.append(String.format(Numbers.FORMAT, ", bikes %,d -> %,d", r.bikesBefore(), r.bikesAfter()));
        if (r.onTrucks() > 0) {
            line.append(String.format(Numbers.FORMAT, " + %,d on trucks", r.onTrucks()));
        }
        line.append(String.format(Numbers.FORMAT, ", %,d of %,d audits off", r.auditsOff(), r.audits()));
        if (r.auditsOff() > 0) {
            line.append(String.format(Numbers.FORMAT, " (up to %,d bikes)", r.maxDeviation()));
        }
        log.info(line.toString());
    }
}
