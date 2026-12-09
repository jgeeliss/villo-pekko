# Villo! bike-sharing simulation

Compares two concurrency models on the same simulation:
Apache Pekko actors vs. Java virtual threads.

## Modules

| Module      | Contents |
|-------------|----------|
| `domain`    | Shared rules, no concurrency, no frameworks: `Station`, `GeoPoint`, `CityMap` (distances, ride time, re-routing), `Trip`, `TripOutcome`, `TimeScale`; workload: `CityGenerator`, `Scenario`, `TripSchedule`; results: `StationSnapshot`, `SimulationStats`, `SimulationResult`; `SimulationConfig` (all parameters of one run); `Numbers` (how numbers are printed: 1.000.000) |
| `sim-pekko` | The simulation with Pekko Typed actors: `SimulationActor` (clock + statistics), `StationActor` (owns one station), `CyclistActor` (one trip), `SnapshotCollector` (counts empty/full stations each tick); `PekkoSimulation` (runs one simulation and returns the result) and `Main` |
| `sim-vthreads` | The same simulation with Java virtual threads: `LockedStation` (a station behind a lock), `Cyclist` (one trip on its own virtual thread); `VirtualThreadSimulation` (runs one simulation and returns the result) and `Main` |
| `benchmarks` | Measurements of both simulations: `BenchmarkMain` (picks the benchmark; throughput: rent and return operations per second, Pekko vs. virtual threads), `ThroughputRun` (one throughput run of one model), `ThroughputWorker` (the Pekko worker actor), `Latencies` (p50 and p99 per operation), `SimulationBenchmark` (both simulations, timed, to `results/1-simulation-*.csv`), `ContentionSweep` (H2: more and more returns to 3 or 1 hot spots), `Scaling` (H3: heap per riding cyclist), `TransferDemo` (H4: trucks moving bikes between two stations, to `results/5-transfer-demo.csv`), `FaultDemo` (H5: a station that crashes now and then, to `results/6-fault-demo.csv`), `Charts` (SVG charts from the CSV files, to `results/charts/`), `Csv` (writes the CSV files) |
| `microbenchmarks` | JMH: the cost of one operation in isolation. `RentBenchmark` (one rent + return on one shared station: no lock, `synchronized`, a Pekko client actor, a blocking Pekko `ask`; at 1, 4 and 16 threads), `StartBenchmark` (starting one virtual thread vs. one actor), `JmhMain` (runs them, to `results/7-jmh-summary.csv`) |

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

From runs on one 16-core laptop, JDK 27; every number below is in the CSV files in `results/`,
numbered per run. Your numbers will differ, the proportions should not.

| # | Hypothesis | Result |
|---|---|---|
| H1 | Uniform load: comparable throughput | **Wrong.** Virtual threads do about 5 times more |
| H2 | Under contention actors hold up as well or better | **Wrong.** Virtual threads stay 3 to 7 times faster |
| H3 | Actors use less memory | **Wrong.** About the same, slightly in favour of virtual threads |
| H4 | Actors: no deadlock, but not atomic | **Right** |
| H5 | Recovery takes less code with supervision | **Half right.** Less code, but not a correct state |

**H1 and H2: throughput.** 1.000 workers doing rent + return back to back, median of 5 runs:

| Scenario | Pekko ops/s | p99 | Virtual threads ops/s | p99 |
|---|---|---|---|---|
| Uniform load | 6.116.610 | 959 µs | 31.611.807 | 0,4 µs |
| Rush hour | 6.901.206 | 1.132 µs | 23.565.897 | 2,3 µs |

The contention sweep: with 3 hot spots the gap shrinks from 6,3x (0% of returns there) to 3,3x
(100%), so contention does hurt the virtual threads more. But with 1 hot spot it grows again to
7,0x: half of all operations then go through one actor, and one actor runs on one thread at a
time. JMH shows why (`results/7-jmh-summary.csv`): one rent + return under a lock costs about
35 ns; as a message round trip between two actors about 5 µs, and it allocates about 580 bytes.
A blocking `ask` from outside the actor system costs 25 to 90 µs.

**H3: memory.** A million cyclists riding at once, extra heap per cyclist: Pekko 1.434 bytes,
virtual threads 1.291 bytes. A parked virtual thread keeps only the frames it uses. Starting them
differs more: a million actors in 2,7 s, a million virtual threads in 0,5 s; JMH: 3 µs and 4,2 KB
per actor, 0,3 µs and 320 bytes per virtual thread.

**H4: truck transfers.** 50 trucks, 10.000 transfers between 10 stations:

