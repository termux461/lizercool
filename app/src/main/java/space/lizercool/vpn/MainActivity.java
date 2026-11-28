package space.lizercool.vpn;

import android.Manifest;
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
import android.net.ConnectivityManager;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int VPN_PERMISSION = 23;
    private static final int NOTIFICATIONS_PERMISSION = 24;
    private static final long PING_ALL_TIMEOUT_MS = 180_000;
    private static final ExecutorService io = Executors.newSingleThreadExecutor();
    private static final ExecutorService updateIo = Executors.newSingleThreadExecutor();
    private static final long UPDATE_INTERVAL_MS = 24L * 60 * 60 * 1000;
    private static final Handler updateMain = new Handler(Looper.getMainLooper());
    private static WeakReference<MainActivity> updateObserver = new WeakReference<>(null);
    private static boolean updateBusy;
    private static GitHubUpdates.Release updateOffer;
    private static boolean updateReady;
    private final Handler main = new Handler(Looper.getMainLooper());
    private static final int PURPLE = 0xff5636d4;
    private static final int LIME = 0xffd9fa91;
    private static final int ON_HERO = 0xfff9f7ff;
    private static final int HERO_SUB = 0xffcbc2e2;
    private int ink, muted, surface, card, border, accent, pale, primary, hero;
    private SessionStore store;
    private LizercoolApi api;
    private ProxyPingClient ping;
    private record PingRun(String session, List<Xray.Server> targets, boolean all) {}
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
    private final TunnelService.Observer tunnelObserver = new TunnelService.Observer() {
        @Override public void changed(TunnelService.State next) {
            if (("home".equals(page) && !busy) || "logs".equals(page) || cookie.isEmpty()
                    || !stoppedWarning().isEmpty()) render();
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
                if (!cookie.isEmpty() && snapshot != null && snapshot.session.equals(cookie) && snapshot.account.active()) {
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
        updateObserver = new WeakReference<>(this);
        showUpdatePrompt();
        if (updatesEnabled()) checkForUpdate(false);
    }

    @Override protected void onPause() {
        if (updateObserver.get() == this) updateObserver.clear();
        super.onPause();
    }

    @Override protected void onDestroy() {
        cancelPing();
        super.onDestroy();
    }

    private int dp(float size) { return Math.round(size * getResources().getDisplayMetrics().density); }

    private void colors() {
        boolean dark = store.dark();
        ink = dark ? 0xfff5f1ff : 0xff211b32;
        muted = dark ? 0xffc1b5d4 : 0xff625b75;
        surface = dark ? 0xff1b1727 : 0xfffaf9fd;
        card = dark ? 0xff282238 : Color.WHITE;
        border = dark ? 0xff423954 : 0xffe3deed;
        accent = dark ? 0xffc8afff : PURPLE;
        primary = dark ? 0xff6b46dc : PURPLE;
        pale = dark ? 0xff383052 : 0xffede8ff;
        hero = dark ? 0xff251b3e : 0xff21183c;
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
        view.setTextColor(fg);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setMinimumHeight(dp(48));
        view.setPadding(dp(10), dp(6), dp(10), dp(6));
        view.setBackground(background(bg, 14, bg == card));
        view.setOnClickListener(v -> click.run());
        return view;
    }

    private LinearLayout card(String title, String detail, int bg) {
        LinearLayout view = column();
        view.setPadding(dp(14), dp(12), dp(14), dp(12));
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
        page = next;
        message = "";
        render();
    }

    private static String stoppedWarning() {
        return TunnelService.state == TunnelService.State.OFF ? TunnelService.detail : "";
    }

    private void render() {
        int firstServerRow = serverList == null ? 0 : serverList.getFirstVisiblePosition();
        int firstServerTop = serverList == null || serverList.getChildCount() == 0 ? 0 : serverList.getChildAt(0).getTop();
        colors();
        LinearLayout root = column();
        root.setBackgroundColor(surface);
        getWindow().getDecorView().setSystemUiVisibility(store.dark() ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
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
        scroll.setFillViewport(true);
        body = column();
        body.setPadding(dp(20), dp(14), dp(20), dp(16));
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

        boolean showKey = cookie.isEmpty() || "key".equals(page);
        String warning = stoppedWarning();
        if (!warning.isEmpty() && (showKey || !"home".equals(page))) add(body, card(warning, "", pale), 0);
        if (showKey) {
            buildKey();
            return;
        }
        if (!message.isEmpty()) add(body, card(message, "", pale), 0);
        if (busy) add(body, text("Загрузка…", 14, muted, false), 9);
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
        LinearLayout nav = row();
        nav.setPadding(dp(8), dp(5), dp(8), dp(7));
        String currentTab = switch (page) {
            case "account" -> "servers";
            case "ping", "logs", "about" -> "settings";
            default -> page;
        };
        for (String[] tab : new String[][]{{"home", "Главная"}, {"servers", "Серверы"},
                {"routes", "Правила"}, {"settings", "Настройки"}}) {
            boolean active = tab[0].equals(currentTab);
            Button item = button(tab[1], active ? pale : surface, active ? accent : muted, () -> show(tab[0]));
            item.setSingleLine(true);
            item.setPadding(dp(3), 0, dp(3), 0);
            item.setTextSize(13);
            item.setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            item.setSelected(active);
            nav.addView(item, new LinearLayout.LayoutParams(0, dp(48), 1));
        }
        root.addView(nav);
        if (serverList != null && (firstServerRow != 0 || firstServerTop != 0)) {
            serverList.setSelectionFromTop(Math.min(firstServerRow, serverList.getCount() - 1), firstServerTop);
        }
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
        header.addView(text("Lizercool", 26, ink, true), new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(button(store.dark() ? "Светлая" : "Тёмная", card, accent, () -> {
            store.dark(!store.dark());
            render();
        }));
        body.addView(header);

        TunnelService.State state = TunnelService.state;
        LinearLayout heroView = column();
        heroView.setPadding(dp(16), dp(14), dp(16), dp(16));
        heroView.setBackground(background(hero, 24, false));
        heroView.addView(text("VPN                                     VLESS / REALITY", 12, HERO_SUB, true));
        heroView.addView(new Radar(state), new LinearLayout.LayoutParams(-1, dp(125)));
        String heading = switch (state) {
            case STARTING -> "Подключение";
            case CONNECTED -> "Подключён";
            case PROTECTING -> "Включаем защиту";
            case WAITING -> "Переподключение";
            case BLOCKED -> "Интернет заблокирован";
            case FAILED -> "Ошибка подключения";
            case OFF -> "Отключён";
        };
        String detail = TunnelService.detail.isEmpty() ? switch (state) {
            case STARTING -> "Устанавливаем VPN-соединение";
            case CONNECTED -> "Сервер ответил через VPN";
            case PROTECTING -> "Android применяет маршруты блокировки.";
            case WAITING -> "VPN подключится автоматически, когда сеть станет доступна.";
            case BLOCKED -> "Kill Switch блокирует интернет до восстановления VPN.";
            case FAILED -> "Не удалось запустить туннель.";
            case OFF -> "Трафик идёт напрямую";
        } : TunnelService.detail;
        heroView.addView(text(heading, 28, ON_HERO, true));
        add(heroView, text(detail, 13, HERO_SUB, false), 4);
        if (policy.killSwitch || TunnelService.systemAlwaysOn()) {
            TextView system = text(TunnelService.systemProtection(), 12, HERO_SUB, false);
            system.setOnClickListener(v -> openSystemVpnSettings());
            add(heroView, system, 7);
        }
        if (state == TunnelService.State.BLOCKED) {
            add(heroView, connectionActions("Повторить", LIME, 0xff211b32, this::connect), 14);
            add(heroView, button(disconnectLabel(), 0xff392d53, ON_HERO, this::disconnect), 8);
        } else {
            boolean connected = state == TunnelService.State.CONNECTED || state == TunnelService.State.STARTING
                || state == TunnelService.State.WAITING || state == TunnelService.State.PROTECTING;
            add(heroView, connectionActions(connected ? state == TunnelService.State.CONNECTED || TunnelService.systemAlwaysOn() ? disconnectLabel() : "Отменить" :
                "Подключить", connected ? 0xff392d53 : LIME, connected ? ON_HERO : 0xff211b32,
                connected ? this::disconnect : this::connect), 14);
        }
        add(body, heroView, 14);
        var serverCard = card(servers.isEmpty() ? "Серверы" : servers.get(selected).name(),
            servers.isEmpty() ? "Серверы из подписки Lizercool" : "Выбранный сервер" + pingSummary(servers.get(selected)), card);
        serverCard.setOnClickListener(v -> show("servers"));
        add(body, serverCard, 14);
        List<String> zones = new ArrayList<>();
        for (var rule : policy.rules) {
            if (rule.zone() && rule.enabled()) zones.add(rule.display() + " " + (rule.action() == RoutePolicy.Action.DIRECT ?
                "напрямую" : "через VPN"));
            if (zones.size() == 2) break;
        }
        var routes = card("Маршруты", zones.isEmpty() ? policy.fallback.label : String.join(" · ", zones), card);
        routes.setOnClickListener(v -> show("routes"));
        add(body, routes, 12);
    }

    private LinearLayout connectionActions(String label, int background, int foreground, Runnable action) {
        LinearLayout actions = row();
        actions.addView(button(label, background, foreground, action), new LinearLayout.LayoutParams(0, dp(48), 1));
        String caption = pingRun != null && !pingRun.all ? "Пинг…" : "Пинг";
        Button quick = button(caption, 0xff392d53, ON_HERO, () -> startPing(false));
        quick.setEnabled(canPing() && pingRun == null);
        var params = new LinearLayout.LayoutParams(-2, dp(48));
        params.leftMargin = dp(8);
        actions.addView(quick, params);
        return actions;
    }

    private void buildServers() {
        title("Серверы", "Доступны по ключу аккаунта.");
        var key = card("Ключ доступа", account == null ? "Подключён один ключ" : account.description(), pale);
        key.setOnClickListener(v -> show("account"));
        add(body, key, 14);
        serverPingButton = allPingButton();
        add(body, serverPingButton, 12);
        body.setPadding(dp(20), dp(14), dp(20), dp(4));
        serverList.addHeaderView(body, null, false);
        LinearLayout footer = column();
        footer.setPadding(dp(20), 0, dp(20), dp(16));
        if (servers.isEmpty() && account != null && !account.active()) add(footer, button("Открыть личный кабинет", primary, Color.WHITE, this::openCabinet), 12);
        add(footer, button("Обновить серверы", card, accent, this::refresh), 12);
        serverList.addFooterView(footer, null, false);
        serverList.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return servers.size(); }
            @Override public Xray.Server getItem(int position) { return servers.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View reusable, ViewGroup parent) {
                ServerRow row = reusable instanceof ServerRow existing ? existing : new ServerRow();
                row.bind(position);
                return row;
            }
        });
        serverList.setOnItemClickListener((parent, view, position, id) -> {
            int chosen = position - serverList.getHeaderViewsCount();
            if (chosen < 0 || chosen >= servers.size() || chosen == selected || busy) return;
            selected = chosen;
            saveSelected(cookie, servers.get(chosen).fingerprint());
            renderPingProgress();
            if (tunnelActive()) connect();
        });
    }

    private final class ServerRow extends LinearLayout {
        private final LinearLayout panel;
        private final TextView name;
        private final TextView description;
        private int position;
        private Boolean highlighted;

        ServerRow() {
            super(MainActivity.this);
            setOrientation(VERTICAL);
            setPadding(dp(20), dp(6), dp(20), dp(4));
            panel = column();
            panel.setPadding(dp(14), dp(12), dp(14), dp(12));
            name = text("", 16, ink, true);
            description = text("", 13, muted, false);
            add(panel, name, 0);
            add(panel, description, 4);
            addView(panel, new LayoutParams(-1, -2));
        }

        void bind(int value) {
            position = value;
            Xray.Server server = servers.get(position);
            name.setText(server.name());
            updatePing();
        }

        void updatePing() {
            if (position >= servers.size()) return;
            Xray.Server server = servers.get(position);
            boolean chosen = position == selected;
            if (highlighted == null || highlighted != chosen) {
                panel.setBackground(background(chosen ? pale : card, 16, true));
                highlighted = chosen;
            }
            String status = server.transport().toUpperCase(java.util.Locale.ROOT) +
                " · REALITY" + (chosen ? " · выбран" : "") + pingSummary(server);
            if (!TextUtils.equals(description.getText(), status)) description.setText(status);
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
        if (updateBusy) {
            if (manual) updateMessage("Проверка или загрузка уже выполняется");
            return;
        }
        var preferences = getSharedPreferences("updates", MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long last = preferences.getLong("last_check", 0);
        if (!manual && last <= now && now - last < UPDATE_INTERVAL_MS) return;
        preferences.edit().putLong("last_check", now).apply();
        updateBusy = true;
        String installed = versionName();
        boolean arm64 = Build.SUPPORTED_ABIS.length > 0 && "arm64-v8a".equals(Build.SUPPORTED_ABIS[0]);
        updateIo.execute(() -> {
            try {
                GitHubUpdates.Release release = GitHubUpdates.latest(installed, arm64);
                updateMain.post(() -> {
                    updateBusy = false;
                    updateOffer = release;
                    MainActivity activity = updateObserver.get();
                    if (activity == null) return;
                    if (release != null) activity.showUpdatePrompt();
                    else if (manual) activity.updateMessage("Подходящих обновлений пока нет");
                });
            } catch (Exception e) {
                updateMain.post(() -> {
                    updateBusy = false;
                    MainActivity activity = updateObserver.get();
                    if (manual && activity != null) activity.updateMessage("Не удалось проверить обновления GitHub");
                });
            }
        });
    }

    private void showUpdatePrompt() {
        if (isFinishing()) return;
        if (updateReady) {
            updateReady = false;
            dialogBuilder().setTitle("Обновление загружено")
                .setMessage("Подтверди установку в системном окне Android.")
                .setNegativeButton("Позже", null)
                .setPositiveButton("Установить", (dialog, which) -> {
                    try {
                        startActivity(UpdateApk.installer(this));
                    } catch (android.content.ActivityNotFoundException | SecurityException e) {
                        updateMessage("Android не открыл установку обновления");
                    }
                }).show();
        } else if (updateOffer != null) {
            GitHubUpdates.Release release = updateOffer;
            updateOffer = null;
            long megabytes = (release.size() + 1024 * 1024 - 1) / (1024 * 1024);
            dialogBuilder().setTitle("Доступна версия " + release.version())
                .setMessage("Скачать APK с GitHub · " + megabytes + " МБ")
                .setNegativeButton("Позже", null)
                .setPositiveButton("Скачать", (dialog, which) -> downloadUpdate(release)).show();
        }
    }

    private void downloadUpdate(GitHubUpdates.Release release) {
        if (updateBusy) return;
        updateBusy = true;
        updateMessage("Обновление загружается");
        Context context = getApplicationContext();
        updateIo.execute(() -> {
            try {
                UpdateApk.download(context, release);
                updateMain.post(() -> {
                    updateBusy = false;
                    updateReady = true;
                    MainActivity activity = updateObserver.get();
                    if (activity != null) activity.showUpdatePrompt();
                });
            } catch (Exception e) {
                updateMain.post(() -> {
                    updateBusy = false;
                    MainActivity activity = updateObserver.get();
                    if (activity != null) activity.updateMessage("Не удалось загрузить или проверить APK");
                });
            }
        });
    }

    private void updateMessage(String value) {
        Toast.makeText(this, value, Toast.LENGTH_SHORT).show();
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
        entry.setOnClickListener(view -> show(target));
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
        boolean running = pingRun != null && pingRun.all;
        button.setText(running ? "Пинг " + pingCompleted + " / " + pingRun.targets.size() + " · Отменить" : "Пинг всех серверов");
        button.setEnabled(running || (canPing() && pingRun == null));
    }

    private String pingSummary(Xray.Server server) {
        Integer delay = pingResults.get(server.fingerprint());
        return delay == null ? "" : " · " + pingLabel(delay);
    }

    private boolean canPing() { return account != null && account.active() && !servers.isEmpty(); }

    private void startPing(boolean all) {
        if (pingRun != null || !canPing()) return;
        List<Xray.Server> targets = all ? new ArrayList<>(servers) : Collections.singletonList(servers.get(selected));
        pingRun = new PingRun(cookie, targets, all);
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
        ping.start(network, configs, tunnelActive(), delays -> {
            if (isDestroyed() || pingRun != run || !cookie.equals(run.session)) return;
            for (int delay : delays) {
                Xray.Server tested = run.targets.get(pingCompleted++);
                pingResults.put(tested.fingerprint(), delay);
            }
            if (pingCompleted == run.targets.size()) {
                pingRun = null;
                main.removeCallbacks(pingDeadline);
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
        cancelPing();
        Toast.makeText(this, "Лимит времени проверки достигнут", Toast.LENGTH_SHORT).show();
        renderPingProgress();
    }

    private void renderPingProgress() {
        if (serverList != null) {
            updateAllPingButton(serverPingButton);
            for (int i = 0; i < serverList.getChildCount(); i++) {
                if (serverList.getChildAt(i) instanceof ServerRow row) row.updatePing();
            }
            return;
        }
        int y = contentScroll.getScrollY();
        render();
        ScrollView rendered = contentScroll;
        rendered.post(() -> rendered.scrollTo(0, y));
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
        title("Маршрутизация", "");
        var killRow = row();
        killRow.setBackground(background(card, 16, true));
        killRow.setPadding(dp(14), dp(10), dp(12), dp(10));
        LinearLayout detail = column();
        detail.addView(text("Kill Switch", 16, ink, true));
        add(detail, text("Блокирует интернет при сбое туннеля, пока работает служба VPN.", 13, muted, false), 3);
        killRow.addView(detail, new LinearLayout.LayoutParams(0, -2, 1));
        Switch toggle = new Switch(this);
        toggle.setContentDescription("Kill Switch");
        toggle.setChecked(policy.killSwitch);
        toggle.setOnCheckedChangeListener((v, checked) -> savePolicy(new RoutePolicy(policy.rules, policy.fallback, checked, policy.lanDirect)));
        killRow.addView(toggle);
        add(body, killRow, 14);
        var android = card("Системная блокировка VPN", TunnelService.systemProtection(), card);
        android.setOnClickListener(v -> openSystemVpnSettings());
        add(body, android, 10);
        var lan = new Switch(this);
        lan.setText("Локальная сеть напрямую");
        lan.setTextColor(ink);
        lan.setPadding(dp(14), dp(10), dp(12), dp(10));
        lan.setBackground(background(card, 16, true));
        lan.setChecked(policy.lanDirect);
        lan.setOnCheckedChangeListener((v, checked) -> savePolicy(new RoutePolicy(policy.rules, policy.fallback, policy.killSwitch, checked)));
        add(body, lan, 12);
        var fallback = card("Остальной трафик", policy.fallback.label, pale);
        fallback.setOnClickListener(v -> dialogBuilder().setTitle("Остальной трафик")
            .setSingleChoiceItems(new String[]{"Напрямую", "Через VPN"}, policy.fallback.ordinal(), (dialog, which) -> {
                savePolicy(new RoutePolicy(policy.rules, RoutePolicy.Action.values()[which], policy.killSwitch, policy.lanDirect));
                dialog.dismiss();
            }).setNegativeButton("Закрыть", null).show());
        add(body, fallback, 12);
        add(body, text("Правила", 21, ink, true), 13);
        for (int i = 0; i < policy.rules.size(); i++) {
            int index = i;
            RoutePolicy.Rule rule = policy.rules.get(i);
            var ruleView = row();
            ruleView.setBackground(background(card, 16, true));
            ruleView.setPadding(dp(12), dp(7), dp(9), dp(7));
            LinearLayout copy = column();
            copy.addView(text(rule.display(), 16, ink, true));
            copy.addView(text(rule.zone() ? "Доменная зона" : "Конкретный сайт", 12, muted, false));
            copy.setOnClickListener(v -> editRule(index));
            ruleView.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
            ruleView.addView(button(rule.action().label, pale, accent, () -> editRule(index)));
            Switch enabled = new Switch(this);
            enabled.setContentDescription("Правило " + rule.display());
            enabled.setChecked(rule.enabled());
            enabled.setOnCheckedChangeListener((v, checked) -> {
                var updated = new ArrayList<>(policy.rules);
                updated.set(index, new RoutePolicy.Rule(rule.zone(), rule.value(), rule.action(), checked));
                savePolicy(new RoutePolicy(updated, policy.fallback, policy.killSwitch, policy.lanDirect));
            });
            ruleView.addView(enabled);
            add(body, ruleView, 8);
        }
        add(body, text("Точный домен имеет приоритет. Для зон действует самое длинное совпадение. Если ядро видит только IP, применяется маршрут для остального трафика или правило локальной сети.", 12, muted, false), 12);
        add(body, button("Добавить правило", primary, Color.WHITE, () -> editRule(-1)), 12);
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
        inner.setPadding(dp(22), dp(10), dp(22), 0);
        RadioGroup type = options(context, "Доменная зона", "Конкретный сайт", old == null || old.zone());
        RadioGroup action = options(context, "Напрямую", "Через VPN", old == null || old.action() == RoutePolicy.Action.DIRECT);
        int zone = type.getChildAt(0).getId();
        int direct = action.getChildAt(0).getId();
        EditText value = dialogInput(context, old == null || old.zone() ? ".ru, .рф или .com" : "Например, example.com");
        if (old != null) value.setText(old.display());
        type.setOnCheckedChangeListener((group, id) -> value.setHint(id == zone ? ".ru, .рф или .com" : "Например, example.com"));
        inner.addView(type);
        add(inner, value, 8);
        add(inner, action, 8);
        builder.setTitle(old == null ? "Добавить правило" : "Изменить правило")
            .setView(inner).setPositiveButton("Сохранить", null).setNegativeButton("Отмена", null);
        if (old != null) builder.setNeutralButton("Удалить", (d, w) -> {
            var next = new ArrayList<>(policy.rules);
            next.remove(position);
            savePolicy(new RoutePolicy(next, policy.fallback, policy.killSwitch, policy.lanDirect));
        });
        var dialog = builder.create();
        dialog.setOnShowListener(d -> dialog.getButton(-1).setOnClickListener(v -> {
            try {
                var rule = new RoutePolicy.Rule(type.getCheckedRadioButtonId() == zone, value.getText().toString(),
                    action.getCheckedRadioButtonId() == direct ? RoutePolicy.Action.DIRECT : RoutePolicy.Action.VPN, old == null || old.enabled());
                var rules = new ArrayList<>(policy.rules);
                if (position < 0) rules.add(rule); else rules.set(position, rule);
                savePolicy(new RoutePolicy(rules, policy.fallback, policy.killSwitch, policy.lanDirect));
                dialog.dismiss();
            } catch (IllegalArgumentException failure) { value.setError(failure.getMessage()); }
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
            group.addView(button);
        }
        group.check(group.getChildAt(chooseFirst ? 0 : 1).getId());
        return group;
    }

    private void openCabinet() { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(LizercoolApi.ORIGIN))); }

    private void savePolicy(RoutePolicy updated) {
        policy = updated;
        store.policy(updated);
        if (tunnelActive()) {
            startService(new Intent(this, TunnelService.class).setAction(TunnelService.CONFIGURE));
        }
        render();
    }

    private void connect() {
        if (servers.isEmpty() || account == null || !account.active()) {
            page = "servers";
            message = "Сначала подключите активную подписку.";
            render();
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !store.notificationPrompted()) {
            store.markNotificationPrompted();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATIONS_PERMISSION);
            return;
        }
        Intent permission = VpnService.prepare(this);
        if (permission != null) startActivityForResult(permission, VPN_PERMISSION);
        else startTunnel();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == NOTIFICATIONS_PERMISSION) connect();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != VPN_PERMISSION) return;
        if (result == RESULT_OK) {
            startTunnel();
        } else {
            message = "Для подключения разрешите Lizercool создать VPN в настройках Android.";
            render();
        }
    }

    private void startTunnel() {
        if (servers.isEmpty() || account == null || !account.active()) return;
        TunnelService.request(servers.get(selected), policy, account.expiresAt(), cookie);
        startForegroundService(new Intent(this, TunnelService.class).setAction(TunnelService.CONNECT));
    }

    private void disconnect() {
        if (TunnelService.systemAlwaysOn()) {
            openSystemVpnSettings();
            return;
        }
        if (TunnelService.state != TunnelService.State.OFF) startService(new Intent(this, TunnelService.class).setAction(TunnelService.STOP));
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
        LizercoolApi.Account next = result.account();
        if (next == null || (!next.blocked() && "unknown".equals(next.status()))) {
            render();
            return;
        }
        Xray.Server active = TunnelService.activeServer;
        Xray.Server prior = active != null ? active : servers.isEmpty() ? null : servers.get(selected);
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
            || TunnelService.state == TunnelService.State.PROTECTING;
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

    private final class Radar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TunnelService.State state;

        Radar(TunnelService.State state) { super(MainActivity.this); this.state = state; }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float x = getWidth() / 2f, y = getHeight() / 2f;
            int color = state == TunnelService.State.CONNECTED ? LIME :
                state == TunnelService.State.BLOCKED || state == TunnelService.State.FAILED ? 0xffe9aac4 : 0xffa78ced;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setColor(color);
            for (int i = 0; i < 7; i++) {
                paint.setAlpha(144 - 15 * i);
                canvas.drawCircle(x, y, dp(27 + 15 * i), paint);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            canvas.drawCircle(x + dp(71), y - dp(28), dp(2.5f), paint);
            canvas.drawCircle(x - dp(62), y + dp(20), dp(2), paint);
            paint.setColor(0xff3b2e57);
            canvas.drawCircle(x, y, dp(27), paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(ON_HERO);
            paint.setStrokeWidth(dp(2));
            paint.setStrokeCap(Paint.Cap.ROUND);
            canvas.drawArc(x - dp(11), y - dp(10), x + dp(11), y + dp(12), -50, 280, false, paint);
            canvas.drawLine(x, y - dp(13), x, y, paint);
        }
    }
}
