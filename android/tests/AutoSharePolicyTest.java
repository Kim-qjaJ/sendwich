package app.sendwich;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Synthetic endpoints and in-memory handshakes. No Android device or listening port. */
public final class AutoSharePolicyTest {
    private static final String PHONE = "100.110.2.1", WINDOWS = "100.110.2.2", MAC = "100.110.2.3";
    private static final String OTHER = "100.110.2.4", VPN = "71/" + PHONE;
    private static int checks;

    private interface Attempt { void run() throws IOException; }

    private static void reject(Attempt attempt, String reason) {
        try {
            attempt.run();
            throw new AssertionError(reason);
        } catch (IOException denied) { checks++; }
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
        checks++;
    }

    private static boolean authenticate(ShareServer server, InetAddress local, InetAddress remote,
                                        int mode) throws IOException {
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        new DataOutputStream(request).writeInt(mode);
        return server.authenticate(new DataInputStream(new ByteArrayInputStream(request.toByteArray())),
                new DataOutputStream(new ByteArrayOutputStream()), local, remote);
    }

    public static void main(String[] args) throws IOException {
        for (String bad : new String[]{null, "", " 100.110.2.2", "100.110.2.2\n", "100.110.2.2:47821",
                "100.110.02.2", "100.110.2.256", "100.63.255.255", "100.128.0.1", "100.100.100.100",
                "192.168.1.2", "localhost", "::ffff:100.110.2.2", "100.110.2.2#key"}) {
            reject(() -> new AutoSharePolicy(bad, List.of(WINDOWS)), "invalid local accepted");
            reject(() -> new AutoSharePolicy(PHONE, Collections.singletonList(bad)), "invalid remote accepted");
        }
        reject(() -> new AutoSharePolicy(PHONE, null), "missing selection");
        reject(() -> new AutoSharePolicy(PHONE, List.of()), "empty selection");
        reject(() -> new AutoSharePolicy(PHONE, List.of(MAC, MAC)), "duplicate selection");
        reject(() -> new AutoSharePolicy(PHONE, List.of(WINDOWS, PHONE)), "local device included");
        reject(() -> new AutoSharePolicy(PHONE, List.of(WINDOWS, MAC, OTHER)), "third device accepted");

        InetAddress phone = InetAddress.getByName(PHONE), pc = InetAddress.getByName(WINDOWS);
        InetAddress mac = InetAddress.getByName(MAC), other = InetAddress.getByName(OTHER);
        AtomicReference<String> active = new AtomicReference<>(VPN);
        AutoSharePolicy.LiveRoute route = (here, remote) -> active.get();
        TailAccess single = new AutoSharePolicy(PHONE, List.of(WINDOWS)).incomingOnly(VPN, route);
        single.verify(phone, pc, true);
        reject(() -> single.verify(phone, mac, true), "single peer boundary");

        List<String> selection = new ArrayList<>(List.of(WINDOWS, MAC));
        AutoSharePolicy policy = new AutoSharePolicy(PHONE, selection);
        selection.set(0, OTHER);
        check(policy.remotes.equals(List.of(WINDOWS, MAC)), "copied selection");
        try {
            policy.remotes.clear();
            throw new AssertionError("mutable selection");
        } catch (UnsupportedOperationException expected) { checks++; }

        TailAccess gate = policy.incomingOnly(VPN, route);
        reject(() -> gate.bind(null, pc), "outgoing socket");
        reject(() -> gate.verify(phone, pc, false), "outgoing request");
        reject(() -> gate.verify(other, pc, true), "changed local address");
        reject(() -> policy.incomingOnly(null, route).verify(phone, pc, true), "no initial VPN");
        try (ShareServer server = ShareServer.automatic(null, null, "Android", gate)) {
            check(authenticate(server, phone, pc, Wire.TAIL_MAGIC), "Windows not accepted");
            check(authenticate(server, phone, mac, Wire.TAIL_MAGIC), "Mac not accepted");
            check(!authenticate(server, phone, pc, Wire.MAGIC), "LAN fallback");
            check(!authenticate(server, phone, other, Wire.TAIL_MAGIC), "unlisted peer");
            active.set(null);
            check(!authenticate(server, phone, pc, Wire.TAIL_MAGIC), "missing route");
            active.set("72/" + PHONE);
            check(!authenticate(server, phone, mac, Wire.TAIL_MAGIC), "same IP on different network");
            policy.incomingOnly(active.get(), route).verify(phone, mac, true);
        }
        System.out.println("Automatic share policy: " + checks + " checks passed");
    }
}
