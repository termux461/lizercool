package space.lizercool.vpn;

import static space.lizercool.vpn.HomeControls.Action.*;

public final class HomeControlsAudit {
    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }

    private static void action(String state, boolean permission, boolean queued, boolean stopping,
                               boolean request, boolean server, HomeControls.Action expected) {
        check(HomeControls.action(state, permission, queued, stopping, request, server) == expected,
            state + " expected " + expected);
    }

    public static void main(String[] args) {
        String[] active = {"STARTING", "CONNECTED", "RECONNECTING", "WAITING", "PROTECTING", "BLOCKED"};
        for (String state : active) {
            action(state, false, false, false, false, false, DISCONNECT);
            action(state, false, false, false, true, true, DISCONNECT);
        }
        action("OFF", false, false, false, false, false, CONNECT);
        action("OFF", false, true, false, false, false, DISCONNECT);
        action("FAILED", false, false, false, false, false, CONNECT);
        action("FAILED", false, false, false, false, true, DISCONNECT);
        action("FAILED", false, false, false, true, false, DISCONNECT);
        action("STOPPING", false, false, false, true, true, NONE);
        for (String state : new String[]{"OFF", "FAILED", "STARTING", "CONNECTED", "RECONNECTING", "WAITING", "PROTECTING", "BLOCKED", "STOPPING"}) {
            action(state, true, false, false, false, false, NONE);
            action(state, false, true, true, true, true, NONE);
            if (!state.equals("BLOCKED")) check(!HomeControls.canRetryBlocked(state, false, false, false, false), state);
        }
        check(HomeControls.canRetryBlocked("BLOCKED", false, false, false, false), "blocked retry");
        check(!HomeControls.canRetryBlocked("BLOCKED", true, false, false, false), "permission pending");
        check(!HomeControls.canRetryBlocked("BLOCKED", false, true, false, false), "connect pending");
        check(!HomeControls.canRetryBlocked("BLOCKED", false, false, true, false), "stop pending");
        check(!HomeControls.canRetryBlocked("BLOCKED", false, false, false, true), "retry running");
        for (String page : new String[]{"home", "servers", "routes", "settings", "account", "key", "subscription", "ping", "logs", "about"}) {
            check(page.equals(HomeControls.restorePage(page)), page);
        }
        check("home".equals(HomeControls.restorePage(null)), "null page");
        check("home".equals(HomeControls.restorePage("unknown")), "unknown page");
        check("home".equals(HomeControls.restorePage("")), "empty page");
        System.out.println("HomeControlsAudit passed");
    }
}
