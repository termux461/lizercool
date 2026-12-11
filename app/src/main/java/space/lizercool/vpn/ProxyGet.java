package space.lizercool.vpn;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

final class ProxyGet {
    private static final int TIMEOUT_MS = 5_000;
    private static final int MAX_HEADER_BYTES = 8_192;
    private static final ScheduledThreadPoolExecutor deadline = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "proxy-get-timeout");
        thread.setDaemon(true);
        return thread;
    });
    static { deadline.setRemoveOnCancelPolicy(true); }

    static int loopbackPort() throws IOException {
        try (var reservation = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return reservation.getLocalPort();
        }
    }

    interface PortSource { int next() throws IOException; }
    interface ProxyStarter { void start(int port) throws Exception; }

    static int startLoopback(PortSource source, ProxyStarter starter) throws Exception {
        for (int attempt = 1; ; attempt++) {
            int port = source.next();
            try {
                starter.start(port);
                return port;
            } catch (BindException busy) {
                if (attempt == 3) throw busy;
            }
        }
    }

    static int measure(int proxyPort, String username, String password, URL target) throws IOException {
        return measure(proxyPort, username, password, target, new Cancellation());
    }

    static final class Cancellation {
        private final Set<Socket> sockets = new HashSet<>();
        private final LongSupplier remaining;
        private boolean cancelled;

        Cancellation() { this(() -> Long.MAX_VALUE); }

        Cancellation(LongSupplier remaining) { this.remaining = remaining; }

        synchronized int add(Socket socket) throws IOException {
            if (cancelled) throw new IOException("Proxy GET cancelled");
            long budget = remaining.getAsLong();
            if (budget <= 0) throw new SocketTimeoutException("Proxy GET lease expired");
            sockets.add(socket);
            return (int) Math.min(TIMEOUT_MS, budget);
        }

        synchronized void remove(Socket socket) { sockets.remove(socket); }

        synchronized boolean cancelled() { return cancelled || remaining.getAsLong() <= 0; }

        synchronized void check() throws IOException {
            if (cancelled) throw new IOException("Proxy GET cancelled");
            if (remaining.getAsLong() <= 0) throw new SocketTimeoutException("Proxy GET lease expired");
        }

        synchronized void cancel() {
            cancelled = true;
            for (Socket socket : sockets) {
                try { socket.close(); } catch (IOException ignored) { }
            }
            sockets.clear();
        }
    }

    static int measure(int proxyPort, String username, String password, URL target, Cancellation cancellation) throws IOException {
        if (!"https".equals(target.getProtocol()) || target.getUserInfo() != null || target.getHost().isEmpty()) {
            throw new IOException("Expected an HTTPS endpoint");
        }
        int port = target.getPort() < 0 ? 443 : target.getPort();
        String authority = target.getHost() + ":" + port;
        String host = port == 443 ? target.getHost() : authority;
        String credentials = Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        long started = System.nanoTime();
        withProxySocket(proxyPort, cancellation, socket -> {
            send(socket, "CONNECT " + authority + " HTTP/1.1\r\nHost: " + authority
                + "\r\nProxy-Authorization: Basic " + credentials + "\r\n\r\n");
            if (readResponse(socket) != 200) throw new IOException("Proxy CONNECT failed");
            requestGet(socket, factory, target, port, host, cancellation);
            cancellation.check();
        });
        return (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    static void requireProxyAuthentication(int proxyPort, String host, Cancellation cancellation) throws IOException {
        String authority = host + ":443";
        withProxySocket(proxyPort, cancellation, socket -> {
            send(socket, "CONNECT " + authority + " HTTP/1.1\r\nHost: " + authority + "\r\n\r\n");
            if (readResponse(socket) != 407) throw new IOException("Loopback proxy did not require authentication");
        });
    }

    private interface ProxyExchange { void run(Socket socket) throws IOException; }

    private static void withProxySocket(int proxyPort, Cancellation cancellation, ProxyExchange exchange) throws IOException {
        try (Socket socket = new Socket()) {
            int readBudget = cancellation.add(socket);
            var timedOut = new AtomicBoolean();
            var timeout = deadline.schedule(() -> {
                timedOut.set(true);
                try { socket.close(); } catch (IOException ignored) { }
            }, readBudget, TimeUnit.MILLISECONDS);
            try {
                socket.connect(new InetSocketAddress("127.0.0.1", proxyPort), readBudget);
                exchange.run(socket);
            } catch (IOException failure) {
                if (timedOut.get()) throw new SocketTimeoutException("Proxy GET timed out");
                throw failure;
            } finally {
                timeout.cancel(false);
                cancellation.remove(socket);
            }
        }
    }

    private static void requestGet(Socket socket, SSLSocketFactory factory, URL target, int port, String host,
                                   Cancellation cancellation)
            throws IOException {
        cancellation.check();
        try (SSLSocket tls = (SSLSocket) factory.createSocket(socket, target.getHost(), port, true)) {
            var parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(parameters);
            tls.startHandshake();
            cancellation.check();
            String path = target.getFile().isEmpty() ? "/" : target.getFile();
            send(tls, "GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n");
            int code = readResponse(tls);
            if (code != 204) throw new IOException("Expected a 204 response");
        }
    }

    private static void send(Socket socket, String request) throws IOException {
        var output = socket.getOutputStream();
        output.write(request.getBytes(StandardCharsets.US_ASCII));
        output.flush();
    }

    private static int readResponse(Socket socket) throws IOException {
        var input = new BufferedInputStream(socket.getInputStream());
        var header = new ByteArrayOutputStream();
        int tail = 0;
        while (header.size() < MAX_HEADER_BYTES) {
            int next = input.read();
            if (next < 0) break;
            header.write(next);
            tail = (tail << 8) | next;
            if (tail == 0x0d0a0d0a) {
                String[] status = new String(header.toByteArray(), StandardCharsets.US_ASCII).split("\r\n", 2)[0].split(" ", 3);
                if (status.length >= 2 && status[0].startsWith("HTTP/1.") && status[1].matches("[0-9]{3}")) {
                    return Integer.parseInt(status[1]);
                }
                break;
            }
        }
        throw new IOException("Invalid HTTP response");
    }
}
