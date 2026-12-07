package space.lizercool.vpn;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class VpnLog {
    enum Event {
        STARTING("Подключение VPN"), CONNECTED("Сервер VPN ответил"),
        RECONNECTING("Переподключение VPN"), STOPPING("Отключение VPN"),
        PROTECTING("Android применяет маршруты блокировки"),
        WAITING("Ожидание доступной сети"), BLOCKED("Kill Switch блокирует трафик"),
        FAILED("Ошибка подключения"), STOPPED("Туннель отключён"),
        RETRY("Сбой туннеля · запланирован повтор"),
        PING_OK("GET через прокси выполнен"),
        PING_FAILED("GET через прокси не удался"),
        PING_ALL("Проверка списка серверов завершена"),
        WORKER_FAILED("Внутренняя ошибка VPN"),
        PROTECTION_FAILED("Android не подтвердил блокировку трафика"),
        PROTECTION_STORAGE_FAILED("Не удалось сохранить состояние защиты"),
        PROTECTION_STOP_STORAGE_FAILED("VPN отключён · не удалось сохранить сброс Kill Switch"),
        EXPIRY_ALARM_FAILED("Не удалось настроить системный таймер подписки"),
        CELLULAR_REQUEST_FAILED("Android отклонил запрос резервной мобильной сети"),
        CATALOG_OK("Каталог маршрутизации проверен"),
        CATALOG_FAILED("Каталог недоступен или отклонён · сохранены прежние правила"),
        GUARD_STARTED("Защитное ядро запущено"),
        GUARD_FAILED("Защитное ядро не запустилось · полная блокировка"),
        PROVIDER_ROUTING("Маршрутизация из подписки обработана"),
        PROVIDER_PARTIAL("Часть правил подписки не поддерживается · используются явные правила и каталог"),
        PROVIDER_EMPTY("Подписка не содержит импортируемых маршрутов"),
        PROVIDER_TORRENT_IGNORED("DIRECT для BitTorrent пропущен: разрешён только утверждённый обход");

        final String label;
        Event(String label) { this.label = label; }
    }

    private static final int MAX_ENTRIES = 80;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);
    private static final ArrayDeque<Entry> entries = new ArrayDeque<>();

    record Entry(Instant timestamp, Event event, String detail) {
        String time() { return TIME.format(timestamp.atZone(ZoneId.systemDefault())); }
        String label() { return detail.isEmpty() ? event.label : event.label + " · " + detail; }
    }

    static synchronized void add(Event event) { add(event, ""); }

    static synchronized void add(Event event, String detail) {
        if (entries.size() == MAX_ENTRIES) entries.removeLast();
        entries.addFirst(new Entry(Instant.now(), event, detail));
    }

    static synchronized List<Entry> snapshot() { return new ArrayList<>(entries); }
    static synchronized void clear() { entries.clear(); }
}
