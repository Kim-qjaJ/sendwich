package app.sendwich;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static java.nio.charset.StandardCharsets.UTF_8;
import static app.sendwich.Json.text;

/** Local, capability-protected browser control plane. The LAN port only speaks Wire over TLS. */
final class Control implements Closeable {
    private final String token = Identity.random();
    private final String device;
    private final String authority;
    final String url;
    private final HttpServer web;
    private final ExecutorService tasks = Executors.newFixedThreadPool(16);
    private final Downloads downloads = new Downloads();
    private final DesktopTailAccess tail = new DesktopTailAccess();
    private final Runnable quit;
    interface DriveFactory { Store open() throws IOException; }
    interface DriveNetwork {
        InetAddress address(String device) throws IOException;
        boolean attached(InetAddress local);
        TailAccess restrict(String device);
    }
    private final DriveFactory drives;
    private final DriveNetwork driveNetwork;
    private static final int LOGIN_PORT = 47821;
    private final ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor(
        r -> ShareServer.daemon("Sendwich Tailscale availability", r));
    private ScheduledFuture<?> watch;
    private String automaticDevice = "", autoMessage = "";
    private InetAddress automaticAddress;
    private int automaticPort;
    private boolean closed;
    private volatile Runnable onChange = () -> {};
    private boolean allDrives;
    private final AtomicBoolean picking = new AtomicBoolean();
    private DiskStore folder;
    private Identity identity;
    private ShareServer server;
    private String key = "";
    private int port = 47821;
    private boolean readOnly;
    private final DeviceBook devices;
    private static final class View {
        final Peer peer;
        String name, path = "";
        boolean readOnly = true;
        View(Peer peer) { this.peer = peer; name = peer.address; }
        void update(String location, Listing listing) {
            path = location;
            name = listing.device;
            readOnly = listing.readOnly;
        }
    }
    private final Map<String,View> views = new LinkedHashMap<>();
    // null allows the first incoming session to open. Empty means the user chose the device picker.
    private String selected;

    Control(Path initial, Runnable quit) throws IOException {
        this(initial, quit, DriveStore::local);
    }

    Control(Path initial, Runnable quit, DriveFactory drives) throws IOException {
        this(initial, quit, drives, null);
    }

    Control(Path initial, Runnable quit, DriveFactory drives, DriveNetwork network) throws IOException {
        this(initial, quit, drives, network, new DeviceBook(null));
    }

    Control(Path initial, Runnable quit, DriveFactory drives, DriveNetwork network, DeviceBook devices) throws IOException {
        this.quit = quit;
        this.devices = devices;
        this.drives = drives;
        driveNetwork = network == null ? tail : network;
        device = computerName();
        if (initial != null) folder = new DiskStore(initial);
        web = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
        authority = "127.0.0.1:" + web.getAddress().getPort();
        url = "http://" + authority + "/#" + token;
        web.setExecutor(tasks);
        web.createContext("/", this::handle);
        web.start();
    }

    private static String computerName() {
        String name = System.getenv("COMPUTERNAME");
        if (name != null && !name.isBlank()) return name;
        try { return InetAddress.getLocalHost().getHostName(); }
        catch (UnknownHostException e) { return System.getProperty("os.name"); }
    }

    private void reconcile() {
        List<Peer> incoming = server == null ? List.of() : server.incomingPeers();
        for (View v : List.copyOf(views.values())) {
            if (v.peer.isReverse() && !incoming.contains(v.peer)) removeView(v.peer);
        }
        for (Peer peer : incoming) views.computeIfAbsent(peer.id, ignored -> new View(peer));
        if (selected == null && !incoming.isEmpty()) selected = incoming.get(0).id;
    }

    private void removeView(Peer p) {
        views.remove(p.id);
        downloads.clear(p);
        if (p.id.equals(selected)) selected = views.isEmpty() ? null : "";
    }

    private synchronized boolean alive(Peer p) {
        return !closed && views.containsKey(p.id) && (!p.isReverse() || server != null && server.isIncoming(p));
    }

    private String sessions() {
        StringJoiner list = new StringJoiner(",", "[", "]");
        for (View v : views.values()) {
            Peer p = v.peer;
            list.add("{\"peerId\":" + text(p.id) + ",\"name\":" + text(v.name) + ",\"address\":" + text(p.address)
                + ",\"duplex\":" + text(duplex(p)) + ",\"path\":" + text(v.path)
                + ",\"readOnly\":" + v.readOnly + ",\"keyless\":" + p.isKeyless() + "}");
        }
        return list.toString();
    }

