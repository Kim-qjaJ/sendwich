package app.sendwich;

import java.io.*;
import java.net.*;
import java.security.*;
import java.security.cert.*;
import java.util.*;
import javax.net.ssl.*;

public final class Peer {
    public final String address;
    public final String key;
    private final String host;
    private final int port;
    private final byte[] secret;
    private final SSLContext tls;
    private final Duplex reverse;
    private final TailAccess tail;
    private final boolean nearby;
    private final Nearby.SocketBinder lanRoute;
    private final String phoneId;
    public final String id = UUID.randomUUID().toString();

    Peer(String address, Duplex reverse) {
        this.address = address;
        this.reverse = reverse;
        phoneId = "";
        nearby = false;
        lanRoute = null;
        tail = null;
        key = "";
        host = null;
        port = 0;
        secret = null;
        tls = null;
    }

    public boolean isReverse() { return reverse != null; }
    public boolean isKeyless() { return tail != null && !isPhone(); }
    public boolean isNearby() { return nearby; }
    public String phoneId() { return phoneId; }
    public boolean isPhone() { return !phoneId.isEmpty(); }

    Peer(InetSocketAddress target, SSLContext tls, String phoneId, Nearby.SocketBinder lanRoute, TailAccess tail) {
        this.lanRoute = lanRoute;
        this.tls = tls;
        this.phoneId = phoneId;
        host = target.getAddress().getHostAddress();
        port = target.getPort();
        address = host + ":" + port;
        key = "";
        secret = null;
        nearby = false;
        reverse = null;
        this.tail = tail;
    }

    public Peer(String address, String key) throws IOException {
        this(address, key, null);
    }

    public Peer(String address, String key, TailAccess access) throws IOException {
        this(address, key, access, null);
    }

    static Peer nearby(String address, byte[] credential, Nearby.SocketBinder lanRoute) throws IOException {
        return new Peer(address, Wire.encode(credential), null, Objects.requireNonNull(lanRoute));
    }

    private Peer(String address, String key, TailAccess access, Nearby.SocketBinder lanRoute) throws IOException {
        phoneId = "";
        this.lanRoute = lanRoute;
        this.nearby = lanRoute != null;
        reverse = null;
        String endpoint = address.trim();
        if (endpoint.startsWith("sendwich://")) endpoint = endpoint.substring(11);
        int hash = endpoint.indexOf('#');
        if (hash >= 0) {
            key = endpoint.substring(hash + 1);
            endpoint = endpoint.substring(0, hash);
        }
        if (endpoint.endsWith("/")) endpoint = endpoint.substring(0, endpoint.length() - 1);
        String[] parts = endpoint.split(":", -1);
        host = parts[0].trim();
        if (parts.length > 2 || host.length() > 253 || !host.matches("[a-zA-Z0-9._-]+"))
            throw new IOException("주소를 확인하세요. 예: 192.168.0.10:47821");
        try {
            port = parts.length == 1 ? 47821 : Integer.parseInt(parts[1]);
            if (port < 1 || port > 65535) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            throw new IOException("포트는 1에서 65535 사이의 숫자여야 합니다.");
        }
        this.address = host + ":" + port;
        this.key = key.trim();
        tail = this.key.isEmpty() ? access : null;
        byte[] bytes = tail == null ? Wire.parse(this.key) : null;
        secret = bytes == null ? null : Arrays.copyOfRange(bytes, 16, 32);
        tls = clientTLS(bytes == null ? null : Arrays.copyOf(bytes, 16));
    }

