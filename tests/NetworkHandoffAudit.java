package space.lizercool.vpn;

import java.util.List;
import java.util.Set;
import static space.lizercool.vpn.NetworkHandoff.Action.*;

public final class NetworkHandoffAudit {
    private static final NetworkHandoff.Path<String> WIFI = path("wifi", "192.168.1.1:53");
    private static final NetworkHandoff.Path<String> CELL = path("cell", "192.0.2.1:53");
    private static final NetworkHandoff.Path<String> NEW_CELL_DNS = path("cell", "192.0.2.2:53");

    public static void main(String[] args) {
        handoffAndReturn();
        reconfigureSameNetwork();
        waitAndRecover();
        validationSpeedsUpRecovery();
        backoffAndCancel();
        fallbackAndRetryPrimary();
        lostPathWhileAlternateCoolsDown();
        bootstrapResolverFallback();
        transientWifiDuringMobileStartup();
        cellularRequestTimeouts();
        System.out.println("Network handoff audit passed for Wi-Fi, cellular, outages, retries and cancellation.");
    }

    private static void handoffAndReturn() {
        var handoff = new NetworkHandoff<String>();
        var wifi = link(WIFI, true);
        var unvalidatedWifi = link(WIFI, false);
        var cell = link(CELL, true);
        handoff.begin();
        expect(handoff.decide(List.of(cell, wifi), 0), START, WIFI, 0);
        handoff.connected(WIFI);
        expect(handoff.decide(List.of(cell, wifi), 200), KEEP, WIFI, 0);
        expect(handoff.decide(List.of(unvalidatedWifi, cell), 500), START, CELL, 0);
        handoff.connected(CELL);
        expect(handoff.decide(List.of(unvalidatedWifi, cell), 1_000), KEEP, CELL, 0);
        expect(handoff.decide(List.of(wifi, cell), 1_500), DEFER, WIFI, 2_000);
        expect(handoff.decide(List.of(wifi, cell), 2_000), DEFER, WIFI, 1_500);
        expect(handoff.decide(List.of(unvalidatedWifi, cell), 2_100), KEEP, CELL, 0);
        expect(handoff.decide(List.of(wifi, cell), 2_500), DEFER, WIFI, 2_000);
        expect(handoff.decide(List.of(wifi, cell), 4_500), START, WIFI, 0);
        handoff.connected(WIFI);
        expect(handoff.decide(List.of(cell), 5_000), START, CELL, 0);
        handoff.connected(CELL);
        expect(handoff.decide(List.of(link(NEW_CELL_DNS, true)), 6_000), START, NEW_CELL_DNS, 0);
    }

    private static void waitAndRecover() {
        var handoff = new NetworkHandoff<String>();
        handoff.begin();
        handoff.connected(WIFI);
        expect(handoff.decide(List.of(), 500), WAIT, null, 0);
        expect(handoff.decide(List.of(), 5_000), WAIT, null, 0);
        expect(handoff.decide(List.of(link(CELL, false)), 10_000), START, CELL, 0);
        handoff.connected(CELL);
        expect(handoff.decide(List.of(link(CELL, true)), 11_000), KEEP, CELL, 0);
        expect(handoff.decide(List.of(link(WIFI, true)), 12_000), START, WIFI, 0);
    }

    private static void reconfigureSameNetwork() {
        var handoff = new NetworkHandoff<String>();
        var initial = new NetworkHandoff.Path<>(WIFI.network(), WIFI.dnsServers(), WIFI.interfaceName(),
            Set.of("192.168.1.2/24"), Set.of("0.0.0.0/0 via 192.168.1.1"));
        var changedAddress = new NetworkHandoff.Path<>(initial.network(), initial.dnsServers(), initial.interfaceName(),
            Set.of("192.168.1.3/24"), initial.defaultRoutes());
        var changedGateway = new NetworkHandoff.Path<>(initial.network(), initial.dnsServers(), initial.interfaceName(),
            changedAddress.addresses(), Set.of("0.0.0.0/0 via 192.168.1.254"));
        handoff.begin();
        handoff.connected(initial);
        expect(handoff.decide(List.of(link(changedAddress, true)), 1_000), START, changedAddress, 0);
        handoff.connected(changedAddress);
        expect(handoff.decide(List.of(link(changedGateway, true)), 2_000), START, changedGateway, 0);
        handoff.connected(changedGateway);
        expect(handoff.decide(List.of(link(changedGateway, true)), 3_000), KEEP, changedGateway, 0);
    }

