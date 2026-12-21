package space.lizercool.vpn;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.StatusBarManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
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
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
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
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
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
    private static final long PING_SINGLE_TIMEOUT_MS = 60_000;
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
    private static boolean updateCacheChecked;
    private static GitHubUpdates.Release updateOffer;
    private enum UpdatePhase { IDLE, AVAILABLE, DOWNLOADING, VERIFYING, READY, INSTALLING, INSTALLED, DOWNLOAD_ERROR, INSTALL_ERROR }
    private static UpdatePhase updatePhase = UpdatePhase.IDLE;
    private static int updatePercent;
    private static String updateStatus = "";
    private static boolean updateDismissed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private static final int PRIMARY = 0xff5938c7;
    private int ink, muted, surface, card, border, accent, pale, primary, success, danger;
    private boolean awaitingVpnPermission;
    private boolean connectAfterPermission;
    private boolean resumed;
    private String renderedPage = "";
    private String renderedWarning = "";
    private LinearLayout updateBanner;
    private record UpdateBannerState(UpdatePhase phase, GitHubUpdates.Release release, String status,
                                     boolean busy, boolean dismissed, boolean dark) {}
    private UpdateBannerState renderedUpdateBanner;
    private TextView updateProgressLabel;
    private ProgressBar updateProgress;
    private SessionStore store;
    private LizercoolApi api;
    private ProxyPingClient ping;
    private record PingRun(String session, List<Xray.Server> targets, boolean all, boolean automatic, PingEndpoint endpoint) {}
    private final Map<String, Integer> pingResults = new HashMap<>();
    private PingRun pingRun;
    private AccessLease pingLease;
    private AccessLease pingLimit;
    private java.util.function.BiConsumer<String, SubscriptionCheck.Result> pingObserver;
    private final Runnable pingDeadline = this::expirePing;
    private int pingCompleted;
    private String cookie = "";
    private boolean storageUnavailable;
    private String keyDraft = "";
    private LizercoolApi.Account account;
    private static final DateTimeFormatter SUBSCRIPTION_DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy, HH:mm");
    private enum SubscriptionRefresh { INITIAL, MANUAL, AUTOMATIC }
    private SubscriptionRefresh subscriptionRefresh;
    private boolean showing;
    private final Runnable refreshSubscriptionTask = () -> refresh(SubscriptionRefresh.AUTOMATIC);
    private List<Xray.Server> servers = Collections.emptyList();
    private int selected;
    private RoutePolicy policy;
    private ServerFavorites favorites;
    private boolean busy;
    private String page = "home";
    private String message = "";
    private LinearLayout body;
    private ScrollView contentScroll;
    private ListView serverList;
    private Button serverPingButton;
    private Button autoServerButton;
    private FrameLayout refreshServersButton;
    private TextView subscriptionExpiryText;
    private TextView subscriptionRefreshText;
    private final TunnelService.Observer tunnelObserver = new TunnelService.Observer() {
        @Override public void changed(TunnelService.State next) {
            if ("home".equals(page) || "logs".equals(page) || "settings".equals(page)
                    || "routes".equals(page) || cookie.isEmpty()
                    || !renderedWarning.equals(stoppedWarning())) render();
            else updateServerRows();
        }

        @Override public void subscriptionChanged(String session) {
            if (isDestroyed() || !cookie.equals(session) || busy) return;
            syncCatalog();
            scheduleSubscriptionRefresh();
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        store = new SessionStore(this);
        api = new LizercoolApi(store::deviceId, getSystemService(ConnectivityManager.class), versionName(),
            () -> TunnelService.requiresPhysicalNetwork() || store.protectAfterRestart());
        ping = new ProxyPingClient(this);
        favorites = store.favorites();
        if (state != null) {
            page = HomeControls.restorePage(state.getString("page", "home"));
            awaitingVpnPermission = state.getBoolean("awaitingVpnPermission");
            connectAfterPermission = state.getBoolean("connectAfterPermission");
        }
        loadSession();
    }

    private void loadSession() {
        if (busy) return;
        busy = true;
        render();
        io.execute(() -> {
            RoutePolicy loadedPolicy = store.policy();
            SessionStore.Session saved = store.session();
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                policy = loadedPolicy;
                storageUnavailable = saved.unavailable();
                cookie = saved.cookie();
                if (!cookie.isEmpty()) RoutingCatalogJob.ensureScheduled(this);
                busy = false;
                syncCatalog();
                render();
                if (!cookie.isEmpty() && store.catalog(cookie).nextCheck() == 0) refresh(SubscriptionRefresh.INITIAL);
                else {
                    scheduleSubscriptionRefresh();
                    finishVpnPermission();
                }
            });
        });
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("page", page);
        state.putBoolean("awaitingVpnPermission", awaitingVpnPermission);
        state.putBoolean("connectAfterPermission", connectAfterPermission);
        super.onSaveInstanceState(state);
    }

    @Override public void onBackPressed() {
        switch (page) {
            case "ping", "logs", "about", "subscription" -> show("settings");
            case "account" -> show("servers");
            case "key" -> { if (cookie.isEmpty()) super.onBackPressed(); else show("account"); }
            case "servers", "routes", "settings" -> show("home");
            default -> super.onBackPressed();
        }
    }

    @Override protected void onStart() {
        super.onStart();
        showing = true;
        TunnelService.observe(tunnelObserver);
        if (("home".equals(page) && !busy) || "logs".equals(page) || "ping".equals(page)
                || "settings".equals(page) || "routes".equals(page) || !renderedWarning.equals(stoppedWarning())) {
            render();
        } else {
            updateSubscriptionSummary();
            updateServerRows();
        }
        if (!busy) syncCatalog();
        scheduleSubscriptionRefresh();
    }

    @Override protected void onStop() {
        showing = false;
        main.removeCallbacks(refreshSubscriptionTask);
        TunnelService.removeObserver(tunnelObserver);
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        finishVpnPermission();
        TunnelService.recheckExpiry();
        updateObserver = new WeakReference<>(this);
        confirmInstalledUpdate();
        renderUpdateBanner();
        if (updatesEnabled()) checkForUpdate(false);
    }

    @Override protected void onPause() {
        resumed = false;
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
        ink = dark ? 0xfff5f5ff : 0xff181830;
        muted = dark ? 0xffaaaec6 : 0xff5d6179;
        surface = dark ? 0xff0e101c : 0xfff3f4fc;
        card = dark ? 0xff1a1d30 : Color.WHITE;
        border = dark ? 0xff2e3249 : 0xffdedff0;
        accent = dark ? 0xffbbaaff : PRIMARY;
        primary = dark ? 0xff6947df : PRIMARY;
        pale = dark ? 0xff302950 : 0xffece7ff;
        success = dark ? 0xff8ce5b6 : 0xff166546;
        danger = dark ? 0xffffb4ba : 0xffa32338;
    }

    private int pageInset() {
        int width = getResources().getConfiguration().screenWidthDp;
        return dp(width < 360 ? 16 : Math.max(20, (width - 560) / 2f));
    }

    private boolean narrowLayout() {
        var config = getResources().getConfiguration();
        return config.screenWidthDp / config.fontScale < 340;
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
        if (size >= 20) view.setLetterSpacing(-0.02f);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create(size >= 20 ? "sans-serif" : "sans-serif-medium",
            size >= 20 ? Typeface.BOLD : Typeface.NORMAL));
        return view;
    }

    private void add(LinearLayout parent, View view, int top) {
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        parent.addView(view, params);
    }

    private Button button(String text, int bg, int fg, Runnable click) {
        return button(text, bg, fg, view -> click.run());
    }

    private Button button(String text, int bg, int fg, View.OnClickListener click) {
        Button view = new Button(this);
        view.setAllCaps(false);
        view.setStateListAnimator(null);
        view.setMinWidth(0);
        view.setMinimumWidth(0);
        view.setSingleLine(false);
        view.setGravity(Gravity.CENTER);
        view.setText(text);
        view.setTextSize(15);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setMinimumHeight(dp(48));
        view.setPadding(dp(14), dp(8), dp(14), dp(8));
        var fill = new StateListDrawable();
        fill.addState(new int[]{-android.R.attr.state_enabled}, background(bg == primary ? pale : bg, 14, bg == card));
        fill.addState(new int[]{}, background(bg, 14, bg == card));
        view.setBackground(fill);
        clickable(view, () -> click.onClick(view));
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
        add(body, heading(name, 29), 6);
        if (!subtitle.isEmpty()) add(body, text(subtitle, 14, muted, false), 3);
    }

    private TextView heading(String label, int size) {
        TextView view = text(label, size, ink, true);
        if (Build.VERSION.SDK_INT >= 28) view.setAccessibilityHeading(true);
        return view;
    }

    private void header(String label, View action) {
        var line = row();
        line.addView(heading(label, 29), new LinearLayout.LayoutParams(0, -2, 1));
        line.addView(action);
        add(body, line, 0);
    }

    private void section(String label) {
        add(body, heading(label, 18), 22);
    }

    private LinearLayout group() {
        var group = column();
        group.setBackground(background(card, 20, true));
        group.setPadding(dp(1), dp(1), dp(1), dp(1));
        return group;
    }

    private void divider(LinearLayout group, int inset) {
        View line = new View(this);
        line.setBackgroundColor(border);
        var params = new LinearLayout.LayoutParams(-1, dp(1));
        params.setMarginStart(dp(inset));
        params.setMarginEnd(dp(16));
        group.addView(line, params);
    }

    private FrameLayout badge(Glyph glyph) {
        int tint = switch (glyph) {
            case GLOBE, PING, TILE -> store.dark() ? 0xff88caff : 0xff1562ac;
            case SHIELD, LOCK, KEY -> success;
            default -> accent;
        };
        var badge = new FrameLayout(this);
        badge.setBackground(background((tint & 0x00ffffff) | (store.dark() ? 0x22000000 : 0x16000000), 12, false));
        badge.addView(new VpnIcon(this, glyph, tint), new FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER));
        return badge;
    }

    private LinearLayout rowContent(Glyph glyph, String label, String detail) {
        var copy = column();
        copy.addView(text(label, 16, ink, true));
        if (!detail.isEmpty()) add(copy, text(detail, 13, muted, false), 2);
        return rowContent(glyph, copy);
    }

    private LinearLayout rowContent(Glyph glyph, LinearLayout copy) {
        var entry = row();
        entry.setPadding(dp(14), dp(10), dp(12), dp(10));
        entry.setMinimumHeight(dp(62));
        entry.addView(badge(glyph), new LinearLayout.LayoutParams(dp(38), dp(38)));
        copy.setPadding(dp(12), 0, dp(8), 0);
        entry.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        return entry;
    }

    private void link(LinearLayout group, Glyph glyph, String label, String detail, boolean external, Runnable action) {
        if (group.getChildCount() > 0) divider(group, 64);
        var entry = rowContent(glyph, label, detail);
        entry.addView(new VpnIcon(this, external ? Glyph.EXTERNAL : Glyph.NEXT, muted),
            new LinearLayout.LayoutParams(dp(20), dp(20)));
        clickable(entry, action);
        add(group, entry, 0);
    }

    private void switchRow(LinearLayout group, Glyph glyph, String label, String detail, boolean checked,
                           java.util.function.Consumer<Boolean> change) {
        if (group.getChildCount() > 0) divider(group, 64);
        var entry = rowContent(glyph, label, detail);
        Switch control = toggle(label, checked);
        control.setContentDescription(detail.isEmpty() ? label : label + ". " + detail);
        control.setOnCheckedChangeListener((button, on) -> change.accept(on));
        entry.addView(control);
        // Keep a single accessible switch while making the whole row a touch target.
        clickable(entry, control::performClick);
        entry.setFocusable(false);
        entry.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        add(group, entry, 0);
    }

    private void back(String label, String destination) {
        var back = row();
        back.setMinimumHeight(dp(48));
        back.addView(new VpnIcon(this, Glyph.BACK, accent), new LinearLayout.LayoutParams(dp(22), dp(22)));
        TextView title = text(label, 15, accent, true);
        title.setPadding(dp(8), 0, dp(12), 0);
        back.addView(title);
        clickable(back, () -> show(destination));
        body.addView(back, new LinearLayout.LayoutParams(-2, -2));
    }

    private void show(String next) {
        if (next.equals(page)) return;
        if ("key".equals(page)) keyDraft = "";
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
        if (Build.VERSION.SDK_INT < 35) {
            getWindow().setStatusBarColor(surface);
            getWindow().setNavigationBarColor(card);
        }
        getWindow().getDecorView().setSystemUiVisibility(store.dark() ? 0 :
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var system = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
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
        refreshServersButton = null;
        subscriptionExpiryText = null;
        subscriptionRefreshText = null;
        if (updateBanner == null) {
            updateBanner = column();
            updateBanner.setVisibility(View.GONE);
        } else if (updateBanner.getParent() instanceof ViewGroup parent) {
            parent.removeView(updateBanner);
        }
        updateBanner.setPadding(pageInset(), dp(6), pageInset(), 0);
        root.addView(updateBanner, new LinearLayout.LayoutParams(-1, -2));
        scroll.setFillViewport(true);
        body = column();
        body.setPadding(pageInset(), dp(14), pageInset(), dp(16));
        boolean showServers = !cookie.isEmpty() && "servers".equals(page);
        if (showServers) {
            serverList = new ListView(this);
            serverList.setItemsCanFocus(true);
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
        renderedWarning = warning;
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
            case "subscription" -> buildSubscriptionSettings();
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
            case "ping", "logs", "about", "subscription" -> "settings";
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
            pill.addView(new VpnIcon(this, tab.icon, foreground), new FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER));
            item.addView(pill, new LinearLayout.LayoutParams(dp(56), dp(32)));
            TextView label = text(tab.title, 12, foreground, true);
            label.setAutoSizeTextTypeUniformWithConfiguration(dp(10), Math.max(dp(10) + 1, Math.round(label.getTextSize())), 1,
                android.util.TypedValue.COMPLEX_UNIT_PX);
            label.setGravity(Gravity.CENTER);
            label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            label.setMaxLines(1);
            add(item, label, 2);
            clickable(item, () -> {
                if (!page.equals(tab.page)) show(tab.page);
                else if (serverList != null) serverList.setSelection(0);
                else contentScroll.scrollTo(0, 0);
            });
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
        if (replace) {
            back("Ключ доступа", "account");
            title("Заменить ключ", "Новый ключ заменит текущий после проверки.");
        } else {
            var logo = new FrameLayout(this);
            logo.setBackground(background(primary, 20, false));
            logo.addView(new VpnIcon(this, Glyph.SHIELD, Color.WHITE),
                new FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER));
            var logoLayout = new LinearLayout.LayoutParams(dp(66), dp(66));
            logoLayout.topMargin = dp(26);
            logoLayout.bottomMargin = dp(12);
            body.addView(logo, logoLayout);
            title("Lizercool", "Войдите по ключу из личного кабинета.");
        }
        if (tunnelActive()) {
            String protection = TunnelService.detail.isEmpty() ? "Проверьте состояние VPN" : TunnelService.detail;
            add(body, card("Защита VPN", protection, pale), 12);
            add(body, button(disconnectLabel(), card, accent, this::disconnect), 8);
        }
        if (policy == null) {
            add(body, text("Загружаем настройки маршрутизации…", 14, muted, false), 12);
            return;
        }
        if (storageUnavailable) {
            add(body, card("Хранилище ключей временно недоступно", "", pale), 12);
            Button retry = button("Повторить", primary, Color.WHITE, this::loadSession);
            retry.setEnabled(!busy);
            add(body, retry, 8);
            return;
        }
        EditText input = new EditText(this);
        input.setHint("rw_…");
        input.setId(View.generateViewId());
        var label = text("Ключ доступа", 14, ink, true);
        label.setLabelFor(input.getId());
        add(body, label, 24);
        input.setSingleLine(true);
        input.setTextColor(ink);
        input.setHintTextColor(muted);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setText(keyDraft);
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                keyDraft = text.toString();
            }
            @Override public void afterTextChanged(Editable text) {}
        });
        input.setEnabled(!busy);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        input.setBackground(background(card, 13, true));
        add(body, input, 8);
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
        header("Lizercool", iconButton(store.dark() ? Glyph.SUN : Glyph.MOON,
            store.dark() ? "Включить светлую тему" : "Включить тёмную тему", () -> {
                store.dark(!store.dark());
                render();
            }));

        // Fill short pages without forcing a fixed-height layout on small displays.
        body.addView(new android.widget.Space(this), new LinearLayout.LayoutParams(-1, 0, 1));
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
        boolean retrying = state == TunnelService.State.BLOCKED && TunnelService.hasConnectionRequest();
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
            case BLOCKED -> "Kill Switch блокирует трафик VPN. Доступность прямых маршрутов зависит от состояния защиты.";
            case STOPPING -> "Останавливаем туннель";
            case FAILED -> "Не удалось запустить туннель";
            case OFF -> "Нажмите на кнопку, чтобы подключить VPN";
        } : TunnelService.detail;
        int statusColor = switch (state) {
            case CONNECTED -> success;
            case FAILED, BLOCKED -> danger;
            default -> ink;
        };
        boolean connectQueued = TunnelService.connectQueued();
        boolean stopQueued = TunnelService.stopQueued();
        boolean hasRequest = TunnelService.hasConnectionRequest();
        HomeControls.Action action = HomeControls.action(state.name(), awaitingVpnPermission,
            connectQueued, stopQueued, hasRequest, TunnelService.activeServer != null);
        Glyph glyph = switch (state) {
            case CONNECTED -> Glyph.CHECK;
            case FAILED, BLOCKED -> Glyph.ALERT;
            case RECONNECTING, WAITING, PROTECTING -> Glyph.RETRY;
            default -> Glyph.POWER;
        };
        var config = getResources().getConfiguration();
        boolean sideBySide = config.screenHeightDp < 480 && config.screenWidthDp >= 480;
        int diameter = dp(sideBySide ? 156 : config.screenHeightDp < 700 ? 202 : 244);
        int discSize = Math.round(diameter * (126f / 244));
        int iconSize = Math.round(diameter * (46f / 244));
        var panel = sideBySide ? row() : column();
        boolean connected = state == TunnelService.State.CONNECTED;
        boolean failed = state == TunnelService.State.FAILED || state == TunnelService.State.BLOCKED;
        int color = connected ? success : failed ? danger : accent;
        var dial = new FrameLayout(this);
        dial.addView(new TunnelRing(color, moving || retrying), new FrameLayout.LayoutParams(-1, -1));
        var power = new FrameLayout(this);
        var disc = new GradientDrawable(GradientDrawable.Orientation.TL_BR, connected ?
            new int[]{0xff32bb9f, 0xff087365} : failed ? new int[]{0xffe86f82, 0xffa42654} :
            new int[]{0xffa18aff, 0xff6d49e9, 0xff4626a7});
        disc.setShape(GradientDrawable.OVAL);
        disc.setStroke(dp(1), 0x66ffffff);
        power.setBackground(disc);
        power.addView(new VpnIcon(this, glyph, Color.WHITE), new FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER));
        dial.addView(power, new FrameLayout.LayoutParams(discSize, discSize, Gravity.CENTER));
        panel.addView(dial, new LinearLayout.LayoutParams(sideBySide ? diameter : -1, diameter));
        if (action != HomeControls.Action.NONE) {
            boolean start = action == HomeControls.Action.CONNECT;
            clickable(power, start ? this::connect : this::disconnect);
            power.setForeground(new RippleDrawable(ColorStateList.valueOf(0x55ffffff), null,
                background(Color.WHITE, 64, false)));
            power.setContentDescription(start
                ? (state == TunnelService.State.OFF ? "Подключить" : "Повторить")
                : (TunnelService.systemAlwaysOn() ? "Открыть системные настройки VPN" : "Отключить"));
        } else {
            power.setEnabled(false);
        }
        var caption = column();
        TextView status = text(heading, 27, statusColor, true);
        status.setGravity(Gravity.CENTER);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(caption, status, 0);
        TextView subtitle = text(detail, 14, muted, false);
        subtitle.setGravity(Gravity.CENTER);
        add(caption, subtitle, 5);
        panel.addView(caption, sideBySide ? new LinearLayout.LayoutParams(0, -2, 1)
            : new LinearLayout.LayoutParams(-1, -2));
        add(body, panel, 12);
        if (HomeControls.canRetryBlocked(state.name(), awaitingVpnPermission, connectQueued, stopQueued, hasRequest)) {
            Button retry = button("Повторить подключение", card, accent, this::connect);
            retry.setEnabled(!busy);
            add(body, retry, 8);
        }

        Xray.Server server = servers.isEmpty() ? null : servers.get(selected);
        body.addView(new android.widget.Space(this), new LinearLayout.LayoutParams(-1, 0, 1));
        section("Сервер");
        var serverPanel = group();
        boolean stacked = narrowLayout();
        var serverLine = stacked ? column() : row();
        var summary = rowContent(Glyph.GLOBE, server == null ? "Выбрать сервер" : server.name(),
            server == null ? "Серверы из подписки" : serverMeta(server) + pingSummary(server));
        summary.addView(new VpnIcon(this, Glyph.NEXT, muted), new LinearLayout.LayoutParams(dp(18), dp(18)));
        clickable(summary, () -> show("servers"));
        serverLine.addView(summary, stacked ? new LinearLayout.LayoutParams(-1, -2) :
            new LinearLayout.LayoutParams(0, -2, 1));
        if (server != null) {
            Button quick = button(pingRun != null && !pingRun.all ? "Пинг…" : "Пинг", pale, accent, () -> startPing(false));
            quick.setEnabled(canPing() && pingRun == null);
            var quickLayout = new LinearLayout.LayoutParams(stacked ? -1 : -2, -2);
            if (stacked) quickLayout.setMargins(dp(10), 0, dp(10), dp(10));
            else quickLayout.setMarginEnd(dp(10));
            serverLine.addView(quick, quickLayout);
        }
        add(serverPanel, serverLine, 0);
        add(body, serverPanel, 10);

        var routes = group();
        String protection = policy.killSwitch ? "Kill Switch включён" : "Kill Switch выключен";
        link(routes, Glyph.ROUTES, "Маршрутизация", policy.dns.label + " · " + protection, false, () -> show("routes"));
        add(body, routes, 12);
        body.addView(new android.widget.Space(this), new LinearLayout.LayoutParams(-1, 0, 1.5f));
    }

    private void buildServers() {
        refreshServersButton = iconButton(Glyph.RETRY, getString(R.string.subscription_refresh_servers),
            () -> refresh(SubscriptionRefresh.MANUAL));
        header("Серверы", refreshServersButton);
        buildSubscriptionSummary();
        if (!servers.isEmpty()) {
            var automatic = group();
            switchRow(automatic, Glyph.AUTO, getString(R.string.server_favorites_only), "Для автовыбора по пингу",
                favorites.autoOnly(), checked -> saveFavorites(new ServerFavorites(favorites.fingerprints(), checked), true));
            if (favorites.autoOnly() && favorites.autoCandidates(servers).isEmpty()) {
                var hint = text("Отметьте сервер звёздочкой или отключите фильтр избранного.", 13, muted, false);
                hint.setPadding(dp(14), 0, dp(14), dp(10));
                add(automatic, hint, 0);
            }
            autoServerButton = button("", primary, Color.WHITE, () -> {
                if (pingRun != null && pingRun.automatic) { cancelPing(); renderPingProgress(); }
                else startPing(true, true);
            });
            updateAutoServerButton();
            var action = new LinearLayout.LayoutParams(-1, -2);
            action.setMargins(dp(12), 0, dp(12), dp(12));
            automatic.addView(autoServerButton, action);
            add(body, automatic, 12);
            var listHeader = row();
            listHeader.addView(heading((narrowLayout() ? "Всего " : "Все серверы · ") + servers.size(), 18), new LinearLayout.LayoutParams(0, -2, 1));
            serverPingButton = allPingButton();
            listHeader.addView(serverPingButton);
            add(body, listHeader, 12);
        } else if (busy || subscriptionRefresh != null) {
            add(body, text("Загружаем список серверов…", 14, muted, false), 18);
        } else {
            add(body, text("Пока нет серверов. Обновите список или проверьте подписку в личном кабинете.", 14, muted, false), 18);
        }
        body.setPadding(pageInset(), dp(14), pageInset(), dp(4));
        serverList.addHeaderView(body, null, false);
        LinearLayout footer = column();
        footer.setPadding(pageInset(), 0, pageInset(), dp(16));
        if (servers.isEmpty() && account != null && !account.active()) {
            add(footer, button("Открыть личный кабинет", primary, Color.WHITE, this::openCabinet), 10);
        }
        serverList.addFooterView(footer, null, false);
        List<Xray.Server> displayed = favorites.displayOrder(servers);
        serverList.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return displayed.size(); }
            @Override public Xray.Server getItem(int position) { return displayed.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View reusable, ViewGroup parent) {
                ServerRow row = reusable instanceof ServerRow existing ? existing : new ServerRow();
                row.bind(getItem(position));
                return row;
            }
        });
    }

    private void buildSubscriptionSummary() {
        var summary = group();
        var copy = column();
        copy.addView(text("Ключ доступа", 16, ink, true));
        var key = rowContent(Glyph.KEY, copy);
        if (account != null && (!"active".equals(account.status()) || account.blocked())) {
            add(copy, text(subscriptionStatus(account), 13, danger, true), 3);
        }
        subscriptionExpiryText = text("", 13, muted, false);
        add(copy, subscriptionExpiryText, 3);
        subscriptionRefreshText = text("", 13, muted, false);
        add(copy, subscriptionRefreshText, 2);
        key.addView(new VpnIcon(this, Glyph.NEXT, muted), new LinearLayout.LayoutParams(dp(20), dp(20)));
        clickable(key, () -> show("account"));
        add(summary, key, 0);
        add(body, summary, 12);
        updateSubscriptionSummary();
    }

    private void updateSubscriptionSummary() {
        if (subscriptionExpiryText == null) return;
        SessionStore.SubscriptionDates dates = store.subscriptionDates();
        subscriptionExpiryText.setText(getString(R.string.subscription_expiry, formatSubscriptionDate(dates.expiresAt())));
        boolean refreshing = subscriptionRefresh != null;
        subscriptionRefreshText.setText(refreshing ? getString(R.string.subscription_refreshing) :
            getString(R.string.subscription_refreshed, formatSubscriptionDate(
                dates.refreshedAt() > 0 ? Instant.ofEpochMilli(dates.refreshedAt()) : null)));
        refreshServersButton.setEnabled(!busy && !refreshing);
        refreshServersButton.setAlpha(refreshServersButton.isEnabled() ? 1f : 0.45f);
    }

    private String formatSubscriptionDate(Instant value) {
        if (value != null) {
            try { return SUBSCRIPTION_DATE.format(value.atZone(ZoneId.systemDefault())); }
            catch (DateTimeException invalid) { }
        }
        return getString(R.string.subscription_date_unknown);
    }

    private void saveFavorites(ServerFavorites updated, boolean autoScopeChanged) {
        if (autoScopeChanged && pingRun != null && pingRun.automatic) cancelPing();
        favorites = updated;
        store.favorites(updated);
        render();
    }

    private void chooseServer(Xray.Server server) {
        int index = Xray.serverIndex(servers, server.fingerprint());
        if (!canChooseServer() || index < 0) return;
        if (pingRun != null && pingRun.automatic) cancelPing();
        selectServer(index);
        updateServerRows();
    }

    private boolean canChooseServer() {
        return policy != null && !busy && !awaitingVpnPermission && !TunnelService.connectQueued() && !TunnelService.stopQueued()
            && TunnelService.state != TunnelService.State.STOPPING
            && (!TunnelService.hasConnectionRequest() || TunnelService.activeServer != null);
    }

    private boolean selectServer(int chosen) {
        Xray.Server server = servers.get(chosen);
        Xray.Server active = TunnelService.activeServer;
        if (active != null && !active.fingerprint().equals(server.fingerprint()) && !requestTunnel(server)) return false;
        selected = chosen;
        saveSelected(cookie, server.fingerprint());
        return true;
    }

    private String serverMeta(Xray.Server server) {
        String protocol = switch (server.transport()) {
            case "hysteria" -> "Hysteria 2 · QUIC";
            case "raw", "tcp" -> "VLESS REALITY · TCP";
            case "grpc" -> "VLESS REALITY · gRPC";
            default -> "VLESS REALITY · XHTTP";
        };
        String country = server.country();
        int route = server.routeId();
        return (country.isEmpty() ? "" : country + " · ") + protocol
            + (route < 0 ? "" : " · Маршрут " + route);
    }

    private final class ServerRow extends LinearLayout {
        private final LinearLayout panel;
        private final LinearLayout selection;
        private final TextView name;
        private final TextView description;
        private final TextView status;
        private final FrameLayout favoriteButton;
        private final VpnIcon star;
        private final VpnIcon selectionIcon;
        private Xray.Server server;

        ServerRow() {
            super(MainActivity.this);
            setOrientation(VERTICAL);
            setPadding(pageInset(), dp(4), pageInset(), dp(4));
            setMinimumHeight(dp(64));
            panel = row();
            panel.setPadding(dp(12), dp(10), dp(8), dp(10));
            selection = row();
            selection.setMinimumHeight(dp(48));
            clickable(selection, () -> chooseServer(server));
            panel.addView(selection, new LinearLayout.LayoutParams(0, -2, 1));
            selectionIcon = new VpnIcon(MainActivity.this, Glyph.GLOBE, accent);
            selection.addView(selectionIcon, new LinearLayout.LayoutParams(dp(28), dp(28)));
            var copy = column();
            var copyLayout = new LinearLayout.LayoutParams(0, -2, 1);
            copyLayout.leftMargin = dp(10);
            selection.addView(copy, copyLayout);
            name = text("", 16, ink, true);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            description = text("", 12, muted, false);
            status = text("", 12, muted, true);
            copy.addView(name);
            add(copy, description, 2);
            add(copy, status, 4);
            favoriteButton = new FrameLayout(MainActivity.this);
            star = new VpnIcon(MainActivity.this, Glyph.STAR, accent);
            favoriteButton.addView(star, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
            clickable(favoriteButton, () -> {
                if (server != null && Xray.serverIndex(servers, server.fingerprint()) >= 0) {
                    saveFavorites(favorites.toggled(server), favorites.autoOnly());
                }
            });
            panel.addView(favoriteButton, new LinearLayout.LayoutParams(dp(48), dp(48)));
            addView(panel, new LayoutParams(-1, -2));
        }

        void bind(Xray.Server value) {
            server = value;
            name.setText(value.name());
            description.setText(serverMeta(value));
            boolean favorite = favorites.contains(value);
            favoriteButton.setSelected(favorite);
            favoriteButton.setContentDescription(getString(favorite ? R.string.server_favorite_remove
                : R.string.server_favorite_add, value.name()));
            star.setGlyph(favorite ? Glyph.STAR_FILLED : Glyph.STAR);
            updatePing();
        }

        void updatePing() {
            if (server == null || servers.isEmpty()) return;
            boolean chosen = server.fingerprint().equals(servers.get(selected).fingerprint());
            selection.setEnabled(canChooseServer());
            if (panel.getBackground() == null || selection.isSelected() != chosen) {
                var fill = background(chosen ? pale : card, 18, true);
                if (chosen) fill.setStroke(dp(1), accent);
                panel.setBackground(fill);
                selection.setSelected(chosen);
                selectionIcon.setGlyph(chosen ? Glyph.CHECK : Glyph.GLOBE);
            }
            Integer delay = pingResults.get(server.fingerprint());
            String availability = delay == null ? pingRun != null && pingRun.targets.stream()
                .anyMatch(target -> target.fingerprint().equals(server.fingerprint())) ? "Проверяем…" : "Пинг не измерен"
                : delay > 0 ? getString(R.string.server_latency, delay) : pingLabel(delay);
            status.setText(chosen ? getString(R.string.server_selected_status, availability) : availability);
            status.setTextColor(delay != null && delay > 0 ? success : delay != null ? danger : chosen ? accent : muted);
        }
    }

    private static String subscriptionStatus(LizercoolApi.Account account) {
        if ("active".equals(account.status()) && !account.blocked()) return "Подписка активна по последней проверке";
        return account.description();
    }

    private void buildAccount() {
        back("Серверы", "servers");
        title("Ключ доступа", "");
        add(body, card("Подключён один ключ", account == null ? "Список серверов загружается по этому ключу." :
            subscriptionStatus(account), pale), 14);
        add(body, button("Заменить ключ", card, accent, () -> show("key")), 10);
        add(body, button("Личный кабинет", card, accent, this::openCabinet), 10);
        add(body, button("Выйти", card, danger, this::signOut), 10);
    }

    private void buildAbout() {
        settingsBack();
        title("О приложении", "");
        String version = versionName();
        add(body, card(version.isEmpty() ? "Lizercool" : "Lizercool · " + version,
            "VPN-клиент · Xray-core", pale), 14);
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
            if (manual && updateDismissed) {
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
        boolean restoreCached = !updateCacheChecked && UpdateApk.hasCachedUpdate(preferences);
        long elapsed = SystemClock.elapsedRealtime();
        long last = preferences.getLong("last_successful_check", -1);
        if (!restoreCached && !updateSchedule.canCheck(manual, last, System.currentTimeMillis(), elapsed)) {
            long remaining = updateSchedule.retryDelay(elapsed);
            if (remaining > 0) {
                updateMain.removeCallbacks(retryUpdate);
                updateMain.postDelayed(retryUpdate, remaining);
            }
            return;
        }
        updateMain.removeCallbacks(retryUpdate);
        updateBusy = true;
        if (manual) {
            updateDismissed = false;
            updateStatus = "Проверяем обновления на GitHub…";
            renderUpdateBanner();
        }
        String installed = versionName();
        boolean arm64 = Build.SUPPORTED_ABIS.length > 0 && "arm64-v8a".equals(Build.SUPPORTED_ABIS[0]);
        Context context = getApplicationContext();
        updateIo.execute(() -> {
            try {
                var cached = restoreCached ? UpdateApk.restore(context, preferences, installed, arm64) : null;
                var release = cached != null ? cached : GitHubUpdates.latest(installed, arm64);
                boolean ready = cached != null || (release != null && UpdateApk.reuse(context, release));
                if (ready && cached == null) UpdateApk.remember(preferences, release);
                updateMain.post(() -> {
                    updateCacheChecked = true;
                    long persisted = updateSchedule.succeeded(System.currentTimeMillis(), release != null);
                    preferences.edit().remove("last_check").putLong("last_successful_check", persisted).apply();
                    updateBusy = false;
                    if (release != null) {
                        if (!release.equals(updateOffer)) updateDismissed = false;
                        updateOffer = release;
                        updatePhase = ready ? UpdatePhase.READY : UpdatePhase.AVAILABLE;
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
                    updateCacheChecked = true;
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
        var current = new UpdateBannerState(updatePhase, updateOffer, updateStatus,
            updateBusy, updateDismissed, store.dark());
        if (current.equals(renderedUpdateBanner)) {
            refreshDownloadProgress();
            return;
        }
        renderedUpdateBanner = current;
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
        heading.setMinimumHeight(dp(48));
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
            case DOWNLOADING -> "Обновление до версии " + version;
            case VERIFYING -> "Проверяем APK и подпись";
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
        if (updatePhase != UpdatePhase.DOWNLOADING && updatePhase != UpdatePhase.VERIFYING) {
            heading.addView(iconButton(Glyph.CLOSE, "Скрыть уведомление об обновлении", () -> {
                updateDismissed = true;
                renderUpdateBanner();
            }));
        }
        panel.addView(heading);
        if (updatePhase == UpdatePhase.DOWNLOADING || updatePhase == UpdatePhase.VERIFYING) {
            var tracker = column();
            tracker.setGravity(Gravity.CENTER_VERTICAL);
            tracker.setMinimumHeight(dp(48));
            updateProgressLabel = text("", 12, muted, false);
            tracker.addView(updateProgressLabel);
            updateProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            updateProgress.setProgressTintList(ColorStateList.valueOf(accent));
            updateProgress.setMax(100);
            updateProgress.setContentDescription("Прогресс загрузки обновления");
            add(tracker, updateProgress, 4);
            panel.addView(tracker);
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
        if (updateProgress.getProgress() == updatePercent && updateProgressLabel.length() > 0) return;
        updateProgress.setProgress(updatePercent);
        updateProgressLabel.setText(getString(R.string.update_progress_percent, updatePercent));
    }

    private void downloadUpdate(View source) {
        if (!source.isEnabled() || !source.isAttachedToWindow() || updateBusy || updateOffer == null ||
                (updatePhase != UpdatePhase.AVAILABLE && updatePhase != UpdatePhase.DOWNLOAD_ERROR)) return;
        source.setEnabled(false);
        GitHubUpdates.Release release = updateOffer;
        updateBusy = true;
        updatePhase = UpdatePhase.DOWNLOADING;
        updateDismissed = false;
        updatePercent = 0;
        updateStatus = "";
        renderUpdateBanner();
        Context context = getApplicationContext();
        var preferences = getSharedPreferences("updates", MODE_PRIVATE);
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
                        if (percent == 100) {
                            updatePhase = UpdatePhase.VERIFYING;
                            refreshUpdateView();
                        } else if (activity != null) activity.refreshDownloadProgress();
                    });
                });
                UpdateApk.remember(preferences, release);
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
                    long elapsed = SystemClock.elapsedRealtime();
                    updateSchedule.failed(elapsed);
                    updateMain.removeCallbacks(retryUpdate);
                    updateMain.postDelayed(retryUpdate, updateSchedule.retryDelay(elapsed));
                    updateDismissed = false;
                    updateStatus = "Проверьте соединение и повторите. Android установит только APK с подписью текущей версии.";
                    refreshUpdateView();
                });
            }
        });
    }

    private void installUpdate() {
        if (updateOffer == null || updateBusy || updatePhase == UpdatePhase.INSTALLING) return;
        if (requireUpdateDownload()) return;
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

    private boolean requireUpdateDownload() {
        if (updateOffer == null || UpdateApk.isDownloaded(this, updateOffer)) return false;
        updatePhase = UpdatePhase.DOWNLOAD_ERROR;
        updateStatus = "Файл обновления удалён из кэша. Скачайте его снова.";
        updateDismissed = false;
        renderUpdateBanner();
        return true;
    }

    private boolean confirmInstalledUpdate() {
        var preferences = getSharedPreferences("updates", MODE_PRIVATE);
        String expected = preferences.getString("installing_version", "");
        if (expected.isEmpty() || !expected.equals(versionName())) return false;
        preferences.edit().remove("installing_version").apply();
        UpdateApk.forget(preferences);
        updatePhase = UpdatePhase.INSTALLED;
        updateOffer = null;
        updateDismissed = false;
        updateStatus = "";
        return true;
    }

    private void buildSettings() {
        title("Настройки", "");
        if (tunnelActive() && !TunnelService.systemAlwaysOn()) {
            Button disconnect = button("Отключить VPN", card, danger, this::disconnect);
            disconnect.setEnabled(!TunnelService.stopQueued());
            add(body, disconnect, 12);
        }

        section("Подключение");
        var network = group();
        link(network, Glyph.KEY, "Подписка", store.autoRefreshSubscription() ? "Автообновление включено"
            : "Автообновление выключено", false, () -> show("subscription"));
        link(network, Glyph.PING, "Пинг", store.pingEndpoint().label, false, () -> show("ping"));
        add(body, network, 10);

        section("Приложение");
        var app = group();
        switchRow(app, Glyph.MOON, "Тёмная тема", "", store.dark(), dark -> {
            store.dark(dark);
            render();
        });
        link(app, Glyph.LOGS, "Логи", "События подключения", false, () -> show("logs"));
        link(app, Glyph.INFO, "О приложении", "Lizercool " + versionName(), false, () -> show("about"));
        add(body, app, 10);

        section("Android");
        var system = group();
        link(system, Glyph.TILE, "Добавить плитку VPN", "Для быстрого доступа из шторки", false, this::addVpnTile);
        link(system, Glyph.LOCK, "Системные настройки VPN", "", true, this::openSystemVpnSettings);
        add(body, system, 10);
    }

    private void buildSubscriptionSettings() {
        settingsBack();
        title("Подписка", "");
        var options = group();
        switchRow(options, Glyph.RETRY, getString(R.string.subscription_auto_refresh), "", store.autoRefreshSubscription(), enabled -> {
            store.autoRefreshSubscription(enabled);
            scheduleSubscriptionRefresh();
        });
        add(body, options, 14);
        add(body, text("Список обновляется раз в 6 часов, пока открыто приложение или работает VPN. Проверка доступа к VPN выполняется отдельно.",
            14, muted, false), 10);
    }

    private void addVpnTile() {
        if (Build.VERSION.SDK_INT >= 33) {
            StatusBarManager bar = getSystemService(StatusBarManager.class);
            if (bar == null) {
                showTileInstructions();
                return;
            }
            try {
                bar.requestAddTileService(new ComponentName(this, VpnTileService.class), getString(R.string.vpn_tile_label),
                    Icon.createWithResource(this, R.drawable.ic_vpn_tile), getMainExecutor(), result -> {
                        if (isDestroyed()) return;
                        if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED) {
                            Toast.makeText(this, "Плитка добавлена", Toast.LENGTH_SHORT).show();
                        } else if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                            Toast.makeText(this, "Плитка уже в шторке", Toast.LENGTH_SHORT).show();
                        } else if (result != StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED) {
                            showTileInstructions();
                        }
                    });
                return;
            } catch (SecurityException unavailable) {
                // Some Android builds only allow adding tiles from the system editor.
            }
        }
        showTileInstructions();
    }

    private void showTileInstructions() {
        dialogBuilder().setTitle("Плитка Lizercool VPN")
            .setMessage("Откройте шторку, нажмите «Изменить» и перетащите Lizercool VPN в быстрые настройки.")
            .setPositiveButton("Понятно", null).show();
    }

    private String versionName() {
        try {
            String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return version == null ? "" : version;
        } catch (PackageManager.NameNotFoundException ignored) { return ""; }
    }

    private void openSystemVpnSettings() {
        if (!openExternal(new Intent(Settings.ACTION_VPN_SETTINGS)) && !openExternal(new Intent(Settings.ACTION_SETTINGS))) {
            Toast.makeText(this, "Откройте настройки VPN в Android вручную.", Toast.LENGTH_LONG).show();
        }
    }

    private boolean openExternal(Intent intent) {
        try {
            startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            return false;
        }
    }

    private String disconnectLabel() { return TunnelService.systemAlwaysOn() ? "Настройки VPN" : "Отключить"; }

    private void settingsBack() {
        back("Настройки", "settings");
    }

    private void buildPing() {
        settingsBack();
        title("Пинг", "Выберите адрес для проверки задержки через каждый сервер.");
        var choices = new RadioGroup(this);
        choices.setOrientation(RadioGroup.VERTICAL);
        choices.setBackground(background(card, 16, true));
        choices.setPadding(dp(12), dp(6), dp(12), dp(6));
        PingEndpoint selectedEndpoint = store.pingEndpoint();
        for (PingEndpoint endpoint : PingEndpoint.values()) {
            var choice = new RadioButton(this);
            choice.setId(View.generateViewId());
            choice.setTag(endpoint);
            choice.setText(getString(R.string.ping_endpoint_option, endpoint.label, endpoint.url()));
            choice.setTextSize(14);
            choice.setTextColor(ink);
            choice.setButtonTintList(ColorStateList.valueOf(accent));
            choice.setMinHeight(dp(58));
            choices.addView(choice, new RadioGroup.LayoutParams(-1, -2));
            if (endpoint == selectedEndpoint) choices.check(choice.getId());
        }
        choices.setOnCheckedChangeListener((group, id) -> {
            View choice = group.findViewById(id);
            if (choice == null || !(choice.getTag() instanceof PingEndpoint endpoint) || endpoint == store.pingEndpoint()) return;
            cancelPing();
            pingResults.clear();
            store.pingEndpoint(endpoint);
        });
        add(body, choices, 14);
    }

    private Button allPingButton() {
        Button all = button("", pale, accent, () -> {
            if (pingRun != null && pingRun.all) { cancelPing(); renderPingProgress(); }
            else startPing(true);
        });
        updateAllPingButton(all);
        return all;
    }

    private void updateAllPingButton(Button button) {
        boolean running = pingRun != null && pingRun.all && !pingRun.automatic;
        button.setText(running ? "Отмена · " + pingCompleted + "/" + pingRun.targets.size() : "Пинг всех");
        button.setContentDescription(running ? "Отменить пинг всех серверов" : "Пинг всех серверов");
        button.setEnabled(running || (canPing() && pingRun == null));
    }

    private void updateAutoServerButton() {
        if (autoServerButton == null) return;
        boolean running = pingRun != null && pingRun.automatic;
        boolean hasCandidates = !favorites.autoCandidates(servers).isEmpty();
        autoServerButton.setEnabled(running || (canPing() && canChooseServer() && pingRun == null && hasCandidates));
        autoServerButton.setText(running ? "Проверка " + pingCompleted + " из " + pingRun.targets.size() + " · Отменить"
            : "Выбрать самый быстрый");
    }

    private String pingSummary(Xray.Server server) {
        Integer delay = pingResults.get(server.fingerprint());
        return delay == null ? "" : " · " + pingLabel(delay);
    }

    private boolean canPing() { return !busy && account != null && account.lease() != null && !servers.isEmpty(); }

    private void startPing(boolean all) { startPing(all, false); }

    private void startPing(boolean all, boolean automatic) {
        if (pingRun != null || !canPing() || automatic && !canChooseServer()) return;
        List<Xray.Server> targets = all ? new ArrayList<>(automatic ? favorites.autoCandidates(servers) : servers)
            : Collections.singletonList(servers.get(selected));
        if (targets.isEmpty()) return;
        pingRun = new PingRun(cookie, targets, all, automatic, store.pingEndpoint());
        PingRun started = pingRun;
        pingLimit = account.lease();
        pingObserver = (session, result) -> {
            if (!started.session.equals(session)) return;
            runOnUiThread(() -> {
                if (pingRun != started) return;
                pingLimit = AccessLease.latestLimit(pingLimit, result.account() == null ? null : result.account().lease());
                if (!result.revokedReason(null).isEmpty() || (result.servers() != null && result.servers().isEmpty())
                        || (pingLease != null && pingLimit.deadline() < pingLease.deadline())) {
                    cancelPing();
                    renderPingProgress();
                }
            });
        };
        SubscriptionCheck.observeProbes(pingObserver);
        pingCompleted = 0;
        main.postDelayed(pingDeadline, all ? PING_ALL_TIMEOUT_MS : PING_SINGLE_TIMEOUT_MS);
        for (var server : targets) pingResults.remove(server.fingerprint());
        if (all && !"servers".equals(page)) show("servers");
        else renderPingProgress();
        authorizePing(pingRun);
    }

    private void authorizePing(PingRun run) {
        String retained = run.targets.size() == 1 ? run.targets.get(0).fingerprint() : store.selectedServer();
        SubscriptionCheck.request(api, store, run.session, retained, false, result -> {
            TunnelService.subscriptionRefreshed(run.session, retained, result);
            runOnUiThread(() -> {
                if (isDestroyed() || busy || pingRun != run || !cookie.equals(run.session)) return;
                syncCatalog();
                scheduleSubscriptionRefresh();
                if (pingRun != run) return;
                long now = SystemClock.elapsedRealtime();
                if (!result.authorizesProbes(run.targets.subList(pingCompleted, run.targets.size()), now)) {
                    for (int i = pingCompleted; i < run.targets.size(); i++) {
                        pingResults.put(run.targets.get(i).fingerprint(), ProxyPingService.ERROR);
                    }
                    cancelPing();
                    VpnLog.add(VpnLog.Event.PING_FAILED);
                    renderPingProgress();
                    return;
                }
                pingLease = result.account().lease().cappedBy(pingLimit, now);
                if (pingLease == null) {
                    cancelPing();
                    renderPingProgress();
                    return;
                }
                nextPingGroup(run);
            });
        });
    }

    private void nextPingGroup(PingRun run) {
        if (!pingLease.validAt(SystemClock.elapsedRealtime())) {
            authorizePing(run);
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
        ping.start(network, configs, run.endpoint, tunnelActive(), pingLease.deadline(), delays -> {
            if (isDestroyed() || pingRun != run || !cookie.equals(run.session)) return;
            for (int delay : delays) {
                Xray.Server tested = run.targets.get(pingCompleted++);
                pingResults.put(tested.fingerprint(), delay);
            }
            if (pingCompleted == run.targets.size()) {
                finishPing();
                if (run.automatic) applyAutoSelection(run);
                VpnLog.add(run.all ? VpnLog.Event.PING_ALL :
                    delays[0] > 0 ? VpnLog.Event.PING_OK : VpnLog.Event.PING_FAILED);
            } else {
                nextPingGroup(run);
            }
            if ("home".equals(page) || "servers".equals(page) || "logs".equals(page)) {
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
        if (best >= 0 && canChooseServer() && selectServer(best)) {
            Xray.Server server = servers.get(best);
            Toast.makeText(this, "Выбран сервер «" + server.name() + "» · " + currentRun.get(server.fingerprint()) + " мс",
                Toast.LENGTH_SHORT).show();
        } else if (best < 0) {
            Toast.makeText(this, "Серверы не ответили. Текущий выбор сохранён.", Toast.LENGTH_SHORT).show();
        }
    }

    private void finishPing() {
        if (pingObserver != null) SubscriptionCheck.removeProbes(pingObserver);
        pingObserver = null;
        pingRun = null;
        pingLimit = pingLease = null;
        main.removeCallbacks(pingDeadline);
    }

    private void cancelPing() {
        finishPing();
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
        var history = group();
        for (var entry : entries) {
            if (history.getChildCount() != 0) divider(history, 14);
            var line = column();
            line.setPadding(dp(14), dp(10), dp(14), dp(10));
            line.addView(text(entry.time(), 12, muted, true));
            add(line, text(entry.label(), 14, ink, false), 3);
            add(history, line, 0);
        }
        add(body, history, 12);
    }

    private void copyLogs() {
        var content = new StringBuilder();
        for (var entry : VpnLog.snapshot()) {
            content.append(entry.time()).append("  ").append(entry.label()).append('\n');
        }
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Lizercool", content.toString()));
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Логи скопированы", Toast.LENGTH_SHORT).show();
    }

    private void buildRoutes() {
        header("Маршрутизация", iconButton(Glyph.INFO, "Как работают правила", this::showRoutingHelp));
        add(body, text("По умолчанию трафик идёт через VPN. Правила подписки и обязательные маршруты имеют приоритет.",
            14, muted, false), 6);

        var network = group();
        link(network, Glyph.GLOBE, "DNS через VPN", policy.dns.label, false, this::chooseDns);
        add(body, network, 16);

        section("Защита при обрыве");
        var protection = group();
        switchRow(protection, Glyph.SHIELD, "Kill Switch", "Блокирует трафик VPN при потере соединения.",
            policy.killSwitch, on -> savePolicy(policy.withSettings(policy.rules, policy.fallback, on, policy.dns)));
        link(protection, Glyph.LOCK, "Блокировка в Android", TunnelService.systemProtection(), true,
            this::openSystemVpnSettings);
        add(body, protection, 10);

        section("Мои правила");
        add(body, text("Выберите, какие адреса открывать напрямую, а какие через VPN.", 14, muted, false), 5);
        add(body, button("Добавить правило", primary, Color.WHITE, () -> editRule(-1)), 12);
        for (int i = 0; i < policy.rules.size(); i++) {
            RoutePolicy.Rule rule = policy.rules.get(i);
            if (rule.manual()) add(body, ruleRow(i, rule), 10);
        }
    }

    private void showRoutingHelp() {
        dialogBuilder().setTitle("Как работают правила")
            .setMessage("Сначала применяются правила подписки и обязательные маршруты. Российские сервисы из списка и локальная сеть идут напрямую, если правила выше не требуют другого."
                + "\n\nЗатем проверяются ваши правила: точный домен, самая длинная доменная зона и самая узкая IP-подсеть. Если имя скрыто, учитывается IP. Остальной трафик идёт через VPN."
                + "\n\nДля прямых доменных маршрутов используется Яндекс.DNS. Выбор DNS в приложении относится к трафику VPN."
                + "\n\nЧтобы сохранить защиту при перезапуске, в настройках Android откройте Lizercool и включите «Постоянный VPN» и «Блокировать подключения без VPN».")
            .setPositiveButton("Понятно", null).show();
    }

    private LinearLayout ruleRow(int index, RoutePolicy.Rule rule) {
        var panel = group();
        panel.setPadding(dp(14), dp(6), dp(10), dp(8));
        var heading = row();
        var copy = column();
        copy.setGravity(Gravity.CENTER_VERTICAL);
        copy.setMinimumHeight(dp(48));
        copy.addView(text(rule.display(), 16, rule.enabled() ? ink : muted, true));
        add(copy, text(rule.kind().label, 13, muted, false), 2);
        clickable(copy, () -> editRule(index));
        heading.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        Switch enabled = toggle("Правило " + rule.display(), rule.enabled());
        enabled.setOnCheckedChangeListener((v, checked) ->
            updateRule(index, new RoutePolicy.Rule(rule.kind(), rule.value(), rule.action(), checked)));
        heading.addView(enabled);
        panel.addView(heading);
        var controls = row();
        Button direction = button(rule.action().label, pale, accent, () ->
            chooseRoute(rule.display(), rule.action(), action ->
                updateRule(index, new RoutePolicy.Rule(rule.kind(), rule.value(), action, rule.enabled()))));
        direction.setContentDescription("Маршрут для " + rule.display() + " · " + rule.action().label);
        controls.addView(direction, new LinearLayout.LayoutParams(0, -2, 1));
        controls.addView(iconButton(Glyph.EDIT, "Изменить правило " + rule.display(), () -> editRule(index)));
        add(panel, controls, 4);
        return panel;
    }

    private Switch toggle(String label, boolean checked) {
        Switch toggle = new Switch(this);
        toggle.setMinWidth(dp(48));
        toggle.setMinHeight(dp(48));
        toggle.setContentDescription(label);
        toggle.setThumbTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
            new int[]{accent, muted}));
        toggle.setTrackTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
            new int[]{store.dark() ? 0xff59479a : 0xffc7b9ff, border}));
        toggle.setChecked(checked);
        return toggle;
    }

    private void chooseRoute(String name, RoutePolicy.Action selected, java.util.function.Consumer<RoutePolicy.Action> apply) {
        dialogBuilder().setTitle(name).setSingleChoiceItems(new String[]{"Напрямую", "Через VPN"},
            selected == null ? -1 : selected.ordinal(),
            (dialog, index) -> {
                dialog.dismiss();
                RoutePolicy.Action route = RoutePolicy.Action.values()[index];
                if (route != selected) apply.accept(route);
            }).setNegativeButton("Закрыть", null).show();
    }

    private void chooseDns() {
        var profiles = RoutePolicy.Dns.values();
        var labels = Arrays.stream(profiles).map(dns -> dns.label).toArray(String[]::new);
        dialogBuilder().setTitle("DNS через VPN").setSingleChoiceItems(labels, policy.dns.ordinal(), (dialog, index) -> {
            dialog.dismiss();
            if (profiles[index] != policy.dns) {
                savePolicy(policy.withSettings(policy.rules, policy.fallback, policy.killSwitch, profiles[index]));
            }
        }).setNegativeButton("Закрыть", null).show();
    }

    private void updateRule(int index, RoutePolicy.Rule rule) {
        savePolicy(policy.withManualRule(index, rule));
        if (index < 0 && "routes".equals(page)) {
            ScrollView scroll = contentScroll;
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private AlertDialog.Builder dialogBuilder() {
        return new AlertDialog.Builder(this, store.dark() ? R.style.DialogDark : R.style.DialogLight);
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
        var kinds = RoutePolicy.Kind.MANUAL;
        String[] labels = kinds.stream().map(kind -> kind.label).toArray(String[]::new);
        Spinner type = new Spinner(context, Spinner.MODE_DROPDOWN);
        var adapter = new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, labels);
        type.setAdapter(adapter);
        type.setMinimumHeight(dp(48));
        type.setContentDescription("Тип правила");
        type.setSelection(old == null ? 0 : kinds.indexOf(old.kind()));
        var fieldName = text("Адрес или зона", 13, muted, true);
        EditText value = dialogInput(context, "");
        value.setId(View.generateViewId());
        fieldName.setLabelFor(value.getId());
        if (old != null) value.setText(old.display());
        value.setHint(kinds.get(type.getSelectedItemPosition()).example);
        type.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View item, int index, long id) {
                value.setHint(kinds.get(index).example);
                value.setError(null);
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });
        RadioGroup action = options(context, "Напрямую", "Через VPN", old == null || old.action() == RoutePolicy.Action.DIRECT);
        int direct = action.getChildAt(0).getId();
        inner.addView(text("Правила подписки и обязательные маршруты применяются первыми.", 14, muted, false));
        add(inner, text("Тип правила", 13, muted, true), 14);
        add(inner, type, 2);
        add(inner, fieldName, 12);
        add(inner, value, 2);
        add(inner, text("Направление трафика", 13, muted, true), 14);
        add(inner, action, 3);
        builder.setTitle(old == null ? "Добавить правило" : "Изменить правило")
            .setView(scroll).setPositiveButton("Сохранить", null).setNegativeButton("Отмена", null);
        if (old != null) builder.setNeutralButton("Удалить", (d, w) -> updateRule(position, null));
        var dialog = builder.create();
        dialog.show();
        if (old != null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(danger);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            RoutePolicy.Kind kind = kinds.get(type.getSelectedItemPosition());
            try {
                var rule = new RoutePolicy.Rule(kind, value.getText().toString(),
                    action.getCheckedRadioButtonId() == direct ? RoutePolicy.Action.DIRECT : RoutePolicy.Action.VPN,
                    old == null || old.enabled());
                updateRule(position, rule);
                dialog.dismiss();
            } catch (IllegalArgumentException failure) {
                value.requestFocus();
                value.setError(failure.getMessage());
            }
        });
    }

    private RadioGroup options(Context context, String first, String second, boolean chooseFirst) {
        RadioGroup group = new RadioGroup(context);
        group.setOrientation(RadioGroup.VERTICAL);
        for (String label : new String[]{first, second}) {
            RadioButton button = new RadioButton(context);
            button.setId(View.generateViewId());
            button.setText(label);
            button.setButtonTintList(ColorStateList.valueOf(accent));
            button.setMinHeight(dp(48));
            group.addView(button, new RadioGroup.LayoutParams(-1, -2));
        }
        group.check(group.getChildAt(chooseFirst ? 0 : 1).getId());
        return group;
    }

    private void openCabinet() {
        if (!openExternal(new Intent(Intent.ACTION_VIEW, Uri.parse(LizercoolApi.ORIGIN)))) {
            Toast.makeText(this, "Откройте " + LizercoolApi.ORIGIN + " в браузере.", Toast.LENGTH_LONG).show();
        }
    }

    private void savePolicy(RoutePolicy updated) {
        if (policy.rules.equals(updated.rules) && policy.dns == updated.dns && policy.killSwitch == updated.killSwitch) {
            return;
        }
        policy = updated;
        store.policy(updated);
        if (tunnelActive() && !TunnelService.stopQueued()) {
            try {
                startService(new Intent(this, TunnelService.class).setAction(TunnelService.CONFIGURE));
            } catch (IllegalStateException | SecurityException unavailable) {
                message = "Настройки сохранены. Переподключите VPN, чтобы применить изменения.";
            }
        }
        render();
    }

    private void connect() {
        if (policy == null || busy || awaitingVpnPermission || TunnelService.connectQueued() || TunnelService.stopQueued()
                || TunnelService.hasConnectionRequest()) return;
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
            resumeVpnPermission();
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == INSTALL_UPDATE) {
            if (!confirmInstalledUpdate()) {
                getSharedPreferences("updates", MODE_PRIVATE).edit().remove("installing_version").apply();
                updatePhase = UpdatePhase.INSTALL_ERROR;
                updateStatus = "Текущая версия осталась прежней. Можно повторить установку.";
                if (requireUpdateDownload()) return;
            }
            updateDismissed = false;
            renderUpdateBanner();
            return;
        }
        if (request != VPN_PERMISSION) return;
        if (result == RESULT_OK) resumeVpnPermission();
        else {
            awaitingVpnPermission = false;
            message = "Для подключения разрешите Lizercool создать VPN в настройках Android.";
            render();
        }
    }

    private void resumeVpnPermission() {
        awaitingVpnPermission = true;
        connectAfterPermission = true;
        finishVpnPermission();
    }

    private void finishVpnPermission() {
        if (!resumed || policy == null || busy || !connectAfterPermission || subscriptionRefresh == SubscriptionRefresh.INITIAL) return;
        connectAfterPermission = false;
        awaitingVpnPermission = false;
        if (!cookie.isEmpty()) connect();
    }

    private void startTunnel() {
        if (!servers.isEmpty() && account != null && account.lease() != null) requestTunnel(servers.get(selected));
        if ("home".equals(page)) render();
        else updateServerRows();
    }

    private boolean requestTunnel(Xray.Server server) {
        if (policy == null) return false;
        try {
            return TunnelService.connect(this, server, cookie);
        } catch (IllegalStateException | SecurityException unavailable) {
            message = "Android не запустил VPN. Повторите попытку.";
            render();
            return false;
        }
    }

    private void disconnect() {
        if (TunnelService.systemAlwaysOn()) {
            openSystemVpnSettings();
            return;
        }
        try {
            if (!TunnelService.disconnect(this)) return;
        } catch (IllegalStateException | SecurityException unavailable) {
            message = "Android не принял запрос на отключение.";
        }
        render();
    }

    private void acceptKey(String key) {
        if (busy) return;
        forgetPings();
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
                main.post(() -> RoutingCatalogJob.ensureScheduled(getApplicationContext()));
                if (!old.isEmpty() && !old.equals(candidate)) TunnelService.invalidateSession(old, "Ключ доступа изменён");
                String saved = candidate;
                var signedIn = new SubscriptionCheck.Result(next, !list.isEmpty() || next.revoked() ? list : null, false, notice);
                store.recordSubscription(saved, signedIn, "", true, SystemClock.elapsedRealtime());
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
                    subscriptionRefresh = null;
                    page = next.active() && !list.isEmpty() ? "home" : "servers";
                    message = resultMessage;
                    render();
                    scheduleSubscriptionRefresh();
                });
                if (!old.isEmpty() && !old.equals(saved)) try { api.logout(old); } catch (Exception ignored) {}
            } catch (Exception | LinkageError failure) {
                if (!candidate.isEmpty() && !candidate.equals(old)) try { api.logout(candidate); } catch (Exception ignored) {}
                failureMessage(SubscriptionCheck.signInMessage(stage, failure));
            }
        });
    }

    private void syncCatalog() {
        if (cookie.isEmpty()) return;
        if (!store.currentCatalogSession(cookie)) {
            clearAccount();
            message = "";
            render();
            return;
        }
        var cached = store.catalog(cookie);
        var before = account;
        account = cached.account();
        boolean changed = servers != cached.servers() && !sameServers(servers, cached.servers());
        if (changed) applyServerList(cookie, cached.servers());
        else servers = cached.servers();
        if (changed || before == null && account != null
                || before != null && (account == null || !subscriptionStatus(before).equals(subscriptionStatus(account)))) render();
        else updateSubscriptionSummary();
    }

    private void scheduleSubscriptionRefresh() {
        main.removeCallbacks(refreshSubscriptionTask);
        if (!showing || busy || subscriptionRefresh != null || cookie.isEmpty() || !store.autoRefreshSubscription()) return;
        main.postDelayed(refreshSubscriptionTask, Math.max(0, store.catalog(cookie).nextCheck() - SystemClock.elapsedRealtime()));
    }

    private void refresh(SubscriptionRefresh mode) {
        if (busy || subscriptionRefresh != null || cookie.isEmpty()) return;
        if (mode == SubscriptionRefresh.AUTOMATIC && (!showing || !store.autoRefreshSubscription())) return;
        if (mode == SubscriptionRefresh.AUTOMATIC && !store.catalog(cookie).due(SystemClock.elapsedRealtime())) {
            syncCatalog();
            scheduleSubscriptionRefresh();
            return;
        }
        String saved = cookie;
        Xray.Server active = TunnelService.activeServer;
        String retained = active == null ? store.selectedServer() : active.fingerprint();
        subscriptionRefresh = mode;
        if ("servers".equals(page) && servers.isEmpty()) render();
        else updateSubscriptionSummary();
        SubscriptionCheck.request(api, store, saved, retained, mode != SubscriptionRefresh.AUTOMATIC, result -> {
            TunnelService.subscriptionRefreshed(saved, retained, result);
            runOnUiThread(() -> {
                if (isDestroyed() || !cookie.equals(saved)) return;
                subscriptionRefresh = null;
                if (!busy) {
                    syncCatalog();
                    if ("servers".equals(page) && servers.isEmpty()) render();
                    if (showing && mode == SubscriptionRefresh.MANUAL && "servers".equals(page)) {
                        String status = result.refreshedServers() ? "Список серверов обновлён" :
                            result.notice().isEmpty() ? "Не удалось обновить список серверов" : result.notice();
                        Toast.makeText(this, status, Toast.LENGTH_SHORT).show();
                    }
                }
                scheduleSubscriptionRefresh();
                finishVpnPermission();
            });
        });
    }

    private void applyServerList(String session, List<Xray.Server> nextServers) {
        Xray.Server active = TunnelService.activeServer;
        Xray.Server prior = servers.isEmpty() ? active : servers.get(selected);
        String retained = prior == null ? store.selectedServer() : prior.fingerprint();
        servers = nextServers;
        var available = new HashSet<String>();
        for (var server : servers) available.add(server.fingerprint());
        pingResults.keySet().retainAll(available);
        if (pingRun != null && pingRun.targets.stream().anyMatch(server -> !available.contains(server.fingerprint()))) {
            cancelPing();
        }
        int same = Xray.serverIndex(servers, retained);
        selected = Math.max(0, same);
        if (!servers.isEmpty() && (same < 0 || !store.selectedServer().equals(retained))) {
            saveSelected(session, servers.get(selected).fingerprint());
        }
    }

    private static boolean sameServers(List<Xray.Server> first, List<Xray.Server> second) {
        if (first.size() != second.size()) return false;
        for (int i = 0; i < first.size(); i++) {
            Xray.Server before = first.get(i);
            Xray.Server after = second.get(i);
            if (!before.fingerprint().equals(after.fingerprint()) || !before.name().equals(after.name())
                    || !before.countryCode().equals(after.countryCode())) return false;
        }
        return true;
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
            syncCatalog();
            render();
            scheduleSubscriptionRefresh();
        });
    }

    private void signOut() {
        if (busy) return;
        forgetPings();
        String saved = cookie;
        busy = true;
        render();
        io.execute(() -> {
            boolean cleared = store.clearSession(saved);
            if (cleared) {
                TunnelService.invalidateSession(saved, "Выполнен выход из аккаунта");
            }
            boolean revoked = false;
            if (cleared) {
                try { api.logout(saved); revoked = true; }
                catch (Exception unavailable) { /* Local credentials have already been cleared. */ }
            }
            boolean remoteConfirmed = revoked;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                busy = false;
                if (!cookie.equals(saved) && !cookie.isEmpty()) {
                    render();
                    return;
                }
                if (cleared) {
                    clearAccount();
                    page = "home";
                    message = remoteConfirmed ? "" : "Вы вышли на устройстве. Сервер не подтвердил завершение сессии.";
                    render();
                } else {
                    message = "Не удалось удалить сохранённую сессию. Повторите выход.";
                    render();
                    scheduleSubscriptionRefresh();
                }
            });
        });
    }

    private void clearAccount() {
        forgetPings();
        keyDraft = "";
        awaitingVpnPermission = false;
        connectAfterPermission = false;
        cookie = "";
        subscriptionRefresh = null;
        main.removeCallbacks(refreshSubscriptionTask);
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
        private RadialGradient glow;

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

        @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            super.onSizeChanged(width, height, oldWidth, oldHeight);
            int rgb = color & 0x00ffffff;
            glow = new RadialGradient(0, 0, dp(122),
                new int[]{rgb | 0x55000000, rgb | 0x32000000, rgb}, new float[]{0f, .52f, 1f}, Shader.TileMode.CLAMP);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.save();
            canvas.translate(getWidth() / 2f, getHeight() / 2f);
            float scale = (float) getHeight() / dp(244);
            canvas.scale(scale, scale);
            paint.setStyle(Paint.Style.FILL);
            paint.setAlpha(255);
            paint.setShader(glow);
            canvas.drawCircle(0, 0, dp(122), paint);
            paint.setShader(null);
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setAlpha(40);
            canvas.drawCircle(0, 0, dp(108), paint);
            paint.setAlpha(64);
            canvas.drawCircle(0, 0, dp(88), paint);
            paint.setAlpha(120);
            float radius = dp(71);
            canvas.drawCircle(0, 0, radius, paint);
            if (moving) {
                paint.setAlpha(255);
                paint.setStrokeWidth(dp(3));
                canvas.drawArc(-radius, -radius, radius, radius, phase - 90, 100, false, paint);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setAlpha(200);
            canvas.rotate(53);
            canvas.drawCircle(0, -dp(108), dp(3), paint);
            canvas.rotate(105);
            canvas.drawCircle(0, -dp(88), dp(2), paint);
            canvas.rotate(97);
            canvas.drawCircle(0, -dp(108), dp(2), paint);
            canvas.restore();
        }
    }
}
