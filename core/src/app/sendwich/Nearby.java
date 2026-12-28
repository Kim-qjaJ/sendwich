package app.sendwich;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.security.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.net.ssl.*;

/** A short-lived, separately approved LAN share. Discovery never contains a credential. */
final class Nearby implements Closeable {
    static final int PAIR = 0x53570103;
    private static final int HEARTBEAT = 2;
    private static final int MAX_APPROVED = 32;
    private static final long TIMEOUT = TimeUnit.SECONDS.toNanos(60);
    private static final SecureRandom RANDOM = new SecureRandom();
    final InetAddress local;
    final int port;
    private final int prefix;
    private final byte[] pin;
    private final ShareServer server;
    private final Runnable onChange;
    private final LinkedHashMap<String, Request> requests = new LinkedHashMap<>();
    private final List<Grant> grants = new ArrayList<>();
    private boolean closed;

    static final class Request {
        final String id = UUID.randomUUID().toString();
        final String name, ip, code;
        private final CountDownLatch decision = new CountDownLatch(1);
        private final long deadline = System.nanoTime() + TIMEOUT;
        private boolean approved;

        Request(String name, String ip, String code) {
            this.name = name;
            this.ip = ip;
            this.code = code;
        }
    }

    private static final class Grant {
        final InetAddress remote;
        final byte[] token = randomBytes();
        Grant(InetAddress remote) { this.remote = remote; }
    }

    Nearby(SSLContext tls, String key, Store folder, String name, boolean readOnly,
            InetAddress local, int prefix, Runnable onChange) throws IOException {
        if (!privateAddress(local) || prefix < 1 || prefix > 32) throw invalidAddress();
        this.local = local;
        this.prefix = prefix;
        this.onChange = onChange;
        // Only keep the public certificate pin. Never grant the supplied share key.
        pin = Arrays.copyOf(Wire.parse(key), 16);
        server = new ShareServer(this, tls, folder, label(name), readOnly);
        try {
            port = server.bind(new InetSocketAddress(local, 0));
        } catch (IOException | RuntimeException e) {
            server.close();
            throw e;
        }
    }

    private static boolean privateAddress(InetAddress ip) {
        return ip instanceof Inet4Address && (ip.isSiteLocalAddress() || ip.isLoopbackAddress());
    }

    boolean accepts(InetAddress here, InetAddress remote) {
        if (!local.equals(here) || !privateAddress(remote)
                || local.isLoopbackAddress() != remote.isLoopbackAddress()) return false;
        int a = ByteBuffer.wrap(local.getAddress()).getInt();
        int b = ByteBuffer.wrap(remote.getAddress()).getInt();
        return ((a ^ b) >>> (32 - prefix)) == 0;
    }

    synchronized boolean authorized(InetAddress remote, byte[] token) {
        for (Grant grant : grants)
            if (grant.remote.equals(remote) && MessageDigest.isEqual(grant.token, token)) return true;
        return false;
    }

    synchronized int approvedCount() { return grants.size(); }

    synchronized Request pending() {
        return requests.isEmpty() ? null : requests.values().iterator().next();
    }

    void decide(String id, boolean allow) {
        synchronized (this) {
            Request r = pending();
            if (r == null || !r.id.equals(id)) return;
            requests.remove(id);
            r.approved = allow && System.nanoTime() - r.deadline < 0;
            r.decision.countDown();
        }
        changed();
    }

    private void changed() {
        if (onChange != null) {
            try { onChange.run(); } catch (RuntimeException ignored) {}
        }
    }

    private static byte[] randomBytes() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static String label(String name) {
        if (name == null || name.length() > 80) return "센드위치";
        String clean = name.replaceAll("[\\p{Cntrl}\\p{Cf}\\p{Zl}\\p{Zp}]", " ").trim();
        return clean.isEmpty() ? "센드위치" : clean;
    }

    // Both screens show the same check digits for this TLS identity and this request.
    // They are never sent as a password. Only the host's explicit decision issues a grant.
    private static String code(byte[] pin, byte[] client, byte[] host) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(pin);
            digest.update(client);
            int value = ByteBuffer.wrap(digest.digest(host)).getInt() & 0x7fffffff;
            return String.format(Locale.ROOT, "%08d", value % 100000000);
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static IOException invalidAddress() {
        return new IOException("같은 네트워크에 있는 기기의 내부망 IPv4 주소와 포트를 확인하세요.");
    }

    private static InetSocketAddress endpoint(String address) throws IOException {
        if (address == null || !address.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}:[1-9][0-9]{0,4}"))
            throw invalidAddress();
        String[] parts = address.split("[.:]");
        byte[] octets = new byte[4];
        for (int i = 0; i < 4; i++) {
            int value = Integer.parseInt(parts[i]);
            if (value > 255) throw invalidAddress();
            octets[i] = (byte) value;
        }
        InetAddress target = InetAddress.getByAddress(octets);
        int port = Integer.parseInt(parts[4]);
        if (!privateAddress(target) || port > 65535) throw invalidAddress();
        return new InetSocketAddress(target, port);
    }

