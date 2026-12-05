package be.villo.domain;

import java.time.Duration;

/**
 * How many stations were empty or full at one simulated moment.
 * Empty and full stations are what hurt Villo! users, so this is the key domain metric.
 *
 * simTime: the simulated moment, measured from the start of the run.
 * stations: how many stations were counted, so "3 empty" can be read as "3 of 100".
 */
public record StationSnapshot(Duration simTime, int stations, int emptyStations, int fullStations) {
}
