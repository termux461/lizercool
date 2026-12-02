package space.lizercool.vpn;

final class UpdateSchedule {
    private static final long COOLDOWN = 24L * 60 * 60 * 1000;
    private static final long FIRST_RETRY = 30_000;
    private static final long MAX_RETRY = 15 * 60_000;
    private long retryAt;
    private long nextDelay = FIRST_RETRY;
    private long lastSuccessInProcess = -1;

    boolean canCheck(boolean manual, long lastSuccess, long now, long elapsed) {
        if (lastSuccessInProcess >= 0) lastSuccess = lastSuccessInProcess;
        return manual || (retryDelay(elapsed) == 0
            && (lastSuccess < 0 || lastSuccess > now || now - lastSuccess >= COOLDOWN || retryAt != 0));
    }

    long retryDelay(long elapsed) { return Math.max(0, retryAt - elapsed); }

    void failed(long elapsed) {
        retryAt = elapsed + nextDelay;
        nextDelay = Math.min(nextDelay * 2, MAX_RETRY);
    }

    long succeeded(long now, boolean hasOffer) {
        retryAt = 0;
        nextDelay = FIRST_RETRY;
        lastSuccessInProcess = now;
        // The offer lives in memory. A new process must rediscover it.
        return hasOffer ? -1 : now;
    }
}
