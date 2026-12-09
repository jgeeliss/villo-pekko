# Villo! bike-sharing simulation

Compares two concurrency models on the same simulation:
Apache Pekko actors vs. Java virtual threads.

## Modules

| Module      | Contents |
|-------------|----------|
| `domain`    | Shared rules, no concurrency, no frameworks: `Station`, `GeoPoint`, `CityMap` (distances, ride time, re-routing), `Trip`, `TripOutcome`, `TimeScale`; workload: `CityGenerator`, `Scenario`, `TripSchedule`; results: `StationSnapshot`, `SimulationStats`, `SimulationResult`; `SimulationConfig` (all parameters of one run); `Numbers` (how numbers are printed: 1.000.000) |
| `sim-pekko` | The simulation with Pekko Typed actors: `SimulationActor` (clock + statistics), `StationActor` (owns one station), `CyclistActor` (one trip), `SnapshotCollector` (counts empty/full stations each tick); `PekkoSimulation` (runs one simulation and returns the result) and `Main` |
| `sim-vthreads` | The same simulation with Java virtual threads (in progress): `LockedStation` (a station behind a lock), `Cyclist` (one trip on its own virtual thread); `VirtualThreadSimulation` (runs one simulation and returns the result) and `Main` |
| `benchmarks` | Measurements of both simulations (in progress): `BenchmarkMain` (picks the benchmark; throughput: rent and return operations per second, Pekko vs. virtual threads), `ThroughputRun` (one throughput run of one model), `ThroughputWorker` (the Pekko worker actor), `Latencies` (p50 and p99 per operation), `SimulationBenchmark` (both simulations, timed, to `results/simulation-*.csv`), `ContentionSweep` (H2: more and more returns to 3 or 1 hot spots), `Scaling` (H3: heap per riding cyclist), `TransferDemo` (H4: trucks moving bikes between two stations, to `results/transfer-demo.csv`), `FaultDemo` (H5: a station that crashes now and then, to `results/fault-demo.csv`), `Csv` (writes the CSV files) |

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

H1 and H2 use the two workloads in `Scenario` / `TripSchedule` (domain module):

- `UNIFORM`: departures evenly over the departure time window; random origins and destinations.
- `RUSH_HOUR`: departures peak in the middle of the departure time window (triangular distribution); 80% of trips
  head for the 3 stations nearest the city centre.

The departure time window is the stretch of simulated time in which trips can start (e.g. a
3-hour morning). The run itself ends a little later, when the last cyclist has docked.

Both are generated up front from a seed, so the two simulations replay exactly the same trips.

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
mvn -q -pl benchmarks exec:java                          # throughput benchmark (H1, H2), CSV files in results/
mvn -q -pl benchmarks exec:java "-Dexec.args=throughput" # the same: the argument picks the benchmark
mvn -q -pl benchmarks exec:java "-Dexec.args=simulation" # both simulations, timed, CSV files in results/
mvn -q -pl benchmarks exec:java "-Dexec.args=sweep"      # contention sweep (H2): 0-100% of returns to 3 or 1 hot spots
mvn -q -pl benchmarks exec:java "-Dexec.args=scaling"    # scaling (H3): memory per riding cyclist
mvn -q -pl benchmarks exec:java "-Dexec.args=transfers"  # truck transfers (H4): two locks vs. a two-step Pekko truck
mvn -q -pl benchmarks exec:java "-Dexec.args=faults"     # fault injection (H5): a station that crashes now and then
```

While it runs, each version logs a progress line every 10 simulated minutes (about once a second),
starting with `pekko-sim` or `vthreads-sim`:

```
12:00:08 pekko-sim 1h20m | started 869/2.000, riding 210, finished 659 | empty 10, full 1
```

Default run: 100 stations, 2.000 trips over a 3-hour morning, 600x faster than real time,
so one run takes about 20-35 seconds. Run `mvn install` again after changing `domain`:
`-pl sim-pekko` uses the installed copy, not the source.
