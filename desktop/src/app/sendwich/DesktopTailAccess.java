package app.sendwich;

import java.io.*;
import java.math.BigDecimal;
import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Only allow a direct, untagged node of the signed-in user, via the live Tailscale adapter. */
final class DesktopTailAccess implements TailAccess, Control.DriveNetwork {
    record Device(String ip, String id, String key, String name, boolean online) {}
    record State(String ip, BigDecimal owner, Map<String, Device> devices) {
        String peersJson() {
            StringJoiner list = new StringJoiner(",", "[", "]");
            devices.values().stream().sorted(Comparator.comparing(Device::online).reversed()
                .thenComparing(Device::name, String.CASE_INSENSITIVE_ORDER)).forEach(d ->
                    list.add("{\"id\":" + Json.text(d.id) + ",\"ip\":" + Json.text(d.ip) + ",\"name\":" + Json.text(d.name)
                        + ",\"online\":" + d.online + "}"));
            return list.toString();
        }

        Device require(String remote) throws IOException {
            Device device = devices.get(remote);
            if (device == null || remote.equals(ip)) throw denied();
            return device;
        }

        Device requireDevice(String ip, String id) throws IOException {
            Device peer = require(ip);
            if (!Startup.selected(id, peer.id))
                throw new IOException("이 PC는 자동 공유에 지정된 Tailscale 기기만 허용합니다.");
            return peer;
        }

        Device findDevice(String id) throws IOException {
            for (Device peer : devices.values()) {
                if (peer.id.equals(id)) return requireDevice(peer.ip, id);
            }
            throw new IOException("지정한 기기가 Tailscale 목록에 없습니다. 로그인 계정과 공유 기기를 확인하세요.");
        }

        void confirm(String local, String remote, Map<?,?> who) throws IOException {
            Device device = require(remote);
            Map<?,?> node = object(who.get("Node"));
            Map<?,?> profile = object(who.get("UserProfile"));
            if (!ip.equals(local) || !owner.equals(node.get("User")) || !owner.equals(profile.get("ID"))
                    || !device.id.equals(node.get("StableID")) || !device.key.equals(node.get("Key"))
                    || !eligible(node) || !(node.get("Addresses") instanceof List<?> addresses)
                    || !addresses.contains(remote + "/32")) throw denied();
        }
    }

    private static final State OFF = new State("", BigDecimal.ZERO, Map.of());
    private State cached = OFF;
    private long nextRefresh;

    private static IOException denied() {
        return new IOException("같은 Tailscale 계정의 기기인지 확인하세요. 내부망 연결에는 접속 키가 필요합니다.");
    }

    private static IOException unavailable() {
        return new IOException("Tailscale 앱과 로그인 상태를 확인하세요. 확인이 어려우면 내부망 주소와 접속 키를 사용하세요.");
    }

    private static Map<?,?> object(Object value) {
        return value instanceof Map<?,?> map ? map : Map.of();
    }

    private static String address(Map<?,?> node) {
        if (node.get("TailscaleIPs") instanceof List<?> addresses) {
            for (Object addr : addresses) if (addr instanceof String ip && TailAccess.isTail(ip)) return ip;
        }
        return "";
    }

    private static boolean eligible(Map<?,?> node) {
        Object tags = node.get("Tags");
        if (tags != null && !(tags instanceof List<?> list && list.isEmpty())) return false;
        if (Boolean.TRUE.equals(node.get("Expired")) || Boolean.TRUE.equals(node.get("ShareeNode"))
                || Boolean.FALSE.equals(node.get("MachineAuthorized"))) return false;
        Object expiry = node.get("KeyExpiry");
        if (expiry == null || "0001-01-01T00:00:00Z".equals(expiry)) return true;
        try { return expiry instanceof String time && Instant.parse(time).isAfter(Instant.now()); }
        catch (DateTimeException e) { return false; }
    }

    static State parse(Map<?,?> status) throws IOException {
        Map<?,?> self = object(status.get("Self"));
        String local = address(self);
        if (!"Running".equals(status.get("BackendState")) || local.isEmpty() || !eligible(self)
                || !(self.get("UserID") instanceof BigDecimal uid) || uid.signum() <= 0 || uid.scale() != 0)
            throw unavailable();
        Map<String, Device> devices = new HashMap<>();
        for (Object value : object(status.get("Peer")).values()) {
            Map<?,?> peer = object(value);
            if (!uid.equals(peer.get("UserID")) || !eligible(peer)
                    || !Boolean.TRUE.equals(peer.get("InNetworkMap"))
                    || !(peer.get("ID") instanceof String id) || id.isBlank() || id.equals(self.get("ID"))
                    || !(peer.get("PublicKey") instanceof String key) || key.isBlank()) continue;
            String ip = address(peer);
            if (ip.isEmpty() || local.equals(ip)) continue;
            String name = peer.get("HostName") instanceof String host && !host.isBlank() ? host : ip;
            if (devices.put(ip, new Device(ip, id, key, name, Boolean.TRUE.equals(peer.get("Online")))) != null)
                throw unavailable();
        }
        return new State(local, uid, Map.copyOf(devices));
    }

