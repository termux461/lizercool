package space.lizercool.vpn;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.concurrent.FutureTask;

public final class TunnelDnsAudit {
    public static void main(String[] args) throws Exception {
        var loopback = InetAddress.getLoopbackAddress();
        try (var server = new DatagramSocket(0, loopback); var client = new DatagramSocket()) {
            server.setSoTimeout(3000);
            client.connect(loopback, server.getLocalPort());
            var query = new FutureTask<>(() -> TunnelDnsProbe.query(client));
            new Thread(query).start();
            var packet = new DatagramPacket(new byte[512], 512);
            server.receive(packet);
            byte[] question = Arrays.copyOf(packet.getData(), packet.getLength());
            byte[] denied = question.clone();
            denied[2] = (byte) 0x81;
            denied[3] = 3;
            server.send(new DatagramPacket(denied, denied.length, packet.getSocketAddress()));
            packet.setLength(packet.getData().length);
            server.receive(packet);
            byte[] fallback = Arrays.copyOf(packet.getData(), packet.getLength());
            if (Arrays.equals(Arrays.copyOfRange(question, 12, question.length),
                    Arrays.copyOfRange(fallback, 12, fallback.length))) throw new AssertionError("Expected another DNS name");
            question = fallback;
            byte[] record = {(byte) 0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, (byte) 192, 0, 2, 1};
            byte[] answer = Arrays.copyOf(question, question.length + record.length);
            System.arraycopy(record, 0, answer, question.length, record.length);
            answer[2] = (byte) 0x81;
            answer[7] = 1;
            server.send(new DatagramPacket(answer, answer.length, packet.getSocketAddress()));
            if (!query.get()) throw new AssertionError("Expected a valid address answer");
            if (TunnelDnsProbe.hasAddress(question, answer, answer.length - 1)) throw new AssertionError("Short record");
            answer[3] = 2;
            if (TunnelDnsProbe.hasAddress(question, answer, answer.length)) throw new AssertionError("SERVFAIL");
            answer[3] = 0;
            answer[1]++;
            if (TunnelDnsProbe.hasAddress(question, answer, answer.length)) throw new AssertionError("Wrong ID");
        }
        System.out.println("Tunnel DNS probe audit passed.");
    }
}
