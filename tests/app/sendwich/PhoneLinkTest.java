package app.sendwich;

import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

/** Two distinct TLS phones on loopback; storage and credentials exist only in a temporary directory. */
public final class PhoneLinkTest {
    private static final int WAIT = 10;
    private static void check(boolean valid, String label) {
        if (!valid) throw new AssertionError(label);
    }

    private static final class Phone implements PhoneLink.Trust {
        final KeyManager[] keys;
        final X509Certificate cert;
        final String id;
        volatile boolean enrolling;
        final Map<String,String> friends = new ConcurrentHashMap<>();
        final AtomicInteger reads = new AtomicInteger(), exchanges = new AtomicInteger();
        volatile String ownTail = "", learned, seen;

        Phone(Path root) throws Exception {
            Path path = Files.createTempDirectory(root, "identity-");
            Path store = path.resolve("test.p12");
            String pass = Identity.random();
            try {
                String keytool = File.separatorChar == '\\' ? "keytool.exe" : "keytool";
                ProcessBuilder cmd = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", keytool).toString(),
                        "-genkeypair", "-alias", "phone", "-keyalg", "EC", "-groupname", "secp256r1",
                        "-dname", "CN=Sendwich", "-validity", "30", "-storetype", "PKCS12",
                        "-keystore", store.toString(), "-storepass:env", "SENDWICH_TEST_PASS", "-noprompt");
                cmd.environment().put("SENDWICH_TEST_PASS", pass);
                Process proc = cmd.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                try {
                    check(proc.waitFor(30, TimeUnit.SECONDS) && proc.exitValue() == 0, "test certificate");
                } finally { proc.destroy(); }
                KeyStore ks = KeyStore.getInstance("PKCS12");
                try (InputStream in = Files.newInputStream(store)) { ks.load(in, pass.toCharArray()); }
                KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                managers.init(ks, pass.toCharArray());
                keys = managers.getKeyManagers();
                cert = (X509Certificate)ks.getCertificate("phone");
                id = PhoneLink.fingerprint(cert);
            } finally {
                Files.deleteIfExists(store);
                Files.delete(path);
            }
        }
        @Override public boolean enrolling() { return enrolling; }
        @Override public boolean trusted(String id) { return friends.containsKey(id); }
        @Override public boolean remember(String id, String name, String ip) {
            if (!enrolling) return false;
            friends.put(id, name);
            return true;
        }
        @Override public String exchange(String id, String peerTailIp) {
            check(trusted(id), "exchange callback requires prior registration");
            learned = id + "@" + peerTailIp;
            exchanges.incrementAndGet();
            return ownTail;
        }
        @Override public void seen(String id, String ip) {
            check(trusted(id), "address learning requires prior registration");
            seen = id + "@" + ip;
            reads.incrementAndGet();
        }
        Peer peer(String host, String address) throws IOException {
            return PhoneLink.peer(keys, host, address, null);
        }
    }

    private interface Task { void run() throws IOException; }
    private static void refused(Task task, String label) {
        try { task.run(); throw new AssertionError(label); } catch (IOException expected) {}
    }

    private static void waitFor(BooleanSupplier test, String msg) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT);
        while (!test.getAsBoolean()) {
            if (System.nanoTime() - end >= 0) throw new AssertionError(msg);
            Thread.sleep(10);
        }
    }

    private static final class Pair {
        final Future<PhoneLink.Result> future;
        final CountDownLatch confirm = new CountDownLatch(1);
        final AtomicReference<String> shown = new AtomicReference<>();
        Pair(ExecutorService pool, Phone initiator, String address, boolean allow) {
            future = pool.submit(() -> PhoneLink.register(initiator.keys, initiator.cert, "Client",
                    address, null, (code, name) -> {
                check("Host".equals(name), "host name");
                shown.set(code);
                try { return confirm.await(WAIT,TimeUnit.SECONDS) && allow; }
                catch (InterruptedException done) { Thread.currentThread().interrupt(); return false; }
            }));
        }
        PhoneLink.Request pending(PhoneLink service) throws Exception {
            waitFor(() -> future.isDone() || (shown.get() != null && service.pending() != null), "no registration shown");
            if (future.isDone()) throw new AssertionError(future.get());
            PhoneLink.Request r = service.pending();
            check(r.name.equals("Client") && r.ip.equals("127.0.0.1"), "request identity");
            check(r.code.matches("[0-9]{8}") && r.code.equals(shown.get()), "matching eight digits");
            return r;
        }
        void rejected() throws Exception {
            try { future.get(WAIT,TimeUnit.SECONDS); throw new AssertionError("registration should be refused"); }
            catch (ExecutionException e) { if (!(e.getCause() instanceof IOException)) throw e; }
        }
    }

    private static SSLContext context(Phone client, Phone host) throws Exception {
        KeyStore known = KeyStore.getInstance("PKCS12");
        known.load(null, null);
        known.setCertificateEntry("host", host.cert);
        TrustManagerFactory verifier = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        verifier.init(known);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(client.keys, verifier.getTrustManagers(), null);
        return tls;
    }

    // Send an operation directly over mTLS to also test server checks independently of Peer.
    private static void deniedByListener(Phone client, Phone host, PhoneLink listener, int op, boolean revoke)
            throws Exception {
        try (SSLSocket socket = (SSLSocket)context(client, host).getSocketFactory().createSocket("127.0.0.1", listener.port)) {
            socket.setSoTimeout(5000);
            socket.startHandshake();
            Peer.Session session = new Peer.Session(socket, socket);
            session.out.writeInt(PhoneLink.READ);
            session.out.flush();
            if (revoke) host.friends.clear();
            session.out.writeByte(op);
            session.out.writeUTF(op == Wire.LIST ? "" : "must-not-exist");
            session.out.flush();
            check(session.in.readUnsignedByte() == 1, "server refused unauthorized operation");
        }
    }

    private static void checkExchange(Phone client, Phone host, Phone other, PhoneLink service, String address)
            throws Exception {
        String clientIp = "100.70.1.1", hostIp = "100.115.1.2";
        host.ownTail = hostIp;
        AtomicBoolean bound = new AtomicBoolean();
        String received = PhoneLink.exchange(client.keys, host.id, address, socket -> {
            check(!socket.isConnected(), "LAN bind before exchanging addresses");
            bound.set(true);
        }, clientIp);
        check(bound.get() && received.equals(hostIp) && host.learned.equals(client.id + "@" + clientIp),
                "paired phones learn VPN hints");
        host.ownTail = "";
        check(PhoneLink.exchange(client.keys, host.id, address, null, "").isEmpty()
                && host.learned.equals(client.id + "@"), "allow missing VPN hints");
        refused(() -> PhoneLink.exchange(client.keys, other.id, address, null, clientIp), "mismatched exchange pin");
        refused(() -> PhoneLink.exchange(other.keys, host.id, address, null, clientIp), "untrusted exchange");
        refused(() -> PhoneLink.exchange(client.keys, host.id, hostIp + ":47828", null, clientIp), "LAN only");
        for (String invalid : List.of("0.0.0.0", "100.128.1.1", "100.100.100.100", "100.64.0.1:80",
                "192.168.0.111", "hello", "100.66.1.256")) {
            refused(() -> PhoneLink.exchange(client.keys, host.id, address, null, invalid), "invalid hint");
        }
        for (boolean revoke : new boolean[]{false, true}) {
            try (SSLSocket socket = (SSLSocket)context(client, host).getSocketFactory()
                    .createSocket("127.0.0.1", service.port)) {
                socket.setSoTimeout(5000);
                socket.startHandshake();
                Peer.Session s = new Peer.Session(socket, socket);
                s.out.writeInt(PhoneLink.EXCHANGE);
                s.out.flush();
                Wire.check(s.in);
                if (revoke) host.friends.remove(client.id);
                s.out.writeUTF(revoke ? clientIp : "127.0.0.1");
                s.out.flush();
                check(s.in.read() != 0, "no hints after revocation or malformed address");
            } finally { host.friends.put(client.id, "Client"); }
        }
        check(host.exchanges.get() == 2 && host.reads.get() == 0, "no unauthorized hint or spurious READ");
        host.ownTail = "10.0.0.2";
        refused(() -> PhoneLink.exchange(client.keys, host.id, address, null, clientIp), "invalid response hint");
        host.ownTail = hostIp;
    }

    private static void checkLegacy(Phone client, Phone host, ExecutorService pool) throws Exception {
        // A 0.8 listener closes after reading an unrecognized mode. The upgraded phone
        // must not send its VPN address until the other endpoint has accepted EXCHANGE.
        try (SSLServerSocket listener = (SSLServerSocket)context(host, client).getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listener.setNeedClientAuth(true);
            listener.setSoTimeout(5000);
            Future<?> legacy = pool.submit(() -> {
                try (SSLSocket peer = (SSLSocket)listener.accept()) {
                    peer.setSoTimeout(5000);
                    peer.startHandshake();
                    DataInputStream in = new DataInputStream(peer.getInputStream());
                    check(in.readInt() == PhoneLink.EXCHANGE, "independent mode");
                    check(in.available() == 0, "wait for exchange authorization");
                }
                return null;
            });
            refused(() -> PhoneLink.exchange(client.keys, host.id, "127.0.0.1:" + listener.getLocalPort(),
                    null, "100.68.1.1"), "old peer did not accept exchange");
            legacy.get(WAIT, TimeUnit.SECONDS);
        }
    }

    private static void checkTailRestrictions(Phone client, Phone host, Store store) throws Exception {
        String address = "100.75.12.9:47828";
        AtomicInteger attempts = new AtomicInteger();
        TailAccess disconnected = new TailAccess() {
            @Override public void verify(InetAddress local, InetAddress remote, boolean incoming) {
                throw new AssertionError("must bind before verify");
            }
            @Override public void bind(Socket socket, InetAddress remote) throws IOException {
                check(!socket.isConnected() && remote.getHostAddress().equals("100.75.12.9"), "bind before TCP");
                attempts.incrementAndGet();
                throw new IOException("VPN disconnected");
            }
        };
        refused(() -> PhoneLink.overTail(host.keys, host.cert, store, "Host", InetAddress.getLoopbackAddress(),
                0, disconnected, host, null), "no non-VPN listener");
        refused(() -> PhoneLink.overTail(host.keys, host.cert, store, "Host", InetAddress.getByName("0.0.0.0"),
                0, disconnected, host, null), "no wildcard listener");
        refused(() -> PhoneLink.tailPeer(client.keys, host.id, address, null), "no route verifier");
        refused(() -> PhoneLink.tailPeer(client.keys, "", address, disconnected), "no pin");
        for (String bad : List.of("127.0.0.1:47828", "192.168.1.9:47828", "100.100.100.100:47828",
                "100.63.1.2:47828", "test.example:47828", "100.64.1.1:0", address + "#legacy-key")) {
            refused(() -> PhoneLink.tailPeer(client.keys, host.id, bad, disconnected), "non-Tailscale peer");
            refused(() -> PhoneLink.registerTail(client.keys, client.cert, "Client", bad, disconnected,
                    (code,name) -> true), "non-Tailscale enrollment");
        }
        Peer p = PhoneLink.tailPeer(client.keys, host.id, address, disconnected);
        check(p.isPhone() && p.phoneId().equals(host.id) && !p.isKeyless() && !p.isNearby() && !p.isReverse(),
                "phone pin required over VPN");
        for (int op : List.of(Wire.MKDIR, Wire.PUT, Wire.LINK, Wire.CHANNEL))
            refused(() -> p.request(op, "denied", 0), "no write or duplex");
        check(attempts.get() == 0, "invalid modes and addresses blocked before binding");
        refused(() -> p.list(""), "no VPN route for read");
        refused(() -> PhoneLink.registerTail(client.keys, client.cert, "Client", address, disconnected,
                (code,name) -> true), "no VPN route for registration");
        check(attempts.get() == 2, "fresh route required for both VPN operations");
    }

    static void run(Path root) throws Exception {
        Phone host = new Phone(root), client = new Phone(root), other = new Phone(root);
        check(host.id.matches("[a-f0-9]{64}") && !host.id.equals(client.id), "distinct certificate IDs");
        Path dir = Files.createTempDirectory(root, "files-");
        Files.writeString(dir.resolve("fixture.txt"), "fixture");
        Store store = new DiskStore(dir);
        ExecutorService pool = Executors.newCachedThreadPool();
        AtomicInteger events = new AtomicInteger();
        try {
            checkTailRestrictions(client, host, store);
            try (PhoneLink service = PhoneLink.loopback(host.keys, host.cert, store, "Host", host, events::incrementAndGet)) {
                String address = "127.0.0.1:" + service.port;
                check(service.listening(), "listening");
                for (String invalid : List.of("localhost:1234","8.8.8.8:1234","100.64.22.2:1234","10.0.1.2:0",
                        "192.168.0.2:44#secret", "10.0.0.1:65536", "192.168.0.10:47822/"))
                    refused(() -> client.peer(host.id, invalid), "invalid address");
                refused(() -> client.peer("",address), "empty pin");
                refused(() -> client.peer(host.id, address).list(""), "unregistered");
                refused(() -> PhoneLink.register(client.keys, client.cert, "Client", address, null,
                        (code,name) -> true), "not enrolling");
                host.enrolling = true;
                refused(() -> client.peer(host.id, address).list(""), "enrollment gives no file access");
                refused(() -> PhoneLink.exchange(client.keys, host.id, address, null, "100.64.1.2"),
                        "enrollment does not authorize exchange");
                check(host.exchanges.get() == 0 && host.reads.get() == 0, "no hints for unpaired phone");
                refused(() -> new Peer(address,ShareServer.newKey(host.cert)).list(""), "legacy key");
                refused(() -> PhoneLink.register(host.keys, host.cert, "Self", address, null,
                        (code,name) -> true), "self pairing");

                Pair denied = new Pair(pool, client, address, true);
                PhoneLink.Request stale = denied.pending(service);
                denied.confirm.countDown();
                service.decide(stale.id, false);
                denied.rejected();

                Pair deniedClient = new Pair(pool, client, address, false);
                service.decide(deniedClient.pending(service).id, true);
                deniedClient.confirm.countDown();
                deniedClient.rejected();
                check(host.friends.isEmpty(), "both must approve");

                Pair cancelled = new Pair(pool, client, address, true);
                PhoneLink.Request old = cancelled.pending(service);
                service.decide(old.id, true);
                service.cancelPending();
                cancelled.confirm.countDown();
                cancelled.rejected();
                check(host.friends.isEmpty(), "cancellation revokes earlier approval");

                Pair accepted = new Pair(pool, client, address, true);
                PhoneLink.Request current = accepted.pending(service);
                service.decide(stale.id, true);
                check(service.pending() == current, "stale approval");
                service.decide(current.id, true);
                check(host.friends.isEmpty(), "pending client approval");
                accepted.confirm.countDown();
                PhoneLink.Result result = accepted.future.get(WAIT,TimeUnit.SECONDS);
                check(result.fingerprint.equals(host.id) && result.name.equals("Host")
                        && result.ip.equals("127.0.0.1"), "host result");
                check(host.trusted(client.id) && host.friends.size() == 1, "persist host trust");
                client.friends.put(result.fingerprint,result.name);
                host.enrolling = false;
                checkExchange(client, host, other, service, address);
                checkLegacy(client, host, pool);

                Peer p = client.peer(result.fingerprint, address);
                check(p.isPhone() && !p.isNearby() && p.phoneId().equals(host.id) && p.key.isEmpty(), "peer type");
                check(p.list("").readOnly && host.seen.equals(client.id + "@127.0.0.1"), "learn authorized reader");
                refused(() -> p.mkdir("notallowed"), "directory write");
                refused(() -> p.upload("notallowed",new ByteArrayInputStream(new byte[0]),0,null), "file write");
                check(!Files.exists(dir.resolve("notallowed")), "no mutation");
                refused(() -> client.peer(other.id, address).list(""), "wrong host at saved IP");
                refused(() -> other.peer(host.id, address).list(""), "unregistered client at saved IP");
                refused(() -> PhoneLink.register(client.keys, client.cert, "Client", address, null,
                        (code,name) -> true), "re-registration outside explicit enrollment mode");
                deniedByListener(client, host, service, Wire.MKDIR, false);
                deniedByListener(client, host, service, Wire.PUT, false);
                deniedByListener(client, host, service, Wire.LINK, false);
                deniedByListener(client, host, service, Wire.CHANNEL, false);
                check(Files.notExists(dir.resolve("must-not-exist")), "server denies unsupported operations");
                deniedByListener(client, host, service, Wire.LIST, true);
                refused(() -> p.list(""), "immediate revocation, including resumed TLS sessions");
                check(host.reads.get() == 1, "denials do not teach a new address");
                host.friends.put(client.id, "Client");
                check(p.list("").entries.size() == 1, "restored trust");
            }
            try (PhoneLink restored = PhoneLink.loopback(host.keys, host.cert, store, "Host", host, null);
                 PhoneLink reverse = PhoneLink.loopback(client.keys, client.cert, store, "Client", client, null)) {
                AtomicInteger binds = new AtomicInteger();
                Peer p = PhoneLink.peer(client.keys, host.id,"127.0.0.1:"+restored.port,
                        socket -> {
                            binds.incrementAndGet();
                            socket.bind(new InetSocketAddress("127.0.0.2", 0));
                        });
                check(p.list("").readOnly, "persistent trust across endpoint change");
                try (Peer.Download download = p.open("fixture.txt")) {
                    check(Arrays.equals(download.stream.readAllBytes(), "fixture".getBytes()), "download");
                }
                check(binds.get() == 2, "fresh route per request");
                check(host.reads.get() == 4 && host.seen.equals(client.id + "@127.0.0.2"), "learn changed route");
                check(host.peer(client.id,"127.0.0.1:"+reverse.port).list("").readOnly, "reciprocal access");
                check(restored.pending() == null && reverse.pending() == null, "no reapproval");
            }
            check(events.get() > 0, "UI state events");
            System.out.println("PASS phone mTLS, dual approval, reciprocal read, VPN route restrictions, LAN hint exchange and revocation");
        } finally {
            pool.shutdownNow();
            Files.deleteIfExists(dir.resolve("fixture.txt"));
            Files.delete(dir);
        }
    }

    // The optional "virtual" test runs in its own JVM. Socket factories report two
    // synthetic VPN addresses, but every TCP socket only binds/connects to loopback.
    // This exercises the production VPN checks and mTLS without a real adapter.
    private static final class Virtual extends SocketImpl {
        private ServerSocket listener;
        private Socket socket;
        private InetAddress local;

        Virtual(boolean server) {
            try {
                if (server) listener = java.nio.channels.ServerSocketChannel.open().socket();
            } catch (IOException e) { throw new UncheckedIOException(e); }
        }
        @Override protected void create(boolean stream) { fd = new FileDescriptor(); }
        @Override protected void connect(String host, int p) { throw new AssertionError(); }
        @Override protected void connect(InetAddress host, int p) { throw new AssertionError(); }
        @Override protected void connect(SocketAddress destination, int timeout) throws IOException {
            check(socket != null, "must bind before connecting");
            InetSocketAddress target = (InetSocketAddress)destination;
            port = target.getPort();
            address = target.getAddress();
            socket.connect(new InetSocketAddress("127.0.0.1", port), timeout);
        }
        @Override protected void bind(InetAddress host, int p) throws IOException {
            local = host;
            InetSocketAddress loopback = new InetSocketAddress("127.0.0.1", p);
            if (listener != null) {
                listener.bind(loopback);
                localport = listener.getLocalPort();
            } else {
                socket = java.nio.channels.SocketChannel.open().socket();
                socket.bind(loopback);
                localport = socket.getLocalPort();
            }
        }
        @Override protected void listen(int backlog) {}
        @Override protected void accept(SocketImpl next) throws IOException {
            Virtual peer = (Virtual)next;
            peer.fd = new FileDescriptor();
            peer.socket = listener.accept();
            peer.address = InetAddress.getByName("100.73.3.2");
            peer.port = peer.socket.getPort();
            peer.local = local;
            peer.localport = localport;
        }
        @Override protected InputStream getInputStream() throws IOException { return socket.getInputStream(); }
        @Override protected OutputStream getOutputStream() throws IOException { return socket.getOutputStream(); }
        @Override protected int available() throws IOException { return getInputStream().available(); }
        @Override protected void close() throws IOException {
            if (listener != null) listener.close();
            if (socket != null) socket.close();
        }
        @Override protected void shutdownInput() throws IOException { socket.shutdownInput(); }
        @Override protected void shutdownOutput() throws IOException { socket.shutdownOutput(); }
        @Override protected void sendUrgentData(int data) { throw new AssertionError(); }
        @Override public void setOption(int opt, Object value) throws SocketException {
            if (opt == SO_TIMEOUT) socket.setSoTimeout((int)value);
            if (opt == TCP_NODELAY) socket.setTcpNoDelay((boolean)value);
        }
        @Override public Object getOption(int opt) throws SocketException {
            if (opt == SO_BINDADDR) return local;
            if (opt == SO_TIMEOUT) return socket.getSoTimeout();
            if (opt == SO_LINGER) return -1;
            return true;
        }
    }

    @SuppressWarnings({"deprecation", "removal"})
    private static void checkVirtual() throws Exception {
        Path root = Files.createTempDirectory("sendwich-route-");
        try {
            Phone host = new Phone(root), client = new Phone(root);
            Socket.setSocketImplFactory(() -> new Virtual(false));
            ServerSocket.setSocketFactory(() -> new Virtual(true));
            InetAddress serverIp = InetAddress.getByName("100.73.3.1"), clientIp = InetAddress.getByName("100.73.3.2");
            AtomicInteger incoming = new AtomicInteger(), outgoing = new AtomicInteger(), fail = new AtomicInteger();
            TailAccess tail = new TailAccess() {
                @Override public void bind(Socket socket, InetAddress remote) throws IOException {
                    check(remote.equals(serverIp) && !socket.isConnected(), "bind");
                    socket.bind(new InetSocketAddress(clientIp, 0));
                }
                @Override public void verify(InetAddress local, InetAddress remote, boolean in) throws IOException {
                    check(local.equals(in ? serverIp : clientIp) && remote.equals(in ? clientIp : serverIp), "route");
                    int count = (in ? incoming : outgoing).incrementAndGet();
                    if (in && fail.get() == count) throw new IOException("VPN down");
                }
            };
            try (PhoneLink service = PhoneLink.overTail(host.keys, host.cert, new DiskStore(root), "Host",
                    serverIp, 0, tail, host, null)) {
                check(service.local.equals(serverIp) && service.listening(), "VPN listener");
                String address = serverIp.getHostAddress() + ":" + service.port;
                Peer peer = PhoneLink.tailPeer(client.keys, host.id, address, tail);
                refused(() -> peer.list(""), "not trusted");
                host.friends.put(client.id, "Previously paired over LAN");
                check(peer.list("").readOnly && service.pending() == null, "reuse existing LAN registration");
                host.friends.clear();
                host.enrolling = true;
                PhoneLink.Result registration = PhoneLink.registerTail(client.keys, client.cert, "Client", address,
                        tail, (code, name) -> {
                    PhoneLink.Request r = service.pending();
                    check(r.code.equals(code) && r.ip.equals(clientIp.getHostAddress()), "challenge");
                    service.decide(r.id, true);
                    return true;
                });
                host.enrolling = false;
                check(registration.ip.equals(serverIp.getHostAddress()) && registration.fingerprint.equals(host.id),
                        "VPN registration");
                incoming.set(0);
                outgoing.set(0);
                check(peer.list("").readOnly && host.seen.equals(client.id + "@" + clientIp.getHostAddress()),
                        "VPN read");
                check(incoming.get() >= 3 && outgoing.get() >= 2, "all route checks");
                for (int i = 1; i <= 3; i++) {
                    incoming.set(0);
                    fail.set(i);
                    refused(() -> peer.list(""), "route lost on incoming check " + i);
                    check(host.reads.get() == 2, "no failed seen");
                }
                fail.set(0);
                check(peer.list("").readOnly, "reconnected VPN");
                host.friends.clear();
                refused(() -> peer.list(""), "revoked");
                System.out.println("PASS virtual VPN, existing LAN trust, enrollment, read-only, route loss and revocation");
            }
        } finally { Files.deleteIfExists(root); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("virtual")) { checkVirtual(); return; }
        Path root = Files.createTempDirectory("sendwich-test-phone-");
        try { run(root); } finally { Files.deleteIfExists(root); }
    }
}
