package space.lizercool.vpn;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Selects the physical network and times retries for one VPN connection. */
final class NetworkHandoff<N> {
    enum Action { IDLE, WAIT, KEEP, DEFER, START }
    record Path<N>(N network, List<String> dnsServers, String interfaceName,
                   Set<String> addresses, Set<String> defaultRoutes) {}
    record Candidate<N>(Path<N> path, boolean validated, boolean preferred) {}
    record Decision<N>(Action action, Path<N> path, long delayMs) {}
    private record Retry(int failures, int dnsOffset, long until, long promotionUntil) {}

    private static final long WIFI_STABLE_MS = 2_000;
    private static final long FIRST_PROMOTION_RETRY_MS = 30_000;
    private static final long MAX_PROMOTION_RETRY_MS = 300_000;
    private boolean active;
    private Path<N> running;
    private boolean connected;
    private final Map<Path<N>, Retry> failed = new HashMap<>();
    private Path<N> promotion;
    private long promoteAt;

    void begin() {
        stop();
        active = true;
    }

    void stop() {
        active = false;
        running = null;
        connected = false;
        promotion = null;
        failed.clear();
    }

    Path<N> running() { return running; }

    void networkValidated(N network) {
        failed.replaceAll((path, retry) -> path.network.equals(network)
            ? new Retry(retry.failures, retry.dnsOffset, 0, retry.promotionUntil) : retry);
    }

    Decision<N> decide(List<Candidate<N>> candidates, long now) {
        if (!active) return new Decision<>(Action.IDLE, null, 0);
        failed.keySet().removeIf(path -> candidates.stream().noneMatch(candidate -> candidate.path.equals(path)));
        Candidate<N> best = null;
        Candidate<N> current = candidates.stream().filter(candidate -> candidate.path.equals(running))
            .findFirst().orElse(null);
        boolean holdAlternate = connected && current != null && current.validated && !current.preferred;
        Candidate<N> bestCooling = null;
        long earliestRetry = Long.MAX_VALUE;
        for (Candidate<N> candidate : candidates) {
            Retry retry = failed.get(candidate.path);
            if (retry != null) {
                long until = holdAlternate && candidate.preferred ? retry.promotionUntil : retry.until;
                if (until > now) {
                    earliestRetry = Math.min(earliestRetry, until);
                    if (bestCooling == null || priority(candidate) > priority(bestCooling)) bestCooling = candidate;
                    continue;
                }
            }
            if (best == null || priority(candidate) > priority(best)) best = candidate;
        }
        if (best == null) {
            // The last bound network can disappear while every alternate is cooling down.
            running = null;
            connected = false;
            promotion = null;
            if (bestCooling != null) return new Decision<>(Action.DEFER, bestCooling.path, earliestRetry - now);
            return new Decision<>(Action.WAIT, null, 0);
        }

        Path<N> path = best.path;
        if (path.equals(running)) {
            promotion = null;
            if (bestCooling != null && priority(bestCooling) > priority(best)) {
                return new Decision<>(Action.DEFER, bestCooling.path, earliestRetry - now);
            }
            return new Decision<>(Action.KEEP, path, 0);
        }
        if (current != null && current.validated && best.validated && best.preferred
                && !path.network.equals(running.network)) {
            if (!path.equals(promotion)) {
                promotion = path;
                promoteAt = now + WIFI_STABLE_MS;
            }
            if (now < promoteAt) return new Decision<>(Action.DEFER, path, promoteAt - now);
        }
        promotion = null;
        return new Decision<>(Action.START, path, 0);
    }

    void connected(Path<N> path) {
        running = path;
        connected = true;
        failed.remove(path);
    }

    void starting(Path<N> path) {
        // Reloading the same path retains its promotion cooldown against a failing Wi-Fi network.
        connected = connected && path.equals(running);
        running = path;
    }

    int dnsOffset(Path<N> path) {
        Retry previous = failed.get(path);
        return previous == null ? 0 : previous.dnsOffset;
    }

    long failed(Path<N> path, long now) {
        running = null;
        connected = false;
        Retry previous = failed.get(path);
        int failures = previous == null ? 0 : previous.failures;
        long delay = Math.min(30_000, 1_000L << failures);
        int nextDns = (dnsOffset(path) + 1) % path.dnsServers.size();
        long promotionDelay = Math.min(MAX_PROMOTION_RETRY_MS, FIRST_PROMOTION_RETRY_MS << failures);
        failed.put(path, new Retry(Math.min(failures + 1, 5), nextDns, now + delay, now + promotionDelay));
        return delay;
    }

    private int priority(Candidate<N> candidate) {
        int score = candidate.validated ? candidate.preferred ? 4 : 2 : 0;
        if (candidate.path.equals(running)) score++;
        return score;
    }
}
