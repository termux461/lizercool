package space.lizercool.vpn;

/** Delay explicit cellular network requests after Android rejects or times one out. */
final class CellularRetry {
    private static final long FIRST_RETRY_MS = 5_000;
    private long nextRequestAt;
    private long backoff = FIRST_RETRY_MS;

    long delay(long now) {
        return Math.max(1_200, nextRequestAt - now);
    }

    void failed(long now) {
        nextRequestAt = now + backoff;
        backoff = Math.min(60_000, backoff * 2);
    }

    void reset() {
        nextRequestAt = 0;
        backoff = FIRST_RETRY_MS;
    }
}
