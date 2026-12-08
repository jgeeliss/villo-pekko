package be.villo.pekko;

import com.typesafe.config.ConfigFactory;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.actor.testkit.typed.javadsl.TestProbe;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.javadsl.Adapter;
import org.apache.pekko.persistence.testkit.PersistenceTestKitSnapshotPlugin;
import org.apache.pekko.persistence.testkit.javadsl.SnapshotTestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Tests that a PersistentStationActor gets its bike count back after it stopped: a new actor
 * with the same station id replays the stored events.
 */
class PersistentStationActorTest {

    private static ActorTestKit testKit;

    /** Lets a test check which snapshots were saved. */
    private static SnapshotTestKit snapshots;

    /**
     * The test kit's actor system with a journal and a snapshot store, both in memory: they keep
     * what they get as long as the actor system runs. serialize = off: the snapshots are kept as
     * the State objects themselves, so they need no serializer.
     */
    @BeforeAll
    static void setUp() {
        testKit = ActorTestKit.create(ConfigFactory.parseString("""
                pekko.persistence.journal.plugin = "pekko.persistence.journal.inmem"
                pekko.persistence.testkit.snapshots.serialize = off
                """).withFallback(PersistenceTestKitSnapshotPlugin.config()));
        // The snapshot test kit still speaks Pekko's older (classic) API: Adapter converts.
        snapshots = SnapshotTestKit.create(Adapter.toClassic(testKit.system()));
    }

    @AfterAll
    static void tearDown() {
        testKit.shutdownTestKit();
    }

    @Test
    void getsItsBikesBackAfterAStop() {
        // 5 bikes in 10 docks; rent 2.
        ActorRef<StationActor.Command> station = testKit.spawn(PersistentStationActor.create("p1", 10, 5));
        TestProbe<StationActor.RentResult> rents = testKit.createTestProbe();
        station.tell(new StationActor.RentBike(rents.ref()));
        rents.expectMessage(new StationActor.Rented("p1"));
        station.tell(new StationActor.RentBike(rents.ref()));
        rents.expectMessage(new StationActor.Rented("p1"));

        // Stop it: the actor and its state are gone. stop waits until it has really stopped.
        testKit.stop(station);

        // A new actor for the same station. Its initial state says 5 bikes, but it replays the
        // two BikeRented events first, so it reports 3.
        ActorRef<StationActor.Command> again = testKit.spawn(PersistentStationActor.create("p1", 10, 5));
        TestProbe<StationActor.StationStatus> status = testKit.createTestProbe();
        again.tell(new StationActor.GetStatus(status.ref()));
        status.expectMessage(new StationActor.StationStatus(3, 10));
    }

    @Test
    void takesASnapshotAndStillGetsItsBikesBack() {
        // 200 bikes; rent 150. After the 100th rent Pekko saves a snapshot: 100 bikes left.
        ActorRef<StationActor.Command> station = testKit.spawn(PersistentStationActor.create("p3", 200, 200));
        TestProbe<StationActor.RentResult> rents = testKit.createTestProbe();
        for (int i = 0; i < 150; i++) {
            station.tell(new StationActor.RentBike(rents.ref()));
            rents.expectMessage(new StationActor.Rented("p3"));
        }
        snapshots.expectNextPersisted("station-p3", new PersistentStationActor.State(100, 200));

        // A new actor loads that snapshot and replays only the 50 events after it.
        testKit.stop(station);
        ActorRef<StationActor.Command> again = testKit.spawn(PersistentStationActor.create("p3", 200, 200));
        TestProbe<StationActor.StationStatus> status = testKit.createTestProbe();
        again.tell(new StationActor.GetStatus(status.ref()));
        status.expectMessage(new StationActor.StationStatus(50, 200));
    }

    @Test
    void refusesRentWhenEmpty() {
        ActorRef<StationActor.Command> station = testKit.spawn(PersistentStationActor.create("p2", 10, 0));
        TestProbe<StationActor.RentResult> rents = testKit.createTestProbe();
        station.tell(new StationActor.RentBike(rents.ref()));
        rents.expectMessage(new StationActor.NoBikeAvailable("p2"));
    }
}
