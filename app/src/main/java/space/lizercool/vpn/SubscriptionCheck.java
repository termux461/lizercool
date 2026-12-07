package space.lizercool.vpn;

import android.os.SystemClock;

import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import javax.net.ssl.SSLException;

final class SubscriptionCheck {
    enum SignInStage { LOGIN, ACCOUNT, SERVERS, SAVE_SESSION }

    record Result(LizercoolApi.Account account, List<Xray.Server> servers, boolean sessionExpired, String notice) {
        boolean refreshedServers() {
            return !sessionExpired && account != null && !account.revoked() && servers != null && !servers.isEmpty() && notice.isEmpty();
        }

        String revokedReason(String fingerprint) {
            if (sessionExpired) return "Сессия истекла";
            if (account == null) return "";
            if (account.revoked()) return account.description();
            if (fingerprint != null && servers != null && servers.stream().noneMatch(server -> server.fingerprint().equals(fingerprint))) {
                return notice.isEmpty() ? "Активный сервер больше недоступен в подписке" : notice;
            }
            return "";
        }

        Xray.Server serverForStartup(String preferred, long now) {
            if (sessionExpired || account == null || !account.activeAt(now) || servers == null || servers.isEmpty()) return null;
            if (preferred.isEmpty()) return servers.get(0);
            for (var server : servers) if (server.fingerprint().equals(preferred)) return server;
            return null;
        }

        boolean authorizesProbes(List<Xray.Server> targets, long now) {
            if (targets.isEmpty() || !refreshedServers() || !account.activeAt(now)) return false;
            var allowed = new HashSet<String>();
            for (var server : servers) allowed.add(server.fingerprint());
            return targets.stream().allMatch(server -> allowed.contains(server.fingerprint()));
        }

        AccessLease confirmedLease(String fingerprint, long now) {
            if (sessionExpired || account == null || !account.activeAt(now) || servers == null
                    || servers.stream().noneMatch(server -> server.fingerprint().equals(fingerprint))) return null;
            return account.lease();
        }

        boolean hasConfirmedAccount(long now) {
            return !sessionExpired && account != null && (account.revoked() || (servers != null && account.activeAt(now)));
        }
    }

    // Process-local: neither server configurations nor lease clocks survive process death.
    record Catalog(LizercoolApi.Account account, List<Xray.Server> servers, long nextCheck, long retryDelay) {
        static final long INTERVAL = 6 * 60 * 60_000L;
        static final Catalog EMPTY = new Catalog(null, Collections.emptyList(), 0, 0);

        boolean due(long now) { return now >= nextCheck; }

        boolean shouldRefresh(boolean force, boolean automatic, long now) {
            return force || (automatic && due(now));
        }

        Catalog after(Result result, String retained, boolean refresh, long now) {
            boolean confirmed = result.hasConfirmedAccount(now);
            var nextAccount = confirmed ? result.account : account;
            var nextServers = servers;
            long next = nextCheck;
            long retry = retryDelay;
            if (confirmed) {
                if (result.account.revoked()) nextServers = Collections.emptyList();
                else if (refresh || result.servers.isEmpty()) nextServers = result.servers;
                else nextServers = stillAvailable(result.servers, retained);
            }
            if (refresh) {
                if (confirmed) {
                    next = now + INTERVAL;
                    retry = 0;
                } else if (due(now)) {
                    retry = retry == 0 ? 60_000 : Math.min(retry * 2, 15 * 60_000);
                    next = now + retry;
                }
            }
            return new Catalog(nextAccount, nextServers, next, retry);
        }

        private List<Xray.Server> stillAvailable(List<Xray.Server> verified, String retained) {
            if (servers.isEmpty()) return servers;
            // A capped list proves removal only for the specifically requested fingerprint.
            var available = new HashMap<String, Xray.Server>();
            for (var server : verified) available.put(server.fingerprint(), server);
            var remaining = new ArrayList<Xray.Server>();
            boolean changed = false;
            for (var old : servers) {
                var fresh = available.get(old.fingerprint());
                if (fresh != null) {
                    // Security polls may change routing or labels without
                    // changing the transport fingerprint or the list ordering.
                    if (!old.equals(fresh)) changed = true;
                    remaining.add(old.equals(fresh) ? old : fresh);
                } else if (verified.size() < Xray.MAX_SERVERS || retained.equals(old.fingerprint())) {
                    changed = true;
                } else {
                    remaining.add(old);
                }
            }
            return changed ? Collections.unmodifiableList(remaining) : servers;
        }
    }

    private record Observer(boolean forceCatalog, Consumer<Result> callback) {}
    private record Lookup(String session, String retainFingerprint) {}
    private static final Map<Lookup, List<Observer>> pending = new HashMap<>();
    private static final ExecutorService io = Executors.newSingleThreadExecutor();

