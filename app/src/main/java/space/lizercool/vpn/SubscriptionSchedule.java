package space.lizercool.vpn;

/** Subscription checks use elapsed time and never extend the authorization deadline. */
final class SubscriptionSchedule {
    private static final long INTERVAL_MS = 10 * 60_000;
    private static final long LEASE_MARGIN_MS = 60_000;
    private static final long MIN_SUCCESS_DELAY_MS = 30_000;
    private static final long FIRST_RETRY_MS = 5_000;
    private static final long MAX_RETRY_MS = 15 * 60_000;

    private long nextCheck;
    private long earliestRenewal;
    private long retry = FIRST_RETRY_MS;

    long delay(long now) { return Math.max(0, nextCheck - now); }

    void succeeded(long now, long deadline, double random) {
        retry = FIRST_RETRY_MS;
        earliestRenewal = now + MIN_SUCCESS_DELAY_MS;
        long remaining = deadline - now - LEASE_MARGIN_MS;
        nextCheck = now + Math.max(MIN_SUCCESS_DELAY_MS, Math.min(jitter(INTERVAL_MS, random), remaining));
    }

    void shorten(long deadline) {
        // Never postpone a retry or restart the 30-second floor on each UI report.
        nextCheck = Math.min(nextCheck, Math.max(earliestRenewal, deadline - LEASE_MARGIN_MS));
    }

    void failed(long now, double random) {
        nextCheck = now + Math.min(MAX_RETRY_MS, jitter(retry, random));
        retry = Math.min(MAX_RETRY_MS, retry * 2);
    }

    void reset() {
        earliestRenewal = 0;
        nextCheck = 0;
        retry = FIRST_RETRY_MS;
    }

    // random is in [0, 1], with 0.5 selecting the nominal delay.
    private static long jitter(long delay, double random) {
        return Math.round(delay * (0.8 + 0.4 * random));
    }
}
