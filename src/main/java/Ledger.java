import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * The running tallies for one settlement, written by many worker threads at once.
 *
 * <p>Each field uses the concurrency tool that fits how it is used, so workers never
 * take a shared lock and never serialise:
 * <ul>
 *   <li>earnings: {@link ConcurrentHashMap#merge}, an atomic read-modify-write per driver;</li>
 *   <li>pool fares: {@link LongAdder}, a contended counter that is read once at the end;</li>
 *   <li>pool notes: a concurrent set, whose {@code add} is an atomic add-if-absent.</li>
 * </ul>
 * A Ledger lives for one settlement only. Finished results leave it as an immutable
 * {@link SettlementReport}.
 */
final class Ledger {

    private final Map<String, Long> earnings = new ConcurrentHashMap<>();
    private final LongAdder poolFares = new LongAdder();
    private final Set<String> poolNotes = ConcurrentHashMap.newKeySet();

    /** Thread-safe. Adds one trip to the tallies. */
    void record(Trip trip) {
        // addExact: an overflow fails loudly instead of wrapping to a wrong payout.
        earnings.merge(trip.driver(), Tariff.driverShare(trip), Math::addExact);

        // What each kind adds to the reports beyond earnings. Exhaustive, no default:
        // a new kind has to decide what it reports before the code compiles.
        switch (trip) {
            case Trip.Standard s -> { /* standard rides only count towards earnings */ }
            case Trip.Pool p -> {
                poolFares.add(p.fare());
                poolNotes.add(Tariff.poolNote(p));
            }
        }
    }

    /**
     * Immutable copy of the tallies. Call it only after every worker has finished.
     * {@code Future.get()} on each task provides the happens-before edge that makes their writes visible.
     */
    SettlementReport snapshot() {
        return SettlementReport.of(earnings, poolFares.sum(), poolNotes.size());
    }
}