    private static Path executable() throws IOException {
        String os = System.getProperty("os.name");
        if (os.startsWith("Windows")) {
            String dir = System.getenv("ProgramFiles");
            if (dir != null) {
                Path cli = Path.of(dir, "Tailscale", "tailscale.exe");
                if (cli.isAbsolute() && Files.isRegularFile(cli)) return cli;
            }
        } else if (os.startsWith("Mac")) {
            for (String path : List.of("/usr/local/bin/tailscale", "/opt/homebrew/bin/tailscale",
                    "/Applications/Tailscale.app/Contents/MacOS/Tailscale")) {
                Path cli = Path.of(path);
                if (Files.isRegularFile(cli) && Files.isExecutable(cli)) return cli;
            }
        }
        throw unavailable();
    }

    private static Map<?,?> query(String... args) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(executable().toString());
        Collections.addAll(command, args);
        ProcessBuilder builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("TAILSCALE_BE_CLI", "1");
        int limit = 8 * 1024 * 1024;
        try {
            Process process = builder.start();
            try (InputStream stdout = process.getInputStream()) {
                FutureTask<byte[]> read = new FutureTask<>(() -> stdout.readNBytes(limit + 1));
                ShareServer.daemon("Sendwich Tailscale status", read).start();
                try {
                    if (!process.waitFor(3, TimeUnit.SECONDS) || process.exitValue() != 0) throw unavailable();
                    byte[] bytes = read.get(1, TimeUnit.SECONDS);
                    if (bytes.length > limit) throw unavailable();
                    return JsonReader.read(new String(bytes, UTF_8));
                } finally {
                    if (process.isAlive()) process.destroyForcibly();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ExecutionException | TimeoutException | IOException | SecurityException e) {
            throw unavailable();
        }
    }

    private static InetAddress adapter(String ip) throws IOException {
        if (!TailAccess.isTail(ip)) throw unavailable();
        InetAddress address = InetAddress.getByName(ip);
        NetworkInterface nic = NetworkInterface.getByInetAddress(address);
        if (nic == null || !nic.isUp()) throw unavailable();
        String name = (nic.getName() + " " + nic.getDisplayName()).toLowerCase(Locale.ROOT);
        if (!(name.contains("tailscale") || (System.getProperty("os.name").startsWith("Mac")
                && nic.getName().startsWith("utun")))) throw unavailable();
        return address;
    }

    // Cache only the device picker. Each connection obtains fresh status and an exact whois match.
    synchronized void invalidate() { nextRefresh = 0; }

    synchronized State status() {
        if (nextRefresh == 0 || System.nanoTime() - nextRefresh >= 0) {
            try {
                State state = parse(query("status", "--json"));
                adapter(state.ip);
                cached = state;
            } catch (IOException | RuntimeException e) { cached = OFF; }
            nextRefresh = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        }
        return cached;
    }

    @Override public void bind(Socket socket, InetAddress remote) throws IOException {
        State state = parse(query("status", "--json"));
        state.require(remote.getHostAddress());
        socket.bind(new InetSocketAddress(adapter(state.ip), 0));
    }

    @Override public void verify(InetAddress local, InetAddress remote, boolean incoming) throws IOException {
        verifyPeer(local, remote, null);
    }

    private void verifyPeer(InetAddress local, InetAddress remote, String required) throws IOException {
        State state = parse(query("status", "--json"));
        if (!adapter(state.ip).equals(local)) throw unavailable();
        String ip = remote.getHostAddress();
        if (required != null) state.requireDevice(ip, required);
        else state.require(ip);
        state.confirm(local.getHostAddress(), ip, query("whois", "--json", ip));
    }

    // Store a stable device identity at enrollment. An IP reassignment cannot grant access.
    void validateSelection(String device) throws IOException {
        State state = parse(query("status", "--json"));
        adapter(state.ip);
        if (!Startup.validSelection(device)) throw denied();
        for (String id : device.split(",")) {
            String ip = state.findDevice(id).ip;
            state.confirm(state.ip, ip, query("whois", "--json", ip));
        }
    }

    @Override public InetAddress address(String device) throws IOException {
        State state = parse(query("status", "--json"));
        if (state.devices.values().stream().noneMatch(peer -> Startup.selected(device, peer.id)))
            throw new IOException("지정한 기기가 Tailscale 목록에 없습니다. 로그인 계정과 공유 기기를 확인하세요.");
        return adapter(state.ip);
    }

    @Override public boolean attached(InetAddress local) {
        try { return adapter(local.getHostAddress()).equals(local); }
        catch (IOException | RuntimeException e) { return false; }
    }

    @Override public TailAccess restrict(String device) {
        return (local, remote, incoming) -> {
            if (!incoming) throw denied();
            verifyPeer(local, remote, device);
        };
    }
}
