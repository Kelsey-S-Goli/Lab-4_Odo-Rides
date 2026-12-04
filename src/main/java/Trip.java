/**
 * One trip from a log line. The set of trip kinds is <b>closed</b>: {@code sealed}
 * means only the records listed in {@code permits} can be a {@code Trip}.
 *
 * <p>Every place that needs to treat kinds differently does so with an exhaustive
 * {@code switch} over {@code Trip} and <b>no {@code default} branch</b>. Adding a kind
 * (for example {@code Delivery}) to {@code permits} therefore makes every one of those
 * switches stop compiling until it says what the new kind does. See
 * {@link Tariff#driverShare}, {@link Ledger#record} and {@link TripParser#parse}.
 *
 * <p>Records are immutable value objects: safe to hand between threads without locks.
 */
public sealed interface Trip permits Trip.Standard, Trip.Pool {

    String driver();
    String tripId();
    /** Fare paid by the rider(s), in pesewas. */
    long fare();

    /** A standard ride: one rider. */
    record Standard(String driver, String tripId, long fare) implements Trip {
        public Standard { Trip.validate(driver, tripId, fare); }
    }

    /** A pool ride: the fare is split between riders and the driver keeps a smaller share. */
    record Pool(String driver, String tripId, long fare) implements Trip {
        public Pool { Trip.validate(driver, tripId, fare); }
    }

    private static void validate(String driver, String tripId, long fare) {
        if (driver == null || driver.isBlank()) throw new IllegalArgumentException("missing driver");
        if (tripId == null || tripId.isBlank()) throw new IllegalArgumentException("missing trip id");
        if (fare < 0) throw new IllegalArgumentException("negative fare " + fare);
    }
}
