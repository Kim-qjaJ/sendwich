package app.sendwich;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.*;
import javax.net.ssl.*;

/**
 * A separate read-only service for phones. The address is a routing hint only.
 * mTLS proves possession of each installation's key. Only certificate fingerprints
 * explicitly confirmed on both screens can be used to read a shared volume.
 */
final class PhoneLink implements Closeable {
    static final int REGISTER = 0x53570104, READ = 0x53570105, EXCHANGE = 0x53570106;
    private static final int EXCHANGE_TIMEOUT = 2500;
    private static final int WAITING = 2, ALLOW = 3, DENY = 4, COMPLETE = 5;
    private static final long TIMEOUT = TimeUnit.SECONDS.toNanos(90);
    private static final SecureRandom RANDOM = new SecureRandom();

    interface Trust {
        boolean enrolling();
        boolean trusted(String fingerprint);
        boolean remember(String fingerprint, String name, String ip);
        default String exchange(String fingerprint, String peerTailIp) throws IOException { return ""; }
        default void seen(String fingerprint, String remoteIp) {}
    }

    interface Confirm {
        boolean confirm(String code, String name) throws IOException;
    }

    static final class Result {
        final String fingerprint, name, ip;
        Result(String fingerprint, String name, String ip) {
            this.fingerprint = fingerprint;
            this.name = name;
            this.ip = ip;
        }
    }

    static final class Request {
        final String id = UUID.randomUUID().toString();
        final String name, ip, code;
        private final long began = System.nanoTime();
        private int answer = WAITING;
        Request(String name, String ip, String code) {
            this.name = name;
            this.ip = ip;
            this.code = code;
        }
    }

    final InetAddress local;
    final int port;
    private final LanDiscovery.Lan lan;
    private final TailAccess tail;
    private final String fingerprint, name;
    private final ShareServer server;
    private final Trust trust;
    private final Runnable onChange;
    private Request request;
    private volatile boolean closed;

    PhoneLink(KeyManager[] keys, X509Certificate certificate, Store store, String ownName,
              LanDiscovery.Lan lan, int port, Trust trust, Runnable onChange) throws IOException {
        this(keys, certificate, store, ownName, Objects.requireNonNull(lan), lan.local, port, null, trust, onChange);
    }

    static PhoneLink overTail(KeyManager[] keys, X509Certificate certificate, Store store, String ownName,
                              InetAddress local, int port, TailAccess tail, Trust trust, Runnable onChange) throws IOException {
        if (tail == null || !TailAccess.isTail(local)) throw invalid(true);
        return new PhoneLink(keys, certificate, store, ownName, null, local, port, tail, trust, onChange);
    }

    // Host-side tests exercise the actual protocol without listening on any physical adapter.
    static PhoneLink loopback(KeyManager[] keys, X509Certificate certificate, Store store, String name,
                              Trust trust, Runnable onChange) throws IOException {
        return new PhoneLink(keys, certificate, store, name, null, InetAddress.getByAddress(new byte[]{127,0,0,1}),
                0, null, trust, onChange);
    }

    private PhoneLink(KeyManager[] keys, X509Certificate certificate, Store store, String ownName,
                      LanDiscovery.Lan lan, InetAddress local, int port, TailAccess tail, Trust trust, Runnable onChange) throws IOException {
        this.lan = lan;
        this.tail = tail;
        this.local = local;
        this.trust = Objects.requireNonNull(trust);
        this.onChange = onChange;
        this.name = label(ownName);
        fingerprint = fingerprint(certificate);
        server = new ShareServer(this, tls(keys, trust, null), Objects.requireNonNull(store), this.name);
        try {
            this.port = server.bind(new InetSocketAddress(local, port));
        } catch (IOException | RuntimeException e) {
            server.close();
            throw e;
        }
    }

    boolean listening() { return !closed && server.listening(); }

