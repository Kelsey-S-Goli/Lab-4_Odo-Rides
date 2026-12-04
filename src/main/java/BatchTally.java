import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

// Odo Rides: daily driver settlement.
// Reads the day's trip logs, split across many files, and totals what each driver
// earned, in pesewas. On a standard ride the driver keeps 80% of the fare; on a pool
// ride, where the fare is split between riders, the driver keeps 70% (see Tariff).
//
// This class is the entry point and orchestration only. The pieces:
//   Trip              sealed set of trip kinds (records)
//   TripParser        log line -> Trip (the only place type codes are read)
//   Tariff            driver share per trip kind
//   TripLogs          listing and reading log files (readers always closed)
//   Ledger            thread-safe running tallies for one settlement
//   SettlementReport  immutable result, printed in the original format
public class BatchTally {

    static final int FILES = 150;
    static final int RECORDS_PER_FILE = 60;
    static final Path DATA = Paths.get("data");

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "run";
        switch (cmd) {
            case "generate" -> generate();
            case "stress" -> stress(args.length > 1 ? Integer.parseInt(args[1]) : 200,
                                    args.length > 2 ? Integer.parseInt(args[2]) : 16);
            default -> {
                try {
                    settle(DATA, 8).print(System.out);
                } catch (SettlementException | IOException e) {
                    // Print nothing that looks like a result, and exit non-zero so a scheduler
                    // or the finance team sees a failed run, not a short payout.
                    System.err.println("SETTLEMENT FAILED, do not pay out: " + e.getMessage());
                    System.exit(1);
                }
            }
        }
    }

    /**
     * Settles every log file in {@code dir} on {@code threads} workers.
     * <ul>
     *   <li>One task per file, all writing to one thread-safe {@link Ledger}. There is no global
     *       lock, so files really are read in parallel.</li>
     *   <li>{@code submit} + {@code Future.get()} on every task: a worker's failure aborts
     *       the settlement here instead of vanishing, and {@code get()} is the
     *       happens-before edge that makes every worker's writes visible to the snapshot.</li>
     *   <li>No timeout guess: the job waits for every file or fails.</li>
     *   <li>The pool is closed by try-with-resources (Java 19+), even on failure.</li>
     * </ul>
     * @return an immutable report; never a partial one
     * @throws SettlementException if any file cannot be read or parsed
     */
    static SettlementReport settle(Path dir, int threads) throws IOException, InterruptedException {
        List<Path> files = TripLogs.list(dir);
        Ledger ledger = new Ledger();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<Void>> results = new ArrayList<>(files.size());
            for (Path f : files) {
                results.add(pool.submit(() -> {
                    TripLogs.read(f, trip -> ledger.record(f, trip));
                    return null;
                }));
            }
            for (Future<Void> result : results) {
                try {
                    result.get();
                } catch (ExecutionException e) {
                    pool.shutdownNow(); // stop the rest: this settlement is already invalid
                    Throwable cause = e.getCause();
                    String why = cause instanceof SettlementException ? cause.getMessage() : cause.toString();
                    throw new SettlementException("settlement aborted: " + why, cause);
                } catch (InterruptedException e) {
                    pool.shutdownNow();
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        return ledger.snapshot();
    }

    // ---------------------------------------------------------------- generate
    // Independent oracle: works out the expected answer with its own arithmetic, not
    // with Tariff, so a mistake in the settlement rules cannot hide itself.
    static void generate() throws IOException {
        Files.createDirectories(DATA);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(DATA, "*.log")) {
            for (Path p : ds) Files.delete(p);
        }
        Random rnd = new Random(42);
        long expectedGrand = 0, expectedScalar = 0;
        Set<String> expectedWarnings = new HashSet<>();
        for (int i = 0; i < FILES; i++) {
            StringBuilder sb = new StringBuilder();
            int hour = i % 15 + 6;
            for (int j = 0; j < RECORDS_PER_FILE; j++) {
                String driver = String.format("DRIVER_%02d", rnd.nextInt(12) + 1);
                String trip = String.format("T%03d-%02d", i + 1, j + 1);
                long fare = 1500 + rnd.nextInt(6000);
                if (rnd.nextInt(14) == 0) {
                    sb.append(driver).append(',').append(trip).append(",POOL,").append(fare).append('\n');
                    expectedGrand += fare * 70 / 100;
                    expectedScalar += fare;
                    expectedWarnings.add("Pool trip " + trip + " for " + driver + ": fare " + fare + ", driver share 70%");
                } else {
                    sb.append(driver).append(',').append(trip).append(",STANDARD,").append(fare).append('\n');
                    expectedGrand += fare * 80 / 100;
                }
            }
            Files.writeString(DATA.resolve(String.format("trips_%03d_h%02d.log", i + 1, hour)), sb.toString());
        }
        Files.writeString(DATA.resolve("EXPECTED.txt"),
                expectedGrand + "," + expectedScalar + "," + expectedWarnings.size() + "\n");
        System.out.println("Generated " + FILES + " files. Expected: grand total " + expectedGrand
                + ", pool fares " + expectedScalar + ", " + expectedWarnings.size() + " pool settlement notes.");
    }

    // ---------------------------------------------------------------- stress
    static void stress(int runs, int threads) throws Exception {
        String[] e = Files.readString(DATA.resolve("EXPECTED.txt")).trim().split(",");
        long expGrand = Long.parseLong(e[0]), expScalar = Long.parseLong(e[1]);
        int expWarnings = Integer.parseInt(e[2]);
        AtomicInteger crashedWorkers = new AtomicInteger();
        Thread.setDefaultUncaughtExceptionHandler((t, ex) -> crashedWorkers.incrementAndGet());
        TripLogs.READERS_OPENED.set(0);
        TripLogs.READERS_CLOSED.set(0);
        int wrong = 0, crashedRuns = 0, shown = 0;
        for (int i = 0; i < runs; i++) {
            int before = crashedWorkers.get();
            long grand = -1, poolFares = -1;
            int notes = -1;
            boolean failed = false;
            try {
                SettlementReport report = settle(DATA, threads);
                grand = report.grandTotal();
                poolFares = report.poolFares();
                notes = report.poolTrips();
            } catch (SettlementException ex) {
                failed = true;   // a worker failed: the run is reported, not hidden
            }
            boolean crashed = failed || crashedWorkers.get() > before;
            boolean bad = grand != expGrand || poolFares != expScalar || notes != expWarnings;
            if (crashed) crashedRuns++;
            if (bad) wrong++;
            if ((crashed || bad) && shown++ < 10) {
                System.out.println("run " + i + ": grand " + grand + " (expected " + expGrand + "), pool fares "
                        + poolFares + " (expected " + expScalar + "), pool settlement notes " + notes
                        + " (expected " + expWarnings + ")" + (crashed ? ", a worker thread crashed" : ""));
            }
        }
        System.out.println("--- " + runs + " runs on " + threads + " threads: " + wrong + " wrong, "
                + crashedRuns + " with a crashed worker, " + (runs - wrong) + " correct");
        System.out.println("--- log readers opened: " + TripLogs.READERS_OPENED.get()
                + ", closed: " + TripLogs.READERS_CLOSED.get());
    }
}
