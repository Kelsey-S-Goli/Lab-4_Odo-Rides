import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.LongAdder;

/**
 * The running tallies for one settlement, written by many worker threads at once.
 *
 * <p>Each field uses the concurrency tool that fits how it is used, so workers never
 * take a shared lock and never serialise:
 * <ul>
 *   <li>earnings: {@link ConcurrentHashMap#merge}, an atomic read-modify-write per driver;</li>
 *   <li>pool fares: {@link LongAdder}, a contended counter that is read once at the end;</li>
 *   <li>pool notes: a concurrent set, whose {@code add} is an atomic add-if-absent;</li>
 *   <li>trip ids: {@link ConcurrentHashMap#putIfAbsent}, an atomic "first one wins" claim,
 *       so a trip that appears twice is caught even when both copies are read at once.</li>
 * </ul>
 * A Ledger lives for one settlement only. Finished results leave it as an immutable
 * {@link SettlementReport}.
 */
final class Ledger {

    /** How many duplicates to name in the failure message. All of them are counted. */
    static final int DUPLICATES_SHOWN = 10;

    private final Map<String, Long> earnings = new ConcurrentHashMap<>();
    private final LongAdder poolFares = new LongAdder();
    private final Set<String> poolNotes = ConcurrentHashMap.newKeySet();
    private final Map<String, Path> firstSeenIn = new ConcurrentHashMap<>();
    private final Queue<String> duplicates = new ConcurrentLinkedQueue<>();

    /**
     * Thread-safe. Adds one trip, read from {@code source}, to the tallies.
     * A trip id that has already been recorded is not paid again; it is noted as a
     * duplicate and {@link #snapshot()} will refuse to produce a report.
     */
    void record(Path source, Trip trip) {
        Path earlier = firstSeenIn.putIfAbsent(trip.tripId(), source);
        if (earlier != null) {
            duplicates.add(trip.tripId() + " (in " + earlier.getFileName() + " and " + source.getFileName() + ")");
            return;
        }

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
     *
     * @throws SettlementException if any trip id appeared more than once: paying the day
     *         would double-pay those trips, and dropping them silently would hide a data
     *         problem that someone has to look at.
     */
    SettlementReport snapshot() {
        if (!duplicates.isEmpty()) {
            List<String> sorted = duplicates.stream().sorted().toList();
            List<String> shown = sorted.subList(0, Math.min(DUPLICATES_SHOWN, sorted.size()));
            throw new SettlementException(sorted.size() + " duplicate trip id(s), refusing to settle: "
                    + String.join(", ", shown) + (sorted.size() > shown.size() ? ", ..." : ""));
        }
        return SettlementReport.of(earnings, poolFares.sum(), poolNotes.size());
    }
}
