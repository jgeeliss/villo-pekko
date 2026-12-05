package be.villo.domain;

/**
 * The two workloads the simulations are compared on.
 */
public enum Scenario {

    /** Departures spread evenly over time; origins and destinations spread evenly over stations (H1). */
    UNIFORM,

    /** Departures peak in the middle of the departure time window, and most trips head for a few central stations (H2). */
    RUSH_HOUR
}