    private static void backoffAndCancel() {
        var handoff = new NetworkHandoff<String>();
        var cell = List.of(link(CELL, true));
        handoff.begin();
        expect(handoff.decide(cell, 0), START, CELL, 0);
        long now = 100;
        for (long delay : new long[]{1_000, 2_000, 4_000, 8_000, 16_000, 30_000, 30_000}) {
            handoff.starting(CELL);
            expect(handoff.decide(cell, now), KEEP, CELL, 0);
            if (handoff.failed(CELL, false, now) != delay) throw new AssertionError("Incorrect backoff");
            expect(handoff.decide(cell, now), DEFER, CELL, delay);
            expect(handoff.decide(cell, now + delay - 1), DEFER, CELL, 1);
            now += delay;
            expect(handoff.decide(cell, now), START, CELL, 0);
        }
        handoff.failed(CELL, false, now);
        expect(handoff.decide(List.of(link(NEW_CELL_DNS, true)), now), START, NEW_CELL_DNS, 0);
        expect(handoff.decide(List.of(), now), WAIT, null, 0);
        expect(handoff.decide(cell, now), START, CELL, 0);
        handoff.failed(CELL, false, now);
        handoff.stop();
        expect(handoff.decide(cell, now + 60_000), IDLE, null, 0);
        handoff.begin();
        expect(handoff.decide(cell, now), START, CELL, 0);
    }

    private static void validationSpeedsUpRecovery() {
        var handoff = new NetworkHandoff<String>();
        handoff.begin();
        expect(handoff.decide(List.of(link(WIFI, false)), 0), START, WIFI, 0);
        handoff.failed(WIFI, true, 10);
        handoff.networkValidated(CELL.network());
        expect(handoff.decide(List.of(link(WIFI, false)), 20), DEFER, WIFI, 990);
        handoff.networkValidated(WIFI.network());
        expect(handoff.decide(List.of(link(WIFI, true)), 30), START, WIFI, 0);
    }

    private static void fallbackAndRetryPrimary() {
        var handoff = new NetworkHandoff<String>();
        var both = List.of(link(WIFI, true), link(CELL, true));
        handoff.begin();
        expect(handoff.decide(both, 0), START, WIFI, 0);
        handoff.failed(WIFI, true, 10);
        expect(handoff.decide(both, 10), START, CELL, 0);
        handoff.connected(CELL);
        expect(handoff.decide(both, 20), DEFER, WIFI, 29_990);
        handoff.networkValidated(WIFI.network());
        handoff.starting(CELL); // Apply a new policy on the working mobile path.
        expect(handoff.decide(both, 5_010), DEFER, WIFI, 25_000);
        expect(handoff.decide(both, 30_010), DEFER, WIFI, 2_000);
        expect(handoff.decide(both, 32_010), START, WIFI, 0);
        long delay = handoff.failed(WIFI, true, 32_100);
        if (delay != 2000) throw new AssertionError("Mobile success must preserve Wi-Fi backoff");
        expect(handoff.decide(both, 32_100), START, CELL, 0);
        handoff.connected(CELL);
        expect(handoff.decide(both, 32_150), DEFER, WIFI, 59_950);
        var wifiOnly = List.of(link(WIFI, true));
        expect(handoff.decide(wifiOnly, 32_150), DEFER, WIFI, 1_950);
        if (handoff.running() != null) throw new AssertionError("Stop using the lost mobile path");
        expect(handoff.decide(wifiOnly, 34_100), START, WIFI, 0);
    }

