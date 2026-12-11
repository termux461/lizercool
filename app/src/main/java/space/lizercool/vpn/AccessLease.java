package space.lizercool.vpn;

import java.time.Duration;
import java.time.Instant;

/** In-memory authorization measured against Android elapsed realtime, including sleep. */
record AccessLease(long startedAt, long deadline) {
    private static final Duration MAXIMUM = Duration.ofMinutes(2);

    static AccessLease fromServer(long startedAt, Instant serverTime, Instant expiresAt, Instant leaseExpiresAt) {
        Instant end = leaseExpiresAt != null && leaseExpiresAt.isBefore(expiresAt) ? leaseExpiresAt : expiresAt;
        // Server timestamps may be rounded down to whole seconds. Start counting before the HTTP request.
        Duration remaining = Duration.between(serverTime.plusSeconds(1), end);
        long duration = remaining.isNegative() ? 0 :
            remaining.compareTo(MAXIMUM) > 0 ? MAXIMUM.toMillis() : remaining.toMillis();
        return new AccessLease(startedAt, startedAt + duration);
    }

    boolean validAt(long now) { return now >= startedAt && now < deadline; }

    static AccessLease latestLimit(AccessLease previous, AccessLease report) {
        if (report == null) return previous;
        if (previous == null || report.startedAt > previous.startedAt
                || (report.startedAt == previous.startedAt && report.deadline < previous.deadline)) return report;
        return previous;
    }

    AccessLease cappedBy(AccessLease limit, long now) {
        AccessLease shorter = deadline > limit.deadline ? limit : this;
        return shorter.validAt(now) ? shorter : null;
    }
}
