package adbx;

/** A failure reported to the client as {"ok":false,"code":...,"message":...}. */
final class AdbxError extends Exception {
    final String code;

    AdbxError(String code, String message) {
        super(message);
        this.code = code;
    }
}
