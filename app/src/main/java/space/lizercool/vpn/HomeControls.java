package space.lizercool.vpn;

final class HomeControls {
    enum Action { NONE, CONNECT, DISCONNECT }

    static String restorePage(String page) {
        if (page == null) return "home";
        return switch (page) {
            case "home", "servers", "routes", "settings", "account", "key", "subscription", "ping", "logs", "about" -> page;
            default -> "home";
        };
    }

    static Action action(String state, boolean awaitingPermission, boolean connectQueued,
                         boolean stopQueued, boolean hasRequest, boolean activeServer) {
        if (awaitingPermission || stopQueued || "STOPPING".equals(state)) return Action.NONE;
        if (connectQueued || hasRequest) return Action.DISCONNECT;
        return switch (state) {
            case "OFF" -> Action.CONNECT;
            case "FAILED" -> activeServer ? Action.DISCONNECT : Action.CONNECT;
            case "STARTING", "CONNECTED", "RECONNECTING", "WAITING", "PROTECTING", "BLOCKED" -> Action.DISCONNECT;
            default -> Action.NONE;
        };
    }

    static boolean canRetryBlocked(String state, boolean awaitingPermission, boolean connectQueued,
                                   boolean stopQueued, boolean hasRequest) {
        return "BLOCKED".equals(state) && !awaitingPermission && !connectQueued && !stopQueued && !hasRequest;
    }
}
