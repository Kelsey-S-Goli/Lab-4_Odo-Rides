import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** End-to-end: the whole job against the sample data, under load. */
class SettlementTest {

    static final Path DATA = Path.of("data");

    static long[] expected() throws Exception {
        String[] e = Files.readString(DATA.resolve("EXPECTED.txt")).trim().split(",");
        return new long[] { Long.parseLong(e[0]), Long.parseLong(e[1]), Long.parseLong(e[2]) };
    }

    /** Repeated on 16 threads: the old races failed every single multithreaded run. */
    @RepeatedTest(25)
    void settlesTheSampleDayCorrectlyUnderLoad() throws Exception {
        long[] exp = expected();
        SettlementReport report = BatchTally.settle(DATA, 16);
        assertEquals(exp[0], report.grandTotal(), "grand total");
        assertEquals(exp[1], report.poolFares(), "pool fares");
        assertEquals(exp[2], report.poolTrips(), "pool settlement notes");
    }

    @Test
    void printsExactlyTheOriginalReport() throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        BatchTally.settle(DATA, 8).print(new PrintStream(buf, true, StandardCharsets.UTF_8));
        String actual = buf.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        String reference = Files.readString(Path.of("evidence/expected_report.txt")).replace("\r\n", "\n");
        assertEquals(reference, actual);
    }

    @Test
    void closesEveryReaderItOpens() throws Exception {
        int opened = TripLogs.READERS_OPENED.get(), closed = TripLogs.READERS_CLOSED.get();
        BatchTally.settle(DATA, 16);
        assertEquals(TripLogs.READERS_OPENED.get() - opened, TripLogs.READERS_CLOSED.get() - closed);
    }

    @Test
    void sameResultOnOneThreadAndManyThreads() throws Exception {
        assertEquals(BatchTally.settle(DATA, 1), BatchTally.settle(DATA, 32));
    }

    @Test
    void aReuploadedLogIsRefusedNotPaidTwice(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("a.log"), "D1,T1,STANDARD,1000\nD2,T2,POOL,2000\n");
        Files.copy(dir.resolve("a.log"), dir.resolve("a (1).log"));
        SettlementException e = assertThrows(SettlementException.class, () -> BatchTally.settle(dir, 4));
        assertTrue(e.getMessage().contains("2 duplicate trip id(s)"), e.getMessage());
    }

    @Test
    void anUnknownTripTypeFailsTheWholeSettlement(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("a.log"), "D1,T1,STANDARD,1000\n");
        Files.writeString(dir.resolve("b.log"), "D1,T2,DELIVERY,1000\n");
        SettlementException e = assertThrows(SettlementException.class, () -> BatchTally.settle(dir, 4));
        assertTrue(e.getMessage().contains("b.log:1: unknown trip type 'DELIVERY'"), e.getMessage());
    }

    @Test
    void aMalformedLineIsReportedWithItsFileAndLine(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("a.log"), "D1,T1,STANDARD,1000\nD1,T2,POOL\n");
        SettlementException e = assertThrows(SettlementException.class, () -> BatchTally.settle(dir, 2));
        assertTrue(e.getMessage().contains("a.log:2: expected 4 fields"), e.getMessage());
    }

    @Test
    void blankLinesAreIgnored(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("a.log"), "D1,T1,STANDARD,1000\n\n", StandardOpenOption.CREATE);
        assertEquals(800, BatchTally.settle(dir, 1).grandTotal());
    }

    @Test
    void theReportCannotBeChangedAfterItIsMade() {
        Map<String, Long> source = new HashMap<>(Map.of("D1", 10L));
        SettlementReport report = SettlementReport.of(source, 0, 0);
        source.put("D1", 999L);
        assertEquals(10L, report.earnings().get("D1"));
        assertThrows(UnsupportedOperationException.class, () -> report.earnings().put("D2", 1L));
    }
}
