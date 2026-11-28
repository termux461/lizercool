package space.lizercool.vpn;

import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import javax.net.ssl.SSLException;

final class SubscriptionCheck {
    enum SignInStage { LOGIN, ACCOUNT, SERVERS, SAVE_SESSION }

    record Result(LizercoolApi.Account account, List<Xray.Server> servers, boolean sessionExpired, String notice) {
        String revokedReason(String fingerprint) {
            if (sessionExpired) return "Сессия истекла";
            if (account == null) return "";
            if (account.revoked()) return account.description();
            if (fingerprint != null && servers != null && servers.stream().noneMatch(server -> server.fingerprint().equals(fingerprint))) {
                return notice.isEmpty() ? "Активный сервер больше недоступен в подписке" : notice;
            }
            return "";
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
            if (result.sessionExpired) store.recognizeRevokedSession(session);
            try { complete(lookup, result); }
            finally { if (result.sessionExpired) store.clearSession(session); }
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
            if (!account.active()) return new Result(account, account.revoked() ? Collections.emptyList() : null,
                false, account.revoked() ? "" : account.description());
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
