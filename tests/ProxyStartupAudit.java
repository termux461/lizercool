package space.lizercool.vpn;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class ProxyStartupAudit {
    public static void main(String[] args) throws Exception {
        var loopback = InetAddress.getByName("127.0.0.1");
        var attempts = new AtomicInteger();
        try (var occupied = new ServerSocket(0, 1, loopback)) {
            int bound = ProxyGet.startLoopback(
                () -> attempts.getAndIncrement() == 0 ? occupied.getLocalPort() : ProxyGet.loopbackPort(),
                port -> {
                    try (var listener = new ServerSocket(port, 1, loopback)) { }
                });
            if (bound == occupied.getLocalPort() || attempts.get() != 2) {
                throw new AssertionError("Retry must bind a different port");
            }
        }
        checkChallenge(loopback, 407, true);
        checkChallenge(loopback, 200, false);
        System.out.println("Loopback proxy startup audit passed.");
    }

    private static void checkChallenge(InetAddress loopback, int status, boolean accepted) throws Exception {
        try (var listener = new ServerSocket(0, 1, loopback)) {
            listener.setSoTimeout(5_000);
            var response = new FutureTask<Void>(() -> {
                try (var socket = listener.accept()) {
                    socket.setSoTimeout(5_000);
                    var request = new java.io.BufferedReader(
                        new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    if (!"CONNECT example.invalid:443 HTTP/1.1".equals(request.readLine())) throw new AssertionError("Expected CONNECT");
                    String header;
                    while ((header = request.readLine()) != null && !header.isEmpty()) {
                        if (header.startsWith("Proxy-Authorization:")) throw new AssertionError("Expected no credentials");
                    }
                    socket.getOutputStream().write(("HTTP/1.1 " + status + " Fixture\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                }
                return null;
            });
            new Thread(response).start();
            boolean passed;
            try {
                ProxyGet.requireProxyAuthentication(listener.getLocalPort(), "example.invalid", new ProxyGet.Cancellation());
                passed = true;
            } catch (IOException rejected) {
                passed = false;
            }
            response.get(6, TimeUnit.SECONDS);
            if (passed != accepted) throw new AssertionError("Unexpected outcome for status " + status);
        }
    }
}
