package be.villo.pekko;

import be.villo.domain.Station;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.actor.testkit.typed.javadsl.TestProbe;
import org.apache.pekko.actor.typed.ActorRef;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Tests a StationActor through its messages only, the same way other actors will use it.
 * The test never touches the actor object itself: it sends a message and checks the reply.
 */
class StationActorTest {

    /**
     * ActorTestKit starts a real (small) actor system for the tests. Starting one takes
     * about a second, so it is shared by all tests in this class: created once before
     * the first test and shut down after the last.
     */
    private static ActorTestKit testKit;

    @BeforeAll
    static void setUp() {
        testKit = ActorTestKit.create();
    }

    @AfterAll
    static void tearDown() {
        testKit.shutdownTestKit(); // stops every actor and the system's threads
    }

    @Test
    void rentsUntilEmpty() {
        // A station with one bike. Each test makes its own station and actor, so tests
        // do not affect each other even though they share the actor system.
        Station station = new Station("t1", "Test", 0, 0, 5, 1);

        // spawn starts the actor and returns its address. From here on we can only send messages.
        ActorRef<StationActor.Command> actor = testKit.spawn(StationActor.create(station));

        // A TestProbe is a fake actor that keeps every message it receives, so the test can
        // check them. Its type says it only accepts RentResult replies.
        TestProbe<StationActor.RentResult> probe = testKit.createTestProbe();

        // Ask for a bike, with the probe as the reply address.
        actor.tell(new StationActor.RentBike(probe.ref()));
        // expectMessage waits (3 s by default) for the next message and checks it equals this
        // one. Records compare by value, so a new Rented("t1") equals the one the actor sent.
        probe.expectMessage(new StationActor.Rented("t1"));

        // The only bike is gone, so the second request must be refused.
        actor.tell(new StationActor.RentBike(probe.ref()));
        probe.expectMessage(new StationActor.NoBikeAvailable("t1"));
    }

    @Test
    void refusesReturnWhenFull() {
        // 2 bikes in 2 docks: no free dock.
        Station station = new Station("t2", "Test", 0, 0, 2, 2);
        ActorRef<StationActor.Command> actor = testKit.spawn(StationActor.create(station));
        TestProbe<StationActor.ReturnResult> probe = testKit.createTestProbe();

        actor.tell(new StationActor.ReturnBike(probe.ref()));
        probe.expectMessage(new StationActor.StationFull("t2"));
    }

    @Test
    void truckGetsWhatFits() {
        // 3 bikes in 5 docks.
        Station station = new Station("t3", "Test", 0, 0, 5, 3);
        ActorRef<StationActor.Command> actor = testKit.spawn(StationActor.create(station));
        TestProbe<StationActor.BikesTaken> taken = testKit.createTestProbe();
        TestProbe<StationActor.BikesDocked> docked = testKit.createTestProbe();

        // Wants 4, only 3 there.
        actor.tell(new StationActor.TakeBikes(4, taken.ref()));
        taken.expectMessage(new StationActor.BikesTaken("t3", 3));

        // Now empty: offers 7, only 5 docks free.
        actor.tell(new StationActor.DockBikes(7, docked.ref()));
        docked.expectMessage(new StationActor.BikesDocked("t3", 5));
    }
}
