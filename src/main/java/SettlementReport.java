import java.io.PrintStream;
import java.util.Collections;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * The finished result of one settlement. Deeply immutable: the compact constructor
 * takes a sorted, unmodifiable copy of the earnings, so nothing the ledger or a caller
 * does later can change a report that has been handed out. ({@code final} on a field
 * holding a mutable map would not be enough.)
 *
 * @param earnings  pesewas earned per driver, sorted by driver id
 * @param poolFares pool fares collected, in pesewas
 * @param poolTrips number of distinct pool settlement notes
 */
record SettlementReport(SortedMap<String, Long> earnings, long poolFares, int poolTrips) {

    /** Builds a report from any map of earnings (copied and sorted). */
    static SettlementReport of(Map<String, Long> earnings, long poolFares, int poolTrips) {
        return new SettlementReport(new TreeMap<>(earnings), poolFares, poolTrips);
    }

    SettlementReport {
        earnings = Collections.unmodifiableSortedMap(new TreeMap<>(earnings));
    }

    /** Total paid to all drivers. Overflow fails rather than wrapping. */
    long grandTotal() {
        long grand = 0;
        for (long v : earnings.values()) grand = Math.addExact(grand, v);
        return grand;
    }

    /** Prints the report in exactly the format the original job produced. */
    void print(PrintStream out) {
        out.println("Earnings per driver (pesewas):");
        earnings.forEach((driver, pesewas) -> out.println("  " + driver + ": " + pesewas));
        out.println("Pool fares collected: " + poolFares + " (" + poolTrips + " pool trips)");
        out.println("Total paid to drivers: " + grandTotal());
    }
}
