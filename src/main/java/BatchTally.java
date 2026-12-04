import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

// Odo Rides: daily driver settlement.
// Reads the day's trip logs, split across many files, and totals what each driver
// earned, in pesewas. On a standard ride the driver keeps 80% of the fare; on a pool
// ride, where the fare is split between riders, the driver keeps 70%. It works most
// days. Run "stress" to see the trouble the finance team keeps hitting.
public class BatchTally {

    static final int FILES = 150;
    static final int RECORDS_PER_FILE = 60;
    static final Path DATA = Paths.get("data");

    // Shared tallies. 'final' only freezes the reference, not the object behind it, so
    // each tally needs a thread-safe type of its own.
    // ConcurrentHashMap.merge is an atomic read-modify-write per key: two workers paying
    // the same driver can no longer overwrite each other's share.
    final Map<String, Long> totals = new ConcurrentHashMap<>();   // pesewas earned per driver
    // LongAdder: a contended counter that only needs its sum at the end. Each thread adds
    // to its own cell, so there are no lost updates and no CAS retry storm under load.
    final LongAdder poolFares = new LongAdder();                 // pool fares collected, for the pool report
    // A concurrent set: add() is an atomic "add if absent", O(1), and safe while other
    // threads add. It replaces an ArrayList that was scanned and appended without a lock.
    final Set<String> warnings = ConcurrentHashMap.newKeySet();  // one settlement note per pool trip

    // Counts every log reader opened and closed. The stress mode reports them.
    static final AtomicInteger READERS_OPENED = new AtomicInteger();
    static final AtomicInteger READERS_CLOSED = new AtomicInteger();

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "run";
        switch (cmd) {
            case "generate" -> generate();
            case "stress" -> stress(args.length > 1 ? Integer.parseInt(args[1]) : 200,
                                    args.length > 2 ? Integer.parseInt(args[2]) : 16);
            default -> {
                try {
                    new BatchTally().runOnce();
                } catch (SettlementException | IOException e) {
                    // Print nothing that looks like a result, and exit non-zero so a scheduler
                    // or the finance team sees a failed run, not a short payout.
                    System.err.println("SETTLEMENT FAILED, do not pay out: " + e.getMessage());
                    System.exit(1);
                }
            }
        }
    }

    // Read one log file and add its records to the shared tallies.
    // Any problem (unreadable file, malformed line, unknown trip type) is thrown, never
    // printed and skipped: a settlement that silently leaves trips out pays drivers wrong.
    void processFile(Path f) throws IOException {
        // try-with-resources: the reader (and its OS file handle) is closed on every
        // path out of this block, including when a line fails to parse.
        try (BufferedReader r = openLog(f)) {
            String line;
            int lineNo = 0;
            while ((line = r.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) continue;
                String[] p = line.split(",");
                if (p.length != 4) throw new SettlementException(f + ":" + lineNo + ": expected 4 fields, got " + p.length + ": " + line);
                String key = p[0];
                String id = p[1];
                String type = p[2];
                long value;
                try {
                    value = Long.parseLong(p[3]);
                } catch (NumberFormatException e) {
                    throw new SettlementException(f + ":" + lineNo + ": fare is not a whole number of pesewas: " + p[3]);
                }
                if (type.equals("STANDARD")) {
                    totals.merge(key, value * 80 / 100, Long::sum);
                } else if (type.equals("POOL")) {
                    totals.merge(key, value * 70 / 100, Long::sum);
                    poolFares.add(value);
                    addWarning("Pool trip " + id + " for " + key + ": fare " + value + ", driver share 70%");
                } else {
                    throw new SettlementException(f + ":" + lineNo + ": unknown trip type '" + type + "'");
                }
            }
        }
    }

    void addWarning(String msg) {
        warnings.add(msg); // de-duplicates atomically; no check-then-act window
    }

    // Runs every file on a fixed pool and waits for *each* task's outcome.
    // - submit() + Future.get() re-throws a worker's failure here instead of losing it in
    //   an uncaught-exception handler while the pool quietly replaces the thread.
    // - Future.get() on every task is also the happens-before edge that makes all the
    //   workers' writes visible before the totals are summed.
    // - No arbitrary timeout: a busy day takes longer, it is never summed half-finished.
    // - try-with-resources on the ExecutorService (Java 19+) always shuts the pool down.
    long tally(int threads) throws IOException, InterruptedException {
        totals.clear(); poolFares.reset(); warnings.clear();
        List<Path> files = listData();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<Void>> results = new ArrayList<>(files.size());
            for (Path f : files) results.add(pool.submit(() -> { processFile(f); return null; }));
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
        long grand = 0;
        for (long v : totals.values()) grand += v;
        return grand;
    }

    void runOnce() throws Exception {
        long grand = tally(8);
        System.out.println("Earnings per driver (pesewas):");
        new TreeMap<>(totals).forEach((k, v) -> System.out.println("  " + k + ": " + v));
        System.out.println("Pool fares collected: " + poolFares.sum() + " (" + warnings.size() + " pool trips)");
        System.out.println("Total paid to drivers: " + grand);
    }

    /** A settlement that cannot be trusted. It is never reported as a result. */
    static final class SettlementException extends RuntimeException {
        SettlementException(String message) { super(message); }
        SettlementException(String message, Throwable cause) { super(message, cause); }
    }

    static BufferedReader openLog(Path f) throws IOException {
        READERS_OPENED.incrementAndGet();
        // Explicit UTF-8 rather than FileReader's platform-default charset.
        return new BufferedReader(new InputStreamReader(Files.newInputStream(f), StandardCharsets.UTF_8)) {
            @Override public void close() throws IOException {
                READERS_CLOSED.incrementAndGet();
                super.close();
            }
        };
    }

    static List<Path> listData() throws IOException {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(DATA, "*.log")) {
            for (Path p : ds) out.add(p);
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    // ---------------------------------------------------------------- generate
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
        READERS_OPENED.set(0);
        READERS_CLOSED.set(0);
        int wrong = 0, crashedRuns = 0, shown = 0;
        for (int i = 0; i < runs; i++) {
            int before = crashedWorkers.get();
            BatchTally job = new BatchTally();
            long grand;
            boolean failed = false;
            try {
                grand = job.tally(threads);
            } catch (SettlementException ex) {
                grand = -1; failed = true;   // a worker failed: the run is reported, not hidden
            }
            boolean crashed = failed || crashedWorkers.get() > before;
            boolean bad = grand != expGrand || job.poolFares.sum() != expScalar || job.warnings.size() != expWarnings;
            if (crashed) crashedRuns++;
            if (bad) wrong++;
            if ((crashed || bad) && shown++ < 10) {
                System.out.println("run " + i + ": grand " + grand + " (expected " + expGrand + "), pool fares "
                        + job.poolFares.sum() + " (expected " + expScalar + "), pool settlement notes " + job.warnings.size()
                        + " (expected " + expWarnings + ")" + (crashed ? ", a worker thread crashed" : ""));
            }
        }
        System.out.println("--- " + runs + " runs on " + threads + " threads: " + wrong + " wrong, "
                + crashedRuns + " with a crashed worker, " + (runs - wrong) + " correct");
        System.out.println("--- log readers opened: " + READERS_OPENED.get() + ", closed: " + READERS_CLOSED.get());
    }
}
