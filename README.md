# Villo! bike-sharing simulation

Villo! is the public bike-sharing system of Brussels, run by JCDecaux for the Brussels-Capital
Region since 2009. It has about 340 stations spread over the city, each with a row of docks. You
take a bike from a dock at one station, ride, and put it back in a free dock at any other
station. Two things can go wrong: the station you start from has no bikes left, or the station
you ride to has no free dock, and then you ride on to the next one.

That happens most at rush hour, when many people ride to the same few stations at once: the
centre fills up and the stations around it run empty. For a program, that is a concurrency
problem: thousands of cyclists who want to change the same few bike counts at the same moment,
and none of them may take a bike that is no longer there.

This project simulates that city twice, with the 338 real stations, and compares two concurrency
models on it: Apache Pekko actors vs. Java virtual threads.

## Project structure

| Module      | Contents |
|-------------|----------|
| `domain`    | Shared rules, no concurrency, no frameworks: `Station`, `GeoPoint`, `CityMap` (distances, ride time, re-routing), `Trip`, `TripOutcome`, `TimeScale`; the city: `VilloStations` (the 338 open Villo stations, from `villo-stations.csv`); workload: `Scenario`, `TripSchedule`; results: `StationSnapshot`, `SimulationStats`, `SimulationResult`; `SimulationConfig` (all parameters of one run); `Numbers` (how numbers are printed: 1.000.000) |
| `sim-pekko` | The simulation with Pekko Typed actors: `SimulationActor` (clock + statistics), `StationActor` (owns one station), `CyclistActor` (one trip), `SnapshotCollector` (counts empty/full stations each tick); `PekkoSimulation` (runs one simulation and returns the result) and `Main` |
| `sim-vthreads` | The same simulation with Java virtual threads: `LockedStation` (a station behind a lock), `Cyclist` (one trip on its own virtual thread); `VirtualThreadSimulation` (runs one simulation and returns the result) and `Main` |
| `benchmarks` | Measurements of both simulations: `BenchmarkMain` (picks the benchmark; throughput: rent and return operations per second, Pekko vs. virtual threads), `ThroughputRun` (one throughput run of one model), `ThroughputWorker` (the Pekko worker actor), `Latencies` (p50 and p99 per operation), `SimulationBenchmark` (both simulations, timed, to `results/1-simulation-*.csv`), `ContentionSweep` (H2: more and more returns to 3 or 1 hot spots), `Scaling` (H3: heap per riding cyclist), `TransferDemo` (H4: trucks moving bikes between two stations, to `results/5-transfer-demo.csv`), `FaultDemo` (H5: a station that crashes now and then, to `results/6-fault-demo.csv`), `Charts` (SVG charts from the CSV files, to `results/charts/`), `Csv` (writes the CSV files) |
| `microbenchmarks` | JMH: the cost of one operation in isolation. `RentBenchmark` (one rent + return on one shared station: no lock, `synchronized`, a Pekko client actor, a blocking Pekko `ask`; at 1, 4 and 16 threads), `StartBenchmark` (starting one virtual thread vs. one actor), `JmhMain` (runs them, to `results/7-jmh-summary.csv`) |
| `live-map` | The Pekko simulation without end, on a map of Brussels in the browser (Pekko HTTP, Pekko Streams, Leaflet): `LiveCity` (the guardian: the stations, new trips every tick, switches between uniform and rush hour, stations behind a crash switch, the latest state), `LiveMain` (the web server: the page, the stations as JSON, a WebSocket with the state 4 times a second, buttons for the scenario, a click to crash a station) |

## Libraries and tools

Everything outside the JDK that the project uses; the versions are set in the root `pom.xml`.