    boolean accepts(Socket socket) {
        if (closed || !local.equals(socket.getLocalAddress())) return false;
        if (tail == null) return lan != null ? lan.other(socket.getInetAddress()) : socket.getInetAddress().isLoopbackAddress();
        try {
            TailAccess.check(tail, local, socket.getInetAddress(), true);
            return true;
        } catch (IOException | RuntimeException e) { return false; }
    }

    private boolean authorized(Peer.Session session, String client) {
        // Recheck on every operation, including resumed TLS sessions and pre-opened sockets.
        return accepts(session.tcp) && !fingerprint.equals(client) && trust.trusted(client);
    }

    boolean authorizeRead(Peer.Session session) throws IOException {
        String client = remoteIdentity(session.socket);
        if (!authorized(session, client)) return false;
        trust.seen(client, session.tcp.getInetAddress().getHostAddress());
        return true;
    }

    synchronized Request pending() {
        return request != null && request.answer == WAITING && !closed ? request : null;
    }

    synchronized boolean confirming() { return !closed && request != null && request.answer == ALLOW; }

    void decide(String id, boolean allow) {
        synchronized (this) {
            if (pending() == null || !request.id.equals(id)) return;
            request.answer = allow && System.nanoTime() - request.began < TIMEOUT ? ALLOW : DENY;
        }
        changed();
    }

    void cancelPending() {
        synchronized (this) {
            if (request == null) return;
            request.answer = DENY;
            request = null;
        }
        changed();
    }

    private void changed() {
        if (onChange != null) {
            try { onChange.run(); } catch (RuntimeException ignored) {}
        }
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    static String fingerprint(X509Certificate cert) {
        byte[] hash;
        try { hash = digest().digest(cert.getEncoded()); }
        catch (CertificateException e) { throw new IllegalArgumentException("인증서를 읽을 수 없어요.", e); }
        String alphabet = "0123456789abcdef";
        StringBuilder out = new StringBuilder(64);
        for (byte b : hash) out.append(alphabet.charAt((b & 255) >>> 4)).append(alphabet.charAt(b & 15));
        return out.toString();
    }

    private static String identity(Certificate[] chain) throws SSLPeerUnverifiedException {
        if (chain == null || chain.length != 1 || !(chain[0] instanceof X509Certificate))
            throw new SSLPeerUnverifiedException("휴대폰의 인증서를 확인할 수 없어요.");
        return fingerprint((X509Certificate)chain[0]);
    }

    private static String remoteIdentity(SSLSocket socket) throws IOException {
        return identity(socket.getSession().getPeerCertificates());
    }

    static void verifyServer(SSLSocket socket, String expected) throws IOException {
        if (!expected.equals(remoteIdentity(socket)))
            throw new SSLPeerUnverifiedException("등록된 휴대폰과 다른 기기예요.");
    }

    private static SSLContext tls(KeyManager[] keys, Trust server, String expected) throws IOException {
        if (keys == null || keys.length == 0) throw new IOException("휴대폰의 인증 정보가 없어요.");
        X509TrustManager checker = new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }

            private String verify(X509Certificate[] chain) throws CertificateException {
                if (chain == null || chain.length != 1 || chain[0] == null)
                    throw new CertificateException("missing phone identity");
                chain[0].checkValidity();
                try { chain[0].verify(chain[0].getPublicKey()); }
                catch (GeneralSecurityException e) { throw new CertificateException(e); }
                return fingerprint(chain[0]);
            }

            public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                String client = verify(chain);
                if (server == null || (!server.trusted(client) && !server.enrolling()))
                    throw new CertificateException("unregistered phone");
            }

