package space.lizercool.vpn;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import libXray.LibXray;

public final class TunnelService extends VpnService {
    enum State { OFF, STARTING, CONNECTED, RECONNECTING, WAITING, PROTECTING, BLOCKED, STOPPING, FAILED }
    interface Observer {
        void changed(State state);
        default void subscriptionChanged(String session) {}
    }
    private record Request(Xray.Server server, String fingerprint, RoutePolicy policy, AccessLease lease, String session) {}
    private static final String CONNECT = "space.lizercool.CONNECT";
    private static final String CONNECT_SAVED = "space.lizercool.CONNECT_SAVED";
    private static final String STOP = "space.lizercool.STOP";
    static final String CONFIGURE = "space.lizercool.CONFIGURE";
    private static final String CHECK_EXPIRY = "space.lizercool.CHECK_EXPIRY";
    static volatile State state = State.OFF;
    static volatile String detail = "";
    static volatile Xray.Server activeServer;
    private record SocketTarget(TunnelService service, Network network, AccessLease lease, boolean guardOnly) {
        SocketTarget(TunnelService service, Network network, AccessLease lease) {
            this(service, network, lease, false);
        }
        boolean valid() {
            return guardOnly || (lease != null && lease.validAt(SystemClock.elapsedRealtime()));
        }
    }
    private static volatile SocketTarget socketTarget;
    private static boolean protectorRegistered;
    // libXray discards its instance reference even when Close returns an error.
    private static boolean coreStopUnconfirmed;
    private static final libXray.DialerController PROTECTOR = fd -> {
        SocketTarget target = socketTarget;
        if (target == null || !target.valid()) return false;
        try {
            if (!target.service.protect((int) fd)) return false;
            try (ParcelFileDescriptor socket = ParcelFileDescriptor.fromFd((int) fd)) {
                target.network.bindSocket(socket.getFileDescriptor());
            }
            return socketTarget == target && target.valid();
        } catch (IOException | RuntimeException invalid) { return false; }
    };
    private static final AtomicReference<Request> requested = new AtomicReference<>();
    private static volatile boolean connectQueued;
    private static volatile boolean stopQueued;
    private static volatile TunnelService runningService;
    private static final CopyOnWriteArrayList<Observer> observers = new CopyOnWriteArrayList<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final String CHANNEL = "vpn";
    private static final int NOTIFICATION_ID = 27;
    private static final int FAILURE_NOTIFICATION_ID = 28;
    private static final String REVALIDATE = "Откройте Lizercool, чтобы проверить подписку и подключиться";
    private static final String BLOCKED_SUFFIX = " · трафик VPN заблокирован";
    private static final String PROTECTION_NOT_SAVED = "Не удалось сохранить состояние Kill Switch";
    private static final Network[] NO_UPSTREAM = new Network[0];
    private static final long HEALTH_INTERVAL_MS = 60_000;
    private static final long SUBSCRIPTION_INTERVAL_MS = 30_000;
    private static final long SUBSCRIPTION_RETRY_MS = 5_000;
    private static final long ROUTE_CONFIRM_TIMEOUT_MS = 3_000;
    private static final String NODE_UNAVAILABLE = "Сервер не ответил на проверку через VPN";
    private static final String OFFLINE = "Нет доступной сети · ждём восстановления связи";
    private static final String VPN4 = "10.77.0.1";
    private static final String VPN6 = "fd77::1";
    private static final InetAddress tunnelDns6 = numericAddress(Xray.TUN_DNS6);
    private static InetAddress numericAddress(String value) {
        try { return InetAddress.getByName(value); }
        catch (java.net.UnknownHostException impossible) { throw new AssertionError(impossible); }
    }
    private static final byte[] VPN6_BYTES = {(byte) 0xfd, 0x77, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};

    static boolean connect(Context context, Xray.Server server, RoutePolicy policy, String session) {
        return sendConnect(context, CONNECT, new Request(server, server.fingerprint(), policy, null, session));
    }

    static boolean connectSaved(Context context) {
        return sendConnect(context, CONNECT_SAVED, null);
    }

    private static boolean sendConnect(Context context, String action, Request request) {
        if (connectQueued || stopQueued) return false;
        connectQueued = true;
        requested.set(request);
        try {
            context.startForegroundService(new Intent(context, TunnelService.class).setAction(action));
            return true;
        } catch (IllegalStateException | SecurityException unavailable) {
            requested.set(null);
            connectQueued = false;
            throw unavailable;
        }
    }

    static boolean connectQueued() { return connectQueued; }
    static boolean stopQueued() { return stopQueued; }

    static boolean hasConnectionRequest() {
        TunnelService service = runningService;
        return service != null && service.current != null;
    }

    static boolean disconnect(Context context) {
        if (stopQueued || (runningService == null && !connectQueued)) return false;
        stopQueued = true;
        try {
            context.startService(new Intent(context, TunnelService.class).setAction(STOP));
            return true;
        } catch (IllegalStateException | SecurityException unavailable) {
            stopQueued = false;
            throw unavailable;
        }
    }

    static void invalidateSession(String session, String reason) {
        requested.updateAndGet(next -> next != null && next.session.equals(session) ? null : next);
        TunnelService service = runningService;
        if (service == null) return;
        service.execute(() -> {
            if (!service.disposed && service.current != null && service.current.session.equals(session)) {
                service.accessLost(reason);
            }
        });
    }
    static void observe(Observer observer) { observers.add(observer); }
    static void removeObserver(Observer observer) { observers.remove(observer); }
    static boolean requiresPhysicalNetwork() { return runningService != null || state != State.OFF; }

    static void recheckExpiry() {
        TunnelService service = runningService;
        if (service != null) service.execute(service::checkExpiry);
    }

    static void subscriptionRefreshed(String session, String retained, SubscriptionCheck.Result result) {
        TunnelService service = runningService;
        if (service != null) service.execute(() -> service.applySubscription(session, retained, result, false));
    }
    static boolean systemAlwaysOn() {
        TunnelService service = runningService;
        return service != null && (Build.VERSION.SDK_INT >= 29 ? service.isAlwaysOn() : service.legacyAlwaysOn);
    }

    static String systemProtection() {
        TunnelService service = runningService;
        String how = "Значок шестерёнки рядом с Lizercool в настройках VPN Android → Постоянный VPN → "
            + "Блокировать подключения без VPN. Только Android может сохранить блокировку при остановке процесса или перезагрузке.";
        if (service == null || Build.VERSION.SDK_INT < 29) return how;
        if (service.isAlwaysOn() && service.isLockdownEnabled()) return "Android блокирует подключения без VPN";
        return "Системная блокировка выключена. " + how;
    }

    static Network upstreamNetwork() {
        SocketTarget target = socketTarget;
        return target == null ? null : target.network;
    }

