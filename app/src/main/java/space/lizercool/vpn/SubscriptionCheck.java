package space.lizercool.vpn;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

final class SubscriptionCheck {
    record Result(LizercoolApi.Account account, List<Xray.Server> servers, boolean sessionExpired, String notice) {
        String revokedReason(String fingerprint) {
            if (sessionExpired) return "Сессия истекла";
            if (account == null || (!account.blocked() && "unknown".equals(account.status()))) return "";
            if (!account.active()) return account.description();
            if (fingerprint != null && servers != null && servers.stream().noneMatch(server -> server.fingerprint().equals(fingerprint))) {
                return notice.isEmpty() ? "Активный сервер больше недоступен в подписке" : notice;
            }
            return "";
        }
    }

    private record Lookup(String session, String retainFingerprint) {}
    private static final Map<Lookup, List<Consumer<Result>>> pending = new HashMap<>();
    private static final ExecutorService io = Executors.newSingleThreadExecutor();

    static synchronized void request(LizercoolApi api, SessionStore store, String session, String retainFingerprint,
                                     Consumer<Result> completed) {
        var lookup = new Lookup(session, retainFingerprint);
        List<Consumer<Result>> observers = pending.get(lookup);
        if (observers != null) {
            observers.add(completed);
            return;
        }
        var callbacks = new ArrayList<Consumer<Result>>();
        callbacks.add(completed);
        pending.put(lookup, callbacks);
        io.execute(() -> {
            Result result = fetch(api, session, retainFingerprint);
            if (result.sessionExpired) store.clearSession(session);
            complete(lookup, result);
        });
    }

    private static void complete(Lookup lookup, Result result) {
        List<Consumer<Result>> callbacks;
        synchronized (SubscriptionCheck.class) { callbacks = pending.remove(lookup); }
        for (Consumer<Result> callback : callbacks) callback.accept(result);
    }

    private static Result fetch(LizercoolApi api, String session, String retainFingerprint) {
        try {
            var account = api.me(session);
            if (!account.active()) {
                boolean unknown = !account.blocked() && "unknown".equals(account.status());
                return new Result(account, unknown ? null : Collections.emptyList(), false, unknown ? account.description() : "");
            }
            try {
                var servers = Xray.parseServers(api.subscription(account), retainFingerprint);
                return new Result(account, servers, false, "");
            } catch (Exception | LinkageError failure) {
                boolean revoked = failure instanceof LizercoolApi.SubscriptionDenied ||
                    (failure instanceof Xray.SubscriptionFormat format && format.emptyList);
                return new Result(account, revoked ? Collections.emptyList() : null, false, subscriptionMessage(failure));
            }
        } catch (LizercoolApi.SessionExpired expired) {
            return new Result(null, null, true, expired.getMessage());
        } catch (Exception | LinkageError failure) {
            String message = failure instanceof LizercoolApi.Failure expected ? expected.getMessage() : "Не удалось проверить подписку.";
            return new Result(null, null, false, message);
        }
    }

    static String subscriptionMessage(Throwable failure) {
        if (failure instanceof Xray.SubscriptionFormat format) return format.getMessage();
        if (failure instanceof LizercoolApi.Failure expected) return expected.getMessage();
        return "Не удалось загрузить список серверов Remnawave.";
    }
}
