package app.sendwich;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.Map;
import static app.sendwich.Integration.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Login-share tests use a fake adapter, a synthetic drive and no Windows settings. */
final class AutoDriveTests {
    private static final String PHONE = "test-phone";
    private static final String PHONE_IP = "100.70.0.2";
    private static final String OTHER_IP = "100.70.0.3";

    private static final class Network implements Control.DriveNetwork {
        volatile boolean available;
        volatile String restricted;
        volatile int lookups;

        @Override public InetAddress address(String device) throws IOException {
            if (!PHONE.equals(device)) throw new AssertionError("wrong target");
            lookups++;
            if (!available) throw new IOException("test VPN unavailable");
            return InetAddress.getByName("127.0.0.1");
        }

        @Override public boolean attached(InetAddress local) {
            return available && local.isLoopbackAddress();
        }

        @Override public TailAccess restrict(String device) {
            restricted = device;
            return (local, remote, incoming) -> { throw new IOException("test network"); };
        }
    }

    private static boolean accept(ShareServer server, int mode, String ip) throws IOException {
        var hello = new ByteArrayOutputStream();
        var request = new DataOutputStream(hello);
        request.writeInt(mode);
        if (mode == Wire.MAGIC) request.write(new byte[16]);
        return server.authenticate(new DataInputStream(new ByteArrayInputStream(hello.toByteArray())),
            new DataOutputStream(OutputStream.nullOutputStream()), InetAddress.getByName("100.70.0.1"),
            InetAddress.getByName(ip));
    }

    private static void policy() throws Exception {
        var state = DesktopTailAccess.parse(JsonReader.read("""
            {"BackendState":"Running","Self":{"ID":"pc","UserID":5,"TailscaleIPs":["100.70.0.1"]},
             "Peer":{"a":{"ID":"test-phone","UserID":5,"InNetworkMap":true,"PublicKey":"A","TailscaleIPs":["100.70.0.2"]},
                     "b":{"ID":"other","UserID":5,"InNetworkMap":true,"PublicKey":"B","TailscaleIPs":["100.70.0.3"]}}}
            """));
        check(state.devices().size() == 2, "both devices are eligible for ordinary same-owner sharing");
        state.requireDevice(PHONE_IP, PHONE);
        rejects("different same-owner node", () -> state.requireDevice(OTHER_IP, PHONE));
        rejects("replacement node with reused IP", () -> state.requireDevice(PHONE_IP, "other"));
        TailAccess restricted = (local, remote, incoming) -> state.requireDevice(remote.getHostAddress(), PHONE);
        try (var server = ShareServer.automatic(null, null, "test", restricted)) {
            check(accept(server, Wire.TAIL_MAGIC, PHONE_IP) && !accept(server, Wire.TAIL_MAGIC, OTHER_IP),
                "automatic server limits Tailscale to the designated phone");
            check(!accept(server, Wire.MAGIC, PHONE_IP) && !accept(server, Wire.TAIL_MAGIC, "127.0.0.1"),
                "automatic server rejects keyed and loopback requests");
            rejects("automatic wildcard bind", () -> server.start(0));
            rejects("automatic share cannot offer reverse access",
                () -> server.link(new Peer(OTHER_IP, "", restricted)));
            try {
                server.setTailAccess((local, remote, incoming) -> {});
                throw new AssertionError("restricted policy replaced");
            } catch (IllegalStateException expected) {
                check(!accept(server, Wire.TAIL_MAGIC, OTHER_IP), "restricted policy cannot be replaced");
            }
        }
    }

    private static Map<?,?> status(Browser web) throws Exception {
        return JsonReader.read(web.api("status", null));
    }

    private static void pending(Browser web, String message) throws Exception {
        var s = status(web);
        check(Boolean.TRUE.equals(s.get("autoPending")) && Boolean.FALSE.equals(s.get("automatic"))
            && Boolean.FALSE.equals(s.get("sharing")) && "".equals(s.get("key"))
            && s.get("autoMessage") instanceof String note && !note.isBlank(), message);
    }

    private static int active(Browser web, String message) throws Exception {
        var s = status(web);
        int port = ((Number)s.get("port")).intValue();
        check(port > 0 && Boolean.FALSE.equals(s.get("autoPending")) && Boolean.TRUE.equals(s.get("automatic"))
            && Boolean.TRUE.equals(s.get("sharing")) && Boolean.TRUE.equals(s.get("allDrives"))
            && Boolean.TRUE.equals(s.get("readOnly")) && "".equals(s.get("key")), message);
        return port;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "login-test-");
        try { run(dir); }
        finally { Files.deleteIfExists(dir); }
    }

    static void run(Path dir) throws Exception {
        policy();
        var network = new Network();
        Control.DriveFactory drives = () -> new DriveStore(Map.of("T", dir));
        try (var control = new Control(null, () -> {}, drives, network)) {
            Browser web = new Browser(control);
            String manual = "allDrives=true&readOnly=false&port=" + loopbackPort();
            rejects("invalid startup target", () -> control.beginAutomatic("bad device", 0));
            control.beginAutomatic(PHONE, 0);
            pending(web, "delayed Tailscale keeps automatic sharing pending without a LAN fallback");
            web.call("api/start", manual.getBytes(UTF_8), true, 400);
            network.available = true;
            control.refreshAutomatic();
            int first = active(web, "network recovery starts read-only drive sharing without a LAN key");
            check(PHONE.equals(network.restricted), "startup passes the exact selected device to the policy");
            web.call("api/start", manual.getBytes(UTF_8), true, 400);
            control.refreshAutomatic();
            check(((Number)status(web).get("port")).intValue() == first, "healthy share survives polling");

            network.available = false;
            control.refreshAutomatic();
            pending(web, "adapter loss removes the active share");
            try (var occupied = new ServerSocket(first, 1, InetAddress.getByName("127.0.0.1"))) {
                web.api("stop", "");
                int calls = network.lookups;
                network.available = true;
                control.refreshAutomatic();
                check(network.lookups == calls && Boolean.FALSE.equals(status(web).get("autoPending")),
                    "cancelling a pending login share prevents later retries");
                control.beginAutomatic(PHONE, occupied.getLocalPort());
                pending(web, "port conflict keeps the restricted share pending");
            }
            control.refreshAutomatic();
            check(active(web, "freeing the port resumes the original policy") == first,
                "retry keeps the requested share port");
            network.available = false;
            control.refreshAutomatic();
            network.available = true;
            control.refreshAutomatic();
            check(active(web, "adapter reconnect restores the restricted share") == first, "rebind preserves the port");
            web.api("stop", "");
            control.refreshAutomatic();
            var stopped = status(web);
            check(Boolean.FALSE.equals(stopped.get("sharing")) && Boolean.FALSE.equals(stopped.get("autoPending"))
                && Boolean.FALSE.equals(stopped.get("automatic")), "user stop persists for this login");
            var regular = JsonReader.read(web.api("start", manual));
            check(Boolean.FALSE.equals(regular.get("automatic")) && Boolean.FALSE.equals(regular.get("readOnly"))
                && regular.get("key") instanceof String key && !key.isBlank(), "manual sharing works after user stop");
            rejects("cannot replace manual sharing with login sharing", () -> control.beginAutomatic(PHONE, first));
            control.refreshAutomatic();
            check(regular.get("key").equals(status(web).get("key")), "login retry cannot replace manual sharing");
            web.api("stop", "");
        }
    }
}