    private synchronized String duplex(Peer peer) {
        if (peer == null || server == null) return "off";
        if (server.isIncoming(peer)) return "incoming";
        return server.linkedTo(peer) ? "outgoing" : "off";
    }

    private synchronized String status() {
        DesktopTailAccess.State network = tail.status();
        devices.seed(network, automaticDevice);
        reconcile();
        Peer remote = views.containsKey(selected) ? views.get(selected).peer : null;
        return "{\"device\":" + text(device) + ",\"folder\":" + text(folder == null ? "" : folder.root.toString())
            + ",\"allDrives\":" + allDrives + ",\"sharing\":" + (server != null) + ",\"readOnly\":" + readOnly + ",\"port\":" + port
            + ",\"addresses\":" + Json.addresses() + ",\"key\":" + text(key)
            + ",\"tailIp\":" + text(network.ip()) + ",\"tailPeers\":" + network.peersJson()
            + ",\"sessions\":" + sessions() + ",\"savedDevices\":" + devices.json()
            + ",\"startupSupported\":" + Startup.supported() + ",\"startupEnabled\":" + Startup.enabled()
            + ",\"startupDevice\":" + text(Startup.device()) + ",\"startupPlatform\":" + text(Startup.platform())
            + ",\"macInstallable\":" + MacInstall.available()
            + ",\"automatic\":" + (automaticAddress != null) + ",\"autoPending\":" + pending()
            + ",\"autoMessage\":" + text(autoMessage)
            + ",\"duplex\":" + text(duplex(remote)) + ",\"peerId\":" + text(remote == null ? "" : remote.id)
            + ",\"connected\":" + (remote != null) + ",\"address\":" + text(remote == null ? "" : remote.address) + "}";
    }

    private String choose() throws IOException {
        if (!picking.compareAndSet(false, true)) throw new IOException("폴더 선택 창이 이미 열려 있습니다.");
        try {
            Path previous;
            synchronized (this) {
                if (server != null || pending()) throw new IOException("공유 또는 자동 공유 대기를 먼저 중지하세요.");
                previous = folder == null ? null : folder.root;
            }
            Path selected = DesktopApp.pick(previous);
            synchronized (this) {
                if (server == null && !pending() && selected != null) {
                    folder = new DiskStore(selected);
                    allDrives = false;
                }
                return status();
            }
        } finally { picking.set(false); }
    }

    private synchronized String start(int requested, boolean ro, boolean whole) throws IOException {
        if (pending()) throw new IOException("자동 공유 대기를 먼저 취소하세요.");
        if (server != null) throw new IOException("이미 공유 중입니다.");
        if (picking.get()) throw new IOException("폴더 선택 창을 먼저 닫으세요.");
        if (!whole && folder == null) throw new IOException("먼저 폴더를 선택하세요.");
        if (requested < 1 || requested > 65535) throw new IOException("포트는 1에서 65535 사이의 숫자여야 합니다.");
        Store store = whole ? drives.open() : folder;
        if (identity == null) identity = Identity.create();
        String newKey = ShareServer.newKey(identity.certificate());
        ShareServer sharing = new ShareServer(identity.tls(), store, device, ro, newKey);
        sharing.setTailAccess(tail);
        port = sharing.start(requested);
        readOnly = ro;
        allDrives = whole;
        key = newKey;
        server = sharing;
        onChange.run();
        return status();
    }

    private boolean pending() { return !automaticDevice.isEmpty() && server == null; }
    synchronized boolean sharingOrPending() { return server != null || pending(); }
    synchronized String trayStatus() {
        if (pending()) return "센드위치 · 자동 공유 대기 중";
        if (automaticAddress != null) return "센드위치 · 전체 드라이브 자동 공유 중 (읽기 전용)";
        return server == null ? "센드위치 · 공유 꺼짐" : "센드위치 · 공유 중";
    }
    void onChange(Runnable action) { onChange = action; action.run(); }

    private void checkAutomatic(String device) throws IOException {
        if (closed || !Startup.validSelection(device)) throw new IOException("자동 공유 기기를 확인하세요.");
        if (picking.get() || (server != null && automaticDevice.isEmpty()))
            throw new IOException("폴더 선택이나 기존 공유를 먼저 종료하세요.");
    }

