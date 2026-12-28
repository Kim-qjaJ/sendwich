package app.sendwich;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import static app.sendwich.Integration.*;
import static java.nio.charset.StandardCharsets.UTF_8;

final class MultiDesktopTest {
    private static final class Fixture implements AutoCloseable {
        final ShareServer server;
        final String addr, key;
        Fixture(Identity id, Path root, String name) throws Exception {
            Path dir = Files.createDirectories(root.resolve(name));
            Files.createDirectory(dir.resolve("inside"));
            Files.writeString(dir.resolve("inside/data.txt"), name);
            key = ShareServer.newKey(id.certificate());
            server = new ShareServer(id.tls(), new DiskStore(dir), name, true, key);
            addr = "127.0.0.1:" + server.bind(new InetSocketAddress("127.0.0.1", 0));
        }
        String connect(Browser browser, String offer) throws Exception {
            return browser.field(browser.api("connect", "address=" + addr + "&key=" + key + offer), "peerId");
        }
        public void close() { server.close(); }
    }

    private static String request(Browser b, String path, String body, String id, int code) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(b.url + "api/" + path))
            .header("X-Sendwich", b.token).header("X-Sendwich-Peer-Id", id);
        if (body != null) builder.POST(HttpRequest.BodyPublishers.ofString(body));
        var reply = b.client.send(builder.build(), HttpResponse.BodyHandlers.ofString(UTF_8));
        if (reply.statusCode() != code) throw new AssertionError(path + " status " + reply.statusCode());
        return reply.body();
    }

    private static int count(String status, String field) throws IOException {
        return ((List<?>)JsonReader.read(status).get(field)).size();
    }

    static void run(Path root) throws Exception {
        Identity identity = Identity.create();
        Path file = root.resolve("prefs/devices.json");
        Path local = Files.createDirectory(root.resolve("local"));
        try (var win = new Fixture(identity, root, "Windows");
             var mac = new Fixture(identity, root, "Mac mini")) {
            try (var app = new Control(local, () -> {}, DriveStore::local, null, new DeviceBook(file))) {
                var b = new Browser(app);
                var own = b.field(b.api("start", "readOnly=true&port=" + loopbackPort()), "key");
                String offer = "&duplex=true&shareKey=" + own;
                String w = win.connect(b, offer);
                b.api("list?path=inside", null);
                String ticket = b.field(b.api("ticket", "path=inside/data.txt"), "url").substring(1);
                String m = mac.connect(b, offer);
                String status = b.api("status", null);
                check(count(status, "sessions") == 2 && count(status, "savedDevices") == 2
                    && win.server.incoming() != null && mac.server.incoming() != null, "two simultaneous desktop links");
                check(new String(b.call(ticket, null, false, 200).body(), UTF_8).equals("Windows"),
                    "switching views preserves the original download target");
                String list = b.api("select", "peerId=");
                check(count(list, "sessions") == 2 && list.contains("\"connected\":false") &&
                    list.contains("\"path\":\"inside\""), "return to picker keeps both peers and last path");
                check(m.equals(JsonReader.read(b.api("select", "peerId=" + m)).get("peerId")), "select existing peer");
                check(request(b, "list?path=inside", null, w, 200).contains("Windows") &&
                    request(b, "list?path=inside", null, m, 200).contains("Mac mini"),
                    "separate tab headers keep identical paths isolated");
                String keep = b.field(request(b, "ticket", "path=inside/data.txt", m, 200), "url").substring(1);
                String drop = b.field(request(b, "ticket", "path=inside/data.txt", w, 200), "url").substring(1);
                String after = request(b, "disconnect", "", w, 200);
                check(count(after,"sessions") == 1 && count(after,"savedDevices") == 2 && m.equals(JsonReader.read(after).get("peerId")),
                    "disconnect one peer without forgetting either");
                b.call(drop, null, false, 400);
                check(new String(b.call(keep, null, false, 200).body(), UTF_8).equals("Mac mini"), "other ticket remains usable");
                request(b, "list", null, w, 400);
                await("separate return link still active", () -> win.server.incoming() == null && mac.server.incoming() != null);
                String w2 = win.connect(b, "");
                check(!w.equals(w2) && count(b.api("status", null), "savedDevices") == 2,
                    "reconnecting reuses bookmark but rotates session");
                b.call("api/forget", ("address=" + win.addr + "&peerId=" + w).getBytes(UTF_8), true, 400);
                b.call("api/select", ("peerId=" + w).getBytes(UTF_8), true, 400);
                check(!Files.readString(file).contains(own) && !Files.readString(file).contains(win.key)
                    && !Files.readString(file).contains(mac.key) && !Files.readString(file).contains("inside"),
                    "credentials and remote paths never persisted");
            }
            try (var app = new Control(null, () -> {}, DriveStore::local, null, new DeviceBook(file))) {
                Browser browser = new Browser(app);
                String state = browser.api("status", null);
                check(count(state, "savedDevices") == 2 && count(state, "sessions") == 0, "bookmarks survive app restart");
                browser.api("forget", "address=" + win.addr);
                check(!new DeviceBook(file).json().contains(win.addr) && new DeviceBook(file).json().contains(mac.addr),
                    "forget affects only chosen device across restarts");
            }
        }
        var network = DesktopTailAccess.parse(JsonReader.read("""
            {"BackendState":"Running","Self":{"ID":"self","UserID":1,"TailscaleIPs":["100.74.0.1"]},
             "Peer":{"a":{"ID":"phone","UserID":1,"InNetworkMap":true,"PublicKey":"A","TailscaleIPs":["100.74.0.2"]},
                     "b":{"ID":"other","UserID":1,"InNetworkMap":true,"PublicKey":"B","TailscaleIPs":["100.74.0.3"]},
                     "c":{"ID":"mini","UserID":1,"InNetworkMap":true,"PublicKey":"C","TailscaleIPs":["100.74.0.4"]}}}
            """));
        network.requireDevice("100.74.0.2", "phone,mini");
        network.requireDevice("100.74.0.4", "phone,mini");
        rejects("unselected same-owner device denied with two authorized", () -> network.requireDevice("100.74.0.3","phone,mini"));
        for (var ids : List.of("phone,phone","phone,","phone,,mini","phone,mini,other","phone;mini",",mini"))
            check(!Startup.validSelection(ids), "invalid share selection rejected " + ids);
        var seed = new DeviceBook(root.resolve("seed/devices.json"));
        seed.seed(network, "phone,mini");
        check(seed.json().contains("100.74.0.2") && seed.json().contains("100.74.0.4") &&
            !seed.json().contains("100.74.0.3"), "only enrolled devices seeded, no background connection");
    }
}
