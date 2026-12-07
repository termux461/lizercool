package space.lizercool.vpn;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.util.concurrent.ThreadLocalRandom;

final class TunnelDnsProbe {
    private static final byte[] PRIMARY = {7, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 3, 'c', 'o', 'm', 0};
    private static final byte[] FALLBACK = {4, 'i', 'a', 'n', 'a', 3, 'o', 'r', 'g', 0};
    private static final byte[] DOMESTIC_PRIMARY = {2, 'y', 'a', 2, 'r', 'u', 0};
    private static final byte[] DOMESTIC_FALLBACK = {6, 'y', 'a', 'n', 'd', 'e', 'x', 2, 'r', 'u', 0};

    static boolean domestic(DatagramSocket socket) throws IOException {
        try {
            if (query(socket, DOMESTIC_PRIMARY)) return true;
        } catch (java.net.SocketTimeoutException firstTimeout) { /* Try another name. */ }
        return query(socket, DOMESTIC_FALLBACK);
    }

    static boolean query(DatagramSocket socket) throws IOException {
        try {
            if (query(socket, PRIMARY)) return true;
        } catch (java.net.SocketTimeoutException firstTimeout) {
            // An independent name can still resolve through the same listener.
        }
        return query(socket, FALLBACK);
    }

    private static boolean query(DatagramSocket socket, byte[] name) throws IOException {
        int id = ThreadLocalRandom.current().nextInt(65536);
        byte[] question = new byte[12 + name.length + 4];
        question[0] = (byte) (id >>> 8);
        question[1] = (byte) id;
        question[2] = 1;
        question[5] = 1;
        System.arraycopy(name, 0, question, 12, name.length);
        question[question.length - 3] = 1;
        question[question.length - 1] = 1;
        socket.setSoTimeout(3000);
        socket.send(new DatagramPacket(question, question.length));
        byte[] answer = new byte[512];
        var packet = new DatagramPacket(answer, answer.length);
        socket.receive(packet);
        return hasAddress(question, answer, packet.getLength());
    }

    static boolean hasAddress(byte[] question, byte[] answer, int length) {
        if (length < question.length + 12 || answer[0] != question[0] || answer[1] != question[1]
                || (answer[2] & 0xfa) != 0x80 || (answer[3] & 15) != 0
                || answer[4] != 0 || answer[5] != 1 || (answer[6] == 0 && answer[7] == 0)) return false;
        for (int i = 12; i < question.length; i++) if (answer[i] != question[i]) return false;
        int offset = question.length;
        int records = unsignedShort(answer, 6);
        for (int record = 0; record < records; record++) {
            // Only the length of the owner name is needed. A DNS compression pointer ends it.
            while (true) {
                if (offset >= length) return false;
                int label = answer[offset++] & 255;
                if (label == 0) break;
                if ((label & 0xc0) == 0xc0) {
                    if (offset >= length) return false;
                    offset++;
                    break;
                }
                if (label > 63) return false;
                offset += label;
            }
            if (offset + 10 > length) return false;
            int size = unsignedShort(answer, offset + 8);
            if (offset + 10 + size > length) return false;
            if (unsignedShort(answer, offset) == 1 && unsignedShort(answer, offset + 2) == 1 && size == 4) return true;
            offset += 10 + size;
        }
        return false;
    }

    private static int unsignedShort(byte[] bytes, int offset) {
        return ((bytes[offset] & 255) << 8) | (bytes[offset + 1] & 255);
    }
}