| Variant | Completed | Bikes moved | Notes |
|---|---|---|---|
| `vthreads-naive` | 5 | 25 | deadlock: all 50 trucks stuck |
| `vthreads-ordered` | 10.000 | 33.565 | lock order by station id; the auditor never off |
| `vthreads-trylock` | 10.000 | 30.625 | 4.821 retries; the auditor never off |
| `pekko-two-step` | 10.000 | 20.930 | no deadlock; 148 of 7.855 audits off, by up to 100 bikes; 117 loads brought back |

**H5: a crashing station.** 100.000 trips, station S01 crashes on every 100th operation:

| Variant | Trips completed | Done twice | Bikes missing | Time |
|---|---|---|---|---|
| `vthreads-uncaught` | 91.577 (183 cyclists dead) | 0 | 91 | 167 ms |
| `vthreads-retry` | 100.000 | 202 | 4 | 96 ms |
| `vthreads-durable` | 100.000 | 0 | 0 | 114 ms |
| `pekko-stop` | 90.115 (S01 gone, 9.885 given up) | 0 | 0 | 507 ms |
| `pekko-restart` | 100.000 | 0 | 200 | 455 ms |
| `pekko-persistent` | 99.801 | can't tell | 54 | 1.764 ms |

Supervision makes recovery one line, and the rest of the system never notices the crash. But a
restarted actor starts from scratch: correct state after a crash needs event sourcing, and that
works the same without actors (`vthreads-durable`, about 20 lines). The real difference is what
the caller knows: an exception is a certain failure, a missing answer is a guess with a timeout,
and a retry after that guess can do a request twice.

**A side result: which lock.** JMH, on platform threads, found `ReentrantLock` 4 times faster than
`synchronized` under contention. In `LockedStation`, with virtual threads, it was the other way
around: 25 to 50% less throughput in the contention sweep, and a p99 of about 1,8 ms instead of
2 µs. A microbenchmark says what it measured, nothing more. (Why: see `LockedStation`.)

**Conclusion.** On one machine, virtual threads are faster, about as small, quicker to start and
easier to read: a cyclist is one method from top to bottom instead of three message handlers.
Actors make some things impossible (deadlocks, sharing state by accident) and make supervision
and event sourcing easy to add, at the cost of a message per operation and timeouts on every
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
mvn install -DskipTests                                  # once, so sim-pekko finds domain
mvn -q -pl sim-pekko exec:java                           # rush hour (the default)
mvn -q -pl sim-pekko exec:java "-Dexec.args=UNIFORM"
mvn -q -pl sim-vthreads exec:java                        # the same, with virtual threads
mvn -q -pl sim-vthreads exec:java "-Dexec.args=UNIFORM"
mvn -q -pl benchmarks exec:java "-Dexec.args=simulation" # both simulations, timed, CSV files in results/
mvn -q -pl benchmarks exec:java                          # throughput benchmark (H1, H2), CSV files in results/
mvn -q -pl benchmarks exec:java "-Dexec.args=throughput" # the same: the argument picks the benchmark
mvn -q -pl benchmarks exec:java "-Dexec.args=sweep"      # contention sweep (H2): 0-100% of returns to 3 or 1 hot spots
mvn -q -pl benchmarks exec:java "-Dexec.args=scaling"    # scaling (H3): memory per riding cyclist
mvn -q -pl benchmarks exec:java "-Dexec.args=transfers"  # truck transfers (H4): two locks vs. a two-step Pekko truck
mvn -q -pl benchmarks exec:java "-Dexec.args=faults"     # fault injection (H5): a station that crashes now and then
mvn -q -pl benchmarks exec:java "-Dexec.args=charts"     # SVG charts in results/charts/, from the CSV files above
java --sun-misc-unsafe-memory-access=allow -jar microbenchmarks/target/microbenchmarks.jar        # JMH (after mvn install): the cost of one operation
java --sun-misc-unsafe-memory-access=allow -jar microbenchmarks/target/microbenchmarks.jar quick  # the same, shorter: a check that it works
```

While it runs, each version logs a progress line every 10 simulated minutes (about once a second),
starting with `pekko-sim` or `vthreads-sim`:

```
12:00:08 pekko-sim 1h20m | started 869/2.000, riding 210, finished 659 | empty 10, full 1
```

Default run: 100 stations, 2.000 trips over a 3-hour morning, 600x faster than real time,
so one run takes about 20-35 seconds. Run `mvn install` again after changing `domain`:
`-pl sim-pekko` uses the installed copy, not the source.
