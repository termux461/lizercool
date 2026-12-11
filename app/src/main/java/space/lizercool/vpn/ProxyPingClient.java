package space.lizercool.vpn;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Network;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.function.Consumer;

final class ProxyPingClient {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Context context;
    private Request pending;

    ProxyPingClient(Context context) { this.context = context; }

    void start(Network network, ArrayList<String> outbounds, PingEndpoint endpoint, boolean protect, long deadline,
               Consumer<int[]> result) {
        if (pending != null) {
            int[] delays = failedDelays(outbounds.size(), ProxyPingService.ERROR);
            main.post(() -> result.accept(delays));
            return;
        }
        var data = new Bundle();
        data.putParcelable(ProxyPingService.NETWORK, network);
        data.putStringArrayList(ProxyPingService.OUTBOUNDS, outbounds);
        data.putString(ProxyPingService.ENDPOINT, endpoint.name());
        data.putBoolean(ProxyPingService.PROTECT, protect);
        data.putLong(ProxyPingService.DEADLINE, deadline);
        var request = new Request(data, outbounds.size(), result);
        pending = request;
        long remaining = deadline - android.os.SystemClock.elapsedRealtime();
        if (remaining <= 0) {
            main.post(() -> request.fail(ProxyPingService.TIMEOUT));
            return;
        }
        if (outbounds.stream().mapToLong(String::length).sum() > ProxyPingService.MAX_GROUP_CHARS) {
            main.post(() -> request.fail(ProxyPingService.ERROR));
            return;
        }
        if (network == null) {
            main.post(() -> request.fail(ProxyPingService.NO_NETWORK));
            return;
        }
        try {
            request.bindingAttempted = true;
            if (context.bindService(new Intent(context, ProxyPingService.class), request, Context.BIND_AUTO_CREATE)) {
                main.postDelayed(request.timeout, Math.min(32_000, remaining));
                return;
            }
        } catch (RuntimeException unavailable) {
            // The same cleanup applies if binding is rejected or throws.
        }
        main.post(() -> request.fail(ProxyPingService.ERROR));
    }

    void cancel() {
        if (pending != null) pending.close(true);
    }

    private static int[] failedDelays(int count, int error) {
        var delays = new int[count];
        Arrays.fill(delays, error);
        return delays;
    }

    private final class Request implements ServiceConnection {
        final Bundle data;
        final int count;
        final Consumer<int[]> result;
        final Runnable timeout = () -> fail(ProxyPingService.TIMEOUT);
        boolean bindingAttempted;
        Messenger service;
        Messenger callback;

        Request(Bundle data, int count, Consumer<int[]> result) {
            this.data = data;
            this.count = count;
            this.result = result;
        }

        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if (pending != this) return;
            Message request = Message.obtain(null, ProxyPingService.PROBE);
            request.setData(data);
            callback = new Messenger(new Handler(Looper.getMainLooper(), reply -> {
                if (reply.what == ProxyPingService.PROBE) {
                    int[] delays = reply.getData().getIntArray(ProxyPingService.DELAYS);
                    if (delays == null || delays.length != count) fail(ProxyPingService.ERROR);
                    else finish(delays);
                }
                return true;
            }));
            request.replyTo = callback;
            service = new Messenger(binder);
            try { service.send(request); }
            catch (RemoteException | RuntimeException failure) { fail(ProxyPingService.ERROR); }
        }

        @Override public void onServiceDisconnected(ComponentName name) { fail(ProxyPingService.ERROR); }
        @Override public void onBindingDied(ComponentName name) { fail(ProxyPingService.ERROR); }
        @Override public void onNullBinding(ComponentName name) { fail(ProxyPingService.ERROR); }

        void fail(int error) {
            finish(failedDelays(count, error), true);
        }

        void finish(int[] delays) {
            finish(delays, false);
        }

        void finish(int[] delays, boolean abort) {
            if (pending != this) return;
            close(abort);
            result.accept(delays);
        }

        void close(boolean abort) {
            pending = null;
            main.removeCallbacks(timeout);
            if (abort && service != null) {
                var cancel = Message.obtain(null, ProxyPingService.CANCEL);
                cancel.replyTo = callback;
                try { service.send(cancel); } catch (RemoteException | RuntimeException ignored) { }
                service = null;
            }
            if (bindingAttempted) {
                try { context.unbindService(this); }
                catch (IllegalArgumentException ignored) { }
            }
        }
    }
}
