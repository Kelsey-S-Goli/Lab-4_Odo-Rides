/**
 * Odo's settlement rules: how much of each kind of trip the driver keeps.
 * The rules live here, in one place, rather than spread through the reading code.
 */
final class Tariff {

    static final int STANDARD_DRIVER_PERCENT = 80;
    static final int POOL_DRIVER_PERCENT = 70;

    private Tariff() { }

    /**
     * Driver's share of one trip, in whole pesewas, truncated per trip
     * ({@code fare * percent / 100}). That truncation is the job's reported behaviour
     * and the expected answer is computed the same way, so it is kept exactly.
     */
    static long driverShare(Trip trip) {
        // Exhaustive pattern switch, deliberately no default: a new Trip kind must get a
        // rule here before the code compiles.
        return switch (trip) {
            case Trip.Standard s -> percentOf(s.fare(), STANDARD_DRIVER_PERCENT);
            case Trip.Pool p     -> percentOf(p.fare(), POOL_DRIVER_PERCENT);
        };
    }

    /** The settlement note the pool report keeps for each pool trip. */
    static String poolNote(Trip.Pool p) {
        return "Pool trip " + p.tripId() + " for " + p.driver() + ": fare " + p.fare()
                + ", driver share " + POOL_DRIVER_PERCENT + "%";
    }

    private static long percentOf(long fare, int percent) {
        return Math.multiplyExact(fare, percent) / 100;
    }
}
