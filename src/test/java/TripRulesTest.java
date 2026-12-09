import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/** The parsing and the settlement rules, one trip at a time. */
class TripRulesTest {

    static final Path SRC = Path.of("x.log");

    @Test
    void parsesEachKnownKind() {
        assertEquals(new Trip.Standard("D1", "T1", 4263), TripParser.parse("D1,T1,STANDARD,4263", SRC, 1));
        assertEquals(new Trip.Pool("D2", "T2", 6741), TripParser.parse("D2,T2,POOL,6741", SRC, 1));
    }

    @Test
    void driverSharesAreTruncatedPerTripLikeTheOriginal() {
        assertEquals(4263 * 80 / 100, Tariff.driverShare(new Trip.Standard("D", "T", 4263))); // 3410
        assertEquals(6741 * 70 / 100, Tariff.driverShare(new Trip.Pool("D", "T", 6741)));     // 4718
        assertEquals(0, Tariff.driverShare(new Trip.Standard("D", "T", 1)));
    }

    @Test
    void poolNoteKeepsTheOriginalWording() {
        assertEquals("Pool trip T9 for D3: fare 5000, driver share 70%",
                Tariff.poolNote(new Trip.Pool("D3", "T9", 5000)));
    }

    @Test
    void rejectsUnknownTypesBadFaresAndMissingFields() {
        assertThrows(SettlementException.class, () -> TripParser.parse("D1,T1,Pool,100", SRC, 3));
        assertThrows(SettlementException.class, () -> TripParser.parse("D1,T1,POOL,1.5", SRC, 3));
        assertThrows(SettlementException.class, () -> TripParser.parse("D1,T1,POOL,-5", SRC, 3));
        assertThrows(SettlementException.class, () -> TripParser.parse(",T1,POOL,100", SRC, 3));
        assertThrows(SettlementException.class, () -> TripParser.parse("D1,T1,POOL", SRC, 3));
    }
}