    private static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("연결 요청을 취소했습니다.");
    }

    interface SocketBinder {
        void bind(Socket socket) throws IOException;
    }

    static Peer connect(String address, String ownName, Consumer<String> showCode) throws IOException {
        return connect(address, ownName, showCode, null);
    }

    static Peer connect(String address, String ownName, Consumer<String> showCode, SocketBinder bind) throws IOException {
        InetSocketAddress target = endpoint(address);
        Objects.requireNonNull(showCode);
        checkCancelled();
        try (Socket tcp = new Socket()) {
            if (bind != null) bind.bind(tcp);
            tcp.connect(target, 6000);
            InetAddress source = tcp.getLocalAddress();
            if (!privateAddress(source)) throw invalidAddress();
            try (SSLSocket socket = (SSLSocket) Peer.clientTLS(null).getSocketFactory()
                    .createSocket(tcp, target.getAddress().getHostAddress(), target.getPort(), true)) {
                Wire.secure(socket);
                socket.setSoTimeout(10000);
                socket.setTcpNoDelay(true);
                socket.startHandshake();
                byte[] pin = Wire.pin(socket.getSession().getPeerCertificates()[0]);
                byte[] client = randomBytes(), host = new byte[16];
                Peer.Session session = new Peer.Session(tcp, socket);
                DataOutputStream out = session.out;
                DataInputStream in = session.in;
                checkCancelled();
                out.writeInt(PAIR);
                out.writeUTF(label(ownName));
                out.write(client);
                out.flush();
                Wire.check(in);
                in.readFully(host);
                checkCancelled();
                showCode.accept(code(pin, client, host));
                long deadline = System.nanoTime() + TIMEOUT;
                while (true) {
                    checkCancelled();
                    int status = in.readUnsignedByte();
                    checkCancelled();
                    if (status == 0) break;
                    if (status != HEARTBEAT) throw rejected();
                    if (System.nanoTime() - deadline >= 0) throw rejected();
                    out.writeByte(HEARTBEAT);
                    out.flush();
                }
                byte[] credential = Arrays.copyOf(pin, 32);
                in.readFully(credential, 16, 16);
                // A changed route must not silently move a paired session to another network.
                return Peer.nearby(address, credential, next -> {
                    if (bind != null) bind.bind(next);
                    if (!next.isBound()) next.bind(new InetSocketAddress(source, 0));
                    if (!source.equals(next.getLocalAddress())) throw invalidAddress();
                });
            }
        } catch (EOFException | SocketException | SocketTimeoutException | SSLException e) {
            throw new IOException("주변 기기에 연결할 수 없습니다. 공유 상태와 같은 네트워크인지 확인하세요.", e);
        }
    }

    private static IOException rejected() {
        return new IOException("연결 요청이 거절되었거나 시간이 지났습니다. 다시 요청하세요.");
    }

    void pair(Peer.Session session) throws IOException {
        InetAddress remote = session.tcp.getInetAddress();
        DataInputStream in = session.in;
        DataOutputStream out = session.out;
        String name = label(in.readUTF());
        byte[] client = new byte[16], host = randomBytes();
        in.readFully(client);
        Request request = new Request(name, remote.getHostAddress(), code(pin, client, host));
        boolean busy;
        synchronized (this) {
            busy = closed || requests.size() >= 4 || grants.size() >= MAX_APPROVED;
            if (!busy) requests.put(request.id, request);
        }
        if (busy) {
            ShareServer.reject(out, "주변 기기 연결 요청이 많습니다. 잠시 후 다시 시도하세요.");
            return;
        }
        Grant grant = null;
        boolean sent = false;
        try {
            out.writeByte(0);
            out.write(host);
            out.flush();
            changed();
            session.socket.setSoTimeout(4000);
            // Detect cancellation while the approval UI is open on the other device.
            while (!request.decision.await(750, TimeUnit.MILLISECONDS)) {
                if (System.nanoTime() - request.deadline >= 0) break;
                out.writeByte(HEARTBEAT);
                out.flush();
                if (in.readUnsignedByte() != HEARTBEAT) return;
            }
            synchronized (this) {
                if (!closed && request.approved && grants.size() < MAX_APPROVED) {
                    grant = new Grant(remote);
                    grants.add(grant);
                }
            }
            if (grant == null) {
                out.writeByte(1);
            } else {
                out.writeByte(0);
                out.write(grant.token);
            }
            out.flush();
            sent = true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) {
                requests.remove(request.id);
                if (!sent && grant != null) grants.remove(grant);
            }
            changed();
        }
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            for (Request r : requests.values()) r.decision.countDown();
            requests.clear();
            grants.clear();
        }
        server.close();
    }
}