    synchronized void configureStartup(boolean enabled, String device) throws IOException {
        if (!enabled && !device.isEmpty()) throw new IOException("자동 실행 설정을 확인하세요.");
        if (!device.isEmpty()) {
            checkAutomatic(device);
            tail.validateSelection(device);
        }
        Startup.setEnabled(enabled, device);
        if (device.isEmpty()) {
            if (!automaticDevice.isEmpty()) stop();
        } else beginAutomatic(device, LOGIN_PORT);
    }

    synchronized void beginAutomatic(String device, int requested) throws IOException {
        checkAutomatic(device);
        if (requested < 0 || requested > 65535) throw new IOException("자동 공유 포트를 확인하세요.");
        if (!device.equals(automaticDevice) || requested != automaticPort) {
            if (!automaticDevice.isEmpty()) stop();
            automaticDevice = device;
            automaticPort = requested;
            port = requested;
            allDrives = readOnly = true;
        }
        refreshAutomatic();
        if (watch == null) watch = monitor.scheduleWithFixedDelay(this::refreshAutomatic, 8, 8, TimeUnit.SECONDS);
    }

    // A late VPN, a temporarily busy port, or an adapter replacement must never
    // trigger the regular LAN listener. Stop clears the intent before tearing down.
    synchronized void refreshAutomatic() {
        if (closed || automaticDevice.isEmpty()) return;
        try {
            if (server != null && server.listening() && driveNetwork.attached(automaticAddress)) return;
            if (server != null) closeShare();
            InetAddress local = driveNetwork.address(automaticDevice);
            if (local == null) throw new IOException("Tailscale을 기다리고 있습니다.");
            Store store = drives.open();
            if (identity == null) identity = Identity.create();
            ShareServer next = ShareServer.automatic(identity.tls(), store, device, driveNetwork.restrict(automaticDevice));
            try {
                port = next.bind(new InetSocketAddress(local, automaticPort));
            } catch (IOException | RuntimeException failure) {
                next.close();
                throw failure;
            }
            server = next;
            automaticAddress = local;
            autoMessage = "지정한 Tailscale 기기 " + automaticDevice.split(",").length + "대에 전체 드라이브를 읽기 전용으로 공유 중입니다.";
        } catch (IOException | RuntimeException e) {
            if (server != null) closeShare();
            autoMessage = (e.getClass() == IOException.class && e.getMessage() != null
                ? e.getMessage() : "자동 공유를 시작할 수 없습니다.") + " 잠시 후 자동으로 다시 시도합니다.";
        }
        onChange.run();
    }

    synchronized void stop() {
        automaticDevice = autoMessage = "";
        if (watch != null) watch.cancel(false);
        watch = null;
        closeShare();
        onChange.run();
    }

    private void closeShare() {
        if (server != null) server.close();
        server = null;
        automaticAddress = null;
        for (View v : List.copyOf(views.values())) {
            if (v.peer.isReverse() || (!key.isEmpty() && v.peer.key.equals(key))) removeView(v.peer);
        }
        key = "";
    }

    private void disconnect(Peer p) {
        if (server != null) server.unlink(p);
        removeView(p);
    }

    private synchronized Peer remote(HttpExchange x) throws IOException {
        reconcile();
        String expected = x.getRequestHeaders().getFirst("X-Sendwich-Peer");
        String id = x.getRequestHeaders().getFirst("X-Sendwich-Peer-Id");
        View view = views.get(id == null ? selected : id);
        if (view == null || (expected != null && !expected.equals(view.peer.address)))
            throw new IOException("이 기기의 연결이 끊겼습니다. 기기 목록에서 다시 연결하세요.");
        return view.peer;
    }

    private void offer(Peer p, String localKey) throws IOException {
        ShareServer active;
        synchronized (this) {
            if (server == null) throw new IOException("내 공유를 먼저 시작하세요.");
            if (automaticAddress != null) throw new IOException("자동 공유는 지정한 기기에서 연결을 시작하세요.");
            if (!key.equals(localKey)) throw new IOException("공유 설정이 바뀌었습니다. 새로고침 후 다시 시도하세요.");
            if (!alive(p) || p.isReverse()) throw new IOException("상대 기기와의 연결이 변경됐습니다.");
            active = server;
        }
        active.link(p);
        synchronized (this) {
            if (server != active || !alive(p)) {
                if (active.linkedTo(p)) active.unlink(p);
                throw new IOException("연결이 변경됐습니다. 다시 시도하세요.");
            }
        }
    }

