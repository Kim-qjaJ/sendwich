package app.sendwich;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import java.util.zip.*;
import static java.nio.charset.StandardCharsets.UTF_8;

public class Integration {
    static int checks;
    static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
        checks++;
        System.out.println("OK " + reason);
    }

    interface Task { void run() throws Exception; }
    static void rejects(String name, Task task) throws Exception {
        try { task.run(); } catch (IOException e) { check(true, name + " (" + e.getMessage() + ")"); return; }
        throw new AssertionError("accepted " + name);
    }

    static byte[] data(int size) {
        byte[] bytes = new byte[size];
        new Random(9).nextBytes(bytes);
        return bytes;
    }

    static void core(Path dir) throws Exception {
        DiskStore store = new DiskStore(dir);
        Identity identity = Identity.create();
        String key = ShareServer.newKey(identity.certificate());
        byte[] bytes = data(12*1024*1024+37);
        int port;
        try (ShareServer server = new ShareServer(identity.tls(),store,"테스트 PC",false,key)) {
            port = server.start(0);
            String host = "127.0.0.1:" + port;
            Peer remote = new Peer("sendwich://" + host + "#" + key, "");
            check(remote.list("").device.equals("테스트 PC"), "link parser, TLS, root");
            String wrong = ShareServer.newKey(identity.certificate());
            rejects("wrong secret", () -> new Peer(host,wrong).list(""));
            byte[] pin = Wire.parse(key);
            pin[0] ^= 1;
            rejects("wrong certificate", () -> new Peer(host, Wire.encode(pin)).list(""));
            rejects("public IP", () -> new Peer("192.0.2.1", key).list(""));
            for (String path : List.of("../secret", "a/..", "a\\b", "c:stream", "CON.txt", "dir//b",
                "/tmp", "a/./b", ".sendwich-001", "Lpt1", "dir. ", "dir/\u202efdp.exe"))
                rejects("path " + path, () -> store.mkdir(path));
            remote.mkdir("내 자료");
            String path = "내 자료/수업 & 😀#2+.bin";
            remote.upload(path, new ByteArrayInputStream(bytes), bytes.length, null);
            Listing result = remote.list("내 자료");
            check(result.entries.size() == 1 && result.entries.get(0).size == bytes.length, "12 MiB + 37 bytes uploaded");
            ByteArrayOutputStream target = new ByteArrayOutputStream();
            remote.download(path, target, null);
            check(Arrays.equals(bytes, target.toByteArray()), "byte equality, Unicode and emoji");
            rejects("duplicate", () -> remote.upload(path, new ByteArrayInputStream(bytes), bytes.length,null));
            rejects("size mismatch", () -> remote.upload("short", new ByteArrayInputStream(bytes), bytes.length+1,null));
            remote.upload("empty", InputStream.nullInputStream(),0,null);
            check(Files.size(dir.resolve("empty")) == 0, "empty");
            remote.upload("unknown", new ByteArrayInputStream(bytes),-1,null);
            check(Arrays.equals(bytes, Files.readAllBytes(dir.resolve("unknown"))), "unknown-length upload");
            rejects("cancelled transfer", () -> remote.upload("cancelled", new ByteArrayInputStream(bytes),-1,
                (done,total) -> { if (done > 500000) throw new IOException("cancel"); }));
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Callable<Boolean> race = () -> {
                    try { remote.upload("race", new ByteArrayInputStream(bytes),bytes.length,null); return true; }
                    catch (IOException e) { return false; }
                };
                var jobs = pool.invokeAll(List.of(race,race));
                check(jobs.get(0).get() ^ jobs.get(1).get(), "concurrent duplicate, one winner");
            } finally { pool.shutdownNow(); }
            Thread.sleep(200);
            try (var files = Files.list(dir)) {
                check(files.noneMatch(f -> f.getFileName().toString().startsWith(Wire.PART)) &&
                    !Files.exists(dir.resolve("short")) && !Files.exists(dir.resolve("cancelled")), "partial cleanup");
            }
            Path outside = Files.createDirectory(dir.resolveSibling("outside"));
            Files.writeString(outside.resolve("secret.txt"),"elsewhere");
            Path link = dir.resolve("link");
            try {
                Files.createSymbolicLink(link, outside);
            } catch (IOException e) {
                if (File.separatorChar == '\\') {
                    Process child = new ProcessBuilder("cmd.exe","/d","/c","mklink","/J",link.toString(),outside.toString())
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                    if (child.waitFor() != 0) System.out.println("Skipped junction fixture");
                }
            }
            if (Files.exists(link)) {
                rejects("link read", () -> remote.download("link/secret.txt", target,null));
                rejects("link write", () -> remote.mkdir("link/new"));
                check(remote.list("").entries.stream().noneMatch(e -> e.name.equals("link")), "link hidden");
                DriveStore drives = new DriveStore(Map.of("C", dir));
                rejects("drive link read", () -> drives.open("C/link/secret.txt").close());
                rejects("drive link write", () -> drives.mkdir("C/link/new"));
                check(drives.list("C").stream().noneMatch(e -> e.name.equals("link")), "drive link hidden");
                Files.delete(link);
            }
        }
        String next = ShareServer.newKey(identity.certificate());
        try (ShareServer server = new ShareServer(identity.tls(),store,"phone",true,next)) {
            String host = "127.0.0.1:" + server.start(port);
            rejects("rotated key", () -> new Peer(host,key).list(""));
            Peer ro = new Peer(host,next);
            check(ro.list("").readOnly, "read only listing");
            rejects("read only mkdir", () -> ro.mkdir("newDir"));
            rejects("read only upload", () -> ro.upload("new", InputStream.nullInputStream(),0,null));
        }
    }

    static class Browser {
        final HttpClient client = HttpClient.newHttpClient();
        final String url, token;
        Browser(Control app) {
            String[] parts = app.url.split("#");
            url = parts[0]; token = parts[1];
        }
        HttpResponse<byte[]> call(String path, byte[] body, boolean auth, int code) throws Exception {
            var req = HttpRequest.newBuilder(URI.create(url+path));
            if (auth) req.header("X-Sendwich",token);
            if (body != null) req.POST(HttpRequest.BodyPublishers.ofByteArray(body));
            var res = client.send(req.build(),HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode()!=code) throw new AssertionError(path+" status="+res.statusCode()+" "+new String(res.body(), UTF_8));
            return res;
        }
        String api(String path, String body) throws Exception {
            return new String(call("api/"+path,body==null?null:body.getBytes(UTF_8),true,200).body(),UTF_8);
        }
        String field(String json, String k) {
            Matcher m = Pattern.compile("\""+k+"\":\"([^\"]*)\"").matcher(json);
            if (!m.find()) throw new AssertionError("missing "+k);
            return m.group(1);
        }
    }

    static void desktop(Path dir) throws Exception {
        try (Control host = new Control(dir,()->{}); Control client = new Control(null,()->{})) {
            Browser a = new Browser(host), b = new Browser(client);
            check(a.call("",null,false,200).body().length>0, "desktop UI");
            a.call("api/status",null,false,403);
            b.call("api/start",null,true,403);
            a.call("api/startup", "enabled=true".getBytes(UTF_8),false,403);
            a.call("api/startup", null,true,403);
            a.call("api/install", null,true,403);
            a.call("api/install", new byte[0],false,403);
            a.call("api/install", new byte[0],true,400);
            a.call("api/startup", "enabled=abc".getBytes(UTF_8),true,400);
            String initial = a.api("status", null);
            check(initial.contains("\"tailPeers\":[") && initial.contains("\"tailIp\":\"")
                && initial.contains("\"startupSupported\":false") && initial.contains("\"startupEnabled\":false"),
                "Tailscale discovery and startup control contract");
            check(true, "controller requires token and correct method");
            int port;
            try (ServerSocket s = new ServerSocket(0)) { port = s.getLocalPort(); }
            String state = a.api("start","port="+port+"&readOnly=false");
            String key = a.field(state,"key");
            b.call("api/connect", ("address=127.0.0.1:"+port).getBytes(UTF_8),true,400);
            check(b.api("status",null).contains("\"connected\":false"), "LAN never downgrades to keyless");
            String list = b.api("connect","address=127.0.0.1:"+port+"&key="+key);
            check(list.contains("\"entries\":[]"), "two independent apps connected");
            b.api("mkdir?path=sample","");
            byte[] bytes = data(3*1024*1024+1);
            String path = URLEncoder.encode("sample/파일 #1.txt", UTF_8);
            b.call("api/upload?path="+path,bytes,true,200);
            b.call("api/upload?path=empty",new byte[0],true,200);
            check(b.api("list?path=sample",null).contains("파일 #1.txt"), "folder, upload, list");
            String link = b.field(b.api("ticket?path="+path,""),"url").substring(1);
            byte[] actual = b.call(link,null,false,200).body();
            check(Arrays.equals(bytes,actual), "single file ticket bytes");
            b.call(link,null,false,400);
            check(true,"ticket only once");
            String empty = b.field(b.api("ticket","path=empty"),"url").substring(1);
            check(b.call(empty,null,false,200).body().length == 0, "zero-length download");
            String zip = b.field(b.api("ticket","path=sample&path=empty&zip=true"),"url").substring(1);
            try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(b.call(zip,null,false,200).body()))) {
                check(in.getNextEntry().isDirectory(), "zip directory");
                check(in.getNextEntry().getName().equals("sample/파일 #1.txt")
                    && Arrays.equals(in.readAllBytes(),bytes), "nested zip name, data and CRC");
                check(in.getNextEntry().getName().equals("empty") && in.read()==-1 && in.getNextEntry()==null, "zip multi-select");
            }
            a.api("stop","");
            b.call("api/list",null,true,400);
            check(true, "stop rejects new requests");
        }
    }

    /** Inject temporary roots so the tests never grant a session access to real volumes. */
    static void drives(Path dir) throws Exception {
        Path c = Files.createDirectory(dir.resolve("diskC"));
        Path d = Files.createDirectory(dir.resolve("diskD"));
        Files.writeString(c.resolve("fixture.txt"), "from C");
        Files.writeString(d.resolve("fixture.txt"), "from D");
        Files.writeString(c.resolve(".dotfile"), "dot contents");
        Files.writeString(c.resolve(Wire.PART + "unfinished"), "partial");
        if (File.separatorChar == '\\') {
            Path hidden = Files.writeString(c.resolve("hidden.txt"), "hidden");
            Files.setAttribute(hidden, "dos:hidden", true);
        }
        Map<String,Path> roots = Map.of("C", c, "D", d);
        DriveStore store = new DriveStore(roots);
        rejects("unknown drive", () -> store.list("X"));
        rejects("drive path traversal", () -> store.list("C/../diskD"));
        rejects("drive parent write", () -> store.mkdir("C/../diskD/escaped"));
        check(!Files.exists(d.resolve("escaped")), "drive mounts are isolated");
        try (Control host = new Control(null, () -> {}, () -> new DriveStore(roots));
             Control client = new Control(c, () -> {}, () -> new DriveStore(roots))) {
            Browser a = new Browser(host), b = new Browser(client);
            int port;
            try (ServerSocket s = new ServerSocket(0)) { port = s.getLocalPort(); }
            String start = "port=" + port + "&allDrives=true";
            String address = "address=127.0.0.1:" + port + "&key=";
            check(a.api("status", null).contains("\"allDrives\":false"), "whole storage starts disabled");
            String state = a.api("start", start);
            check(state.contains("\"allDrives\":true") && state.contains("\"readOnly\":true"),
                "whole storage without a chosen folder defaults to read only");
            String oldKey = a.field(state, "key");
            String list = b.api("connect", address + oldKey);
            check(list.contains("\"virtualRoot\":true") && list.contains("\"readOnly\":true")
                && list.contains("\"name\":\"C\"") && list.contains("\"name\":\"D\"")
                && !list.contains("fixture.txt"), "only drive labels at virtual root");
            String inside = b.api("list?path=C", null);
            check(inside.contains("\"virtualRoot\":false") && inside.contains(".dotfile")
                && !inside.contains(Wire.PART), "drive exposes dotfiles and hides incomplete transfers");
            if (File.separatorChar == '\\')
                check(inside.contains("hidden.txt"), "Windows hidden attribute in whole mode");
            for (String path : List.of("C/fixture.txt", "D/fixture.txt", "C/.dotfile")) {
                String url = b.field(b.api("ticket?path=" + path, ""), "url").substring(1);
                String contents = new String(b.call(url, null, false, 200).body(), UTF_8);
                check(contents.equals(path.endsWith(".dotfile") ? "dot contents" : "from " + path.charAt(0)),
                    "drive download " + path);
            }
            String zip = b.field(b.api("ticket?path=C&zip=true", ""), "url").substring(1);
            b.call(zip, null, false, 400);
            check(true, "whole volume ZIP rejected");
            b.call("api/mkdir?path=C/test", new byte[0], true, 400);
            b.call("api/upload?path=D/test", data(7), true, 400);
            check(!Files.exists(c.resolve("test")) && !Files.exists(d.resolve("test")), "read only on every drive");
            a.api("stop", "");
            b.call("api/list", null, true, 400);
            String next = a.field(a.api("start", start + "&readOnly=false"), "key");
            b.call("api/connect", (address + oldKey).getBytes(UTF_8), true, 400);
            check(!next.equals(oldKey) && b.api("connect", address + next).contains("\"readOnly\":false"),
                "drive session key rotates when enabling uploads");
            b.call("api/mkdir?path=E", new byte[0], true, 400);
            b.call("api/upload?path=C", data(7), true, 400);
            b.call("api/upload?path=X/test", data(7), true, 400);
            check(true, "cannot write at virtual root or to an unknown drive");
            b.api("mkdir?path=D/Inbox", "");
            byte[] bytes = data(65539);
            b.call("api/upload?path=D/Inbox/new.bin", bytes, true, 200);
            b.call("api/upload?path=D/Inbox/new.bin", data(1), true, 400);
            check(Arrays.equals(Files.readAllBytes(d.resolve("Inbox/new.bin")), bytes)
                && !Files.exists(c.resolve("Inbox")), "write to selected drive only, no overwrite");
            a.api("stop", "");
            b.api("disconnect", "");
            b.api("start", start + "&readOnly=false");
            b.api("stop", "");
            String normal = b.api("start", "port=" + port + "&allDrives=false");
            String folder = a.api("connect", address + b.field(normal, "key"));
            check(normal.contains("\"allDrives\":false") && folder.contains("\"virtualRoot\":false")
                && folder.contains("fixture.txt") && !folder.contains(".dotfile") && !folder.contains("hidden.txt"),
                "returning to selected folder restores hidden-file filtering");
            a.call("api/list?path=D", null, true, 400);
            b.api("stop", "");
        }
    }

    interface Condition { boolean ready() throws Exception; }
    static void await(String reason, Condition condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.ready()) {
            if (System.nanoTime() >= deadline) throw new AssertionError("Timed out: " + reason);
            Thread.sleep(25);
        }
        check(true, reason);
    }

    static int loopbackPort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return s.getLocalPort();
        }
    }

    static byte[] read(Peer peer, String path) throws IOException {
        var sink = new ByteArrayOutputStream();
        peer.download(path, sink, null);
        return sink.toByteArray();
    }

    /** A enters B's key once. B has no key or callback address for A. */
    static void duplex(Path dir) throws Exception {
        Path aDir = Files.createDirectory(dir.resolve("a")), bDir = Files.createDirectory(dir.resolve("b"));
        byte[] fromA = data(1024*1024+17), fromB = data(1024*1024+53);
        Files.write(aDir.resolve("한글.bin"), fromA);
        Files.write(bDir.resolve("second.bin"), fromB);
        Identity ai = Identity.create(), bi = Identity.create(), ci = Identity.create();
        String ak = ShareServer.newKey(ai.certificate()), bk = ShareServer.newKey(bi.certificate());
        var loop = new InetSocketAddress("127.0.0.1", 0);
        try (var a = new ShareServer(ai.tls(), new DiskStore(aDir), "A", false, ak);
             var b = new ShareServer(bi.tls(), new DiskStore(bDir), "B", true, bk);
             var other = new ShareServer(ci.tls(), new DiskStore(aDir), "C", true, ShareServer.newKey(ci.certificate()))) {
            String aHost = "127.0.0.1:" + a.bind(loop), bHost = "127.0.0.1:" + b.bind(loop);
            other.bind(loop);
            var opened = new CountDownLatch(1);
            b.setOnLinkChanged(() -> { if (b.incoming() != null) opened.countDown(); });
            Peer direct = new Peer(bHost, bk), self = new Peer(aHost, ak);
            check(!direct.isReverse() && direct.list("").readOnly && b.incoming() == null,
                "regular browsing alone never grants return access");
            self.list("");
            rejects("self-link with own key", () -> a.link(self));
            a.link(direct);
            check(opened.await(8, TimeUnit.SECONDS) && a.linkedTo(direct), "receiver notified of one-sided login");
            Peer back = b.incoming();
            check(back != null && back.isReverse() && !ak.equals(back.key), "reverse peer without initiator's key");
            Listing root = back.list("");
            check(root.device.equals("A") && !root.readOnly && root.entries.get(0).name.equals("한글.bin"),
                "reverse browsing has its own scope and permissions");
            rejects("read-only direct write", () -> direct.mkdir("blocked"));
            back.mkdir("받은 파일");
            back.upload("받은 파일/empty", InputStream.nullInputStream(), 0, null);
            rejects("duplicate reverse upload", () -> back.upload("받은 파일/empty", InputStream.nullInputStream(), 0, null));
            rejects("missing reverse file", () -> read(back, "absent"));
            check(back.list("받은 파일").entries.size() == 1 && read(back, "받은 파일/empty").length == 0,
                "reverse connection reusable after rejected requests");
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<byte[]> forward = pool.submit(() -> read(direct, "second.bin"));
                Future<byte[]> reverse = pool.submit(() -> read(back, "한글.bin"));
                check(Arrays.equals(fromA, reverse.get(20, TimeUnit.SECONDS)) &&
                    Arrays.equals(fromB, forward.get(20, TimeUnit.SECONDS)), "simultaneous direct and reverse file transfers");
            } finally { pool.shutdownNow(); }
            back.upload("받은 파일/new.bin", new ByteArrayInputStream(fromB), -1, null);
            check(Arrays.equals(Files.readAllBytes(aDir.resolve("받은 파일/new.bin")), fromB),
                "reverse unknown-length upload preserves bytes");
            Peer second = new Peer(bHost, bk);
            second.list("");
            rejects("same initiator cannot offer the same endpoint twice", () -> a.link(second));
            check(b.incoming() == back && !a.linkedTo(second), "duplicate link preserves original session");
            a.unlink();
            await("initiator revocation reaches receiver", () -> b.incoming() == null && !a.linkedTo(direct));
            check(direct.list("").device.equals("B"), "unlink keeps independently authorized direct access");
            a.link(direct);
            await("a new reverse session is created", () -> b.incoming() != null && b.incoming() != back);
            rejects("previous reverse peer cannot use new session", () -> back.list(""));
            b.unlink();
            await("receiver revocation reaches initiator", () -> b.incoming() == null && !a.linkedTo(direct));
            b.link(self);
            await("roles can switch after unlink", () -> a.incoming() != null && b.linkedTo(self));
            Peer readOnly = a.incoming();
            check(readOnly.list("").readOnly, "reverse read-only permission advertised");
            rejects("reverse read-only mkdir", () -> readOnly.mkdir("blocked"));
            rejects("reverse read-only upload", () -> readOnly.upload("blocked", InputStream.nullInputStream(), 0, null));
            b.close();
            await("stopping the initiating share removes reverse access", () -> a.incoming() == null);
            rejects("stopped share invalidates old reverse peer", () -> readOnly.list(""));
            other.link(self);
            await("receiver accepts a fresh authorized link", () -> a.incoming() != null && other.linkedTo(self));
            a.close();
            await("stopping receiving share tears down link", () -> !other.linkedTo(self));
        }
    }

    static void desktopDuplex(Path dir) throws Exception {
        Path aDir = Files.createDirectory(dir.resolve("a")), bDir = Files.createDirectory(dir.resolve("b"));
        Files.writeString(aDir.resolve("A.txt"), "generated A");
        Files.writeString(bDir.resolve("B.txt"), "generated B");
        try (Control one = new Control(aDir, () -> {}); Control two = new Control(bDir, () -> {})) {
            Browser a = new Browser(one), b = new Browser(two);
            int port = loopbackPort();
            String bk = b.field(b.api("start", "port=" + port + "&readOnly=false"), "key");
            String connect = "address=127.0.0.1:" + port + "&key=" + bk;
            check(a.api("connect", connect).contains("B.txt") && b.api("status",null).contains("\"connected\":false"),
                "one-way desktop login does not silently share local files");
            String ak = a.field(a.api("start", "port=" + loopbackPort() + "&readOnly=true"), "key");
            a.call("api/duplex", ("shareKey=" + bk).getBytes(UTF_8), true, 400);
            check(b.api("status", null).contains("\"duplex\":\"off\""), "stale share key cannot enable reverse access");
            check(a.api("duplex", "shareKey=" + ak).contains("\"duplex\":\"outgoing\""),
                "upgrade existing desktop connection without repeating login");
            await("incoming desktop peer is visible", () -> b.api("status",null).contains("\"duplex\":\"incoming\""));
            String list = b.api("list",null);
            check(list.contains("A.txt") && list.contains("\"readOnly\":true") && !list.contains(ak),
                "receiver can already browse without learning initiator's key");
            String link = b.field(b.api("ticket?path=A.txt",""),"url").substring(1);
            check(new String(b.call(link, null, false, 200).body(), UTF_8).equals("generated A"),
                "reverse browser download works through ticket");
            String stale = b.field(b.api("ticket?path=A.txt",""),"url").substring(1);
            b.call("api/mkdir?path=blocked", new byte[0], true, 400);
            b.api("disconnect","");
            await("receiver disconnects reverse access", () -> a.api("status",null).contains("\"duplex\":\"off\""));
            b.call("api/list", null, true, 400);
            a.api("disconnect","");
            check(a.api("connect", connect + "&duplex=false").contains("B.txt") &&
                b.api("status",null).contains("\"connected\":false"), "duplex opt-out even with both shares running");
            a.api("disconnect","");
            String direct = a.api("connect", connect + "&duplex=true&shareKey=" + ak);
            check(direct.contains("\"duplex\":\"outgoing\"") && direct.contains("B.txt"), "desktop one-step duplex login");
            await("receiver available on fresh pairing", () -> b.api("status",null).contains("\"duplex\":\"incoming\""));
            b.call(stale, null, false, 400);
            check(true, "downloads issued for a previous pair expire on disconnect");
            a.api("disconnect","");
            await("direct disconnect clears remote desktop state", () -> b.api("status",null).contains("\"connected\":false"));
            b.call("api/list", null, true, 400);
        }
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "test-");
        try {
            WinTests.run();
            WinStartupTest.run();
            MacStartupTest.run();
            TailTests.run();
            AutoDriveTests.run(Files.createDirectory(base.resolve("auto-drives")));
            core(Files.createDirectory(base.resolve("core")));
            desktop(Files.createDirectory(base.resolve("desktop")));
            drives(Files.createDirectory(base.resolve("drives")));
            duplex(Files.createDirectory(base.resolve("duplex")));
            MultiDuplexTest.run(Files.createDirectory(base.resolve("multi-duplex")));
            MultiDesktopTest.run(Files.createDirectory(base.resolve("multi-desktop")));
            NearbyTest.run(Files.createDirectory(base.resolve("nearby")));
            PhoneLinkTest.run(Files.createDirectory(base.resolve("phone-link")));
            desktopDuplex(Files.createDirectory(base.resolve("desktop-duplex")));
            System.out.println("PASS " + checks);
        } finally {
            try (var paths = Files.walk(base)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