| Library or tool | Version | Used in | What for |
|---|---|---|---|
| [Apache Pekko](https://pekko.apache.org/) Actor Typed | 1.6.0 | `sim-pekko`, `benchmarks`, `microbenchmarks`, `live-map` | the actors: stations, cyclists, the city, supervision |
| Apache Pekko Persistence Typed | 1.6.0 | `sim-pekko`, `benchmarks` | `PersistentStationActor`: event sourcing |
| Apache Pekko Stream Typed | 1.6.0 | `live-map` | the stream of states to the browser |
| [Apache Pekko HTTP](https://pekko.apache.org/docs/pekko-http/current/) | 1.4.2 | `live-map` | the web server and the WebSocket |
| [Logback](https://logback.qos.ch/) | 1.5.18 | `sim-pekko`, `sim-vthreads`, `live-map` | logging (Pekko logs through SLF4J) |
| [JUnit 5](https://junit.org/) | 5.11.4 | every module | the tests |
| Pekko Actor TestKit Typed, Persistence TestKit | 1.6.0 | tests, `benchmarks` | testing actors; an in-memory journal and snapshot store |
| [JMH](https://github.com/openjdk/jmh) | 1.37 | `microbenchmarks` | the cost of one operation, measured properly |
| [PMD](https://pmd.github.io/) | 7.30.0 | root `pom.xml` | code complexity (`pmd-complexity.xml`) |
| [Leaflet](https://leafletjs.com/) | 1.9.4 | `live-map` (in the page, from unpkg.com) | the map in the browser |
| [OpenStreetMap](https://www.openstreetmap.org/) | | `live-map` (in the page) | the map tiles |
| [stations-villo-bruxelles-rbc](https://opendata.brussels.be/explore/dataset/stations-villo-bruxelles-rbc/) | | `domain` | the 338 Villo stations (CC BY 4.0) |

Maven plugins: `exec-maven-plugin` (runs the main classes), `maven-shade-plugin` (the JMH jar),
`maven-pmd-plugin`, and the standard compiler and surefire plugins.

## Scenarios

Each scenario tests one hypothesis about Pekko actors vs. virtual threads.

| # | Scenario | Hypothesis |
|---|----------|------------|
| H1 | **Uniform load**: trips spread evenly over time and over all stations | Throughput is comparable; virtual threads may be slightly faster, because an uncontended lock is cheaper than a message |
| H2 | **Rush hour**: most trips head for a few central stations at the same time | Under heavy contention actors hold up as well as or better than locks, because waiting threads must be parked and woken |
| H2 | **Contention sweep**: the same throughput test with 0%, 20%, 40%, 60%, 80%, 90%, 95% and 100% of returns sent to the 3 central stations, and again to just 1 | The gap between the two models changes as contention grows; if actors win anywhere, it is at the high end |
| H3 | **Scaling**: 10.000 to 1.000.000 cyclists riding at the same moment | Actors use less memory: a riding cyclist is a scheduled message, not a sleeping thread with a stack |
| H4 | **Truck transfers**: moving bikes between two stations at once | Two-station operations are easier to make deadlock-free with actors, but harder to make atomic (see below) |
| H5 | **Fault injection**: a station that crashes now and then | Recovering from a crash takes less code with Pekko supervision |

**H4 in more detail.** A rebalancing truck takes bikes from a full station A and docks them at
an empty station B. "Atomic" means the transfer happens all at once: nobody can ever see a
moment where the bikes have left A but not yet arrived at B, and it can never half-succeed.

- *Virtual threads:* the truck locks A, then B, moves the bikes and unlocks both. While it holds
  both locks nobody else can look at either station, so the transfer is atomic. The danger is
  the order: if one truck goes A→B (holds A, waits for B) while another goes B→A (holds B,
  waits for A), both wait forever: a **deadlock**. The fix is a rule every truck must follow,
  such as always locking the station with the lower id first.
- *Actors:* there is no way to lock two actors at once. Each station only handles its own
  messages, so a transfer becomes two separate steps: ask A for the bikes, then ask B to dock
  them. Nobody ever waits while holding something, so a deadlock cannot happen. But the transfer
  is **not atomic**: between the two steps the bikes are on the truck, so anyone counting all
  bikes in the city sees too few. And B may have filled up in the meantime, so the truck needs
  an extra step to bring the leftover bikes back to A (a compensating action).

**H5 in more detail.** Station S01 crashes on every 100th rent or return; 1.000 cyclists each
do 100 trips. Three ways to handle it per model:

| Virtual threads | Pekko |
|---|---|
| `vthreads-uncaught`: nobody catches the exception, so it ends the cyclist's thread | `pekko-stop`: no supervision, so the station actor is stopped after its first crash (Pekko's default) |
| `vthreads-retry`: a try/catch around every station call, then retry | `pekko-restart`: the supervisor restarts the station; its bike count starts over |
| `vthreads-durable`: the station logs every change and rebuilds from that log after a crash | `pekko-persistent`: event sourcing with Pekko Persistence; a restart replays the stored events |

- *Where the crash sits:* with virtual threads it comes after the change, like a bug between
  `bikes--` and the answer, and the caller gets an exception at once. With Pekko it comes in
  front of the actor. Halfway would make no difference there: a stopped station is gone, a
  restart forgets everything, and a persistent station never stored the half-done change.
- *What the caller knows:* a method call that throws is a certain failure. An actor that crashes
  just doesn't answer, so a Pekko cyclist waits 50 ms (a choice; normal answers take
  microseconds), then retries, and with a slow but healthy station it may do a request twice.
- *Counting:* every variant counts the bikes after the run. Retries that repeated a change
  cancel out in that total (one bike too many taken, one too many docked), so `vthreads-retry`
  counts them separately as "done twice". For `pekko-persistent` they can't be told apart from
  lost answers.
- *Caveats:* both logs live in memory: `vthreads-durable` appends to a plain list, Pekko sends
  every event through its journal actor, so their speed difference says more about the log than
  about the model. The fault is friendly (a thrown exception in a running JVM, no lost process
  or disk), and every variant runs once, without warm-up.

H1 and H2 use the two workloads in `Scenario` / `TripSchedule` (domain module):

- `UNIFORM`: departures evenly over the departure time window; random origins and destinations.
- `RUSH_HOUR`: departures peak in the middle of the departure time window (triangular distribution); 80% of trips
  head for the 3 stations nearest the city centre.

The departure time window is the stretch of simulated time in which trips can start (e.g. a
3-hour morning). The run itself ends a little later, when the last cyclist has docked.

Both are generated up front from a seed, so the two simulations replay exactly the same trips.

## Results

From one full set of runs on a 16-core laptop with JDK 27, on the 338 real Villo stations. Every number below comes from the CSV
files in `results/`, numbered per run; the charts in `results/charts/` are drawn from them
(`-Dexec.args=charts`). Your numbers will differ, the proportions should not.

| # | Hypothesis | Result |
|---|---|---|
| H1 | Uniform load: comparable throughput | **Wrong.** Virtual threads do about 4 times more |
| H2 | Under contention actors hold up as well or better | **Wrong.** Virtual threads stay 3 to 7 times faster |
| H3 | Actors use less memory | **Wrong.** Virtual threads use about 13% less, and start 12 times faster |
| H4 | Actors: no deadlock, but not atomic | **Right** |
| H5 | Recovery takes less code with supervision | **Half right.** Less code, but not a correct state |

**H1 and H2: throughput.** 1.000 workers doing rent + return back to back, median of 5 runs:

| Scenario | Pekko ops/s | p99 | Virtual threads ops/s | p99 |
|---|---|---|---|---|
| Uniform load | 8.055.606 | 1.302 µs | 32.877.541 | 0,4 µs |
| Rush hour | 9.010.982 | 857 µs | 26.655.649 | 2,3 µs |

![Throughput](results/charts/2-throughput.svg)

The contention sweep sends more and more returns to 3, then 1 hot-spot station. With 3 hot spots
the gap shrinks from 5,0x (0% of returns there) to 3,2x (100%): contention does hurt the virtual
threads more. With 1 hot spot it grows again, to 6,8x: half of all operations then go through one
actor, and one actor runs on one thread at a time.

![Contention sweep](results/charts/3-sweep-ratio.svg)

JMH shows why (`results/7-jmh-summary.csv`): one rent + return under a lock costs about 60 ns; as
a message round trip between two actors about 3,8 µs, and that allocates about 580 bytes. A
blocking `ask` from outside the actor system costs 20 to 40 µs.

**H3: memory.** A million cyclists riding at once, extra heap per cyclist: Pekko 1.439 bytes,
virtual threads 1.255 bytes. A parked virtual thread keeps only the stack frames it uses.
Starting them differs more: a million actors in 4,0 s, a million virtual threads in 0,34 s. JMH:
5 µs and 4,6 KB to spawn an actor and let it stop, 0,7 µs and 310 bytes to start a virtual
thread and let it finish.

![Memory per riding cyclist](results/charts/4-scaling-memory.svg)

**H4: truck transfers.** 50 trucks, 10.000 transfers between 10 stations:

| Variant | Completed | Bikes moved | Notes |
|---|---|---|---|
| `vthreads-naive` | 14 | 70 | deadlock: all 50 trucks stuck |
| `vthreads-ordered` | 10.000 | 33.550 | lock order by station id; the auditor never off |
| `vthreads-trylock` | 10.000 | 31.435 | 3.984 retries; the auditor never off |
| `pekko-two-step` | 10.000 | 20.100 | no deadlock; 116 of 5.433 audits off, by up to 90 bikes; 69 loads brought back |

**H5: a crashing station.** 100.000 trips, station S01 crashes on every 100th operation:

| Variant | Trips completed | Done twice | Bikes missing | Time |
|---|---|---|---|---|
| `vthreads-uncaught` | 91.227 (183 cyclists dead) | 0 | 78 | 140 ms |
| `vthreads-retry` | 100.000 | 202 | 14 extra | 67 ms |
| `vthreads-durable` | 100.000 | 0 | 0 | 87 ms |
| `pekko-stop` | 90.116 (S01 gone, 9.884 given up) | 0 | 0 | 472 ms |
| `pekko-restart` | 100.000 | 0 | 194 | 288 ms |
| `pekko-persistent` | 99.813 | can't tell | 568 | 1.859 ms |

Supervision makes recovery one line, and the rest of the system never notices the crash. But a
restarted actor starts from scratch: correct state after a crash needs event sourcing, and that
works the same without actors (`vthreads-durable`, about 20 lines). The real difference is what
the caller knows: an exception is a certain failure, a missing answer is a guess with a timeout,
and a retry after that guess can do a request twice. That is also why `pekko-persistent` is off:
storing every event made the station slow enough for some answers to miss the 50 ms timeout.

**The simulation itself** gives the same outcome in both models (5.994 for both of 6.500 trips
completed at uniform load, 4.456 and 4.479 at rush hour); the lines of empty stations lie on top
of each other:

![Empty stations](results/charts/1-empty-stations.svg)

**A side result: which lock.** JMH, on platform threads, found `ReentrantLock` 4 times faster than
`synchronized` under contention. In `LockedStation`, with virtual threads, it was the other way
around: 25 to 50% less throughput in the contention sweep, and a p99 of about 1,8 ms instead of
2 µs. A microbenchmark says what it measured, nothing more. (Why: see `LockedStation`.)

**Code complexity.** The same simulation, the same rules, measured with PMD
(`pmd-complexity.xml`); `PersistentStationActor` is left out, it has no counterpart in
`sim-vthreads`. Lines: code without comments and blank lines. Cognitive complexity: how hard
the code is to follow, +1 per branch or loop and more when nested, summed over all methods.

| Part | Pekko | Lines | Virtual threads | Lines |
|---|---|---|---|---|
| Station | `StationActor` | 71 | `LockedStation` | 20 |
| One trip | `CyclistActor` | 110 | `Cyclist` | 56 |
| Running the city | `SimulationActor`, `PekkoSimulation`, `SnapshotCollector` | 191 | `VirtualThreadSimulation` | 101 |
| `Main` | | 20 | | 18 |
| **Total** | | **392** | | **195** |

| | Pekko | Virtual threads |
|---|---|---|
| Methods | 33 | 13 |
| Cognitive complexity, total | 20 | 22 |
| Cognitive complexity, highest of one method | 7 | 10 |
| Message types | 15 | 0 |

The actor version is twice the code for the same logic: the decisions (total cognitive
complexity) are about the same, but spread over 2,5 times as many methods, plus 15 message
types. Per method the actors look simpler; the complexity is still there, between the methods:
which message comes next, and what the actor has to remember until then. (PMD's statement
count and cyclomatic complexity skip lambdas, where much of the Pekko code lives, so those two
are left out.)

**Conclusion.** On one machine, virtual threads are faster, smaller, quicker to start and easier
to read: a cyclist is one method from top to bottom instead of three message handlers. Actors
make some things impossible (deadlocks, sharing state by accident) and make supervision and
event sourcing easy to add, at the cost of a message per operation and a timeout on every
request. Not tested here, and where actors should shine: a system spread over several machines
(Pekko Cluster).

## Requirements

- JDK 25 or newer (the code is compiled for Java 25; JDK 24 stopped `synchronized` from pinning virtual threads)
- Maven 3.9+

## Build and test

```bash
mvn clean install
```

## Run

```bash
mvn install -DskipTests                                   # once, so sim-pekko finds domain
mvn -q -pl sim-pekko exec:java "-Dexec.args=RUSH_HOUR"    # rush hour (the default)
mvn -q -pl sim-pekko exec:java "-Dexec.args=UNIFORM"
mvn -q -pl sim-vthreads exec:java "-Dexec.args=RUSH_HOUR" # rush hour, with virtual threads
mvn -q -pl sim-vthreads exec:java "-Dexec.args=UNIFORM"
mvn -q -pl benchmarks exec:java "-Dexec.args=simulation"  # both simulations, timed, CSV files in results/
mvn -q -pl benchmarks exec:java "-Dexec.args=throughput"  # throughput benchmark (H1, H2), CSV files in results/
mvn -q -pl benchmarks exec:java "-Dexec.args=sweep"       # contention sweep (H2): 0-100% of returns to 3 or 1 hot spots
mvn -q -pl benchmarks exec:java "-Dexec.args=scaling"     # scaling (H3): memory per riding cyclist
mvn -q -pl benchmarks exec:java "-Dexec.args=transfers"   # truck transfers (H4): two locks vs. a two-step Pekko truck
mvn -q -pl benchmarks exec:java "-Dexec.args=faults"      # fault injection (H5): a station that crashes now and then
mvn -q -pl benchmarks exec:java "-Dexec.args=charts"      # SVG charts in results/charts/, from the CSV files above
mvn -q -pl sim-pekko,sim-vthreads pmd:pmd                 # code complexity, to target/pmd.xml in each module
java --sun-misc-unsafe-memory-access=allow -jar microbenchmarks/target/microbenchmarks.jar        # JMH (after mvn install): the cost of one operation
java --sun-misc-unsafe-memory-access=allow -jar microbenchmarks/target/microbenchmarks.jar quick  # the same, shorter: a check that it works
mvn -q -pl live-map exec:java                             # the live map: open http://localhost:8080
mvn -q -pl live-map exec:java "-Dexec.args=RUSH_HOUR"     # the same, starting with rush hour
```

While it runs, each version logs a progress line every 10 simulated minutes (about once a second),
starting with `pekko-sim` or `vthreads-sim`:

```
12:00:08 pekko-sim 1h20m | started 2.544/6.500, riding 1.508, finished 1.036 | empty 91, full 13
```

Default run: 338 stations, 6.500 trips over a 3-hour morning, 600x faster than real time,
so one run takes about 25-45 seconds. (6.500: as many trips per dock as 2.000 trips in the
earlier generated city of 100 stations.) Run `mvn install` again after changing `domain`:
`-pl sim-pekko` uses the installed copy, not the source.

The city is the 338 open Villo stations from
[stations-villo-bruxelles-rbc](https://opendata.brussels.be/explore/dataset/stations-villo-bruxelles-rbc/)
(JCDecaux, opendata.brussels, CC BY 4.0, downloaded on 9 December 2026). The dataset has no bike
counts: each station starts with a random number of bikes, the same for every run.