    private static void reply(HttpExchange x, int status, String data) throws IOException {
        byte[] bytes = data.getBytes(UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        x.sendResponseHeaders(status, bytes.length);
        x.getResponseBody().write(bytes);
    }

    private static void params(Map<String,List<String>> params, String query) {
        if (query == null || query.isEmpty()) return;
        for (String item : query.split("&")) {
            String[] kv = item.split("=", 2);
            if (kv.length == 2) params.computeIfAbsent(URLDecoder.decode(kv[0], UTF_8),
                k -> new ArrayList<>()).add(URLDecoder.decode(kv[1], UTF_8));
        }
    }

    private static String param(Map<String,List<String>> params, String name, String fallback) {
        List<String> values = params.get(name);
        return values == null ? fallback : values.get(0);
    }

    private String api(HttpExchange x, String route) throws IOException {
        Map<String,List<String>> params = new HashMap<>();
        params(params, x.getRequestURI().getRawQuery());
        if (!route.equals("/api/upload") && x.getRequestMethod().equals("POST")) {
            byte[] bytes = x.getRequestBody().readNBytes(2_000_001);
            if (bytes.length > 2_000_000) throw new IOException("한 번에 선택한 항목이 너무 많습니다.");
            params(params, new String(bytes, UTF_8));
        }
        String path = param(params, "path", "");
        switch (route) {
            case "/api/status":
                if ("true".equals(param(params, "refresh", ""))) tail.invalidate();
                return status();
            case "/api/install": {
                MacInstall.install();
                return status();
            }
            case "/api/startup": {
                String enabled = param(params, "enabled", "");
                if (!enabled.equals("true") && !enabled.equals("false")) throw new IOException("자동 실행 설정을 확인하세요.");
                configureStartup(Boolean.parseBoolean(enabled), param(params, "device", ""));
                return status();
            }
            case "/api/choose": return choose();
            case "/api/start": {
                boolean whole = "true".equals(param(params, "allDrives", "false"));
                boolean ro = !"false".equals(param(params, "readOnly", whole ? "true" : "false"));
                return start(Integer.parseInt(param(params, "port", "47821")), ro, whole);
            }
            case "/api/stop": stop(); return status();
            case "/api/select": {
                synchronized (this) {
                    reconcile();
                    String id = param(params, "peerId", "");
                    if (!id.isEmpty() && !views.containsKey(id))
                        throw new IOException("이미 종료된 연결입니다. 기기 목록에서 다시 연결하세요.");
                    selected = id;
                    return status();
                }
            }
            case "/api/forget": {
                synchronized (this) {
                    String address = param(params, "address", "");
                    String id = param(params, "peerId", "");
                    if (address.isBlank()) throw new IOException("삭제할 기기를 선택하세요.");
                    View v = direct(address);
                    if (!id.isEmpty() && (v == null || !v.peer.id.equals(id)))
                        throw new IOException("기기 연결이 바뀌었습니다. 다시 확인하세요.");
                    devices.forget(address);
                    if (v != null) disconnect(v.peer);
                    return status();
                }
            }
            case "/api/disconnect": {
                synchronized (this) {
                    disconnect(remote(x));
                    return status();
                }
            }
            case "/api/connect": {
                Peer p = new Peer(param(params, "address", ""), param(params, "key", ""), tail);
                Listing first = p.list("");
                String warning = "";
                synchronized (this) {
                    if (closed) throw new IOException("센드위치가 종료되었습니다.");
                    // Only a successful fresh login to this exact endpoint replaces that endpoint.
                    View old = direct(p.address);
                    if (old != null) disconnect(old.peer);
                    View view = new View(p);
                    view.update("", first);
                    views.put(p.id, view);
                    selected = p.id;
                    if (key.isEmpty() || !key.equals(p.key)) {
                        try { devices.remember(p, first.device); }
                        catch (IOException | SecurityException e) {
                            warning = "연결했지만 이 컴퓨터에 기기 목록을 저장할 수 없습니다.";
                        }
                    }
                }
                if ("true".equals(param(params, "duplex", "false"))) {
                    try { offer(p, param(params, "shareKey", "")); }
                    catch (IOException e) {
                        warning += " 단방향으로 연결했습니다. " + (e.getMessage() == null ? "양쪽 앱 버전을 확인하세요." : e.getMessage());
                    }
                }
                if (!alive(p)) throw new IOException("연결이 변경됐습니다. 새로고침하세요.");
                return Json.listing(p, "", first, duplex(p), warning.strip());
            }
            case "/api/duplex": {
                offer(remote(x), param(params, "shareKey", ""));
                return status();
            }
            case "/api/list": {
                Peer p = remote(x);
                Listing result = p.list(path);
                synchronized (this) {
                    if (!alive(p)) throw new IOException("연결이 변경됐습니다. 새로고침하세요.");
                    views.get(p.id).update(path, result);
                }
                return Json.listing(p, path, result, duplex(p), "");
            }
            case "/api/mkdir": remote(x).mkdir(path); return "{}";
            case "/api/upload": {
                String length = x.getRequestHeaders().getFirst("Content-Length");
                remote(x).upload(path, x.getRequestBody(), length == null ? -1 : Long.parseLong(length), null);
                return "{}";
            }
            case "/api/ticket": return downloads.create(remote(x), params.getOrDefault("path", List.of()),
                    Boolean.parseBoolean(param(params, "zip", "false")));
            case "/api/quit": return "{}";
            default: throw new IOException("지원하지 않는 요청입니다.");
        }
    }

    private void handle(HttpExchange x) throws IOException {
        boolean exit = false;
        try {
            Headers res = x.getResponseHeaders();
            res.set("Cache-Control", "no-store");
            res.set("X-Content-Type-Options", "nosniff");
            res.set("Referrer-Policy", "no-referrer");
            res.set("X-Frame-Options", "DENY");
            res.set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
                + "img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
            String origin = x.getRequestHeaders().getFirst("Origin");
            if (!authority.equals(x.getRequestHeaders().getFirst("Host")) ||
                (origin != null && !origin.equals("http://" + authority))) {
                reply(x, 403, "{}");
                return;
            }
            String route = x.getRequestURI().getPath();
            String method = x.getRequestMethod();
            if (method.equals("GET") && (route.equals("/") || route.equals("/styles.css") || route.equals("/app.js"))) {
                String asset = route.equals("/") ? "/index.html" : route;
                String mime = route.equals("/") ? "text/html" : route.endsWith(".js") ? "text/javascript" : "text/css";
                try (InputStream in = getClass().getResourceAsStream("/web" + asset)) {
                    if (in == null) throw new IOException("화면 리소스를 찾지 못했습니다.");
                    byte[] data = in.readAllBytes();
                    res.set("Content-Type", mime + "; charset=utf-8");
                    x.sendResponseHeaders(200, data.length);
                    x.getResponseBody().write(data);
                }
            } else if (method.equals("GET") && route.startsWith("/get/")) {
                downloads.send(x, route.substring(5), this::alive);
            } else if (route.startsWith("/api/")) {
                boolean get = route.equals("/api/status") || route.equals("/api/list");
                if (!method.equals(get ? "GET" : "POST") || !token.equals(x.getRequestHeaders().getFirst("X-Sendwich"))) {
                    reply(x, 403, "{\"error\":\"앱에서 화면을 다시 열어 주세요.\"}");
                    return;
                }
                reply(x, 200, api(x, route));
                exit = route.equals("/api/quit");
            } else reply(x, 404, "{}");
        } catch (IOException | RuntimeException e) {
            if (x.getResponseCode() == -1) {
                String message = e.getClass() == IOException.class ? e.getMessage() : null;
                if (message == null || message.isBlank()) message = "요청을 처리하지 못했습니다. 연결 상태와 폴더 권한을 확인하세요.";
                reply(x, 400, "{\"error\":" + text(message) + "}");
            }
        } finally {
            x.close();
            if (exit) new Thread(quit, "Sendwich quit").start();
        }
    }

    private View direct(String address) {
        for (View v : views.values())
            if (!v.peer.isReverse() && v.peer.address.equalsIgnoreCase(address)) return v;
        return null;
    }

    @Override public void close() {
        synchronized (this) { closed = true; }
        stop();
        monitor.shutdownNow();
        synchronized (this) { views.clear(); downloads.clear(); }
        web.stop(0);
        tasks.shutdownNow();
    }
}
