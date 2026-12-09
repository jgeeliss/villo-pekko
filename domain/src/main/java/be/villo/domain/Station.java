package be.villo.domain;

/**
 * A Villo! station: the shared business rules for renting and returning bikes.
 *
 * Deliberately NOT thread-safe. Each simulation must protect it in its own way:
 *   Pekko: only one actor owns a Station, and an actor handles one message at a time.
 *   Virtual threads: callers must lock around every access.
 * That difference is exactly what I want to compare.
 */
public final class Station {

    private final String id;
    private final String name;
    private final double latitude;
    private final double longitude;
    private final int capacity;
    private int bikes;

    public Station(String id, String name, double latitude, double longitude, int capacity, int bikes) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        if (bikes < 0 || bikes > capacity) {
            throw new IllegalArgumentException("number of bikes must be between 0 and capacity");
        }
        this.id = id;
        this.name = name;
        this.latitude = latitude;
        this.longitude = longitude;
        this.capacity = capacity;
        this.bikes = bikes;
    }

    /** @return true if a bike was taken, false if the station is empty. */
    public boolean tryRent() {
        if (bikes == 0) {
            return false;
        }
        bikes--;
        return true;
    }

    /** @return true if the bike was docked, false if the station is full. */
    public boolean tryReturn() {
        if (bikes == capacity) {
            return false;
        }
        bikes++;
        return true;
    }

    /**
     * A rebalancing truck loads bikes: takes as many as it wants, but no more than there are.
     * Returns how many it took (0 if the station is empty).
     */
    public int takeUpTo(int wanted) {
        if (wanted < 0) {
            throw new IllegalArgumentException("wanted must not be negative");
        }
        int taken = Math.min(wanted, bikes);
        bikes -= taken;
        return taken;
    }

    /**
     * A rebalancing truck unloads bikes: docks as many as it offers, but no more than there are
     * free docks. Returns how many it docked; the rest stays on the truck.
     */
    public int dockUpTo(int offered) {
        if (offered < 0) {
            throw new IllegalArgumentException("offered must not be negative");
        }
        int docked = Math.min(offered, capacity - bikes);
        bikes += docked;
        return docked;
    }

    public String id() { return id; }
    public String name() { return name; }
    public GeoPoint location() { return new GeoPoint(latitude, longitude); }
    public int capacity() { return capacity; }
    public int bikes() { return bikes; }

    @Override
    public String toString() {
        return "%s (%s) %d/%d bikes".formatted(name, id, bikes, capacity);
    }
}
