import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.RepeatedTest;

/**
 * Hammers one Ledger from many threads that are released at the same instant, on the
 * same driver, which is the worst case for the lost-update race the original HashMap had.
 */
class LedgerConcurrencyTest {

    static final int THREADS = 16;
    static final int TRIPS_PER_THREAD = 5_000;

    @RepeatedTest(10)
    void noUpdateIsLostWhenEveryThreadPaysTheSameDriver() throws Exception {
        Ledger ledger = new Ledger();
        Path src = Path.of("mem.log");
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(THREADS)) {
            List<Future<?>> done = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                int thread = t;
                done.add(pool.submit(() -> {
                    start.await();                           // all threads collide together
                    for (int i = 0; i < TRIPS_PER_THREAD; i++) {
                        String id = "T" + thread + "-" + i;
                        ledger.record(src, i % 2 == 0
                                ? new Trip.Standard("D1", id, 1000)  // driver keeps 800
                                : new Trip.Pool("D1", id, 1000));    // driver keeps 700, fare 1000
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : done) f.get();
        }
        SettlementReport r = ledger.snapshot();
        long trips = (long) THREADS * TRIPS_PER_THREAD;
        assertEquals(trips / 2 * 800 + trips / 2 * 700, r.grandTotal());
        assertEquals(trips / 2 * 1000, r.poolFares());
        assertEquals(trips / 2, r.poolTrips());
    }

    @RepeatedTest(10)
    void aDuplicateIsCaughtEvenWhenBothCopiesArriveAtOnce() throws Exception {
        Ledger ledger = new Ledger();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<Future<?>> done = new ArrayList<>();
            for (String file : List.of("a.log", "a (1).log")) {
                done.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 1_000; i++) ledger.record(Path.of(file), new Trip.Standard("D1", "T" + i, 1000));
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : done) f.get();
        }
        SettlementException e = assertThrows(SettlementException.class, ledger::snapshot);
        assertTrue(e.getMessage().startsWith("1000 duplicate trip id(s)"), e.getMessage());
    }
}