    // libXray has one process-wide core. Cleanup from a previous service must finish before another starts.
    private static final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1);
    private static final ExecutorService healthIo = Executors.newSingleThreadExecutor();
    private static final ExecutorService peerDnsIo = Executors.newFixedThreadPool(2);
    static { worker.setRemoveOnCancelPolicy(true); }

    private static final class PhysicalLink {
        NetworkCapabilities capabilities;
        LinkProperties properties;
        boolean blocked;
    }

    private final Map<Network, PhysicalLink> links = new LinkedHashMap<>();
    private final NetworkHandoff<Network> handoff = new NetworkHandoff<>();
    private ScheduledFuture<?> expiry;
    private ScheduledFuture<?> networkChange;
    private ScheduledFuture<?> retry;
    private ScheduledFuture<?> cellularDelay;
    private ConnectivityManager.NetworkCallback cellular;
    private final CellularRetry cellularRetry = new CellularRetry();
    private volatile Request current;
    private ParcelFileDescriptor tun;
    private ConnectivityManager networkManager;
    private AlarmManager alarmManager;
    private PendingIntent expiryAlarm;
    private Uri expiryToken;
    private ScheduledFuture<?> routeConfirmation;
    private Future<?> peerDnsTask;
    private long peerDnsGeneration;
    private ScheduledFuture<?> healthTimer;
    private ScheduledFuture<?> subscriptionTimer;
    private boolean subscriptionChecking;
    private LizercoolApi api;
    private boolean authorized;
    private long connectionGeneration;
    private record Health(NetworkHandoff.Path<Network> path, int port, String password,
                          ProxyGet.Cancellation cancellation, Xray.ResolvedServer preflightServer) {}
    private Health health;
    private int healthFailures;
    private long guardRetryAt;
    private boolean reconnecting;
    private SessionStore store;
    private boolean coreRunning;
    private Network guardNetwork;
    private RoutePolicy guardPolicy;
    private RoutePolicy.ProviderRouting lastProvider = RoutePolicy.ProviderRouting.EMPTY;
    private int processedStartId;
    private volatile boolean disposed;
    private volatile boolean legacyAlwaysOn;

    private final ConnectivityManager.NetworkCallback networks = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            execute(() -> {
                if (!disposed) links.put(network, new PhysicalLink());
            });
        }
        @Override public void onLost(Network network) {
            execute(() -> {
                links.remove(network);
                SocketTarget target = socketTarget;
                if (target != null && target.service == TunnelService.this && target.network.equals(network)) {
                    socketTarget = null;
                    if (current == null || guardNetwork != null) queueNetworkChange();
                    else reconcile();
                } else {
                    queueNetworkChange();
                }
            });
        }
        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
            execute(() -> {
                PhysicalLink link = links.get(network);
                if (link == null) return;
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        && (link.capabilities == null
                            || !link.capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))) {
                    handoff.networkValidated(network);
                }
                link.capabilities = capabilities;
                queueNetworkChange();
            });
        }
        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            execute(() -> {
                PhysicalLink link = links.get(network);
                if (link == null) return;
                link.properties = properties;
                queueNetworkChange();
            });
        }
        @Override public void onBlockedStatusChanged(Network network, boolean blocked) {
            execute(() -> {
                PhysicalLink link = links.get(network);
                if (link == null) return;
                link.blocked = blocked;
                queueNetworkChange();
            });
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        store = new SessionStore(this);
        networkManager = getSystemService(ConnectivityManager.class);
        api = new LizercoolApi(store::deviceId, networkManager, versionName(), () -> true);
        alarmManager = getSystemService(AlarmManager.class);
        getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel(CHANNEL, "VPN Lizercool", NotificationManager.IMPORTANCE_LOW));
        networkManager.registerNetworkCallback(new NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), networks);
        runningService = this;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (STOP.equals(action)) {
            stopQueued = true;
            requested.set(null);
        }
        if (Build.VERSION.SDK_INT < 29 && SERVICE_INTERFACE.equals(action)) legacyAlwaysOn = true;
        boolean restore = action == null || SERVICE_INTERFACE.equals(action);
        boolean connecting = CONNECT.equals(action) || CONNECT_SAVED.equals(action);
        Request next = null;
        if (connecting || restore || CHECK_EXPIRY.equals(action)) {
            State last = state;
            boolean starting = last == State.OFF || last == State.FAILED && current == null;
            startForeground(NOTIFICATION_ID, notification(starting ? State.STARTING : last, starting ? "" : detail, true));
            getSystemService(NotificationManager.class).cancel(FAILURE_NOTIFICATION_ID);
            if (CONNECT.equals(action)) next = requested.getAndSet(null);
        }
        Request connect = next;
        Uri alarm = intent == null ? null : intent.getData();
        execute(() -> {
            try {
                handleCommand(action, restore, connect, alarm, startId);
            } finally {
                if (connecting) connectQueued = false;
                if (STOP.equals(action)) stopQueued = false;
                if (connecting || STOP.equals(action)) MAIN.post(() -> notifyObservers(state));
            }
        });
        return START_STICKY;
    }

    private void handleCommand(String action, boolean restore, Request connect, Uri alarm, int startId) {
        if (disposed) return;
        boolean firstCommand = processedStartId == 0;
        processedStartId = startId;
        if (STOP.equals(action)) {
            update(State.STOPPING);
            if (systemAlwaysOn()) blockTraffic("Отключено вручную · для подключения нажмите «Подключить»");
            else disconnectManually();
        } else if (CONNECT.equals(action) || CONNECT_SAVED.equals(action)) {
            if (stopQueued) return;
            boolean savedServer = CONNECT_SAVED.equals(action);
            boolean replacing = current != null;
            if (replacing && (savedServer || (connect != null && current.fingerprint.equals(connect.fingerprint)
                    && current.session.equals(connect.session)))) return;
            if (!replacing && state != State.BLOCKED && state != State.PROTECTING) {
                publish(State.STARTING, "Проверяем подписку и выбранный сервер");
            }
            SessionStore.Session saved = store.session();
            if (savedServer) {
                if (saved.unavailable() || saved.cookie().isEmpty()) {
                    String reason = saved.unavailable() ? "Хранилище Android недоступно · попробуйте снова"
                        : "Войдите по ключу в Lizercool";
                    if (store.protectAfterRestart() || systemAlwaysOn()) blockTraffic(reason);
                    else end(State.FAILED, true, reason);
                    return;
                }
                connect = new Request(null, store.selectedServer(), store.policy(), null, saved.cookie());
            } else if (connect == null || saved.unavailable() || !connect.session.equals(saved.cookie())) {
                if (current == null && state != State.BLOCKED && state != State.PROTECTING) restoreProtection();
                return;
            }
            boolean guarded = connect.policy.killSwitch || systemAlwaysOn();
            if (!rememberProtection(guarded)) {
                protectionSaveFailed("Подключение отменено");
                return;
            }
            if (!clearRuntime()) {
                stopUnconfirmed("Подключение отменено");
                return;
            }
            lastProvider = connect.server == null ? RoutePolicy.ProviderRouting.EMPTY : connect.server.routing();
            current = new Request(connect.server, connect.fingerprint, connect.policy.withProvider(lastProvider), connect.lease, connect.session);
            reconnecting = replacing;
            activeServer = connect.server;
            publishConnecting("Проверяем подписку и выбранный сервер");
            reconcile();
        } else if (CHECK_EXPIRY.equals(action)) {
            if (current != null && alarm != null && alarm.equals(expiryToken)) checkExpiry();
            else if (firstCommand && current == null) restoreProtection();
        } else if (restore) {
            if (current == null && state != State.BLOCKED && state != State.PROTECTING) restoreProtection();
            else checkExpiry();
        } else if (CONFIGURE.equals(action)) {
            RoutePolicy next = store.policy().withProvider(lastProvider);
            if (current == null) {
                if (!next.killSwitch && !systemAlwaysOn()) disconnectManually();
                else if (tun != null) refreshGuard(next);
                return;
            }
            if (!rememberProtection(next.killSwitch || systemAlwaysOn())) {
                protectionSaveFailed("Изменение маршрутов отменено");
                return;
            }
            RoutePolicy before = current.policy;
             current = new Request(current.server, current.fingerprint, next, current.lease, current.session);
            if (!authorized) {
                waitForNetwork("Проверяем подписку и выбранный сервер");
                reconcile();
                return;
            }
            if (!next.rules.equals(before.rules) || !next.services.equals(before.services)
                    || next.fallback != before.fallback || next.dns != before.dns
                    || !next.catalog.equals(before.catalog)) {
                var running = handoff.running();
                if (running != null) startCore(running);
                else {
                    if (next.killSwitch || systemAlwaysOn()) refreshGuard(next);
                    reconcile();
                }
            } else if (next.killSwitch != before.killSwitch && (guardNetwork != null || !coreRunning)) {
                waitForNetwork();
            }
        }
    }

    private String versionName() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (PackageManager.NameNotFoundException unavailable) { return ""; }
    }

    private void verifySubscription() {
        if (disposed || current == null || stopQueued || subscriptionChecking) return;
        if (current.lease != null && !current.lease.validAt(SystemClock.elapsedRealtime())) {
            pauseForRenewal();
            return;
        }
        long generation = connectionGeneration;
        String session = current.session;
        String fingerprint = current.fingerprint;
        subscriptionChecking = true;
        SubscriptionCheck.request(api, store, session, fingerprint, false, result -> {
            execute(() -> {
                if (disposed || connectionGeneration != generation || current == null || stopQueued) return;
                subscriptionChecking = false;
                applySubscription(session, fingerprint, result, true);
            });
            MAIN.post(() -> {
                for (Observer observer : observers) observer.subscriptionChanged(session);
            });
        });
    }

    private void applySubscription(String session, String retained, SubscriptionCheck.Result result, boolean serviceCheck) {
        if (disposed || current == null || stopQueued || !current.session.equals(session)) return;
        String fingerprint = current.fingerprint;
        boolean mayBeTruncated = result.servers() != null && result.servers().size() == Xray.MAX_SERVERS && !fingerprint.equals(retained);
        String revoked = result.revokedReason(mayBeTruncated || fingerprint.isEmpty() ? null : fingerprint);
        if (!revoked.isEmpty()) {
            accessLost(revoked);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        Xray.Server server = current.server;
        if (serviceCheck && server == null) {
            if (result.servers() != null && result.servers().isEmpty()) {
                accessLost(result.notice().isEmpty() ? "В подписке нет доступных серверов" : result.notice());
                return;
            }
            server = result.serverForStartup(fingerprint, now);
        }
        if (serviceCheck && server != null && result.servers() != null) {
            for (var verified : result.servers()) if (verified.fingerprint().equals(server.fingerprint())) {
                server = verified;
                break;
            }
        }
        AccessLease confirmed = serviceCheck && server != null ? result.confirmedLease(server.fingerprint(), now) : null;
        boolean routingChanged = confirmed != null && !lastProvider.equals(server.routing());
        if (confirmed == null && current.lease != null && !current.lease.validAt(now)) {
            pauseForRenewal();
            return;
        }
        AccessLease accountLimit = result.account() == null ? null : result.account().lease();
        AccessLease next = confirmed;
        if (next == null && current.lease != null && accountLimit != null
                && accountLimit.deadline() < current.lease.deadline()) next = accountLimit;
        if (next != null) {
            if (fingerprint.isEmpty()) store.selectedServer(session, server.fingerprint());
            if (confirmed != null) {
                lastProvider = server.routing();
                if (routingChanged || !authorized) {
                    VpnLog.add(lastProvider.partial() ? VpnLog.Event.PROVIDER_PARTIAL :
                        lastProvider.rules().isEmpty() ? VpnLog.Event.PROVIDER_EMPTY : VpnLog.Event.PROVIDER_ROUTING);
                    if (lastProvider.torrentBypassIgnored()) VpnLog.add(VpnLog.Event.PROVIDER_TORRENT_IGNORED);
                }
            }
            current = new Request(server, server.fingerprint(), current.policy.withProvider(lastProvider), next, session);
            activeServer = server;
            SocketTarget target = socketTarget;
            if (target != null && !target.guardOnly) socketTarget = new SocketTarget(this, target.network, next);
            checkExpiry();
            if (current == null) return;
        }
        if (!serviceCheck) return;
        cancel(subscriptionTimer);
        subscriptionTimer = schedule(this::reconcileSubscription,
            confirmed != null ? SUBSCRIPTION_INTERVAL_MS : SUBSCRIPTION_RETRY_MS);
        if (!authorized) {
            if (confirmed == null) {
                String reason = result.notice().isEmpty() ? "Не удалось подтвердить подписку" : result.notice();
                waitForNetwork(reason + " · Повторим проверку автоматически");
                reconcile();
                return;
            }
            authorized = true;
            handoff.begin();
            reconcile();
        } else if (routingChanged && current != null) {
            var running = handoff.running();
            if (running != null) startCore(running);
            else { refreshGuard(current.policy); reconcile(); }
        }
    }

    private void restoreProtection() {
        if (store.protectAfterRestart() || systemAlwaysOn()) blockTraffic(REVALIDATE);
        else end(State.OFF, true);
    }

    private boolean rememberProtection(boolean enabled) {
        boolean saved = store.protectAfterRestart(enabled);
        if (!saved) VpnLog.add(VpnLog.Event.PROTECTION_STORAGE_FAILED);
        return saved;
    }

    private void protectionSaveFailed(String action) {
        String reason = PROTECTION_NOT_SAVED + " · " + action;
        if (tun != null || systemAlwaysOn()) blockTraffic(reason);
        else end(State.FAILED, true, reason);
    }

    private void disconnectManually() {
        if (!clearRuntime()) {
            stopUnconfirmed("Отключено вручную");
            return;
        }
        boolean saved = store.protectAfterRestart(false);
        if (!saved) VpnLog.add(VpnLog.Event.PROTECTION_STOP_STORAGE_FAILED);
        finishEnd(State.OFF, true, saved ? "" :
            "VPN отключён. Не удалось сохранить сброс Kill Switch. Восстановление защиты могло остаться включённым.");
    }

    private void update(State next) {
        publish(next, "");
    }

    private void publish(State next, String reason) {
        if (state == next && detail.equals(reason)) return;
        VpnLog.add(switch (next) {
            case OFF -> VpnLog.Event.STOPPED;
            case STARTING -> VpnLog.Event.STARTING;
            case RECONNECTING -> VpnLog.Event.RECONNECTING;
            case STOPPING -> VpnLog.Event.STOPPING;
            case CONNECTED -> VpnLog.Event.CONNECTED;
            case WAITING -> VpnLog.Event.WAITING;
            case PROTECTING -> VpnLog.Event.PROTECTING;
            case BLOCKED -> VpnLog.Event.BLOCKED;
            case FAILED -> VpnLog.Event.FAILED;
        });
        detail = reason;
        state = next;
        MAIN.post(() -> {
            if (state != next || !detail.equals(reason)) return;
            notifyObservers(next);
            if (disposed || next == State.OFF) return;
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(next, reason, true));
        });
    }

    private static void notifyObservers(State current) {
        for (Observer observer : observers) observer.changed(current);
    }

    private void publishConnecting(String reason) {
        publish(reconnecting ? State.RECONNECTING : State.STARTING, reason);
    }

    private void checkExpiry() {
        cancelExpiry();
        if (disposed || current == null || current.lease == null) return;
        long now = SystemClock.elapsedRealtime();
        if (!current.lease.validAt(now)) {
            pauseForRenewal();
            return;
        }
        expiry = schedule(this::checkExpiry, current.lease.deadline() - now);
        expiryToken = Uri.parse("lizercool:expiry/" + UUID.randomUUID());
        expiryAlarm = PendingIntent.getForegroundService(this, 2, new Intent(this, TunnelService.class)
            .setAction(CHECK_EXPIRY).setData(expiryToken), PendingIntent.FLAG_IMMUTABLE);
        try { alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, current.lease.deadline(), expiryAlarm); }
        catch (RuntimeException unavailable) { VpnLog.add(VpnLog.Event.EXPIRY_ALARM_FAILED); }
    }

    private void cancelExpiry() {
        cancel(expiry);
        expiry = null;
        expiryToken = null;
        if (expiryAlarm != null) {
            try { alarmManager.cancel(expiryAlarm); expiryAlarm.cancel(); }
            catch (RuntimeException unavailable) { VpnLog.add(VpnLog.Event.EXPIRY_ALARM_FAILED); }
            expiryAlarm = null;
        }
    }

    private Notification notification(State state, String reason, boolean ongoing) {
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), flags);
        int title = switch (state) {
            case OFF -> R.string.vpn_notification_off;
            case STARTING -> R.string.vpn_notification_starting;
            case CONNECTED -> R.string.vpn_notification_connected;
            case RECONNECTING -> R.string.vpn_notification_reconnecting;
            case WAITING -> R.string.vpn_notification_waiting;
            case PROTECTING -> R.string.vpn_tile_protecting;
            case BLOCKED -> R.string.vpn_notification_blocked;
            case STOPPING -> R.string.vpn_notification_stopping;
            case FAILED -> R.string.vpn_tile_failed;
        };
        String text = reason;
        if (state == State.BLOCKED && text.endsWith(BLOCKED_SUFFIX)) {
            text = text.substring(0, text.length() - BLOCKED_SUFFIX.length());
        }
        if (text.isEmpty()) {
            text = switch (state) {
                case STARTING -> getString(R.string.vpn_notification_starting_hint);
                case WAITING -> getString(R.string.vpn_notification_waiting_hint);
                case PROTECTING -> getString(R.string.vpn_notification_protecting_hint);
                case BLOCKED -> getString(R.string.vpn_notification_blocked_hint);
                case FAILED -> getString(R.string.vpn_notification_failed_hint);
                default -> "";
            };
        }
        int lineBreak = text.indexOf(" · ");
        var notification = new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_vpn_tile)
            .setColor(0xff5738d2).setCategory(Notification.CATEGORY_SERVICE)
            .setContentTitle(getString(title)).setShowWhen(false).setOnlyAlertOnce(true)
            .setContentIntent(open).setOngoing(ongoing).setAutoCancel(!ongoing);
        if (!text.isEmpty()) {
            notification.setContentText(lineBreak < 0 ? text : text.substring(0, lineBreak))
                .setStyle(new Notification.BigTextStyle().bigText(text.replace(" · ", "\n")));
        }
        if (ongoing) {
            boolean alwaysOn = systemAlwaysOn();
            PendingIntent action = alwaysOn
                ? PendingIntent.getActivity(this, 3, new Intent(android.provider.Settings.ACTION_VPN_SETTINGS), flags)
                : PendingIntent.getService(this, 1, new Intent(this, TunnelService.class).setAction(STOP), flags);
            int label = alwaysOn ? R.string.vpn_notification_settings : R.string.vpn_notification_disconnect;
            notification.addAction(new Notification.Action.Builder(null, getString(label), action).build());
        }
        return notification.build();
    }

    private void queueNetworkChange() {
        if (disposed || networkChange != null) return;
        networkChange = schedule(() -> {
            networkChange = null;
            if (current != null) {
                if (guardNetwork != null && (current.policy.killSwitch || systemAlwaysOn())) refreshGuard(current.policy);
                reconcile();
            } else if (tun != null && (state == State.BLOCKED || state == State.PROTECTING)) {
                refreshGuard(store.policy().withProvider(lastProvider));
            }
        }, 120);
    }

    private void reconcileSubscription() {
        subscriptionTimer = null;
        reconcile();
    }

    private void reconcile() {
        cancel(retry);
        retry = null;
        if (disposed || current == null || stopQueued) return;
        if (current.lease != null && !current.lease.validAt(SystemClock.elapsedRealtime())) {
            pauseForRenewal();
            return;
        }
        if (!authorized && (current.policy.killSwitch || systemAlwaysOn())) {
            if (!guardReady()) return;
            refreshGuard(current.policy);
        }
        var candidates = new ArrayList<NetworkHandoff.Candidate<Network>>();
        for (var entry : links.entrySet()) {
            PhysicalLink link = entry.getValue();
            NetworkCapabilities caps = link.capabilities;
            LinkProperties properties = link.properties;
            if (caps == null || properties == null || link.blocked
                    || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                    || (Build.VERSION.SDK_INT >= 28 && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED))) {
                continue;
            }
            boolean preferred = isPreferred(caps);
            var addresses = properties.getLinkAddresses().stream()
                .map(LinkAddress::toString).collect(Collectors.toSet());
            if (addresses.isEmpty()) continue;
            var defaultRoutes = properties.getRoutes().stream().filter(RouteInfo::isDefaultRoute)
                .map(RouteInfo::toString).collect(Collectors.toSet());
            var path = new NetworkHandoff.Path<>(entry.getKey(), bootstrapDns(properties),
                properties.getInterfaceName(), addresses, defaultRoutes);
            candidates.add(new NetworkHandoff.Candidate<>(path,
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), preferred));
        }
        if (candidates.isEmpty()) {
            cancel(subscriptionTimer);
            subscriptionTimer = null;
        } else if (subscriptionTimer == null && !subscriptionChecking) {
            if (!authorized) publishConnecting("Проверяем подписку и выбранный сервер");
            verifySubscription();
        }
        var previouslyRunning = handoff.running();
        var decision = handoff.decide(candidates, SystemClock.elapsedRealtime());
        switch (decision.action()) {
            case WAIT -> waitForNetwork(OFFLINE);
            case START -> startCore(decision.path());
            case DEFER -> {
                if (previouslyRunning != null && handoff.running() == null) waitForNetwork();
                if (current != null) retry = schedule(this::reconcile, decision.delayMs());
            }
            default -> {
                if (!authorized && candidates.isEmpty()) waitForNetwork(OFFLINE);
            }
        }
        var running = handoff.running();
        boolean preferredRunning = state == State.CONNECTED && candidates.stream().anyMatch(candidate ->
            candidate.preferred() && candidate.validated() && candidate.path().equals(running));
        if (preferredRunning) {
            releaseCellular();
        } else if (cellular == null && cellularDelay == null && current != null
                && (authorized || candidates.isEmpty())) {
            // Android normally brings mobile up itself. Only request it after a short grace period.
            cellularDelay = schedule(this::requestCellular, cellularRetry.delay(SystemClock.elapsedRealtime()));
        }
    }

    private boolean guardReady() {
        long now = SystemClock.elapsedRealtime();
        try {
            if (tun != null && routesInstalled()) return true;
            if (now >= guardRetryAt) {
                guardRetryAt = now + ROUTE_CONFIRM_TIMEOUT_MS;
                if (!stopCoreQuietly()) {
                    stopUnconfirmed("Не удалось восстановить защитный туннель");
                    return false;
                }
                replaceTun(NO_UPSTREAM);
            }
        } catch (IOException | RuntimeException unavailable) {
            VpnLog.add(VpnLog.Event.PROTECTION_FAILED);
        }
        publish(State.WAITING, "Блокировка не подтверждена Android · повторяем проверку");
        retry = schedule(this::reconcile, 500);
        return false;
    }

    private void requestCellular() {
        cellularDelay = null;
        if (disposed || current == null || stopQueued || cellular != null) return;
        var callback = new ConnectivityManager.NetworkCallback() {
            @Override public void onUnavailable() {
                execute(() -> {
                    if (cellular != this) return;
                    cellular = null;
                    retryCellular();
                });
            }
        };
        try {
            networkManager.requestNetwork(new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR).build(), callback, 15_000);
            cellular = callback;
        } catch (RuntimeException unavailable) {
            VpnLog.add(VpnLog.Event.CELLULAR_REQUEST_FAILED);
            retryCellular();
        }
    }

    private void retryCellular() {
        cellularRetry.failed(SystemClock.elapsedRealtime());
        reconcile();
    }

    private void releaseCellular() {
        cancel(cellularDelay);
        cellularDelay = null;
        cellularRetry.reset();
        var callback = cellular;
        cellular = null;
        if (callback != null) {
            try { networkManager.unregisterNetworkCallback(callback); }
            catch (IllegalArgumentException ignored) {} // The request may have timed out already.
        }
    }

    private static void cancel(ScheduledFuture<?> task) {
        if (task != null) task.cancel(false);
    }

    private void execute(Runnable task) {
        worker.execute(() -> runSafely(task));
    }

    private ScheduledFuture<?> schedule(Runnable task, long delayMs) {
        return worker.schedule(() -> runSafely(task), delayMs, TimeUnit.MILLISECONDS);
    }

    private void runSafely(Runnable task) {
        try { task.run(); }
        catch (RuntimeException | LinkageError failure) {
            VpnLog.add(VpnLog.Event.WORKER_FAILED);
            if (!disposed) {
                if (current != null) accessLost("Внутренняя ошибка VPN");
                else if (store.protectAfterRestart() || systemAlwaysOn()) blockTraffic("Внутренняя ошибка VPN");
                else end(State.FAILED, true, "Внутренняя ошибка VPN");
            }
        }
    }

    static List<String> bootstrapDns(LinkProperties link) {
        var servers = new LinkedHashSet<String>();
        if (link != null) for (InetAddress dns : link.getDnsServers()) {
            String address = dns.getHostAddress();
            servers.add(address.contains(":") ? "[" + address + "]:53" : address + ":53");
        }
        if (servers.isEmpty()) return Arrays.asList("1.1.1.1:53", "[2606:4700:4700::1111]:53");
        return Collections.unmodifiableList(new ArrayList<>(servers));
    }

    static void installBootstrapDns(libXray.DialerController protector, List<String> servers, int offset) throws Exception {
        Exception last = null;
        for (int i = 0; i < servers.size(); i++) {
            try {
                LibXray.setDNS(protector, servers.get((offset + i) % servers.size()));
                return;
            } catch (Exception unavailable) { last = unavailable; }
        }
        throw new IOException("Не удалось настроить DNS VPN", last);
    }

    private void ensureTun(Network[] upstream) throws IOException {
        if (tun != null && setUnderlyingNetworks(upstream)) return;
        replaceTun(upstream);
    }

    private void replaceTun(Network[] upstream) throws IOException {
        ParcelFileDescriptor replacement = new Builder().setSession("Lizercool").setMtu(1400)
            .addAddress(VPN4, 30).addAddress(VPN6, 126)
            .addRoute("0.0.0.0", 0).addRoute("::", 0)
            .addDnsServer(Xray.TUN_DNS).addDnsServer(Xray.TUN_DNS6).setBlocking(false).setUnderlyingNetworks(upstream).establish();
        if (replacement == null) throw new IOException("No TUN");
        closeTun();
        tun = replacement;
    }

    private void startCore(NetworkHandoff.Path<Network> path) {
        reconnecting |= state == State.CONNECTED;
        publishConnecting("Android применяет маршруты VPN");
        socketTarget = null;
        handoff.starting(path);
        try {
            stopCore();
            ensureTun(new Network[]{path.network()});
            awaitRoutes(() -> resolveAndLaunch(path), () -> retryCore(path, "Android не подтвердил маршруты VPN"));
        } catch (Exception | LinkageError failure) {
            retryCore(path, "Не удалось открыть туннель Android");
        }
    }

    private void resolveAndLaunch(NetworkHandoff.Path<Network> path) {
        if (current == null) return;
        publishConnecting("Определяем адрес VPN-сервера");
        Xray.Server server = current.server;
        long generation = ++peerDnsGeneration;
        peerDnsTask = peerDnsIo.submit(() -> {
            Xray.ResolvedServer resolved;
            try { resolved = Xray.resolveServer(server.outbound(), path.network()::getAllByName); }
            catch (Exception | LinkageError invalid) { resolved = null; }
            Xray.ResolvedServer configuration = resolved;
            execute(() -> {
                if (disposed || current == null || generation != peerDnsGeneration) return;
                peerDnsTask = null;
                if (configuration == null) retryCore(path, "Не удалось подготовить подключение к серверу");
                else launchCore(path, configuration);
            });
        });
    }

    private void launchCore(NetworkHandoff.Path<Network> path, Xray.ResolvedServer server) {
        startNative(path, server, current != null && (current.policy.killSwitch || systemAlwaysOn()));
    }

    private void startNative(NetworkHandoff.Path<Network> path, Xray.ResolvedServer server,
                             boolean preflight) {
        if (current == null || stopQueued) return;
        if (!current.lease.validAt(SystemClock.elapsedRealtime())) {
            pauseForRenewal();
            return;
        }
        try {
            int port = ProxyGet.loopbackPort();
            String password = UUID.randomUUID().toString();
            socketTarget = new SocketTarget(this, path.network(), current.lease);
            // Registration appends to Xray's global list. Change the target rather than adding a callback at each reconnect.
            if (!protectorRegistered) {
                LibXray.registerDialerController(PROTECTOR);
                protectorRegistered = true;
            }
            installBootstrapDns(PROTECTOR, path.dnsServers(), handoff.dnsOffset(path));
            if (preflight) {
                try (var borrowed = ParcelFileDescriptor.dup(tun.getFileDescriptor())) {
                    if (Build.VERSION.SDK_INT >= 30) {
                        int flags = Os.fcntlInt(borrowed.getFileDescriptor(), OsConstants.F_GETFL, 0);
                        Os.fcntlInt(borrowed.getFileDescriptor(), OsConstants.F_SETFL, flags | OsConstants.O_NONBLOCK);
                    }
                    var config = Xray.guardConfig(current.policy, borrowed.getFd(), server, port, password);
                    coreRunning = true;
                    Xray.start(config);
                }
            } else {
                // Xray duplicates a valid descriptor. Keep the service's master TUN FD out of the native call.
                try (var borrowed = ParcelFileDescriptor.dup(tun.getFileDescriptor())) {
                    if (Build.VERSION.SDK_INT >= 30) {
                        int flags = Os.fcntlInt(borrowed.getFileDescriptor(), OsConstants.F_GETFL, 0);
                        Os.fcntlInt(borrowed.getFileDescriptor(), OsConstants.F_SETFL, flags | OsConstants.O_NONBLOCK);
                    }
                    var config = Xray.config(server, current.policy, borrowed.getFd(), port, password);
                    coreRunning = true;
                    Xray.start(config);
                }
            }
            if (!current.lease.validAt(SystemClock.elapsedRealtime())) {
                pauseForRenewal();
                return;
            }
            health = new Health(path, port, password, new ProxyGet.Cancellation(), preflight ? server : null);
            publishConnecting(preflight ? "Проверяем ответ сервера через VPN" : "Проверяем туннель и DNS");
            checkHealth(health);
        } catch (Exception | LinkageError failure) {
            // Core errors can contain subscription credentials. UI exposes a state only.
            retryCore(path, "Xray не запустился · повторяем подключение");
        }
    }

    private void checkHealth(Health probe) {
        if (current == null || health != probe) return;
        if (!current.lease.validAt(SystemClock.elapsedRealtime())) {
            pauseForRenewal();
            return;
        }
        healthIo.execute(() -> {
            boolean ready = probeEndpoints(probe);
            boolean dnsReady = !ready || probe.preflightServer != null || tunnelDnsResponds(probe, false);
            boolean domesticReady = !ready || probe.preflightServer != null || tunnelDnsResponds(probe, true);
            execute(() -> {
                if (health == probe && !domesticReady) VpnLog.add(VpnLog.Event.DOMESTIC_DNS_FAILED);
                finishHealth(probe, ready, dnsReady);
            });
        });
    }

    private boolean probeEndpoints(Health probe) {
        for (PingEndpoint endpoint : PingEndpoint.values()) {
            if (probe.cancellation.cancelled()) return false;
            try {
                ProxyGet.measure(probe.port, Xray.probeUser(0), probe.password, new URL(endpoint.url()), probe.cancellation);
                return true;
            } catch (Exception | LinkageError unavailable) {
                // An unavailable check endpoint does not establish that the VPN node is down.
            }
        }
        return false;
    }

    private boolean tunnelDnsResponds(Health probe, boolean domestic) {
        // Bind to this VPN before sending to its virtual DNS address, even during a handoff.
        try {
            Network vpn = networkManager.getActiveNetwork();
            if (vpn == null || !routesInstalled(vpn) || probe.cancellation.cancelled()) return false;
            try (var socket = new java.net.DatagramSocket()) {
                vpn.bindSocket(socket);
                socket.connect(InetAddress.getByName(Xray.TUN_DNS), 53);
                return domestic ? TunnelDnsProbe.domestic(socket) : TunnelDnsProbe.query(socket);
            }
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    private void finishHealth(Health probe, boolean ready, boolean dnsReady) {
        if (disposed || health != probe || current == null || stopQueued) return;
        if (!current.lease.validAt(SystemClock.elapsedRealtime())) {
            pauseForRenewal();
        } else if (ready && probe.preflightServer != null) {
            if (!stopCoreQuietly() || !routesInstalled()) {
                retryCore(probe.path, "Android не подтвердил маршруты VPN");
                return;
            }
            startNative(probe.path, probe.preflightServer, false);
        } else if (!dnsReady) {
            reconnecting |= state == State.CONNECTED;
            publishConnecting("Нет ответа DNS через туннель");
            if (++healthFailures < 2) healthTimer = schedule(() -> checkHealth(probe), 1_000);
            else retryCore(probe.path, "DNS через туннель недоступен");
        } else if (ready) {
            boolean firstConnected = state != State.CONNECTED;
            healthFailures = 0;
            reconnecting = false;
            handoff.connected(probe.path);
            update(State.CONNECTED);
            if (firstConnected) diagnoseDomesticHttps(probe);
            healthTimer = schedule(() -> checkHealth(probe), HEALTH_INTERVAL_MS);
            reconcile();
        } else if ((!(current.policy.killSwitch || systemAlwaysOn()) || state != State.CONNECTED) && ++healthFailures < 2) {
            healthTimer = schedule(() -> checkHealth(probe), 1_000);
        } else {
            retryCore(probe.path, NODE_UNAVAILABLE);
        }
    }

    // Fixed public endpoints only. No browsing history or credentials in logs.
    private void diagnoseDomesticHttps(Health probe) {
        Network vpn = networkManager.getActiveNetwork();
        Network physical = probe.path.network();
        if (vpn == null || !routesInstalled(vpn)) return;
        peerDnsIo.execute(() -> {
            for (String host : new String[]{"ya.ru", "yandex.ru"}) {
                if (probe.cancellation.cancelled()) return;
                var tunnelResult = domesticHttps(vpn, host, false);
                if (probe.cancellation.cancelled()) return;
                var physicalResult = domesticHttps(physical, host, true);
                execute(() -> {
                    if (disposed || health != probe || stopQueued || state != State.CONNECTED) return;
                    VpnLog.add(tunnelResult.event, tunnelResult.detail);
                    VpnLog.add(physicalResult.event, physicalResult.detail);
                });
            }
        });
    }

    private record DomesticResult(VpnLog.Event event, String detail) {}
    private static final java.util.Set<String> DOMESTIC_PROBE_HOSTS =
        java.util.Collections.unmodifiableSet(new java.util.HashSet<>(java.util.Arrays.asList(
            "ya.ru", "www.ya.ru", "yandex.ru", "www.yandex.ru", "yandex.com", "www.yandex.com")));

    private static DomesticResult domesticHttps(Network network, String host, boolean physical) {
        String label = host;
        int redirects = 0;
        try {
            URL target = new URL("https://" + host + "/");
            for (int i = 0; i < 4; i++) {
                java.net.HttpURLConnection c = null;
                try {
                    c = (java.net.HttpURLConnection) network.openConnection(target, java.net.Proxy.NO_PROXY);
                    c.setInstanceFollowRedirects(false);
                    c.setUseCaches(false);
                    c.setConnectTimeout(4500);
                    c.setReadTimeout(4500);
                    c.setRequestMethod("GET");
                    c.setRequestProperty("Accept", "text/html");
                    int status = c.getResponseCode();
                    if (status >= 200 && status < 300) {
                        try (var body = c.getInputStream()) { body.read(); }
                        return new DomesticResult(physical ? VpnLog.Event.RU_PHYSICAL_OK : VpnLog.Event.RU_TUN_HTTPS_OK,
                            label + " · HTTP " + status + " · переходов " + redirects);
                    }
                    if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                        String location = c.getHeaderField("Location");
                        if (location != null) {
                            URL next = new URL(target, location);
                            if ("https".equals(next.getProtocol()) && next.getUserInfo() == null
                                    && (next.getPort() == -1 || next.getPort() == 443)
                                    && DOMESTIC_PROBE_HOSTS.contains(next.getHost().toLowerCase(java.util.Locale.ROOT))) {
                                redirects++;
                                target = next;
                                continue;
                            }
                        }
                        return new DomesticResult(physical ? VpnLog.Event.RU_PHYSICAL_HTTP : VpnLog.Event.RU_TUN_HTTP,
                            label + " · HTTP " + status + " · переход не проверен");
                    }
                    return new DomesticResult(physical ? VpnLog.Event.RU_PHYSICAL_HTTP : VpnLog.Event.RU_TUN_HTTP,
                        label + " · HTTP " + status);
                } finally {
                    if (c != null) c.disconnect();
                }
            }
            return new DomesticResult(physical ? VpnLog.Event.RU_PHYSICAL_HTTP : VpnLog.Event.RU_TUN_HTTP,
                label + " · превышен лимит переходов");
        } catch (java.net.UnknownHostException failure) {
            return new DomesticResult(physical ? VpnLog.Event.RU_PHYSICAL_DNS : VpnLog.Event.RU_TUN_DNS, label);
        } catch (javax.net.ssl.SSLException failure) {
            return new DomesticResult(physical ? VpnLog.Event.RU_PHYSICAL_TLS : VpnLog.Event.RU_TUN_TLS, label);
        } catch (IOException | RuntimeException failure) {
            return new DomesticResult(physical ? VpnLog.Event.RU_PHYSICAL_FAILED : VpnLog.Event.RU_TUN_HTTPS_FAILED, label);
        }
    }

    private static boolean isPreferred(NetworkCapabilities caps) {
        return caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
    }

    private void retryCore(NetworkHandoff.Path<Network> path, String reason) {
        VpnLog.add(VpnLog.Event.RETRY);
        reconnecting = true;
        PhysicalLink link = links.get(path.network());
        handoff.failed(path, link != null && isPreferred(link.capabilities), SystemClock.elapsedRealtime());
        if (NODE_UNAVAILABLE.equals(reason) && (link == null || link.capabilities == null
                || !link.capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))) {
            reason = "Интернет недоступен на текущей сети · повторим подключение";
        }
        waitForNetwork(reason);
        if (current != null) retry = schedule(this::reconcile, 0);
    }

    private boolean routesInstalled() {
        return routesInstalled(networkManager.getActiveNetwork());
    }

    private boolean routesInstalled(Network network) {
        if (network == null) return false;
        NetworkCapabilities capabilities = networkManager.getNetworkCapabilities(network);
        if (capabilities == null || !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false;
        if (Build.VERSION.SDK_INT >= 30) {
            int owner = capabilities.getOwnerUid();
            if (owner >= 0 && owner != android.os.Process.myUid()) return false;
        }
        LinkProperties link = networkManager.getLinkProperties(network);
        if (link == null) return false;
        boolean hasAddress4 = link.getLinkAddresses().stream().anyMatch(addr -> VPN4.equals(addr.getAddress().getHostAddress()));
        boolean hasAddress6 = link.getLinkAddresses().stream().anyMatch(addr -> java.util.Arrays.equals(addr.getAddress().getAddress(), VPN6_BYTES));
        boolean hasRoute4 = link.getRoutes().stream().anyMatch(route -> route.isDefaultRoute() && route.getDestination().getAddress() instanceof Inet4Address);
        boolean hasRoute6 = link.getRoutes().stream().anyMatch(route -> route.isDefaultRoute() && route.getDestination().getAddress() instanceof Inet6Address);
        boolean dns4 = link.getDnsServers().stream().anyMatch(address -> Xray.TUN_DNS.equals(address.getHostAddress()));
        boolean dns6 = link.getDnsServers().stream().anyMatch(address -> address instanceof Inet6Address
            && address.equals(tunnelDns6));
        return hasAddress4 && hasAddress6 && hasRoute4 && hasRoute6 && dns4 && dns6;
    }

    private void awaitRoutes(Runnable confirmed, Runnable failed) {
        awaitRoutes(confirmed, failed, SystemClock.elapsedRealtime() + ROUTE_CONFIRM_TIMEOUT_MS);
    }

    private void awaitRoutes(Runnable confirmed, Runnable failed, long deadline) {
        routeConfirmation = null;
        if (disposed || tun == null) return;
        if (routesInstalled()) confirmed.run();
        else if (SystemClock.elapsedRealtime() >= deadline) failed.run();
        else routeConfirmation = schedule(() -> awaitRoutes(confirmed, failed, deadline), 100);
    }

    private void waitForNetwork() {
        waitForNetwork("");
    }

    private void waitForNetwork(String reason) {
        reconnecting |= state == State.CONNECTED;
        if (guardNetwork != null && current != null && (current.policy.killSwitch || systemAlwaysOn())) {
            refreshGuard(current.policy);
            confirmBlocked(reason);
            return;
        }
        if (!stopCoreQuietly()) {
            clearRuntime();
            stopUnconfirmed(reason);
            return;
        }
        if (current.policy.killSwitch || systemAlwaysOn()) {
            try {
                ensureTun(NO_UPSTREAM);
                refreshGuard(current.policy);
                confirmBlocked(reason);
                return;
            } catch (IOException | RuntimeException unavailable) {
                VpnLog.add(VpnLog.Event.PROTECTION_FAILED);
                publish(State.WAITING, "Android не подтвердил блокировку трафика");
                return;
            }
        } else {
            closeTun();
        }
        publish(State.WAITING, reason);
    }

    private void stopCore() throws Exception {
        guardNetwork = null;
        guardPolicy = null;
        socketTarget = null;
        cancel(routeConfirmation);
        cancel(healthTimer);
        ++peerDnsGeneration;
        if (peerDnsTask != null) peerDnsTask.cancel(true);
        peerDnsTask = null;
        routeConfirmation = healthTimer = null;
        if (health != null) health.cancellation.cancel();
        health = null;
        healthFailures = 0;
        if (coreStopUnconfirmed) throw new IOException("Native stop was not confirmed");
        if (!coreRunning) return;
        try {
            Xray.stop();
            coreRunning = false;
        } catch (Exception | LinkageError failure) {
            coreStopUnconfirmed = true;
            throw failure;
        }
    }

    private boolean stopCoreQuietly() {
        try {
            stopCore();
            return true;
        } catch (Exception | LinkageError ignored) {
            VpnLog.add(VpnLog.Event.WORKER_FAILED);
            return false;
        }
    }

    private void pauseForRenewal() {
        cancelExpiry();
        cancel(subscriptionTimer);
        subscriptionTimer = null;
        authorized = false;
        handoff.stop();
        current = new Request(current.server, current.fingerprint, current.policy, null, current.session);
        waitForNetwork("Проверяем срок действия подписки");
        if (current != null) reconcile();
    }

    private void accessLost(String reason) {
        if ((current != null && current.policy.killSwitch) || systemAlwaysOn()) {
            blockTraffic(reason);
        } else {
            if (!clearRuntime()) {
                stopUnconfirmed(reason);
                return;
            }
            finishEnd(State.FAILED, true, rememberProtection(false) ? reason : reason + " · " + PROTECTION_NOT_SAVED);
        }
    }

    private void blockTraffic(String reason) {
        if (!clearRuntime()) {
            stopUnconfirmed(reason);
            return;
        }
        String notice = rememberProtection(true) ? reason : reason + " · " + PROTECTION_NOT_SAVED;
        try {
            ensureTun(NO_UPSTREAM);
            refreshGuard(store.policy().withProvider(lastProvider));
            confirmBlocked(notice);
        } catch (IOException | RuntimeException unavailable) {
            VpnLog.add(VpnLog.Event.PROTECTION_FAILED);
            String failure = notice + " · Android не подтвердил блокировку";
            if (tun != null) publish(State.WAITING, failure);
            else end(State.FAILED, true, failure);
        }
    }

    private void stopUnconfirmed(String reason) {
        boolean saved = rememberProtection(true);
        try { replaceTun(NO_UPSTREAM); }
        catch (IOException | RuntimeException unavailable) { VpnLog.add(VpnLog.Event.PROTECTION_FAILED); }
        publish(State.FAILED, (reason.isEmpty() ? "" : reason + " · ")
            + "Xray не подтвердил остановку. Включите системную блокировку VPN и перезапустите приложение."
            + (saved ? "" : " · " + PROTECTION_NOT_SAVED));
    }

    // Select a usable physical network without turning off Android's full TUN routes.
    private void refreshGuard(RoutePolicy policy) {
        if (disposed || stopQueued || tun == null || coreStopUnconfirmed) return;
        Network selected = null;
        int best = -1;
        for (var entry : links.entrySet()) {
            PhysicalLink link = entry.getValue();
            var caps = link.capabilities;
            if (link.blocked || caps == null || link.properties == null
                    || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                    || link.properties.getLinkAddresses().isEmpty()
                    || (Build.VERSION.SDK_INT >= 28 && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED))) continue;
            int score = (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? 2 : 0)
                + (isPreferred(caps) ? 1 : 0);
            if (score > best || (score == best && entry.getKey().equals(guardNetwork))) {
                best = score;
                selected = entry.getKey();
            }
        }
        if (selected != null && selected.equals(guardNetwork) && guardPolicy != null
                && guardPolicy.catalog.equals(policy.catalog) && guardPolicy.provider.equals(policy.provider) && guardPolicy.dns == policy.dns
                && socketTarget != null && coreRunning) return;
        if (!stopCoreQuietly()) {
            stopUnconfirmed("Не удалось обновить Kill Switch");
            return;
        }
        try {
            if (selected == null) {
                ensureTun(NO_UPSTREAM);
                return;
            }
            ensureTun(new Network[]{selected});
            socketTarget = new SocketTarget(this, selected, null, true);
            if (!protectorRegistered) {
                LibXray.registerDialerController(PROTECTOR);
                protectorRegistered = true;
            }
            try (var borrowed = ParcelFileDescriptor.dup(tun.getFileDescriptor())) {
                if (Build.VERSION.SDK_INT >= 30) {
                    int flags = Os.fcntlInt(borrowed.getFileDescriptor(), OsConstants.F_GETFL, 0);
                    Os.fcntlInt(borrowed.getFileDescriptor(), OsConstants.F_SETFL, flags | OsConstants.O_NONBLOCK);
                }
                var config = Xray.guardConfig(policy, borrowed.getFd(), null, 0, "");
                coreRunning = true;
                Xray.start(config);
            }
            guardNetwork = selected;
            guardPolicy = policy;
            VpnLog.add(VpnLog.Event.GUARD_STARTED);
        } catch (Exception | LinkageError unavailable) {
            // Failure never closes the master TUN or falls back to unrestricted direct traffic.
            VpnLog.add(VpnLog.Event.GUARD_FAILED);
            if (!stopCoreQuietly()) stopUnconfirmed("Ошибка защитного ядра");
            else {
                try { ensureTun(NO_UPSTREAM); }
                catch (IOException | RuntimeException ignored) { VpnLog.add(VpnLog.Event.PROTECTION_FAILED); }
            }
        }
    }

    static void catalogChanged() {
        TunnelService service = runningService;
        if (service != null) service.execute(() -> {
            if (service.disposed || stopQueued) return;
            var next = service.store.policy().withProvider(service.lastProvider);
            if (service.current == null) {
                if (service.tun != null && (state == State.BLOCKED || state == State.PROTECTING))
                    service.refreshGuard(next);
                return;
            }
            var old = service.current;
            if (old.policy.catalog.equals(next.catalog)) return;
            service.current = new Request(old.server, old.fingerprint, old.policy.withCatalog(next.catalog), old.lease, old.session);
            var running = service.handoff.running();
            if (running != null && service.authorized) service.startCore(running);
            else if (old.policy.killSwitch || systemAlwaysOn()) service.refreshGuard(service.current.policy);
        });
    }

    private void confirmBlocked(String reason) {
        publish(State.PROTECTING, reason.isEmpty() ? "" : reason + " · Android применяет маршруты блокировки");
        awaitRoutes(() -> publish(State.BLOCKED, reason.isEmpty() ? "" : reason + BLOCKED_SUFFIX), () -> {
            VpnLog.add(VpnLog.Event.PROTECTION_FAILED);
            publish(State.WAITING, reason.isEmpty() ? "Android не подтвердил блокировку трафика" :
                reason + " · Android не подтвердил блокировку");
        });
    }

    private boolean clearRuntime() {
        boolean stopped = stopCoreQuietly();
        cancelExpiry();
        cancel(networkChange);
        cancel(retry);
        cancel(subscriptionTimer);
        subscriptionTimer = null;
        subscriptionChecking = false;
        networkChange = retry = null;
        releaseCellular();
        handoff.stop();
        reconnecting = false;
        guardRetryAt = 0;
        connectionGeneration++;
        authorized = false;
        current = null;
        activeServer = null;
        socketTarget = null;
        try { LibXray.resetDNS(); }
        catch (RuntimeException | LinkageError ignored) { VpnLog.add(VpnLog.Event.WORKER_FAILED); }
        return stopped;
    }

    private void end(State next, boolean stopService) {
        end(next, stopService, "");
    }

    private void end(State next, boolean stopService, String reason) {
        if (!clearRuntime()) {
            stopUnconfirmed(reason);
            return;
        }
        finishEnd(next, stopService, reason);
    }

    private void finishEnd(State next, boolean stopService, String reason) {
        closeTun();
        publish(next, reason);
        if (stopService) {
            int stopId = processedStartId;
            MAIN.post(() -> {
                if (disposed || !stopSelfResult(stopId)) return;
                stopForeground(STOP_FOREGROUND_REMOVE);
                NotificationManager notifications = getSystemService(NotificationManager.class);
                if ((next == State.FAILED || !reason.isEmpty()) && notifications.areNotificationsEnabled()) {
                    notifications.notify(FAILURE_NOTIFICATION_ID, notification(next, reason, false));
                }
            });
        }
    }

    private void closeTun() {
        if (tun != null) {
            try { tun.close(); } catch (IOException ignored) {}
            tun = null;
        }
    }

    @Override public void onRevoke() {
        SocketTarget target = socketTarget;
        if (target != null && target.service == this) socketTarget = null;
        if (!disposed) execute(() -> {
            String reason = "Android отозвал разрешение VPN";
            if (!clearRuntime()) reason += " · Xray не подтвердил остановку";
            finishEnd(State.FAILED, true, rememberProtection(false) ? reason : reason + " · " + PROTECTION_NOT_SAVED);
        });
    }

    @Override public void onDestroy() {
        disposed = true;
        if (runningService == this) runningService = null;
        networkManager.unregisterNetworkCallback(networks);
        execute(() -> {
            if (current != null || tun != null || coreRunning) {
                boolean stopped = clearRuntime();
                closeTun();
                if (stopped && runningService == null) publish(State.OFF, "");
            }
            links.clear();
        });
        super.onDestroy();
    }
}
