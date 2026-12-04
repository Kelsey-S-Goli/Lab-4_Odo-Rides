import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Finding and reading the day's trip log files. */
final class TripLogs {

    // Counts every log reader opened and closed. The stress mode reports them.
    static final AtomicInteger READERS_OPENED = new AtomicInteger();
    static final AtomicInteger READERS_CLOSED = new AtomicInteger();

    private TripLogs() { }

    /** The day's {@code *.log} files in {@code dir}, in name order. */
    static List<Path> list(Path dir) throws IOException {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.log")) {
            for (Path p : ds) out.add(p);
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    /**
     * Parses every line of {@code file} and hands each trip to {@code sink}.
     * The reader is closed on every path out (try-with-resources), and any bad line
     * throws {@link SettlementException} with its file and line number.
     */
    static void read(Path file, Consumer<Trip> sink) throws IOException {
        try (BufferedReader r = open(file)) {
            String line;
            int lineNo = 0;
            while ((line = r.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) continue;
                sink.accept(TripParser.parse(line, file, lineNo));
            }
        }
    }

    static BufferedReader open(Path f) throws IOException {
        READERS_OPENED.incrementAndGet();
        // Explicit UTF-8 rather than FileReader's platform-default charset.
        return new BufferedReader(new InputStreamReader(Files.newInputStream(f), StandardCharsets.UTF_8)) {
            @Override public void close() throws IOException {
                READERS_CLOSED.incrementAndGet();
                super.close();
            }
        };
    }
}
