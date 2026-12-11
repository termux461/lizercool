package space.lizercool.vpn;

import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.VpnService;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.json.JSONObject;

import libXray.LibXray;

/** The probe runs in a private process so the active VPN can keep using its Xray instance. */
public final class ProxyPingService extends VpnService {
    static final int PROBE = 1;
    static final int CANCEL = 2;
    static final int ERROR = -1;
    static final int TIMEOUT = -2;
    static final int NO_NETWORK = -3;
    static final String OUTBOUNDS = "outbounds";
    static final String ENDPOINT = "endpoint";
    static final String DELAYS = "delays";
    static final String NETWORK = "network";
    static final String PROTECT = "protect";
    static final String DEADLINE = "deadline";
    static final int MAX_GROUP_SIZE = 4;
    static final int MAX_GROUP_CHARS = 250_000;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final ExecutorService requests = Executors.newFixedThreadPool(MAX_GROUP_SIZE);
    private static boolean protectorRegistered;
    private record Upstream(ProxyPingService service, Network network, boolean protect, ProxyGet.Cancellation cancellation) {}
    private static volatile Upstream upstream;
    private static final libXray.DialerController PROTECTOR = fd -> {
        Upstream current = upstream;
        if (current == null || current.cancellation.cancelled()) return false;
        try {
            if (current.protect && !current.service.protect((int) fd)) return false;
            try (var socket = ParcelFileDescriptor.fromFd((int) fd)) {
                current.network.bindSocket(socket.getFileDescriptor());
            }
            return upstream == current && !current.cancellation.cancelled();
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    };

    private record Job(ProxyGet.Cancellation cancellation, Future<?> work) {
        void cancel() { cancellation.cancel(); work.cancel(true); }
    }

    private final Map<IBinder, Job> pending = new HashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Messenger inbox = new Messenger(new Handler(Looper.getMainLooper(), message -> {
        if (message.sendingUid != Process.myUid() || message.replyTo == null) return true;
        Messenger reply = message.replyTo;
        IBinder token = reply.getBinder();
        if (message.what == CANCEL) {
            Job job = pending.remove(token);
            if (job != null) job.cancel();
            return true;
        }
        if (message.what != PROBE || pending.containsKey(token)) return true;
        var request = message.getData();
        var outbounds = request.getStringArrayList(OUTBOUNDS);
        var endpoint = PingEndpoint.fromId(request.getString(ENDPOINT));
        Network network = request.getParcelable(NETWORK);
        boolean protect = request.getBoolean(PROTECT);
        long deadline = request.getLong(DEADLINE);
        var cancellation = new ProxyGet.Cancellation(() -> deadline - SystemClock.elapsedRealtime());
        Future<?> work = worker.submit(() -> {
            int[] delays = measure(outbounds, endpoint, network, protect, cancellation);
            main.post(() -> {
                Job job = pending.get(token);
                if (job == null || job.cancellation != cancellation) return;
                pending.remove(token);
                var response = Message.obtain(null, PROBE);
                var result = new Bundle();
                result.putIntArray(DELAYS, delays);
                response.setData(result);
                try { reply.send(response); }
                catch (RemoteException closed) { }
            });
        });
        pending.put(token, new Job(cancellation, work));
        return true;
    }));

    @Override public IBinder onBind(Intent intent) { return inbox.getBinder(); }

    @Override public void onDestroy() {
        for (Job job : pending.values()) job.cancel();
        pending.clear();
        super.onDestroy();
    }

    private int[] measure(ArrayList<String> input, PingEndpoint endpoint, Network network, boolean protect,
                          ProxyGet.Cancellation cancellation) {
        if (input == null || input.size() > MAX_GROUP_SIZE) return new int[0];
        var delays = new int[input.size()];
        Arrays.fill(delays, ERROR);
        if (endpoint == null || cancellation.cancelled() || input.isEmpty()
                || input.stream().mapToLong(String::length).sum() > MAX_GROUP_CHARS) return delays;
        var link = network == null ? null : getSystemService(ConnectivityManager.class).getLinkProperties(network);
        if (link == null) {
            Arrays.fill(delays, NO_NETWORK);
            return delays;
        }
        try {
            upstream = new Upstream(this, network, protect, cancellation);
            if (!protectorRegistered) {
                LibXray.registerDialerController(PROTECTOR);
                protectorRegistered = true;
            }
            TunnelService.installBootstrapDns(PROTECTOR, TunnelService.bootstrapDns(link), 0);
            int[] group = measureGroup(input, endpoint, network, cancellation);
            if (group != null) return group;
            // A broken outbound must not invalidate the other servers before any GET has run.
            if (input.size() > 1) {
                for (int i = 0; i < input.size() && !cancellation.cancelled(); i++) {
                    int[] one = measureGroup(Collections.singletonList(input.get(i)), endpoint, network, cancellation);
                    if (one != null) delays[i] = one[0];
                }
            }
        } catch (Exception | LinkageError failure) {
            // The result contains status codes only, including when Xray rejects a configuration.
        } finally {
            upstream = null;
            try { LibXray.resetDNS(); } catch (LinkageError failure) { }
        }
        return delays;
    }

    private static int[] measureGroup(List<String> input, PingEndpoint endpoint, Network network,
                                      ProxyGet.Cancellation cancellation) throws Exception {
        URL target = new URL(endpoint.url());
        String password = UUID.randomUUID().toString();
        int port;
        try {
            var outbounds = new ArrayList<JSONObject>(input.size());
            for (String source : input) outbounds.add(new JSONObject(source));
            port = ProxyGet.startLoopback(ProxyGet::loopbackPort, candidate -> {
                var configuration = Xray.proxyProbeConfig(outbounds, candidate, password, endpoint, network::getAllByName);
                cancellation.check();
                Xray.start(configuration);
            });
        } catch (Exception invalid) {
            return null;
        }

        try {
            ProxyGet.requireProxyAuthentication(port, endpoint.host, cancellation);
            var jobs = new ArrayList<Callable<Integer>>(input.size());
            for (int i = 0; i < input.size(); i++) {
                String user = Xray.probeUser(i);
                jobs.add(() -> {
                    try { return ProxyGet.measure(port, user, password, target, cancellation); }
                    catch (SocketTimeoutException timeout) { return TIMEOUT; }
                    catch (Exception | LinkageError failure) { return ERROR; }
                });
            }
            var replies = requests.invokeAll(jobs);
            var delays = new int[replies.size()];
            for (int i = 0; i < replies.size(); i++) delays[i] = replies.get(i).get();
            return delays;
        } finally {
            try { Xray.stop(); } catch (Exception | LinkageError failure) { }
        }
    }
}
