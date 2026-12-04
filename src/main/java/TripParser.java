import java.nio.file.Path;

/**
 * Turns one log line ({@code DRIVER,TRIP_ID,TYPE,FARE}) into a {@link Trip}.
 * This is the only place the text codes in the logs are mapped to trip kinds.
 */
final class TripParser {

    /** The codes that may appear in the TYPE column. */
    enum Code { STANDARD, POOL }

    private TripParser() { }

    /**
     * @throws SettlementException naming the file and line if the line is malformed or
     *         its TYPE is not a known {@link Code}. Nothing is ever skipped silently.
     */
    static Trip parse(String line, Path source, int lineNo) {
        String[] p = line.split(",");
        if (p.length != 4) {
            throw fail(source, lineNo, "expected 4 fields, got " + p.length + ": " + line);
        }
        Code code;
        try {
            code = Code.valueOf(p[2]);
        } catch (IllegalArgumentException e) {
            throw fail(source, lineNo, "unknown trip type '" + p[2] + "'");
        }
        long fare;
        try {
            fare = Long.parseLong(p[3]);
        } catch (NumberFormatException e) {
            throw fail(source, lineNo, "fare is not a whole number of pesewas: " + p[3]);
        }
        try {
            // Exhaustive switch over the enum, no default: a new Code that is not mapped to
            // a Trip record here is a compile error.
            return switch (code) {
                case STANDARD -> new Trip.Standard(p[0], p[1], fare);
                case POOL     -> new Trip.Pool(p[0], p[1], fare);
            };
        } catch (IllegalArgumentException e) {
            throw fail(source, lineNo, e.getMessage() + ": " + line);
        }
    }

    private static SettlementException fail(Path source, int lineNo, String why) {
        return new SettlementException(source + ":" + lineNo + ": " + why);
    }
}