    private static NetworkHandoff.Path<String> path(String network, String dns) {
        return new NetworkHandoff.Path<>(network, List.of(dns), network + "0", Set.of(), Set.of());
    }

    private static void lostPathWhileAlternateCoolsDown() {
        var handoff = new NetworkHandoff<String>();
        var cell = link(CELL, true);
        handoff.begin();
        handoff.failed(CELL, false, 0);
        expect(handoff.decide(List.of(link(WIFI, true), cell), 100), START, WIFI, 0);
        handoff.connected(WIFI);
        expect(handoff.decide(List.of(cell), 200), DEFER, CELL, 800);
        if (handoff.running() != null) throw new AssertionError("Stop using the disappeared network while waiting");
        expect(handoff.decide(List.of(cell), 1_000), START, CELL, 0);
    }

    private static void transientWifiDuringMobileStartup() {
        var handoff = new NetworkHandoff<String>();
        var mobile = link(CELL, true);
        var returned = path("new-android-network", "192.168.1.1:53");
        var wifi = new NetworkHandoff.Candidate<>(returned, true, true);
        handoff.begin();
        handoff.failed(WIFI, true, 0);
        handoff.starting(CELL);
        expect(handoff.decide(List.of(link(WIFI, true), mobile), 3_001), DEFER, WIFI, 26_999);
        expect(handoff.decide(List.of(mobile), 4_000), KEEP, CELL, 0);
        handoff.connected(CELL);
        expect(handoff.decide(List.of(wifi, mobile), 5_000), DEFER, returned, 25_000);
        expect(handoff.decide(List.of(wifi), 6_000), START, returned, 0);
    }

    private static void cellularRequestTimeouts() {
        var retry = new CellularRetry();
        long now = 15_000;
        for (long delay : new long[]{5_000, 10_000, 20_000, 40_000, 60_000, 60_000}) {
            retry.failed(now);
            if (retry.delay(now) != delay) throw new AssertionError("Wrong cellular retry delay");
            now += delay + 15_000;
        }
        retry.reset();
        if (retry.delay(now) != 1_200) throw new AssertionError("New connection retained backoff");
    }

    private static void bootstrapResolverFallback() {
        var handoff = new NetworkHandoff<String>();
        var path = new NetworkHandoff.Path<>("wifi", List.of("192.0.2.1:53", "192.0.2.2:53"), "wifi0", Set.of(), Set.of());
        handoff.begin();
        var noDns = new NetworkHandoff.Path<>("empty", List.of(), "empty0", Set.of(), Set.of());
        handoff.failed(noDns, false, 0);
        if (handoff.dnsOffset(noDns) != 0) throw new AssertionError("Empty DNS list must not crash retry");
        if (handoff.dnsOffset(path) != 0) throw new AssertionError("Start with the network's primary resolver");
        handoff.failed(path, true, 0);
        if (handoff.dnsOffset(path) != 1) throw new AssertionError("Try the backup after a failed attempt");
        handoff.failed(path, true, 1_000);
        if (handoff.dnsOffset(path) != 0) throw new AssertionError("Wrap after the last resolver");
        handoff.failed(path, true, 3_000);
        handoff.connected(path);
        if (handoff.dnsOffset(path) != 0) throw new AssertionError("Clear failure history after success");
    }

    private static NetworkHandoff.Candidate<String> link(NetworkHandoff.Path<String> path, boolean validated) {
        return new NetworkHandoff.Candidate<>(path, validated, "wifi".equals(path.network()));
    }

    private static void expect(NetworkHandoff.Decision<String> actual, NetworkHandoff.Action action,
                               NetworkHandoff.Path<String> path, long delay) {
        var expected = new NetworkHandoff.Decision<>(action, path, delay);
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + " but got " + actual);
    }
}
