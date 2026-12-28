package app.sendwich;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/** Synthetic datagrams only. No listener, broadcast, physical phone, or saved credentials. */
public final class PhoneDiscoveryTest {
    private static final String A = "ab".repeat(32), B = "21".repeat(32), C = "cd".repeat(32);
    private static final String NAME = "사용자 기기";
    private static int checks;

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
        checks++;
    }

    private static LanDiscovery.Lan lan(String ip) throws IOException {
        return new LanDiscovery.Lan(InetAddress.getByName(ip), 24);
    }

    private static DatagramPacket packet(byte[] bytes, InetAddress source) {
        return new DatagramPacket(bytes, bytes.length, source, 54213);
    }

    private static byte[] response(LanDiscovery.Lan b, DatagramPacket request, boolean enabled, String... devices)
            throws IOException {
        return PhoneDiscovery.response(b, request, B, NAME, () -> enabled, () -> Arrays.asList(devices));
    }

    public static void main(String[] args) throws Exception {
        LanDiscovery.Lan a = lan("192.168.50.2"), b = lan("192.168.50.3"), c = lan("192.168.50.4");
        PhoneDiscovery.Probe invite = new PhoneDiscovery.Probe();
        byte[] query = invite.query(a.local);
        DatagramPacket open = packet(query, a.local);
        check(response(b, open, false, A) == null, "hidden when registration closes, even with existing contacts");
        byte[] answer = response(b, open, true);
        check(answer.length <= query.length, "reply bounded by request");
        DatagramPacket offer = packet(answer, b.local);
        PhoneDiscovery.Found found = invite.parse(a, offer);
        check(found != null && found.name.equals(NAME) && found.ip.equals("192.168.50.3"), "find enrollment offer");
        check(new PhoneDiscovery.Probe().parse(a, offer) == null, "ignore stale enrollment replies");
        check(invite.parse(a, open) == null, "ignore own query");
        check(invite.parse(a, packet(answer, a.local)) == null, "ignore own reply");
        check(invite.parse(a, packet(answer, InetAddress.getByName("192.168.51.3"))) == null, "outside LAN");
        check(invite.parse(a, packet(Arrays.copyOf(answer, 8), b.local)) == null, "short message");
        check(invite.parse(a, packet(Arrays.copyOf(answer, 280), b.local)) == null, "oversized message");
        byte[] broken = answer.clone();
        broken[20] = (byte)0xff;
        check(invite.parse(a, packet(broken, b.local)) == null, "malformed UTF-8");
        broken = answer.clone();
        broken[broken.length - 3] = '\n';
        check(invite.parse(a, packet(Arrays.copyOf(broken, broken.length - 2), b.local)) == null, "line break");
        broken = query.clone();
        broken[broken.length - 1] = 1;
        check(response(b, packet(broken, a.local), true) == null, "noncanonical padding");
        for (String invalid : List.of("127.0.0.1","10.0.1.2","192.168.50.0","192.168.50.255",
                "192.168.50.3","100.64.0.1","8.8.8.8","::1"))
            check(response(b, packet(query, InetAddress.getByName(invalid)), true) == null, "invalid source " + invalid);
        DatagramPacket reserved = packet(query, a.local);
        reserved.setPort(80);
        check(response(b, reserved, true) == null, "low source port");

        PhoneDiscovery.Probe pair = new PhoneDiscovery.Probe(A, B);
        byte[] ping = pair.query(a.local);
        DatagramPacket request = packet(ping, a.local);
        check(!Arrays.equals(ping, new PhoneDiscovery.Probe(A, B).query(a.local)), "one-use discovery nonce");
        check(response(b, request, false) == null, "unknown requester");
        check(response(b, request, true, C) == null, "no paired reply to unknown requester during enrollment");
        check(response(b, packet(ping, c.local), false, A) == null, "different requester source");
        check(response(b, packet(new PhoneDiscovery.Probe(A, C).query(a.local), a.local), false, A) == null,
                "wrong target");
        check(response(b, packet(new PhoneDiscovery.Probe(B, A).query(a.local), a.local), false, A) == null,
                "reversed direction");
        byte[] pong = response(b, request, false, C, A);
        check(pong != null && pong.length == ping.length, "registered peer responds with enrollment off");
        check(pong.length == 4 + 16 + 32, "no address, fingerprint, or model in private reply");
        for (byte[] bytes : List.of(ping, pong)) {
            String ascii = new String(bytes, StandardCharsets.UTF_8);
            check(!ascii.contains(NAME) && !ascii.contains(A) && !ascii.contains(B)
                    && !ascii.contains("192.168.50."), "no clear identifiers");
        }
        DatagramPacket reply = packet(pong, b.local);
        PhoneDiscovery.Found paired = pair.parse(a, reply);
        check(paired != null && paired.name.isEmpty() && paired.ip.equals(b.local.getHostAddress()), "reconnect");
        check(pair.parse(a, packet(pong, c.local)) == null, "changed source ignored");
        check(pair.parse(a, offer) == null && invite.parse(a, reply) == null, "separate discovery purposes");
        check(new PhoneDiscovery.Probe(A, B).parse(a, reply) == null, "old response rejected");
        check(response(b, request, false, C) == null, "removal takes effect immediately");
        LanDiscovery.Lan moved = lan("192.168.50.72");
        byte[] fresh = response(moved, request, false, A);
        check(pair.parse(a, packet(fresh, moved.local)).ip.equals("192.168.50.72"), "same phone at new address");
        check(pair.parse(a, packet(Arrays.copyOf(pong, 24), b.local)) == null, "truncated response");
        check(response(b, packet(Arrays.copyOf(ping, 80), a.local), false, A) == null, "unexpected query length");
        for (String invalid : new String[]{A, "", "not a fingerprint", null, C.toUpperCase(), B.substring(1)}) {
            try { new PhoneDiscovery.Probe(A, invalid); throw new AssertionError("invalid identity"); }
            catch (IOException expected) { checks++; }
        }
        System.out.println("Registered Android discovery: " + checks + " checks passed");
    }
}