            public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                String host = verify(chain);
                // The unpinned client context is used solely by the interactive enrollment exchange.
                if (server != null || (expected != null && !expected.equals(host)))
                    throw new CertificateException("wrong phone");
            }
        };
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys, new TrustManager[]{checker}, null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IOException("휴대폰 보안 연결을 준비하지 못했어요.", e);
        }
    }

    private static String label(String name) {
        String safe = name == null ? "" : name.replaceAll("[\\p{C}\\p{Zl}\\p{Zp}]", " ").trim();
        return safe.isEmpty() || safe.length() > 80 ? "Android" : safe;
    }

    private static IOException invalid(boolean vpn) {
        return new IOException(vpn ? "휴대폰의 Tailscale 주소와 포트를 확인하세요." : "같은 Wi-Fi의 휴대폰 주소와 포트를 확인하세요.");
    }
    private static IOException declined() { return new IOException("휴대폰 등록이 취소되었거나 시간이 지났어요."); }

    private static InetSocketAddress target(String address, boolean vpn) throws IOException {
        if (address == null || !address.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}:[1-9][0-9]{0,4}"))
            throw invalid(vpn);
        String[] parts = address.split("[.:]");
        byte[] ip = new byte[4];
        for (int i = 0; i < 4; i++) {
            int n = Integer.parseInt(parts[i]);
            if (n > 255) throw invalid(vpn);
            ip[i] = (byte)n;
        }
        InetAddress host = InetAddress.getByAddress(ip);
        int port = Integer.parseInt(parts[4]);
        boolean allowed = vpn ? TailAccess.isTail(host) : host.isSiteLocalAddress() || host.isLoopbackAddress();
        if (!allowed || port > 65535) throw invalid(vpn);
        return new InetSocketAddress(host, port);
    }

    private static SSLContext pinned(KeyManager[] keys, String expectedFingerprint) throws IOException {
        if (expectedFingerprint == null || !expectedFingerprint.matches("[0-9a-f]{64}"))
            throw new IOException("등록 정보를 확인하세요.");
        return tls(keys, null, expectedFingerprint);
    }

    static Peer peer(KeyManager[] keys, String expectedFingerprint, String address,
                     Nearby.SocketBinder bind) throws IOException {
        return new Peer(target(address, false), pinned(keys, expectedFingerprint), expectedFingerprint, bind, null);
    }

    static Peer tailPeer(KeyManager[] keys, String expectedFingerprint, String address,
                         TailAccess tail) throws IOException {
        if (tail == null) throw invalid(true);
        return new Peer(target(address, true), pinned(keys, expectedFingerprint), expectedFingerprint, null, tail);
    }

    private static String tailHint(String ip) throws IOException {
        if (ip == null || (!ip.isEmpty() && !TailAccess.isTail(ip))) throw invalid(true);
        return ip;
    }

    // This optional LAN operation is independent of READ. A 0.8 peer closes the socket
    // on the unknown mode, before we send a VPN address or change any routing hint.
    static String exchange(KeyManager[] keys, String expectedFingerprint, String address,
                           Nearby.SocketBinder bind, String ownTailIp) throws IOException {
        InetSocketAddress endpoint = target(address, false);
        tailHint(ownTailIp);
        SSLContext context = pinned(keys, expectedFingerprint);
        try (Socket tcp = new Socket()) {
            if (bind != null) bind.bind(tcp);
            tcp.connect(endpoint, EXCHANGE_TIMEOUT);
            try (SSLSocket socket = (SSLSocket)context.getSocketFactory().createSocket(
                    tcp, endpoint.getAddress().getHostAddress(), endpoint.getPort(), true)) {
                Wire.secure(socket);
                socket.setSoTimeout(EXCHANGE_TIMEOUT);
                socket.setTcpNoDelay(true);
                socket.startHandshake();
                verifyServer(socket, expectedFingerprint);
                Peer.Session session = new Peer.Session(tcp, socket);
                session.out.writeInt(EXCHANGE);
                session.out.flush();
                Wire.check(session.in);
                session.out.writeUTF(ownTailIp);
                session.out.flush();
                Wire.check(session.in);
                return tailHint(session.in.readUTF());
            }
        }
    }

    void exchange(Peer.Session session) throws IOException {
        String client = remoteIdentity(session.socket);
        if (tail != null || !authorized(session, client)) {
            ShareServer.reject(session.out, "같은 Wi-Fi에 등록한 휴대폰끼리만 주소를 교환할 수 있어요.");
            return;
        }
        session.socket.setSoTimeout(EXCHANGE_TIMEOUT);
        session.out.writeByte(0);
        session.out.flush();
        String peer = tailHint(session.in.readUTF());
        if (!authorized(session, client)) return;
        String own = tailHint(trust.exchange(client, peer));
        if (!authorized(session, client)) return;
        session.out.writeByte(0);
        session.out.writeUTF(own);
        session.out.flush();
    }

    private static byte[] nonce() {
        byte[] n = new byte[32];
        RANDOM.nextBytes(n);
        return n;
    }

    private static byte[] readNonce(DataInputStream in) throws IOException {
        byte[] n = new byte[32];
        in.readFully(n);
        return n;
    }

    // Commit the initiating nonce and both TLS identities before receiving the other nonce.
    private static byte[] commitment(String host, String client, byte[] a) {
        MessageDigest hash = digest();
        hash.update(host.getBytes(StandardCharsets.US_ASCII));
        hash.update(client.getBytes(StandardCharsets.US_ASCII));
        return hash.digest(a);
    }

    private static String digits(String host, String client, byte[] a, byte[] b) {
        MessageDigest hash = digest();
        hash.update("Sendwich phones v1".getBytes(StandardCharsets.US_ASCII));
        hash.update(host.getBytes(StandardCharsets.US_ASCII));
        hash.update(client.getBytes(StandardCharsets.US_ASCII));
        hash.update(a);
        int value = ByteBuffer.wrap(hash.digest(b)).getInt() & 0x7fffffff;
        return String.format(Locale.ROOT, "%08d", value % 100000000);
    }

    private static void checkCancelled() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw declined();
    }

    static Result register(KeyManager[] keys, X509Certificate certificate, String ownName, String address,
                           Nearby.SocketBinder bind, Confirm confirm) throws IOException {
        return register(keys, certificate, ownName, address, bind, null, confirm);
    }

    static Result registerTail(KeyManager[] keys, X509Certificate certificate, String ownName, String address,
                               TailAccess tail, Confirm confirm) throws IOException {
        if (tail == null) throw invalid(true);
        return register(keys, certificate, ownName, address, null, tail, confirm);
    }

    private static Result register(KeyManager[] keys, X509Certificate certificate, String ownName, String address,
                                   Nearby.SocketBinder bind, TailAccess tail, Confirm confirm) throws IOException {
        InetSocketAddress endpoint = target(address, tail != null);
        String client = fingerprint(certificate);
        Objects.requireNonNull(confirm);
        checkCancelled();
        try (Socket tcp = new Socket()) {
            if (bind != null) bind.bind(tcp);
            if (tail != null) tail.bind(tcp, endpoint.getAddress());
            tcp.connect(endpoint, 6000);
            if (tail != null) TailAccess.check(tail, tcp.getLocalAddress(), tcp.getInetAddress(), false);
            try (SSLSocket socket = (SSLSocket)tls(keys, null, null).getSocketFactory().createSocket(
                    tcp, endpoint.getAddress().getHostAddress(), endpoint.getPort(), true)) {
                Wire.secure(socket);
                socket.setSoTimeout(12000);
                socket.setTcpNoDelay(true);
                socket.startHandshake();
                if (tail != null) TailAccess.check(tail, tcp.getLocalAddress(), tcp.getInetAddress(), false);
                String host = remoteIdentity(socket);
                if (host.equals(client) || !client.equals(identity(socket.getSession().getLocalCertificates())))
                    throw declined();
                Peer.Session session = new Peer.Session(tcp, socket);
                DataOutputStream out = session.out;
                DataInputStream in = session.in;
                byte[] a = nonce();
                checkCancelled();
                out.writeInt(REGISTER);
                out.writeUTF(label(ownName));
                out.write(commitment(host, client, a));
                out.flush();
                Wire.check(in);
                String name = label(in.readUTF());
                byte[] b = readNonce(in);
                out.write(a);
                out.flush();
                Wire.check(in);
                checkCancelled();
                FutureTask<Boolean> decision = new FutureTask<>(() -> confirm.confirm(digits(host, client, a, b), name));
                ShareServer.daemon("Sendwich phone confirmation", decision).start();
                long began = System.nanoTime();
                boolean approved = false;
                try {
                    socket.setSoTimeout(8000);
                    for (;;) {
                        checkCancelled();
                        int state = in.readUnsignedByte();
                        checkCancelled();
                        if (state == COMPLETE && approved) {
                            if (tail != null) TailAccess.check(tail, tcp.getLocalAddress(), tcp.getInetAddress(), false);
                            return new Result(host, name, endpoint.getAddress().getHostAddress());
                        }
                        if (state != WAITING || System.nanoTime() - began >= TIMEOUT) throw declined();
                        int response = WAITING;
                        if (decision.isDone()) {
                            try { approved = decision.get(); }
                            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw declined(); }
                            catch (ExecutionException e) { throw declined(); }
                            response = approved ? ALLOW : DENY;
                        }
                        out.writeByte(response);
                        out.flush();
                        if (response == DENY) throw declined();
                    }
                } finally { decision.cancel(true); }
            }
        } catch (EOFException | SocketException | SocketTimeoutException | SSLException e) {
            throw new IOException("휴대폰을 등록하지 못했어요. 상대가 등록 대기 중인지 확인하세요.", e);
        }
    }

    private synchronized boolean reserve(Request next) {
        if (closed || request != null) return false;
        request = next;
        return true;
    }

    private synchronized int decision(Request r) {
        return !closed && request == r && System.nanoTime() - r.began < TIMEOUT ? r.answer : DENY;
    }

    void register(Peer.Session session) throws IOException {
        String client = remoteIdentity(session.socket);
        DataInputStream in = session.in;
        DataOutputStream out = session.out;
        if (!accepts(session.tcp) || !trust.enrolling() || client.equals(fingerprint)
                || !fingerprint.equals(identity(session.socket.getSession().getLocalCertificates()))) {
            ShareServer.reject(out, "상대 휴대폰에서 등록 대기를 먼저 켜세요.");
            return;
        }
        String ownName = label(in.readUTF());
        byte[] commitment = readNonce(in), b = nonce();
        out.writeByte(0);
        out.writeUTF(name);
        out.write(b);
        out.flush();
        byte[] a = readNonce(in);
        if (!MessageDigest.isEqual(commitment, commitment(fingerprint, client, a))) throw declined();
        Request r = new Request(ownName, session.tcp.getInetAddress().getHostAddress(), digits(fingerprint, client, a, b));
        if (!accepts(session.tcp) || !trust.enrolling() || !reserve(r)) {
            ShareServer.reject(out, "상대 휴대폰이 다른 등록 요청을 확인하고 있어요.");
            return;
        }
        try {
            out.writeByte(0);
            out.flush();
            changed();
            session.socket.setSoTimeout(8000);
            while (decision(r) != DENY && trust.enrolling()) {
                out.writeByte(WAITING);
                out.flush();
                int response = in.readUnsignedByte();
                if (response != ALLOW && response != WAITING) break;
                if (response == ALLOW && decision(r) == ALLOW && accepts(session.tcp) && trust.enrolling()) {
                    if (trust.remember(client, r.name, r.ip)) {
                        out.writeByte(COMPLETE);
                        out.flush();
                        return;
                    }
                    break;
                }
                try { Thread.sleep(350); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            }
            out.writeByte(DENY);
            out.flush();
        } finally {
            synchronized (this) { if (request == r) request = null; }
            changed();
        }
    }

    @Override public void close() {
        closed = true;
        cancelPending();
        server.close();
    }
}
