package space.lizercool.vpn;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.animation.LinearInterpolator;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import space.lizercool.vpn.VpnIcon.Glyph;

public final class MainActivity extends Activity {
    private static final int VPN_PERMISSION = 23;
    private static final int NOTIFICATIONS_PERMISSION = 24;
    private static final int INSTALL_UPDATE = 25;
    private static final int MOTION_MS = 180;
    private static final long PING_ALL_TIMEOUT_MS = 180_000;
    private static final ExecutorService io = Executors.newSingleThreadExecutor();
    private static final ExecutorService updateIo = Executors.newSingleThreadExecutor();
    private static final UpdateSchedule updateSchedule = new UpdateSchedule();
    private static final Handler updateMain = new Handler(Looper.getMainLooper());
    private static WeakReference<MainActivity> updateObserver = new WeakReference<>(null);
    private static final Runnable retryUpdate = () -> {
        MainActivity activity = updateObserver.get();
        if (activity != null && activity.updatesEnabled()) activity.checkForUpdate(false);
    };
    private static boolean updateBusy;
    private static GitHubUpdates.Release updateOffer;
    private enum UpdatePhase { IDLE, AVAILABLE, DOWNLOADING, READY, INSTALLING, INSTALLED, DOWNLOAD_ERROR, INSTALL_ERROR }
    private static UpdatePhase updatePhase = UpdatePhase.IDLE;
    private static int updatePercent;
    private static String updateStatus = "";
    private static boolean updateDismissed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private static final int PRIMARY = 0xff5738d2;
    private int ink, muted, surface, card, border, accent, pale, primary, success, danger, liveSurface;
    private boolean awaitingVpnPermission;
    private String renderedPage = "";
    private LinearLayout updateBanner;
    private TextView updateProgressLabel;
    private ProgressBar updateProgress;
    private SessionStore store;
    private LizercoolApi api;
    private ProxyPingClient ping;
    private record PingRun(String session, List<Xray.Server> targets, boolean all, boolean automatic) {}
    private final Map<String, Integer> pingResults = new HashMap<>();
    private PingRun pingRun;
    private final Runnable pingDeadline = this::expirePing;
    private int pingCompleted;
    private String cookie = "";
    private boolean storageUnavailable;
    private String keyDraft = "";
    private LizercoolApi.Account account;
    private record SubscriptionSnapshot(String session, LizercoolApi.Account account, List<Xray.Server> servers) {}
    private static volatile SubscriptionSnapshot loadedSubscription;
    private List<Xray.Server> servers = Collections.emptyList();
    private int selected;
    private RoutePolicy policy;
    private boolean busy;
    private String page = "home";
    private String message = "";
    private LinearLayout body;
    private ScrollView contentScroll;
    private ListView serverList;
    private Button serverPingButton;
    private Button autoServerButton;
    private final TunnelService.Observer tunnelObserver = new TunnelService.Observer() {
        @Override public void changed(TunnelService.State next) {
            if ("home".equals(page) || "logs".equals(page) || cookie.isEmpty()
                    || !stoppedWarning().isEmpty()) render();
            else updateServerRows();
        }

        @Override public void subscriptionChanged(String session, SubscriptionCheck.Result result) {
            if (!isDestroyed() && cookie.equals(session) && !busy && (result.sessionExpired() || result.servers() != null)) {
                applyRefresh(session, result);
            }
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        store = new SessionStore(this);
        api = new LizercoolApi(store::deviceId, getSystemService(ConnectivityManager.class), versionName(),
            () -> TunnelService.requiresPhysicalNetwork() || store.protectAfterRestart());
        ping = new ProxyPingClient(this);
        policy = store.policy();
        if (state != null) {
            page = state.getString("page", "home");
            awaitingVpnPermission = state.getBoolean("awaitingVpnPermission");
        }
        loadSession();
    }

    private void loadSession() {
        busy = true;
        render();
        io.execute(() -> {
            SessionStore.Session saved = store.session();
            String prior = store.selectedServer();
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                storageUnavailable = saved.unavailable();
                cookie = saved.cookie();
                SubscriptionSnapshot snapshot = loadedSubscription;
                if (!cookie.isEmpty() && snapshot != null && snapshot.session.equals(cookie)) {
                    account = snapshot.account;
                    servers = snapshot.servers;
                    for (int i = 0; i < servers.size(); i++) {
                        if (servers.get(i).fingerprint().equals(prior)) { selected = i; break; }
                    }
                }
                busy = false;
                if (cookie.isEmpty()) render();
                else refresh();
            });
        });
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("page", page);
        state.putBoolean("awaitingVpnPermission", awaitingVpnPermission);
        super.onSaveInstanceState(state);
    }

    @Override public void onBackPressed() {
        switch (page) {
            case "ping", "logs", "about" -> show("settings");
            case "account" -> show("servers");
            case "key" -> { if (cookie.isEmpty()) super.onBackPressed(); else show("account"); }
            case "servers", "routes", "settings" -> show("home");
            default -> super.onBackPressed();
        }
    }

    @Override protected void onStart() {
        super.onStart();
        TunnelService.observe(tunnelObserver);
        if (("home".equals(page) && !busy) || "logs".equals(page) || "ping".equals(page) || "routes".equals(page)
                || !stoppedWarning().isEmpty()) render();
    }

    @Override protected void onStop() {
        TunnelService.removeObserver(tunnelObserver);
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        TunnelService.recheckExpiry();
        updateObserver = new WeakReference<>(this);
        confirmInstalledUpdate();
        renderUpdateBanner();
        if (updatesEnabled()) checkForUpdate(false);
    }

    @Override protected void onPause() {
        if (updateObserver.get() == this) {
            updateObserver.clear();
            updateMain.removeCallbacks(retryUpdate);
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        cancelPing();
        super.onDestroy();
    }

    private int dp(float size) { return Math.round(size * getResources().getDisplayMetrics().density); }

    private void colors() {
        boolean dark = store.dark();
        ink = dark ? 0xfff2f0fc : 0xff1a192a;
        muted = dark ? 0xffb6b4cd : 0xff595971;
        surface = dark ? 0xff11121c : 0xfff3f3f9;
        card = dark ? 0xff1b1d2b : Color.WHITE;
        border = dark ? 0xff3a3c52 : 0xffd8d7e7;
        accent = dark ? 0xffc4b4ff : PRIMARY;
        primary = dark ? 0xff694adc : PRIMARY;
        pale = dark ? 0xff31284e : 0xffeae4ff;
        success = dark ? 0xff8ce5b6 : 0xff166546;
        danger = dark ? 0xffffb4ba : 0xffa32338;
        liveSurface = dark ? 0xff17382f : 0xffddf5e8;
    }

    private int pageInset() {
        int width = getResources().getConfiguration().screenWidthDp;
        return dp(Math.max(20, (width - 560) / 2f));
    }

    private boolean motionEnabled() {
        return ValueAnimator.areAnimatorsEnabled();
    }

    private void clickable(View target, Runnable action) {
        target.setOnClickListener(v -> action.run());
        target.setFocusable(true);
        target.setForeground(new RippleDrawable(ColorStateList.valueOf(store.dark() ? 0x30ffffff : 0x205738d2),
            null, background(Color.WHITE, 14, false)));
    }

    private FrameLayout iconButton(Glyph glyph, String label, Runnable action) {
        var control = new FrameLayout(this);
        control.setMinimumWidth(dp(48));
        control.setMinimumHeight(dp(48));
        control.setContentDescription(label);
        control.addView(new VpnIcon(this, glyph, accent), new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
        clickable(control, action);
        return control;
    }

    private GradientDrawable background(int color, int radius, boolean stroke) {
        GradientDrawable value = new GradientDrawable();
        value.setColor(color);
        value.setCornerRadius(dp(radius));
        if (stroke) value.setStroke(dp(1), border);
        return value;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private void add(LinearLayout parent, View view, int top) {
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        parent.addView(view, params);
    }

    private Button button(String text, int bg, int fg, Runnable click) {
        Button view = new Button(this);
        view.setAllCaps(false);
        view.setText(text);
        view.setTextSize(15);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setMinimumHeight(dp(48));
        view.setPadding(dp(10), dp(6), dp(10), dp(6));
        var fill = new StateListDrawable();
        fill.addState(new int[]{-android.R.attr.state_enabled}, background(bg == primary ? pale : bg, 14, bg == card));
        fill.addState(new int[]{}, background(bg, 14, bg == card));
        view.setBackground(fill);
        clickable(view, click);
        view.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
            new int[]{muted, fg}));
        return view;
    }

    private LinearLayout card(String title, String detail, int bg) {
        LinearLayout view = column();
        view.setPadding(dp(16), dp(14), dp(16), dp(14));
        view.setBackground(background(bg, 16, bg == card));
        view.addView(text(title, 16, ink, true));
        if (!detail.isEmpty()) add(view, text(detail, 13, muted, false), 4);
        return view;
    }

    private void title(String name, String subtitle) {
        add(body, text(name, 31, ink, true), 6);
        if (!subtitle.isEmpty()) add(body, text(subtitle, 14, muted, false), 3);
    }

    private void show(String next) {
        if (next.equals(page)) return;
        page = next;
        message = "";
        render();
    }

    private static String stoppedWarning() {
        return TunnelService.state == TunnelService.State.OFF || TunnelService.state == TunnelService.State.FAILED
            ? TunnelService.detail : "";
    }

    private void render() {
        int previousScroll = contentScroll == null || !page.equals(renderedPage) ? 0 : contentScroll.getScrollY();
        int firstServerRow = serverList == null ? 0 : serverList.getFirstVisiblePosition();
        int firstServerTop = serverList == null || serverList.getChildCount() == 0 ? 0 : serverList.getChildAt(0).getTop();
        colors();
        LinearLayout root = column();
        root.setBackgroundColor(surface);
        getWindow().getDecorView().setSystemUiVisibility(store.dark() ? 0 :
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var system = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                view.setPadding(system.left, system.top, system.right, system.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        ScrollView scroll = new ScrollView(this);
        contentScroll = scroll;
        serverList = null;
        serverPingButton = null;
        autoServerButton = null;
        updateBanner = column();
        updateBanner.setPadding(pageInset(), dp(6), pageInset(), 0);
        updateBanner.setVisibility(View.GONE);
        root.addView(updateBanner, new LinearLayout.LayoutParams(-1, -2));
        scroll.setFillViewport(true);
        body = column();
        body.setPadding(pageInset(), dp(14), pageInset(), dp(16));
        boolean showServers = !cookie.isEmpty() && "servers".equals(page);
        if (showServers) {
            serverList = new ListView(this);
            serverList.setDivider(null);
            serverList.setSelector(android.R.color.transparent);
            serverList.setClipToPadding(false);
            root.addView(serverList, new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            scroll.addView(body);
            root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        }
        setContentView(root);
        root.requestApplyInsets();
        renderUpdateBanner();

        boolean showKey = cookie.isEmpty() || "key".equals(page);
        String warning = stoppedWarning();
        if (!warning.isEmpty() && (showKey || !"home".equals(page))) add(body, card(warning, "", pale), 0);
        if (showKey) {
            buildKey();
            return;
        }
        if (!message.isEmpty()) add(body, card(message, "", pale), 0);
        if (busy && !showServers) add(body, text("Загрузка…", 14, muted, false), 9);
        switch (page) {
            case "servers" -> buildServers();
            case "routes" -> buildRoutes();
            case "account" -> buildAccount();
            case "settings" -> buildSettings();
            case "ping" -> buildPing();
            case "logs" -> buildLogs();
            case "about" -> buildAbout();
            default -> buildHome();
        }
        boolean transition = !renderedPage.isEmpty() && !renderedPage.equals(page);
        root.addView(navigation(transition));
        if (serverList == null && previousScroll > 0) scroll.post(() -> scroll.scrollTo(0, previousScroll));
        if (transition && motionEnabled()) {
            View content = serverList == null ? scroll : serverList;
            content.setAlpha(0.72f);
            content.setTranslationY(dp(6));
            content.animate().alpha(1).translationY(0).setDuration(MOTION_MS).start();
        }
        renderedPage = page;
        if (serverList != null && (firstServerRow != 0 || firstServerTop != 0)) {
            serverList.setSelectionFromTop(Math.min(firstServerRow, serverList.getCount() - 1), firstServerTop);
        }
    }

    private enum Tab {
        HOME("home", "Главная", Glyph.SHIELD), SERVERS("servers", "Серверы", Glyph.SERVERS),
        ROUTES("routes", "Правила", Glyph.ROUTES), SETTINGS("settings", "Настройки", Glyph.SETTINGS);

        final String page;
        final String title;
        final Glyph icon;
        Tab(String page, String title, Glyph icon) {
            this.page = page;
            this.title = title;
            this.icon = icon;
        }
    }

    private View navigation(boolean transition) {
        LinearLayout rail = column();
        rail.setBackgroundColor(card);
        var divider = new View(this);
        divider.setBackgroundColor(border);
        rail.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
        LinearLayout nav = row();
        nav.setPadding(pageInset() - dp(12), dp(4), pageInset() - dp(12), dp(5));
        rail.addView(nav, new LinearLayout.LayoutParams(-1, -2));
        String currentTab = switch (page) {
            case "account" -> "servers";
            case "ping", "logs", "about" -> "settings";
            default -> page;
        };
        for (Tab tab : Tab.values()) {
            boolean active = tab.page.equals(currentTab);
            int foreground = active ? accent : muted;
            var item = column();
            item.setGravity(Gravity.CENTER);
            item.setPadding(dp(2), dp(4), dp(2), dp(4));
            item.setMinimumHeight(dp(60));
            item.setSelected(active);
            item.setContentDescription(tab.title);
            item.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            var pill = new FrameLayout(this);
            pill.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            if (active) pill.setBackground(background(pale, 16, false));
            pill.addView(new VpnIcon(this, tab.icon, foreground), new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
            item.addView(pill, new LinearLayout.LayoutParams(dp(52), dp(30)));
            TextView label = text(tab.title, 12, foreground, true);
            label.setGravity(Gravity.CENTER);
            label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            label.setMaxLines(2);
            add(item, label, 2);
            clickable(item, () -> show(tab.page));
            nav.addView(item, new LinearLayout.LayoutParams(0, -2, 1));
            if (active && transition && motionEnabled()) {
                pill.setScaleX(0.72f);
                pill.setAlpha(0.45f);
                pill.animate().scaleX(1f).alpha(1f).setDuration(MOTION_MS).start();
            }
        }
        return rail;
    }

    private void buildKey() {
        boolean replace = !cookie.isEmpty();
        if (replace) add(body, button("Назад", card, accent, () -> show("account")), 0);
        title(replace ? "Заменить ключ" : "Lizercool", replace ? "Новый ключ заменит текущий после проверки." :
            "Войдите по ключу из личного кабинета.");
        if (tunnelActive()) {
            String protection = TunnelService.detail.isEmpty() ? "Проверьте состояние VPN" : TunnelService.detail;
            add(body, card("Защита VPN", protection, pale), 12);
            add(body, button(disconnectLabel(), card, accent, this::disconnect), 8);
        }
        if (storageUnavailable) {
            add(body, card("Хранилище ключей временно недоступно", "", pale), 12);
            add(body, button("Повторить", primary, Color.WHITE, this::loadSession), 8);
            return;
        }
        EditText input = new EditText(this);
        input.setHint("Ключ Lizercool · rw_…");
        input.setSingleLine(true);
        input.setTextColor(ink);
        input.setHintTextColor(muted);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setText(keyDraft);
        input.setEnabled(!busy);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        input.setBackground(background(card, 13, true));
        add(body, input, 22);
        if (!message.isEmpty()) add(body, card(message, "", pale), 12);
        Button submit = button(busy ? "Проверяем…" : replace ? "Проверить и заменить" : "Войти", primary, Color.WHITE, () -> {
            String key = input.getText().toString().trim();
            acceptKey(key);
        });
        submit.setEnabled(!busy);
        add(body, submit, 12);
        add(body, button("Личный кабинет", card, accent, this::openCabinet), 10);
    }

    private void buildHome() {
        LinearLayout header = row();
        header.addView(text("Lizercool", 30, ink, true), new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(iconButton(store.dark() ? Glyph.SUN : Glyph.MOON,
            store.dark() ? "Включить светлую тему" : "Включить тёмную тему", () -> {
                store.dark(!store.dark());
                render();
            }));
        body.addView(header);

        TunnelService.State state = TunnelService.state;
        boolean waitingToStart = awaitingVpnPermission || TunnelService.connectQueued();
        if (waitingToStart && (state == TunnelService.State.OFF || state == TunnelService.State.FAILED)) {
            state = TunnelService.State.STARTING;
        }
        if (TunnelService.stopQueued()) state = TunnelService.State.STOPPING;
        boolean moving = switch (state) {
            case STARTING, RECONNECTING, WAITING, PROTECTING, STOPPING -> true;
            default -> false;
        };
        boolean retrying = state == TunnelService.State.BLOCKED && TunnelService.activeServer != null;
        String heading = switch (state) {
            case STARTING -> "Подключение";
            case CONNECTED -> "Подключено";
            case RECONNECTING, WAITING -> "Переподключение";
            case PROTECTING -> "Включаем защиту";
            case BLOCKED -> retrying ? "Переподключение" : "Трафик заблокирован";
            case STOPPING -> "Отключение";
            case FAILED -> "Ошибка подключения";
            case OFF -> "Отключено";
        };
        String detail = TunnelService.detail.isEmpty() || waitingToStart || state == TunnelService.State.STOPPING ? switch (state) {
            case STARTING -> awaitingVpnPermission ? "Подтвердите подключение в Android" : "Устанавливаем VPN-соединение";
            case CONNECTED -> "Сервер ответил через VPN";
            case RECONNECTING, WAITING -> "Ждём доступную сеть или ответ сервера";
            case PROTECTING -> "Android применяет маршруты блокировки";
            case BLOCKED -> "Kill Switch удерживает IPv4, IPv6 и DNS внутри VPN";
            case STOPPING -> "Останавливаем туннель";
            case FAILED -> "Не удалось запустить туннель";
            case OFF -> "VPN сейчас выключен";
        } : TunnelService.detail;
        int statusColor = switch (state) {
            case CONNECTED -> success;
            case FAILED, BLOCKED -> danger;
            default -> ink;
        };
        boolean canStart = state == TunnelService.State.OFF || state == TunnelService.State.FAILED && TunnelService.activeServer == null
            || state == TunnelService.State.BLOCKED && !retrying;
        String action = canStart ? state == TunnelService.State.OFF ? "Подключить" : "Повторить"
            : state == TunnelService.State.STOPPING ? "Отключаем…" : disconnectLabel();
        Glyph glyph = switch (state) {
            case CONNECTED -> Glyph.CHECK;
            case FAILED, BLOCKED -> Glyph.ALERT;
            case RECONNECTING, WAITING, PROTECTING -> Glyph.RETRY;
            default -> Glyph.POWER;
        };
        var panel = column();
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        panel.setPadding(dp(16), dp(18), dp(16), dp(18));
        panel.setBackground(background(card, 24, true));
        var power = column();
        power.setGravity(Gravity.CENTER_HORIZONTAL);
        power.setPadding(dp(14), dp(4), dp(14), dp(10));
        boolean enabled = !awaitingVpnPermission && state != TunnelService.State.STOPPING;
        if (enabled) clickable(power, canStart ? this::connect : this::disconnect);
        power.setEnabled(enabled);
        power.setContentDescription(action);
        power.addView(powerGlyph(glyph, state, moving || retrying), new LinearLayout.LayoutParams(dp(128), dp(128)));
        TextView actionText = text(action, 16, canStart ? accent : muted, true);
        actionText.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        power.addView(actionText);
        panel.addView(power, new LinearLayout.LayoutParams(-1, -2));
        TextView status = text(heading, 25, statusColor, true);
        status.setGravity(Gravity.CENTER);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(panel, status, 4);
        TextView subtitle = text(detail, 14, muted, false);
        subtitle.setGravity(Gravity.CENTER);
        add(panel, subtitle, 5);
        if (canStart && state == TunnelService.State.BLOCKED) {
            add(panel, button(disconnectLabel(), card, accent, this::disconnect), 10);
        }
        add(body, panel, 12);

        Xray.Server server = servers.isEmpty() ? null : servers.get(selected);
        LinearLayout serverPanel = row();
        serverPanel.setPadding(dp(14), dp(8), dp(8), dp(8));
        serverPanel.setBackground(background(card, 16, true));
        var summary = column();
        summary.setMinimumHeight(dp(48));
        summary.setGravity(Gravity.CENTER_VERTICAL);
        summary.addView(text(server == null ? "Выбрать сервер" : server.name(), 16, ink, true));
        summary.addView(text(server == null ? "Серверы из подписки" : serverMeta(server) + pingSummary(server), 13, muted, false));
        clickable(summary, () -> show("servers"));
        serverPanel.addView(summary, new LinearLayout.LayoutParams(0, -2, 1));
        Button quick = button(pingRun != null && !pingRun.all ? "Пинг…" : "Пинг", pale, accent, () -> startPing(false));
        quick.setEnabled(canPing() && pingRun == null);
        var quickLayout = new LinearLayout.LayoutParams(-2, -2);
        quickLayout.leftMargin = dp(8);
        serverPanel.addView(quick, quickLayout);
        add(body, serverPanel, 12);

        List<String> zones = new ArrayList<>();
        for (var rule : policy.rules) {
            if (rule.kind() == RoutePolicy.Kind.ZONE && rule.enabled()) {
                zones.add(rule.display() + " " + rule.action().label.toLowerCase(Locale.ROOT).replace("vpn", "VPN"));
            }
            if (zones.size() == 2) break;
        }
        var routes = card("Маршрутизация", zones.isEmpty() ? policy.fallback.label : String.join(" · ", zones), card);
        clickable(routes, () -> show("routes"));
        add(body, routes, 10);
    }

    private FrameLayout powerGlyph(Glyph glyph, TunnelService.State state, boolean moving) {
        var frame = new FrameLayout(this);
        frame.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        boolean connected = state == TunnelService.State.CONNECTED;
        boolean failed = state == TunnelService.State.FAILED || state == TunnelService.State.BLOCKED;
        int color = connected ? success : failed ? danger : accent;
        frame.addView(new TunnelRing(color, moving), new FrameLayout.LayoutParams(-1, -1));
        var disc = new FrameLayout(this);
        disc.setBackground(background(connected ? liveSurface : pale, 56, false));
        disc.addView(new VpnIcon(this, glyph, color), new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER));
        frame.addView(disc, new FrameLayout.LayoutParams(dp(86), dp(86), Gravity.CENTER));
        return frame;
    }

    private void buildServers() {
        title("Серверы", "Выберите, через какой сервер подключаться.");
        var key = card("Ключ доступа", account == null ? "Один ключ для всех серверов" : account.description(), card);
        clickable(key, () -> show("account"));
        add(body, key, 12);

        var automatic = column();
        automatic.setPadding(dp(14), dp(12), dp(14), dp(12));
        automatic.setBackground(background(pale, 18, false));
        var autoHeading = row();
        autoHeading.addView(new VpnIcon(this, Glyph.AUTO, accent), new LinearLayout.LayoutParams(dp(22), dp(22)));
        TextView autoTitle = text("Автовыбор", 17, ink, true);
        var autoTitleLayout = new LinearLayout.LayoutParams(0, -2, 1);
        autoTitleLayout.leftMargin = dp(10);
        autoHeading.addView(autoTitle, autoTitleLayout);
        automatic.addView(autoHeading);
        add(automatic, text("Проверим задержку через каждый сервер и выберем самый быстрый из ответивших.", 13, muted, false), 6);
        autoServerButton = button("", primary, Color.WHITE, () -> {
            if (pingRun != null && pingRun.automatic) { cancelPing(); renderPingProgress(); }
            else startPing(true, true);
        });
        updateAutoServerButton();
        add(automatic, autoServerButton, 8);
        add(body, automatic, 12);
        serverPingButton = allPingButton();
        add(body, serverPingButton, 8);
        if (busy) {
            var loading = row();
            var spinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
            spinner.setIndeterminateTintList(ColorStateList.valueOf(accent));
            loading.addView(spinner, new LinearLayout.LayoutParams(dp(20), dp(20)));
            TextView loadingText = text("Обновляем список серверов…", 14, muted, false);
            loadingText.setPadding(dp(8), 0, 0, 0);
            loading.addView(loadingText, new LinearLayout.LayoutParams(0, -2, 1));
            add(body, loading, 10);
        } else if (servers.isEmpty()) {
            add(body, card("Пока нет серверов", "Обновите список или проверьте подписку в личном кабинете.", card), 10);
        } else {
            add(body, text("Доступные серверы · " + servers.size(), 14, muted, true), 12);
        }
        body.setPadding(pageInset(), dp(14), pageInset(), dp(4));
        serverList.addHeaderView(body, null, false);
        LinearLayout footer = column();
        footer.setPadding(pageInset(), 0, pageInset(), dp(16));
        if (servers.isEmpty() && account != null && !account.active()) {
            add(footer, button("Открыть личный кабинет", primary, Color.WHITE, this::openCabinet), 10);
        }
        Button refresh = button("Обновить серверы", card, accent, this::refresh);
        refresh.setEnabled(!busy);
        add(footer, refresh, 10);
        serverList.addFooterView(footer, null, false);
        serverList.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return servers.size(); }
            @Override public Xray.Server getItem(int position) { return servers.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View reusable, ViewGroup parent) {
                ServerRow row = reusable instanceof ServerRow existing ? existing : new ServerRow();
                row.bind(getItem(position));
                return row;
            }
        });
        serverList.setOnItemClickListener((parent, view, position, id) -> {
            int chosen = position - serverList.getHeaderViewsCount();
            if (!canChooseServer() || chosen < 0 || chosen >= servers.size()) return;
            if (pingRun != null && pingRun.automatic) cancelPing();
            selectServer(chosen);
            updateServerRows();
        });
    }

    private boolean canChooseServer() {
        return !busy && !awaitingVpnPermission && !TunnelService.connectQueued() && !TunnelService.stopQueued()
            && TunnelService.state != TunnelService.State.STOPPING;
    }

    private void selectServer(int chosen) {
        if (chosen == selected) return;
        selected = chosen;
        Xray.Server server = servers.get(chosen);
        saveSelected(cookie, server.fingerprint());
        if (TunnelService.activeServer != null) startTunnel();
    }

    private String serverMeta(Xray.Server server) {
        String transport = "raw".equals(server.transport()) || "tcp".equals(server.transport())
            ? "TCP" : "grpc".equals(server.transport()) ? "gRPC" : "XHTTP";
        String country = server.country();
        return (country.isEmpty() ? "" : country + " · ") + "VLESS REALITY · " + transport;
    }

    private final class ServerRow extends LinearLayout {
        private final LinearLayout panel;
        private final TextView name;
        private final TextView description;
        private final TextView status;
        private Xray.Server server;

        ServerRow() {
            super(MainActivity.this);
            setOrientation(VERTICAL);
            setPadding(pageInset(), dp(4), pageInset(), dp(4));
            setMinimumHeight(dp(64));
            panel = row();
            panel.setPadding(dp(12), dp(10), dp(12), dp(10));
            var globe = new FrameLayout(MainActivity.this);
            globe.setBackground(background(pale, 12, false));
            globe.addView(new VpnIcon(MainActivity.this, Glyph.GLOBE, accent),
                new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
            panel.addView(globe, new LinearLayout.LayoutParams(dp(36), dp(36)));
            var copy = column();
            var copyLayout = new LinearLayout.LayoutParams(0, -2, 1);
            copyLayout.leftMargin = dp(10);
            panel.addView(copy, copyLayout);
            name = text("", 16, ink, true);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            description = text("", 12, muted, false);
            status = text("", 12, muted, true);
            copy.addView(name);
            add(copy, description, 2);
            add(copy, status, 4);
            addView(panel, new LayoutParams(-1, -2));
        }

        void bind(Xray.Server value) {
            server = value;
            name.setText(value.name());
            description.setText(serverMeta(value));
            updatePing();
        }

        void updatePing() {
            if (server == null || servers.isEmpty()) return;
            boolean chosen = server.fingerprint().equals(servers.get(selected).fingerprint());
            if (panel.getBackground() == null || isSelected() != chosen) {
                panel.setBackground(background(chosen ? pale : card, 16, true));
                setSelected(chosen);
            }
            Integer delay = pingResults.get(server.fingerprint());
            String availability = delay == null ? pingRun != null && pingRun.targets.contains(server) ? "Проверяем…" : "Пинг не измерен"
                : delay > 0 ? getString(R.string.server_latency, delay) : pingLabel(delay);
            status.setText(chosen ? getString(R.string.server_selected_status, availability) : availability);
            status.setTextColor(delay != null && delay > 0 ? success : delay != null ? danger : chosen ? accent : muted);
        }
    }

    private void buildAccount() {
        title("Ключ доступа", "");
        add(body, card("Подключён один ключ", account == null ? "Список серверов загружается по этому ключу." :
            account.description(), pale), 14);
        add(body, button("Заменить ключ", card, accent, () -> show("key")), 10);
        add(body, button("Личный кабинет", card, accent, this::openCabinet), 10);
        add(body, button("Выйти", card, accent, this::signOut), 10);
    }

    private void buildAbout() {
        settingsBack();
        title("О приложении", "");
        String version = versionName();
        add(body, card(version.isEmpty() ? "Lizercool" : "Lizercool · " + version,
            "VPN-клиент · Xray-core · VLESS REALITY", pale), 14);
        if (updatesEnabled()) {
            add(body, button("Проверить обновления", card, accent, () -> checkForUpdate(true)), 10);
        }
        add(body, button("Личный кабинет", card, accent, this::openCabinet), 10);
    }

    private boolean updatesEnabled() {
        return (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0;
    }

    private void checkForUpdate(boolean manual) {
        if (updateBusy || updatePhase == UpdatePhase.INSTALLING) {
            if (manual) {
                updateDismissed = false;
                renderUpdateBanner();
            }
            return;
        }
        if (manual && (updatePhase == UpdatePhase.READY || updatePhase == UpdatePhase.INSTALL_ERROR) && updateOffer != null) {
            updateDismissed = false;
            renderUpdateBanner();
            return;
        }
        var preferences = getSharedPreferences("updates", MODE_PRIVATE);
        long elapsed = SystemClock.elapsedRealtime();
        long last = preferences.getLong("last_successful_check", -1);
        if (!updateSchedule.canCheck(manual, last, System.currentTimeMillis(), elapsed)) {
            long remaining = updateSchedule.retryDelay(elapsed);
            if (remaining > 0) {
                updateMain.removeCallbacks(retryUpdate);
                updateMain.postDelayed(retryUpdate, remaining);
            }
            return;
        }
        if (!manual && updatePhase != UpdatePhase.IDLE && updatePhase != UpdatePhase.AVAILABLE) return;
        updateMain.removeCallbacks(retryUpdate);
        updateBusy = true;
        if (manual) {
            updateDismissed = false;
            updateStatus = "Проверяем обновления на GitHub…";
            renderUpdateBanner();
        }
        String installed = versionName();
        boolean arm64 = Build.SUPPORTED_ABIS.length > 0 && "arm64-v8a".equals(Build.SUPPORTED_ABIS[0]);
        updateIo.execute(() -> {
            try {
                GitHubUpdates.Release release = GitHubUpdates.latest(installed, arm64);
                updateMain.post(() -> {
                    preferences.edit().remove("last_check").putLong("last_successful_check", System.currentTimeMillis()).apply();
                    updateSchedule.succeeded();
                    updateBusy = false;
                    if (release != null) {
                        if (!release.equals(updateOffer)) updateDismissed = false;
                        updateOffer = release;
                        updatePhase = UpdatePhase.AVAILABLE;
                        updateStatus = "";
                    } else {
                        updateOffer = null;
                        updatePhase = UpdatePhase.IDLE;
                        updateStatus = manual ? "Установлена актуальная версия" : "";
                    }
                    refreshUpdateView();
                });
            } catch (Exception e) {
                updateMain.post(() -> {
                    updateBusy = false;
                    updateSchedule.failed(SystemClock.elapsedRealtime());
                    if (manual) updateStatus = "Не удалось проверить обновления GitHub";
                    if (updateObserver.get() != null) {
                        updateMain.postDelayed(retryUpdate, updateSchedule.retryDelay(SystemClock.elapsedRealtime()));
                        refreshUpdateView();
                    }
                });
            }
        });
    }

    private static void refreshUpdateView() {
        MainActivity activity = updateObserver.get();
        if (activity != null) activity.renderUpdateBanner();
    }

    private void renderUpdateBanner() {
        if (updateBanner == null || isFinishing()) return;
        updateBanner.removeAllViews();
        updateProgress = null;
        updateProgressLabel = null;
        if (!updatesEnabled() || updateDismissed || (updatePhase == UpdatePhase.IDLE && updateStatus.isEmpty())) {
            updateBanner.setVisibility(View.GONE);
            return;
        }

        var panel = column();
        panel.setBackground(background(pale, 16, false));
        panel.setPadding(dp(12), dp(4), dp(8), dp(7));
        var heading = row();
        Glyph icon = switch (updatePhase) {
            case INSTALLED -> Glyph.CHECK;
            case DOWNLOAD_ERROR, INSTALL_ERROR -> Glyph.ALERT;
            default -> Glyph.DOWNLOAD;
        };
        heading.addView(new VpnIcon(this, icon, accent), new LinearLayout.LayoutParams(dp(20), dp(20)));
        var copy = column();
        var copyLayout = new LinearLayout.LayoutParams(0, -2, 1);
        copyLayout.leftMargin = dp(9);
        heading.addView(copy, copyLayout);
        String version = updateOffer == null ? "" : updateOffer.version();
        String caption = updateBusy && !updateStatus.isEmpty() ? updateStatus : switch (updatePhase) {
            case AVAILABLE -> "Доступна версия " + version;
            case DOWNLOADING -> "Загрузка " + version;
            case READY -> "Версия " + version + " готова к установке";
            case INSTALLING -> "Ожидаем подтверждение Android";
            case INSTALLED -> "Установлена версия " + versionName();
            case DOWNLOAD_ERROR -> "Не удалось загрузить обновление";
            case INSTALL_ERROR -> "Установка не завершена";
            case IDLE -> updateStatus;
        };
        TextView title = text(caption, 14, ink, true);
        title.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        copy.addView(title);
        if (!updateBusy && !updateStatus.isEmpty() && updatePhase != UpdatePhase.IDLE) {
            add(copy, text(updateStatus, 12, muted, false), 3);
        }
        heading.addView(iconButton(Glyph.CLOSE, "Скрыть уведомление об обновлении", () -> {
            updateDismissed = true;
            renderUpdateBanner();
        }));
        panel.addView(heading);
        if (updatePhase == UpdatePhase.DOWNLOADING) {
            updateProgressLabel = text("", 12, muted, false);
            add(panel, updateProgressLabel, 0);
            updateProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            updateProgress.setProgressTintList(ColorStateList.valueOf(accent));
            updateProgress.setMax(100);
            updateProgress.setContentDescription("Прогресс загрузки обновления");
            add(panel, updateProgress, 4);
            refreshDownloadProgress();
        } else if (!updateBusy && updateOffer != null) {
            switch (updatePhase) {
                case AVAILABLE -> add(panel, button("Обновить", primary, Color.WHITE, this::downloadUpdate), 0);
                case DOWNLOAD_ERROR -> add(panel, button("Скачать снова", primary, Color.WHITE, this::downloadUpdate), 0);
                case READY, INSTALL_ERROR -> add(panel, button("Установить", primary, Color.WHITE, this::installUpdate), 0);
                default -> { }
            }
        } else if (!updateBusy && updatePhase == UpdatePhase.INSTALL_ERROR) {
            add(panel, button("Проверить обновления", primary, Color.WHITE, () -> checkForUpdate(true)), 0);
        }
        updateBanner.addView(panel, new LinearLayout.LayoutParams(-1, -2));
        updateBanner.setVisibility(View.VISIBLE);
    }

    private void refreshDownloadProgress() {
        if (updateProgress == null || updateProgressLabel == null) return;
        updateProgress.setProgress(updatePercent);
        updateProgressLabel.setText(updatePercent == 100 ? "Проверяем APK и подпись…" : updatePercent + "%");
    }

    private void downloadUpdate() {
        if (updateBusy || updateOffer == null) return;
        GitHubUpdates.Release release = updateOffer;
        updateBusy = true;
        updatePhase = UpdatePhase.DOWNLOADING;
        updatePercent = 0;
        updateStatus = "";
        renderUpdateBanner();
        Context context = getApplicationContext();
        updateIo.execute(() -> {
            try {
                int[] published = {0};
                UpdateApk.download(context, release, received -> {
                    int percent = (int) (100 * received / release.size());
                    if (percent <= published[0]) return;
                    published[0] = percent;
                    updateMain.post(() -> {
                        updatePercent = percent;
                        MainActivity activity = updateObserver.get();
                        if (activity != null) activity.refreshDownloadProgress();
                    });
                });
                updateMain.post(() -> {
                    updateBusy = false;
                    updatePhase = UpdatePhase.READY;
                    updateStatus = "Подтвердите установку в окне Android.";
                    refreshUpdateView();
                });
            } catch (Exception failure) {
                updateMain.post(() -> {
                    updateBusy = false;
                    updatePhase = UpdatePhase.DOWNLOAD_ERROR;
                    updateDismissed = false;
                    updateStatus = "Проверьте соединение и повторите. Android установит только APK с подписью текущей версии.";
                    refreshUpdateView();
                });
            }
        });
    }

    private void installUpdate() {
        if (updateOffer == null || updateBusy || updatePhase == UpdatePhase.INSTALLING) return;
        var preferences = getSharedPreferences("updates", MODE_PRIVATE);
        try {
            if (!getPackageManager().canRequestPackageInstalls()) {
                updateStatus = "Разрешите Lizercool установку приложений и вернитесь к этому экрану.";
                renderUpdateBanner();
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
                return;
            }
            if (!preferences.edit().putString("installing_version", updateOffer.version()).commit()) {
                updateStatus = "Не удалось сохранить состояние установки. Повторите попытку.";
                renderUpdateBanner();
                return;
            }
            startActivityForResult(UpdateApk.installer(this), INSTALL_UPDATE);
            updatePhase = UpdatePhase.INSTALLING;
            updateStatus = "";
        } catch (android.content.ActivityNotFoundException | SecurityException failure) {
            preferences.edit().remove("installing_version").apply();
            updatePhase = UpdatePhase.INSTALL_ERROR;
            updateStatus = "Android не открыл установщик.";
        }
        renderUpdateBanner();
    }

    private boolean confirmInstalledUpdate() {
        var preferences = getSharedPreferences("updates", MODE_PRIVATE);
        String expected = preferences.getString("installing_version", "");
        if (expected.isEmpty() || !expected.equals(versionName())) return false;
        preferences.edit().remove("installing_version").apply();
        updatePhase = UpdatePhase.INSTALLED;
        updateOffer = null;
        updateDismissed = false;
        updateStatus = "";
        return true;
    }

    private void buildSettings() {
        title("Настройки", "");
        settingsEntry("Пинг", "GET через выбранный прокси", "ping");
        settingsEntry("Логи", "События подключения и проверки", "logs");
        settingsEntry("О приложении", "Версия и личный кабинет", "about");
        add(body, button("Системные настройки VPN", card, accent, this::openSystemVpnSettings), 12);
    }

    private String versionName() {
        try {
            String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return version == null ? "" : version;
        } catch (PackageManager.NameNotFoundException ignored) { return ""; }
    }

    private void openSystemVpnSettings() { startActivity(new Intent(Settings.ACTION_VPN_SETTINGS)); }

    private String disconnectLabel() { return TunnelService.systemAlwaysOn() ? "Настройки VPN" : "Отключить"; }

    private void settingsEntry(String title, String detail, String target) {
        var entry = card(title, detail, card);
        clickable(entry, () -> show(target));
        add(body, entry, 12);
    }

    private void settingsBack() {
        add(body, button("‹ Настройки", card, accent, () -> show("settings")), 0);
    }

    private void buildPing() {
        settingsBack();
        title("Пинг", "HTTPS GET к Cloudflare generate_204 через прокси.");
        if (servers.isEmpty()) {
            add(body, card("Серверы недоступны", "Обновите список серверов из подписки.", card), 14);
            add(body, button("Серверы", card, accent, () -> show("servers")), 10);
            return;
        }
        Xray.Server server = servers.get(selected);
        add(body, card(server.name(), "Выбранный сервер", pale), 14);
        Integer delay = pingResults.get(server.fingerprint());
        String detail = pingRun != null && !pingRun.all ? "Отправляем GET…" :
            delay == null ? "Готов к проверке" : pingLabel(delay);
        var result = card(detail, "", card);
        result.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(body, result, 10);
        Button start = button("Измерить пинг", primary, Color.WHITE, () -> startPing(false));
        start.setEnabled(canPing() && pingRun == null);
        add(body, start, 12);
        add(body, allPingButton(), 8);
    }

    private Button allPingButton() {
        Button all = button("", card, accent, () -> {
            if (pingRun != null && pingRun.all) { cancelPing(); renderPingProgress(); }
            else startPing(true);
        });
        updateAllPingButton(all);
        return all;
    }

    private void updateAllPingButton(Button button) {
        boolean running = pingRun != null && pingRun.all && !pingRun.automatic;
        button.setText(running ? "Пинг " + pingCompleted + " / " + pingRun.targets.size() + " · Отменить" : "Пинг всех серверов");
        button.setEnabled(running || (canPing() && pingRun == null));
    }

    private void updateAutoServerButton() {
        if (autoServerButton == null) return;
        boolean running = pingRun != null && pingRun.automatic;
        autoServerButton.setEnabled(running || (canPing() && canChooseServer() && pingRun == null));
        autoServerButton.setText(running ? "Проверка " + pingCompleted + " из " + pingRun.targets.size() + " · Отменить"
            : "Выбрать автоматически");
    }

    private String pingSummary(Xray.Server server) {
        Integer delay = pingResults.get(server.fingerprint());
        return delay == null ? "" : " · " + pingLabel(delay);
    }

    private boolean canPing() { return account != null && account.active() && !servers.isEmpty(); }

    private void startPing(boolean all) { startPing(all, false); }

    private void startPing(boolean all, boolean automatic) {
        if (pingRun != null || !canPing() || automatic && !canChooseServer()) return;
        List<Xray.Server> targets = all ? new ArrayList<>(servers) : Collections.singletonList(servers.get(selected));
        pingRun = new PingRun(cookie, targets, all, automatic);
        pingCompleted = 0;
        if (all) main.postDelayed(pingDeadline, PING_ALL_TIMEOUT_MS);
        for (var server : targets) pingResults.remove(server.fingerprint());
        if (all && !"servers".equals(page)) show("servers");
        else renderPingProgress();
        nextPingGroup(pingRun);
    }

    private void nextPingGroup(PingRun run) {
        if (!canPing()) {
            cancelPing();
            return;
        }
        var configs = new ArrayList<String>();
        int characters = 0;
        for (int i = pingCompleted; i < run.targets.size() && configs.size() < ProxyPingService.MAX_GROUP_SIZE; i++) {
            String config = run.targets.get(i).outbound().toString();
            if (!configs.isEmpty() && characters + config.length() > ProxyPingService.MAX_GROUP_CHARS) break;
            configs.add(config);
            characters += config.length();
        }
        var network = TunnelService.upstreamNetwork();
        if (network == null) network = api.physicalNetwork();
        ping.start(network, configs, tunnelActive(), account.lease().deadline(), delays -> {
            if (isDestroyed() || pingRun != run || !cookie.equals(run.session)) return;
            for (int delay : delays) {
                Xray.Server tested = run.targets.get(pingCompleted++);
                pingResults.put(tested.fingerprint(), delay);
            }
            if (pingCompleted == run.targets.size()) {
                pingRun = null;
                main.removeCallbacks(pingDeadline);
                if (run.automatic) applyAutoSelection(run);
                VpnLog.add(run.all ? VpnLog.Event.PING_ALL :
                    delays[0] > 0 ? VpnLog.Event.PING_OK : VpnLog.Event.PING_FAILED);
            } else {
                nextPingGroup(run);
            }
            if ("home".equals(page) || "servers".equals(page) || "ping".equals(page) || "logs".equals(page)) {
                renderPingProgress();
            }
        });
    }

    private void applyAutoSelection(PingRun run) {
        // Refresh cancels the run if its server set changes. Only use measurements from this run.
        var currentRun = new HashMap<String, Integer>();
        for (var server : run.targets) {
            Integer delay = pingResults.get(server.fingerprint());
            if (delay != null) currentRun.put(server.fingerprint(), delay);
        }
        int best = Xray.fastestReachable(servers, currentRun, selected);
        if (best >= 0 && canChooseServer()) {
            selectServer(best);
            Xray.Server server = servers.get(best);
            Toast.makeText(this, "Выбран сервер «" + server.name() + "» · " + currentRun.get(server.fingerprint()) + " мс",
                Toast.LENGTH_SHORT).show();
        } else if (best < 0) {
            Toast.makeText(this, "Серверы не ответили. Текущий выбор сохранён.", Toast.LENGTH_SHORT).show();
        }
    }

    private void cancelPing() {
        pingRun = null;
        main.removeCallbacks(pingDeadline);
        ping.cancel();
    }

    private void expirePing() {
        if (pingRun == null) return;
        for (int i = pingCompleted; i < pingRun.targets.size(); i++) {
            pingResults.put(pingRun.targets.get(i).fingerprint(), ProxyPingService.TIMEOUT);
        }
        PingRun timedOut = pingRun;
        cancelPing();
        if (timedOut.automatic) applyAutoSelection(timedOut);
        else Toast.makeText(this, "Лимит времени проверки достигнут", Toast.LENGTH_SHORT).show();
        renderPingProgress();
    }

    private void renderPingProgress() {
        if (serverList != null) {
            updateServerRows();
            return;
        }
        int y = contentScroll.getScrollY();
        render();
        ScrollView rendered = contentScroll;
        rendered.post(() -> rendered.scrollTo(0, y));
    }

    private void updateServerRows() {
        if (serverList == null) return;
        if (serverPingButton != null) updateAllPingButton(serverPingButton);
        updateAutoServerButton();
        for (int i = 0; i < serverList.getChildCount(); i++) {
            if (serverList.getChildAt(i) instanceof ServerRow row) row.updatePing();
        }
    }

    private static String pingLabel(int delay) {
        if (delay > 0) return delay + " мс";
        return switch (delay) {
            case ProxyPingService.NO_NETWORK -> "Нет доступной сети";
            case ProxyPingService.TIMEOUT -> "Время ожидания истекло";
            default -> "GET через прокси не удался";
        };
    }

    private void buildLogs() {
        settingsBack();
        title("Логи", "Хранятся до завершения процесса приложения.");
        List<VpnLog.Entry> entries = VpnLog.snapshot();
        if (entries.isEmpty()) {
            add(body, card("Логи пока пусты", "", card), 14);
            return;
        }
        add(body, button("Скопировать логи", card, accent, this::copyLogs), 12);
        add(body, button("Очистить логи", card, accent, () -> { VpnLog.clear(); render(); }), 8);
        for (var entry : entries) {
            add(body, card(entry.event().label, entry.time(), card), 8);
        }
    }

    private void copyLogs() {
        var content = new StringBuilder();
        for (var entry : VpnLog.snapshot()) {
            content.append(entry.time()).append("  ").append(entry.event().label).append('\n');
        }
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Lizercool", content.toString()));
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Логи скопированы", Toast.LENGTH_SHORT).show();
    }

    private void buildRoutes() {
        title("Маршрутизация", "Укажите, какой трафик пойдёт напрямую, а какой через VPN.");
        var fallback = card("Остальной трафик", policy.fallback.label, pale);
        clickable(fallback, () -> chooseRoute("Остальной трафик", policy.fallback,
            action -> savePolicy(new RoutePolicy(policy.rules, action, policy.killSwitch))));
        add(body, fallback, 14);

        add(body, text("Правила", 21, ink, true), 18);
        add(body, button("Добавить правило", primary, Color.WHITE, () -> editRule(-1)), 8);
        if (policy.rules.isEmpty()) add(body, text("Все запросы идут по маршруту для остального трафика.", 14, muted, false), 10);
        for (int i = 0; i < policy.rules.size(); i++) {
            int index = i;
            RoutePolicy.Rule rule = policy.rules.get(i);
            var panel = column();
            panel.setBackground(background(card, 16, true));
            panel.setPadding(dp(12), dp(6), dp(12), dp(9));
            var heading = row();
            var copy = column();
            copy.setGravity(Gravity.CENTER_VERTICAL);
            copy.setMinimumHeight(dp(48));
            copy.addView(text(rule.display(), 16, ink, true));
            if (rule.kind() != RoutePolicy.Kind.LAN) copy.addView(text(rule.kind().label, 12, muted, false));
            else copy.addView(text("Частные и link-local адреса IPv4 и IPv6", 12, muted, false));
            clickable(copy, () -> editRule(index));
            heading.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
            Switch enabled = toggle("Правило " + rule.display(), rule.enabled());
            enabled.setOnCheckedChangeListener((v, checked) ->
                updateRule(index, new RoutePolicy.Rule(rule.kind(), rule.value(), rule.action(), checked)));
            heading.addView(enabled, new LinearLayout.LayoutParams(-2, -2));
            panel.addView(heading);
            var controls = row();
            Button direction = button(rule.action().label, pale, accent, () ->
                chooseRoute(rule.display(), rule.action(), action ->
                    updateRule(index, new RoutePolicy.Rule(rule.kind(), rule.value(), action, rule.enabled()))));
            direction.setContentDescription("Маршрут для " + rule.display() + " · " + rule.action().label);
            controls.addView(direction, new LinearLayout.LayoutParams(0, -2, 1));
            var editLayout = new LinearLayout.LayoutParams(0, -2, 1);
            editLayout.leftMargin = dp(8);
            controls.addView(button("Изменить", card, accent, () -> editRule(index)), editLayout);
            add(panel, controls, 4);
            add(body, panel, 8);
        }
        add(body, text("Сначала проверяется точный домен, затем самая длинная зона и самая точная IP-подсеть. "
            + "Если имя сайта скрыто, ядро использует IP-правила и маршрут для остального трафика.", 13, muted, false), 10);

        add(body, text("Защита при обрыве", 21, ink, true), 18);
        var killRow = row();
        killRow.setBackground(background(card, 16, true));
        killRow.setPadding(dp(14), dp(10), dp(12), dp(10));
        LinearLayout detail = column();
        detail.addView(text("Kill Switch", 16, ink, true));
        add(detail, text("При обрыве блокирует IPv4, IPv6 и DNS, пока Android держит туннель Lizercool.", 13, muted, false), 3);
        killRow.addView(detail, new LinearLayout.LayoutParams(0, -2, 1));
        Switch kill = toggle("Kill Switch", policy.killSwitch);
        kill.setOnCheckedChangeListener((v, checked) -> savePolicy(new RoutePolicy(policy.rules, policy.fallback, checked)));
        killRow.addView(kill);
        add(body, killRow, 8);
        var android = card("Системная блокировка VPN", TunnelService.systemProtection(), card);
        clickable(android, this::openSystemVpnSettings);
        add(body, android, 8);
    }

    private Switch toggle(String label, boolean checked) {
        Switch toggle = new Switch(this);
        toggle.setMinWidth(dp(48));
        toggle.setMinHeight(dp(48));
        toggle.setContentDescription(label);
        toggle.setThumbTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
            new int[]{accent, muted}));
        toggle.setChecked(checked);
        return toggle;
    }

    private void chooseRoute(String name, RoutePolicy.Action selected, java.util.function.Consumer<RoutePolicy.Action> apply) {
        dialogBuilder().setTitle(name).setSingleChoiceItems(new String[]{"Напрямую", "Через VPN"}, selected.ordinal(),
            (dialog, index) -> {
                dialog.dismiss();
                RoutePolicy.Action route = RoutePolicy.Action.values()[index];
                if (route != selected) apply.accept(route);
            }).setNegativeButton("Закрыть", null).show();
    }

    private void updateRule(int index, RoutePolicy.Rule rule) {
        var rules = new ArrayList<>(policy.rules);
        if (index < 0) rules.add(rule);
        else rules.set(index, rule);
        savePolicy(new RoutePolicy(rules, policy.fallback, policy.killSwitch));
    }

    private AlertDialog.Builder dialogBuilder() {
        int theme = store.dark() ? android.R.style.Theme_Material_Dialog_Alert
            : android.R.style.Theme_Material_Light_Dialog_Alert;
        return new AlertDialog.Builder(this, theme);
    }

    private EditText dialogInput(Context context, String hint) {
        EditText input = new EditText(context);
        input.setHint(hint);
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        return input;
    }

    private void editRule(int position) {
        RoutePolicy.Rule old = position < 0 ? null : policy.rules.get(position);
        AlertDialog.Builder builder = dialogBuilder();
        Context context = builder.getContext();
        LinearLayout inner = column();
        inner.setPadding(dp(20), dp(8), dp(20), dp(8));
        ScrollView scroll = new ScrollView(context);
        scroll.addView(inner);
        RoutePolicy.Kind[] kinds = RoutePolicy.Kind.values();
        String[] labels = new String[kinds.length];
        for (int i = 0; i < kinds.length; i++) labels[i] = kinds[i].label;
        Spinner type = new Spinner(context, Spinner.MODE_DROPDOWN);
        var adapter = new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, labels);
        type.setAdapter(adapter);
        type.setMinimumHeight(dp(48));
        type.setContentDescription("Тип правила");
        type.setSelection(old == null ? RoutePolicy.Kind.DOMAIN.ordinal() : old.kind().ordinal());
        var fieldName = text("Адрес или зона", 13, muted, true);
        EditText value = dialogInput(context, "");
        value.setId(View.generateViewId());
        fieldName.setLabelFor(value.getId());
        if (old != null && old.kind() != RoutePolicy.Kind.LAN) value.setText(old.display());
        var lane = text("Частные и link-local адреса IPv4 и IPv6.", 14, muted, false);
        Runnable showInput = () -> {
            RoutePolicy.Kind kind = kinds[type.getSelectedItemPosition()];
            fieldName.setVisibility(kind == RoutePolicy.Kind.LAN ? View.GONE : View.VISIBLE);
            value.setVisibility(kind == RoutePolicy.Kind.LAN ? View.GONE : View.VISIBLE);
            lane.setVisibility(kind == RoutePolicy.Kind.LAN ? View.VISIBLE : View.GONE);
            lane.setText("Частные и link-local адреса IPv4 и IPv6.");
            lane.setTextColor(muted);
            value.setHint(kind.example);
            value.setError(null);
        };
        type.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View item, int index, long id) { showInput.run(); }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
        RadioGroup action = options(context, "Напрямую", "Через VPN", old == null || old.action() == RoutePolicy.Action.DIRECT);
        int direct = action.getChildAt(0).getId();
        inner.addView(text("Тип правила", 13, muted, true));
        add(inner, type, 2);
        add(inner, fieldName, 12);
        add(inner, value, 2);
        add(inner, lane, 8);
        add(inner, text("Направление трафика", 13, muted, true), 14);
        add(inner, action, 3);
        showInput.run();
        builder.setTitle(old == null ? "Добавить правило" : "Изменить правило")
            .setView(scroll).setPositiveButton("Сохранить", null).setNegativeButton("Отмена", null);
        if (old != null) builder.setNeutralButton("Удалить", (d, w) -> {
            var next = new ArrayList<>(policy.rules);
            next.remove(position);
            savePolicy(new RoutePolicy(next, policy.fallback, policy.killSwitch));
        });
        var dialog = builder.create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            RoutePolicy.Kind kind = kinds[type.getSelectedItemPosition()];
            try {
                var rule = new RoutePolicy.Rule(kind, value.getText().toString(),
                    action.getCheckedRadioButtonId() == direct ? RoutePolicy.Action.DIRECT : RoutePolicy.Action.VPN,
                    old == null || old.enabled());
                updateRule(position, rule);
                dialog.dismiss();
            } catch (IllegalArgumentException failure) {
                if (kind == RoutePolicy.Kind.LAN) {
                    lane.setText(failure.getMessage());
                    lane.announceForAccessibility(failure.getMessage());
                    lane.setTextColor(danger);
                } else {
                    value.requestFocus();
                    value.setError(failure.getMessage());
                }
            }
        }));
        dialog.show();
    }

    private RadioGroup options(Context context, String first, String second, boolean chooseFirst) {
        RadioGroup group = new RadioGroup(context);
        group.setOrientation(RadioGroup.HORIZONTAL);
        for (String label : new String[]{first, second}) {
            RadioButton button = new RadioButton(context);
            button.setId(View.generateViewId());
            button.setText(label);
            button.setButtonTintList(ColorStateList.valueOf(accent));
            button.setMinHeight(dp(48));
            group.addView(button, new RadioGroup.LayoutParams(0, -2, 1));
        }
        group.check(group.getChildAt(chooseFirst ? 0 : 1).getId());
        return group;
    }

    private void openCabinet() { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(LizercoolApi.ORIGIN))); }

    private void savePolicy(RoutePolicy updated) {
        policy = updated;
        store.policy(updated);
        if (tunnelActive() && !TunnelService.stopQueued()) {
            startService(new Intent(this, TunnelService.class).setAction(TunnelService.CONFIGURE));
        }
        render();
    }

    private void connect() {
        if (awaitingVpnPermission || TunnelService.connectQueued() || TunnelService.stopQueued()
                || TunnelService.activeServer != null) return;
        if (servers.isEmpty() || account == null || account.lease() == null) {
            page = "servers";
            message = "Сначала подключите активную подписку.";
            render();
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !store.notificationPrompted()) {
            store.markNotificationPrompted();
            awaitingVpnPermission = true;
            render();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATIONS_PERMISSION);
            return;
        }
        try {
            Intent permission = VpnService.prepare(this);
            if (permission == null) startTunnel();
            else {
                awaitingVpnPermission = true;
                render();
                startActivityForResult(permission, VPN_PERMISSION);
            }
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            awaitingVpnPermission = false;
            message = "Android не открыл разрешение VPN.";
            render();
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == NOTIFICATIONS_PERMISSION) {
            awaitingVpnPermission = false;
            connect();
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == INSTALL_UPDATE) {
            if (!confirmInstalledUpdate()) {
                getSharedPreferences("updates", MODE_PRIVATE).edit().remove("installing_version").apply();
                updatePhase = UpdatePhase.INSTALL_ERROR;
                updateStatus = "Текущая версия осталась прежней. Можно повторить установку.";
            }
            updateDismissed = false;
            renderUpdateBanner();
            return;
        }
        if (request != VPN_PERMISSION) return;
        awaitingVpnPermission = false;
        if (result == RESULT_OK) {
            startTunnel();
        } else {
            message = "Для подключения разрешите Lizercool создать VPN в настройках Android.";
            render();
        }
    }

    private void startTunnel() {
        if (servers.isEmpty() || account == null || account.lease() == null
                || !TunnelService.request(servers.get(selected), policy, cookie)) {
            if ("home".equals(page)) render();
            return;
        }
        try {
            startForegroundService(new Intent(this, TunnelService.class).setAction(TunnelService.CONNECT));
        } catch (IllegalStateException | SecurityException unavailable) {
            TunnelService.cancelUnsentConnect();
            message = "Android не запустил VPN. Повторите попытку.";
            render();
            return;
        }
        if ("home".equals(page)) render();
        else updateServerRows();
    }

    private void disconnect() {
        if (TunnelService.systemAlwaysOn()) {
            openSystemVpnSettings();
            return;
        }
        if (!TunnelService.queueStop()) return;
        try {
            startService(new Intent(this, TunnelService.class).setAction(TunnelService.STOP));
        } catch (IllegalStateException | SecurityException unavailable) {
            TunnelService.cancelUnsentStop();
            message = "Android не принял запрос на отключение.";
        }
        render();
    }

    private void acceptKey(String key) {
        if (busy) return;
        keyDraft = key;
        String old = cookie;
        busy = true;
        message = "";
        render();
        io.execute(() -> {
            String candidate = "";
            var stage = SubscriptionCheck.SignInStage.LOGIN;
            try {
                candidate = api.login(key);
                stage = SubscriptionCheck.SignInStage.ACCOUNT;
                LizercoolApi.Account next = api.me(candidate);
                List<Xray.Server> loaded = Collections.emptyList();
                String notice = "";
                if (next.active()) {
                    stage = SubscriptionCheck.SignInStage.SERVERS;
                    try { loaded = Xray.parseServers(api.subscription(next)); }
                    catch (Exception | LinkageError failure) {
                        if (!old.isEmpty()) throw failure;
                        notice = SubscriptionCheck.signInMessage(stage, failure);
                    }
                }
                List<Xray.Server> list = loaded;
                String resultMessage = notice;
                if (!old.isEmpty() && list.isEmpty()) throw new LizercoolApi.Failure(0, next.description());
                stage = SubscriptionCheck.SignInStage.SAVE_SESSION;
                store.replaceSession(old, candidate);
                if (!old.isEmpty()) TunnelService.invalidateSession(old, "Ключ доступа изменён");
                String saved = candidate;
                loadedSubscription = new SubscriptionSnapshot(saved, next, list);
                if (!list.isEmpty()) store.selectedServer(saved, list.get(0).fingerprint());
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    forgetPings();
                    keyDraft = "";
                    cookie = saved;
                    account = next;
                    servers = list;
                    selected = 0;
                    busy = false;
                    page = next.active() && !list.isEmpty() ? "home" : "servers";
                    message = resultMessage;
                    render();
                });
                if (!old.isEmpty()) try { api.logout(old); } catch (Exception ignored) {}
            } catch (Exception | LinkageError failure) {
                if (!candidate.isEmpty()) try { api.logout(candidate); } catch (Exception ignored) {}
                failureMessage(SubscriptionCheck.signInMessage(stage, failure));
            }
        });
    }

    private void refresh() {
        if (busy || cookie.isEmpty()) return;
        String saved = cookie;
        Xray.Server active = TunnelService.activeServer;
        String retained = active == null ? store.selectedServer() : active.fingerprint();
        busy = true;
        message = "";
        render();
        SubscriptionCheck.request(api, store, saved, retained, result -> {
            TunnelService.subscriptionRefreshed(saved, retained, result);
            runOnUiThread(() -> applyRefresh(saved, result));
        });
    }

    private void applyRefresh(String session, SubscriptionCheck.Result result) {
        if (isDestroyed() || !cookie.equals(session)) return;
        busy = false;
        message = result.notice();
        if (result.sessionExpired()) {
            clearAccount(session);
            render();
            return;
        }
        if (!result.hasConfirmedAccount(SystemClock.elapsedRealtime())) {
            render();
            return;
        }
        LizercoolApi.Account next = result.account();
        Xray.Server active = TunnelService.activeServer;
        Xray.Server prior = servers.isEmpty() ? active : servers.get(selected);
        account = next;
        List<Xray.Server> list = result.servers();
        if (list == null) list = servers.isEmpty() && active != null ? Collections.singletonList(active) : servers;
        servers = list;
        loadedSubscription = new SubscriptionSnapshot(session, next, list);
        var available = new HashSet<String>();
        for (var server : list) available.add(server.fingerprint());
        pingResults.keySet().retainAll(available);
        if (pingRun != null && pingRun.targets.stream().anyMatch(server -> !available.contains(server.fingerprint()))) {
            cancelPing();
        }
        int same = -1;
        String fingerprint = prior == null ? store.selectedServer() : prior.fingerprint();
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).fingerprint().equals(fingerprint)) { same = i; break; }
        }
        selected = Math.max(0, same);
        if (!servers.isEmpty()) saveSelected(session, servers.get(selected).fingerprint());
        render();
    }

    private void saveSelected(String session, String fingerprint) {
        io.execute(() -> store.selectedServer(session, fingerprint));
    }

    private boolean tunnelActive() {
        return TunnelService.state == TunnelService.State.STARTING || TunnelService.state == TunnelService.State.CONNECTED
            || TunnelService.state == TunnelService.State.BLOCKED || TunnelService.state == TunnelService.State.WAITING
            || TunnelService.state == TunnelService.State.PROTECTING || TunnelService.state == TunnelService.State.RECONNECTING;
    }

    private void failureMessage(String notice) {
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            busy = false;
            message = notice;
            render();
        });
    }

    private void signOut() {
        if (busy) return;
        String saved = cookie;
        busy = true;
        render();
        io.execute(() -> {
            boolean cleared = store.clearSession(saved);
            if (cleared) {
                TunnelService.invalidateSession(saved, "Выполнен выход из аккаунта");
                if (loadedSubscription != null && loadedSubscription.session.equals(saved)) loadedSubscription = null;
            }
            runOnUiThread(() -> {
                if (isDestroyed() || !cookie.equals(saved)) return;
                busy = false;
                if (cleared) {
                    clearAccount(saved);
                    show("home");
                } else {
                    message = "Не удалось удалить сохранённую сессию. Повторите выход.";
                    render();
                }
            });
            if (cleared) try { api.logout(saved); } catch (Exception ignored) { }
        });
    }

    private void clearAccount(String session) {
        forgetPings();
        if (loadedSubscription != null && loadedSubscription.session.equals(session)) loadedSubscription = null;
        keyDraft = "";
        cookie = "";
        account = null;
        servers = Collections.emptyList();
        selected = 0;
    }

    private void forgetPings() {
        cancelPing();
        pingResults.clear();
    }

    private final class TunnelRing extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int color;
        private final boolean moving;
        private ValueAnimator spin;
        private float phase;

        TunnelRing(int color, boolean moving) {
            super(MainActivity.this);
            this.color = color;
            this.moving = moving;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override public void onVisibilityAggregated(boolean visible) {
            super.onVisibilityAggregated(visible);
            if (!visible) stopMotion();
            else if (moving && spin == null && motionEnabled()) {
                spin = ValueAnimator.ofFloat(0, 360);
                spin.setInterpolator(new LinearInterpolator());
                spin.setDuration(1400);
                spin.setRepeatCount(ValueAnimator.INFINITE);
                spin.addUpdateListener(animation -> {
                    phase = (SystemClock.uptimeMillis() % 1400) * (360f / 1400);
                    invalidate();
                });
                spin.start();
            }
        }

        @Override protected void onDetachedFromWindow() {
            stopMotion();
            super.onDetachedFromWindow();
        }

        private void stopMotion() {
            if (spin != null) {
                spin.cancel();
                spin = null;
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float x = getWidth() / 2f, y = getHeight() / 2f, radius = dp(52);
            paint.setColor(border);
            paint.setStrokeWidth(dp(2));
            canvas.drawCircle(x, y, radius, paint);
            paint.setColor(color);
            paint.setStrokeWidth(dp(2.5f));
            canvas.drawArc(x - radius, y - radius, x + radius, y + radius,
                moving ? phase - 90 : -90, moving ? 100 : 360, false, paint);
        }
    }
}
