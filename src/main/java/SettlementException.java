/**
 * A settlement that cannot be trusted: an unreadable file, a malformed line, an unknown
 * trip type, a failed worker. It is never turned into a (short) result.
 */
final class SettlementException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    SettlementException(String message) { super(message); }
    SettlementException(String message, Throwable cause) { super(message, cause); }
}