    static SSLContext clientTLS(byte[] expected) throws IOException {
        X509TrustManager trust = new X509TrustManager() {
            private byte[] pin = expected;
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            @Override public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                throw new CertificateException("client certificate not accepted");
            }
            @Override public synchronized void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("missing certificate");
                // Initial Tailscale sessions verify the route. LAN pairing additionally
                // requires a matching code and approval before issuing any file access.
                if (pin == null) {
                    chain[0].checkValidity();
                    try { chain[0].verify(chain[0].getPublicKey()); }
                    catch (GeneralSecurityException e) { throw new CertificateException(e); }
                    pin = Wire.pin(chain[0]);
                }
                if (!MessageDigest.isEqual(pin, Wire.pin(chain[0])))
                    throw new CertificateException("certificate mismatch");
            }
        };
        try {
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(null, new TrustManager[]{trust}, null);
            return tls;
        } catch (GeneralSecurityException e) {
            throw new IOException("보안 연결을 준비하지 못했습니다.", e);
        }
    }

    static final class Session implements Closeable {
        final Socket tcp;
        final SSLSocket socket;
        final DataInputStream in;
        final DataOutputStream out;
        final java.util.concurrent.CountDownLatch finished = new java.util.concurrent.CountDownLatch(1);
        Session(Socket tcp, SSLSocket s) throws IOException {
            this.tcp = tcp;
            socket = s;
            in = new DataInputStream(new BufferedInputStream(s.getInputStream(), Wire.CHUNK));
            out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), Wire.CHUNK));
        }
        @Override public void close() {
            try { socket.close(); } catch (IOException ignored) {}
            finally { finished.countDown(); }
        }
        void abort() {
            try { tcp.close(); } catch (IOException ignored) {}
            finally { finished.countDown(); }
        }
    }

    Session request(int op, String path, long size) throws IOException {
        if (isPhone() && op != Wire.LIST && op != Wire.GET)
            throw new IOException("등록한 휴대폰은 읽기 전용입니다.");
        if (nearby && (op == Wire.LINK || op == Wire.CHANNEL))
            throw new IOException("주변 기기에서는 각자 공유를 열어 연결하세요.");
        Wire.path(path, op == Wire.LIST);
        if (reverse != null) {
            Session session = reverse.open();
            try {
                send(session, op, path, size);
                return session;
            } catch (IOException | RuntimeException e) {
                session.close();
                throw e;
            }
        }
        Socket tcp = new Socket();
        boolean ok = false;
        try {
            InetAddress remote = null;
            for (InetAddress ip : InetAddress.getAllByName(host)) {
                if (tail != null ? TailAccess.isTail(ip) : Wire.local(ip)) { remote = ip; break; }
            }
            if (tail != null && remote == null)
                throw new IOException("내부망 주소에는 접속 키가 필요합니다. 키 없이 연결하려면 Tailscale 주소를 사용하세요.");
            if (remote == null) throw new IOException("내부망 또는 Tailscale의 IPv4 주소로 접속해 주세요.");
            if (tail != null) tail.bind(tcp, remote);
            if (lanRoute != null) lanRoute.bind(tcp);
            tcp.connect(new InetSocketAddress(remote, port), 8000);
            if (tail != null) TailAccess.check(tail, tcp.getLocalAddress(), tcp.getInetAddress(), false);
            SSLSocket s = (SSLSocket) tls.getSocketFactory().createSocket(tcp, host, port, true);
            Wire.secure(s);
            s.setSoTimeout(12000);
            s.setTcpNoDelay(true);
            s.startHandshake();
            s.setSoTimeout(Wire.TIMEOUT);
            Session session = new Session(tcp, s);
            DataOutputStream out = session.out;
            if (isPhone()) {
                PhoneLink.verifyServer(s, phoneId);
                if (tail != null) TailAccess.check(tail, tcp.getLocalAddress(), tcp.getInetAddress(), false);
                out.writeInt(PhoneLink.READ);
            } else if (tail != null) {
                out.writeInt(Wire.TAIL_MAGIC);
                out.flush();
                Wire.check(session.in);
            } else {
                out.writeInt(Wire.MAGIC);
                out.write(secret);
            }
            send(session, op, path, size);
            ok = true;
            return session;
        } catch (SSLException e) {
            if (isPhone()) throw new IOException("등록한 휴대폰의 인증을 확인할 수 없습니다. 두 기기의 등록 상태를 확인하세요.", e);
            if (tail != null) throw new IOException("Tailscale 상대 기기의 인증서를 확인할 수 없습니다. 기기를 확인하고 다시 연결하세요.", e);
            throw new IOException("상대 기기를 확인할 수 없습니다. 주소와 최신 접속 키를 확인하세요.", e);
        } catch (SocketTimeoutException | SocketException | UnknownHostException | EOFException e) {
            throw new IOException("연결할 수 없습니다. 공유 상태, 주소, 같은 네트워크 또는 Tailscale 연결과 방화벽을 확인하세요.", e);
        } finally {
            if (!ok) try { tcp.close(); } catch (IOException ignored) {}
        }
    }

    private static void send(Session session, int op, String path, long size) throws IOException {
        DataOutputStream out = session.out;
        out.writeByte(op);
        out.writeUTF(path);
        if (op == Wire.PUT) out.writeLong(size);
        out.flush();
        Wire.check(session.in);
    }

    public Listing list(String path) throws IOException {
        try (Session session = request(Wire.LIST, path, 0)) {
            DataInputStream in = session.in;
            String device = in.readUTF();
            boolean readOnly = in.readBoolean();
            int count = in.readInt();
            if (count < 0 || count > Wire.MAX_ENTRIES) throw new IOException("잘못된 폴더 목록입니다.");
            List<Entry> entries = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String name = in.readUTF();
                if (!Wire.name(name)) throw new IOException("잘못된 파일 이름입니다.");
                entries.add(new Entry(name, in.readBoolean(), in.readLong(), in.readLong()));
            }
            return new Listing(device, readOnly, entries);
        }
    }

    public void mkdir(String path) throws IOException {
        request(Wire.MKDIR, path, 0).close();
    }

    public void upload(String path, InputStream data, long size, Progress progress) throws IOException {
        try (Session session = request(Wire.PUT, path, size)) {
            Wire.writeFile(data, session.out, size, progress);
            Wire.check(session.in);
        }
    }

    public static final class Download implements Closeable {
        public final long size;
        public final InputStream stream;
        private final Session session;
        private Download(Session session, long size) {
            this.session = session;
            this.size = size;
            stream = new Wire.Frames(session.in, size);
        }
        @Override public void close() { session.close(); }
    }

    public Download open(String path) throws IOException {
        Session session = request(Wire.GET, path, 0);
        try {
            long size = session.in.readLong();
            if (size < -1) throw new IOException("잘못된 파일 크기입니다.");
            return new Download(session, size);
        } catch (IOException e) {
            session.close();
            throw e;
        }
    }

    public void download(String path, OutputStream out, Progress progress) throws IOException {
        try (Download file = open(path)) {
            byte[] buffer = new byte[Wire.CHUNK];
            long bytes = 0;
            int n;
            while ((n = file.stream.read(buffer)) != -1) {
                out.write(buffer, 0, n);
                bytes += n;
                if (progress != null) progress.update(bytes, file.size);
            }
        }
    }
}