    static synchronized void request(LizercoolApi api, SessionStore store, String session, String retainFingerprint,
                                     boolean forceCatalog, Consumer<Result> completed) {
        var lookup = new Lookup(session, retainFingerprint);
        List<Observer> observers = pending.get(lookup);
        if (observers != null) {
            observers.add(new Observer(forceCatalog, completed));
            return;
        }
        var callbacks = new ArrayList<Observer>();
        callbacks.add(new Observer(forceCatalog, completed));
        pending.put(lookup, callbacks);
        io.execute(() -> {
            Result result = fetch(api, session, retainFingerprint);
            List<Observer> listeners;
            synchronized (SubscriptionCheck.class) { listeners = pending.remove(lookup); }
            try {
                if (result.sessionExpired) store.recognizeRevokedSession(session);
                else store.recordSubscription(session, result, retainFingerprint, listeners.stream().anyMatch(Observer::forceCatalog),
                    SystemClock.elapsedRealtime());
            } catch (RuntimeException storageFailure) {
                VpnLog.add(VpnLog.Event.WORKER_FAILED);
            }
            // Delivery of the authorization result is mandatory even when
            // persisting the UI cache fails.
            try {
                for (var observer : listeners) {
                    try { observer.callback.accept(result); }
                    catch (RuntimeException failure) {
                        // A destroyed UI or a failed observer must not prevent
                        // the VPN service from receiving the authorization result.
                        VpnLog.add(VpnLog.Event.WORKER_FAILED);
                    }
                }
            } finally {
                if (result.sessionExpired) {
                    try { store.clearSession(session); }
                    catch (RuntimeException storageFailure) { VpnLog.add(VpnLog.Event.WORKER_FAILED); }
                }
            }
        });
    }

    // Only the serial lookup executor accesses this one-entry, process-local cache.
    private record VerifiedList(String session, String source, String fingerprint, String target, String etag,
                                List<Xray.Server> servers) {}
    private static VerifiedList lastList;

    private static Result fetch(LizercoolApi api, String session, String retainFingerprint) {
        try {
            VerifiedList cached = lastList;
            lastList = null;
            var account = api.me(session);
            if (!account.active()) return new Result(account, account.revoked() ? Collections.emptyList() : null,
                false, account.revoked() ? "" : "Сайт не подтвердил статус подписки.");
            try {
                boolean matches = cached != null && cached.session.equals(session)
                    && cached.source.equals(account.subscriptionUrl()) && cached.fingerprint.equals(retainFingerprint);
                var response = api.subscription(account, matches ? cached.target : "", matches ? cached.etag : "");
                var servers = response.body() == null ? cached.servers : Xray.parseServers(response.body(), retainFingerprint);
                if (!response.etag().isEmpty()) lastList = new VerifiedList(session, account.subscriptionUrl(),
                    retainFingerprint, response.target(), response.etag(), servers);
                return new Result(account, servers, false, "");
            } catch (Exception | LinkageError failure) {
                boolean revoked = failure instanceof LizercoolApi.SubscriptionDenied ||
                    (failure instanceof Xray.SubscriptionFormat format && format.emptyList);
                return new Result(account, revoked ? Collections.emptyList() : null, false,
                    signInMessage(SignInStage.SERVERS, failure));
            }
        } catch (LizercoolApi.SessionExpired expired) {
            return new Result(null, null, true, expired.getMessage());
        } catch (Exception | LinkageError failure) {
            return new Result(null, null, false, signInMessage(SignInStage.ACCOUNT, failure));
        }
    }

    static String subscriptionMessage(Throwable failure) {
        if (failure instanceof Xray.SubscriptionFormat format) return format.getMessage();
        if (failure instanceof LizercoolApi.Failure expected) return expected.getMessage();
        return "Не удалось загрузить список серверов Remnawave.";
    }

    static String signInMessage(SignInStage stage, Throwable failure) {
        if (failure instanceof LizercoolApi.Failure expected) return expected.getMessage();
        if (failure instanceof UnknownHostException) return "Не удалось найти адрес Lizercool. Проверьте подключение к интернету.";
        if (failure instanceof SocketTimeoutException) return "Сервис не ответил вовремя. Повторите попытку.";
        if (failure instanceof SSLException) return "Не удалось установить защищённое соединение с сервисом.";
        return switch (stage) {
            case LOGIN -> "Не удалось связаться с сайтом Lizercool для входа.";
            case ACCOUNT -> "Не удалось получить данные подписки из личного кабинета.";
            case SERVERS -> subscriptionMessage(failure);
            case SAVE_SESSION -> "Android не смог сохранить сессию входа. Повторите попытку.";
        };
    }
}
