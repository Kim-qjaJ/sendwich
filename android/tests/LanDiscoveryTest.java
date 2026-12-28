package app.sendwich;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

public final class LanDiscoveryTest {
    private static final UUID ID = UUID.randomUUID();
    private static int count;
    private static void check(boolean valid) {
        if (!valid) throw new AssertionError("discovery case " + (count+1));
        count++;
    }
    private static DatagramPacket offer(String source, UUID token, int port, String name) throws Exception {
        byte[] label = name.getBytes(StandardCharsets.UTF_8);
        ByteBuffer out = ByteBuffer.allocate(22 + label.length);
        out.putInt(0x53574f01).putLong(token.getMostSignificantBits())
                .putLong(token.getLeastSignificantBits()).putShort((short)port).put(label);
        return new DatagramPacket(out.array(), out.position(), InetAddress.getByName(source), 49024);
    }
    public static void main(String[] args) throws Exception {
        String remote = "192.168.10.17";
        LanDiscovery.Lan lan = new LanDiscovery.Lan(InetAddress.getByName("192.168.10.11"), 24);
        check("192.168.10.255".equals(lan.broadcast().getHostAddress()));
        for (String invalid : new String[]{"192.168.10.11","192.168.10.255","192.168.10.0","192.168.11.1",
                "127.0.0.1","100.120.90.9","8.8.8.8","::1"})
            check(LanDiscovery.parse(lan, offer(invalid, ID, 50001, "other"), ID) == null);
        LanDiscovery.Found f = LanDiscovery.parse(lan, offer(remote,ID,52345,"두 번째 휴대폰"), ID);
        check(f != null && f.address.equals(remote+":52345") && f.name.equals("두 번째 휴대폰"));
        check(LanDiscovery.parse(lan,offer(remote, UUID.randomUUID(), 51002, "stale"),ID)==null);
        check(LanDiscovery.parse(lan,offer(remote, ID, 0, "no port"),ID)==null);
        check(LanDiscovery.parse(lan,offer(remote, ID, 8080, "\n"),ID)==null);
        check(LanDiscovery.parse(lan,offer(remote, ID, 8080, "line\nbreak"),ID)==null);
        check(LanDiscovery.parse(lan,offer(remote, ID, 8080, "x\u202Ey"),ID)==null);
        check(LanDiscovery.parse(lan,offer(remote, ID, 8080, "x".repeat(255)),ID)==null);
        DatagramPacket bad = offer(remote,ID,52345,"xy");
        bad.getData()[22] = (byte)0xff;
        check(LanDiscovery.parse(lan,bad,ID)==null);
        bad.setLength(12);
        check(LanDiscovery.parse(lan,bad,ID)==null);
        LanDiscovery.Lan narrow = new LanDiscovery.Lan(InetAddress.getByName("10.10.8.131"), 26);
        check(narrow.other(InetAddress.getByName("10.10.8.154")));
        check(!narrow.other(InetAddress.getByName("10.10.8.125")));
        check(narrow.broadcast().getHostAddress().equals("10.10.8.191"));
        for (String outside : new String[]{"100.100.1.2","127.0.0.1","169.254.1.1","1.1.1.1"}) {
            try { new LanDiscovery.Lan(InetAddress.getByName(outside),24); throw new AssertionError(); }
            catch (java.io.IOException denied) {check(true);}
        }
        System.out.println("LAN discovery: " + count + " checks passed");
    }
}
