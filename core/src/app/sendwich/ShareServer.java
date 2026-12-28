package app.sendwich;

import java.io.*;
import java.net.*;
import java.security.*;
import java.security.cert.Certificate;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import javax.net.ssl.*;

public final class ShareServer implements Closeable {
    private static final int MAX_LINKS = 16;
    private final SSLContext tls;
    private final Store store;
    private final String deviceName;
    private final boolean readOnly;
    private final byte[] secret;
    private final Nearby nearby;
    private final PhoneLink phone;
    private final Set<Socket> live = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    // Each incoming control connection can occupy a worker for the whole session.
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 12 + MAX_LINKS, 20, TimeUnit.SECONDS,
        new SynchronousQueue<Runnable>(), r -> daemon("Sendwich transfer", r));
    private volatile ServerSocket listener;
    // Keep registrations ordered for legacy incoming(). No network I/O or callbacks under this lock.
    private final Set<Duplex> links = new LinkedHashSet<>();
    private final ConcurrentMap<String, Duplex> channels = new ConcurrentHashMap<>();
    private volatile Runnable onLinkChanged;
    private volatile BooleanSupplier canReceive = () -> true;
    private volatile TailAccess tail;

    public ShareServer(SSLContext tls, Store store, String deviceName, boolean readOnly, String key) {
        nearby = null;
        phone = null;
        this.tls = tls;
        this.store = store;
        this.deviceName = deviceName;
        this.readOnly = readOnly;
        try {
            secret = Arrays.copyOfRange(Wire.parse(key), 16, 32);
        } catch (IOException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** Separate LAN exchange. Neither the manual share key nor Tailscale grants access here. */
    ShareServer(Nearby nearby, SSLContext tls, Store store, String deviceName, boolean readOnly) {
        phone = null;
        this.tls = tls;
        this.store = store;
        this.deviceName = deviceName;
        this.readOnly = readOnly;
        this.nearby = Objects.requireNonNull(nearby);
        secret = null;
    }

    /** Own listener, mutual TLS on both LAN and VPN, no ordinary share credentials. */
    ShareServer(PhoneLink phone, SSLContext tls, Store store, String deviceName) {
        this.phone = Objects.requireNonNull(phone);
        this.tls = tls;
        this.store = store;
        this.deviceName = deviceName;
        readOnly = true;
        nearby = null;
        secret = null;
    }

    /** Restricted desktop login share. No LAN credential exists for this server. */
    private ShareServer(SSLContext tls, Store store, String deviceName, TailAccess restricted) {
        phone = null;
        nearby = null;
        this.tls = tls;
        this.store = store;
        this.deviceName = deviceName;
        readOnly = true;
        secret = null;
        tail = Objects.requireNonNull(restricted);
    }

    static ShareServer automatic(SSLContext tls, Store store, String deviceName, TailAccess restricted) {
        return new ShareServer(tls, store, deviceName, restricted);
    }

    public static String newKey(Certificate cert) {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        System.arraycopy(Wire.pin(cert), 0, bytes, 0, 16);
        return Wire.encode(bytes);
    }

    public static List<String> addresses() {
        Set<String> ips = new LinkedHashSet<>();
        try {
            Enumeration<NetworkInterface> nets = NetworkInterface.getNetworkInterfaces();
            while (nets != null && nets.hasMoreElements()) {
                NetworkInterface net = nets.nextElement();
                if (!net.isUp()) continue;
                for (InetAddress addr : Collections.list(net.getInetAddresses())) {
                    if (Wire.local(addr) && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress())
                        ips.add(addr.getHostAddress());
                }
            }
        } catch (SocketException | SecurityException ignored) {}
        List<String> sorted = new ArrayList<>(ips);
        sorted.sort(Comparator.comparing(ip -> !TailAccess.isTail(ip)));
        return sorted;
    }

    static Thread daemon(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    public void setOnLinkChanged(Runnable listener) { onLinkChanged = listener; }
    public void setCanReceive(BooleanSupplier available) { canReceive = available; }
    public void setTailAccess(TailAccess access) {
        if (secret == null) throw new IllegalStateException("Restricted Tailscale policy");
        tail = access;
    }

    void changed() {
        Runnable notify = onLinkChanged;
        if (notify != null) {
            try { notify.run(); } catch (RuntimeException ignored) {}
        }
    }
    void execute(Runnable task) { workers.execute(task); }
    void release(Duplex pair) {
        synchronized (links) {
            if (!links.remove(pair)) return;
        }
        changed();
    }
    String reserveChannel(Duplex pair) {
        String token;
        do { token = UUID.randomUUID().toString(); } while (channels.putIfAbsent(token, pair) != null);
        return token;
    }
    void releaseChannel(String token, Duplex pair) { channels.remove(token, pair); }

    public List<Peer> incomingPeers() {
        List<Peer> peers = new ArrayList<>();
        synchronized (links) {
            for (Duplex link : links) if (link.ready && link.back != null) peers.add(link.back);
        }
        return peers;
    }
    public Peer incoming() {
        synchronized (links) {
            for (Duplex link : links) if (link.ready && link.back != null) return link.back;
        }
        return null;
    }
    private Duplex find(Peer peer) {
        if (peer != null) synchronized (links) {
            for (Duplex link : links) if (link.direct == peer || link.back == peer) return link;
        }
        return null;
    }
    public boolean isIncoming(Peer peer) {
        Duplex current = find(peer);
        return current != null && current.ready && current.back == peer;
    }
    public boolean linkedTo(Peer peer) {
        Duplex current = find(peer);
        return current != null && current.ready && current.direct == peer;
    }

    private boolean reserve(Duplex next) throws IOException {
        synchronized (links) {
            if (!listening()) throw new IOException("내 공유를 먼저 시작하세요.");
            if (next.direct != null) {
                for (Duplex link : links) {
                    if (link.direct == next.direct && link.ready) return false;
                    if (link.direct != null && link.direct.address.equalsIgnoreCase(next.direct.address))
                        throw new IOException("이 기기와 이미 양방향으로 연결 중입니다.");
                }
            }
            if (links.size() >= MAX_LINKS)
                throw new IOException("동시에 양방향으로 연결할 수 있는 기기는 최대 " + MAX_LINKS + "대입니다.");
            links.add(next);
            return true;
        }
    }

    public void link(Peer peer) throws IOException {
        if (phone != null || peer.isPhone()) throw new IOException("등록한 휴대폰에는 직접 연결하세요.");
        if (nearby != null || peer.isNearby()) throw new IOException("주변 기기에서는 각자 공유를 열어 연결하세요.");
        if (secret == null) throw new IOException("자동 공유는 지정한 기기에서 연결을 시작하세요.");
        if (peer.isReverse() || (!peer.isKeyless() && MessageDigest.isEqual(secret, Arrays.copyOfRange(Wire.parse(peer.key), 16, 32))))
            throw new IOException("이미 양방향으로 연결됐거나 같은 기기입니다.");
        Duplex next = new Duplex(this, peer);
        if (!reserve(next)) return;
        try {
            next.connect();
            if (find(peer) != next || !next.ready) throw new IOException("양방향 연결을 중지했습니다.");
            changed();
        } catch (IOException | RuntimeException e) {
            next.close();
            throw e;
        }
    }
    public void unlink(Peer peer) {
        Duplex current = find(peer);
        if (current != null) current.close();
    }
    public void unlink() {
        List<Duplex> snapshot;
        synchronized (links) { snapshot = new ArrayList<>(links); }
        for (Duplex link : snapshot) link.close();
    }

    public synchronized int start(int port) throws IOException {
        return bind(new InetSocketAddress("0.0.0.0", port));
    }

    synchronized int bind(InetSocketAddress address) throws IOException {
        if (listener != null || workers.isShutdown()) throw new IOException("공유를 새로 시작해 주세요.");
        if ((nearby != null && !nearby.local.equals(address.getAddress()))
                || (phone != null && !phone.local.equals(address.getAddress())))
            throw new IOException("선택한 내부망 주소로만 공유할 수 있습니다.");
        if (phone == null && nearby == null && secret == null && !TailAccess.isTail(address.getAddress()) &&
                (address.getAddress() == null || !address.getAddress().isLoopbackAddress()))
            throw new IOException("Tailscale 주소를 확인해 주세요.");
        ServerSocket socket = new ServerSocket();
        try {
            socket.bind(address, 32);
        } catch (IOException e) {
            socket.close();
            throw new IOException("포트 " + address.getPort() + "을 열 수 없습니다. 다른 공유가 실행 중인지 확인하세요.", e);
        }
        listener = socket;
        daemon("Sendwich listener", () -> accept(socket)).start();
        return socket.getLocalPort();
    }

    boolean listening() {
        ServerSocket socket = listener;
        return socket != null && !socket.isClosed();
    }

    private void accept(ServerSocket server) {
        while (!server.isClosed()) {
            try {
                Socket raw = server.accept();
                if (!Wire.local(raw.getInetAddress()) || !Wire.local(raw.getLocalAddress())
                        || (nearby != null && !nearby.accepts(raw.getLocalAddress(), raw.getInetAddress()))
                        || (phone != null && !phone.accepts(raw))) {
                    raw.close();
                    continue;
                }
                live.add(raw);
                try {
                    workers.execute(() -> serve(raw));
                } catch (RejectedExecutionException e) {
                    live.remove(raw);
                    raw.close();
                }
            } catch (IOException e) {
                if (!server.isClosed()) close();
            }
        }
    }

    private void serve(Socket raw) {
        try (Socket accepted = raw;
             SSLSocket socket = (SSLSocket) tls.getSocketFactory().createSocket(accepted,
                 raw.getInetAddress().getHostAddress(), raw.getPort(), true)) {
            socket.setUseClientMode(false);
            if (phone != null) socket.setNeedClientAuth(true);
            Wire.secure(socket);
            socket.setSoTimeout(12000);
            socket.setTcpNoDelay(true);
            socket.startHandshake();
            if (phone != null && !phone.accepts(raw)) return;
            Peer.Session session = new Peer.Session(raw, socket);
            DataInputStream in = session.in;
            DataOutputStream out = session.out;
            int mode = in.readInt();
            if (phone != null) {
                if (mode == PhoneLink.REGISTER) {
                    phone.register(session);
                } else if (mode == PhoneLink.EXCHANGE) {
                    phone.exchange(session);
                } else if (mode == PhoneLink.READ) {
                    int op = in.readUnsignedByte();
                    String path = in.readUTF();
                    socket.setSoTimeout(Wire.TIMEOUT);
                    dispatch(session, op, path);
                }
                return;
            }
            if (nearby != null && mode == Nearby.PAIR) {
                nearby.pair(session);
                return;
            }
            if (!authenticate(in, out, raw.getLocalAddress(), raw.getInetAddress(), mode)) return;
            socket.setSoTimeout(Wire.TIMEOUT);
            int op = in.readUnsignedByte();
            String path = in.readUTF();
            if (nearby != null && (op == Wire.LINK || op == Wire.CHANNEL)) {
                reject(out, "주변 기기에서는 각자 공유를 열어 연결하세요.");
                return;
            }
            if (op == Wire.LINK && path.equals("return")) {
                if (!canReceive.getAsBoolean()) {
                    reject(out, "상대 기기가 지금 양방향 연결을 받을 수 없습니다.");
                    return;
                }
                Duplex next = new Duplex(this, raw.getInetAddress().getHostAddress(), mode);
                try { reserve(next); }
                catch (IOException e) { reject(out, e.getMessage()); return; }
                try { next.accept(session); } finally { next.close(); }
            } else if (op == Wire.CHANNEL) {
                Duplex current = channels.get(path);
                if (current == null || !current.matches(raw, mode)) reject(out, "양방향 연결이 종료되었습니다.");
                else current.attach(session, path);
            } else dispatch(session, op, path);
        } catch (IOException | RuntimeException ignored) {
            // Disconnects, invalid TLS and timeouts are isolated to this request.
        } finally {
            live.remove(raw);
        }
    }

    boolean authenticate(DataInputStream in, DataOutputStream out, InetAddress local, InetAddress remote) throws IOException {
        return authenticate(in, out, local, remote, in.readInt());
    }

    private boolean authenticate(DataInputStream in, DataOutputStream out, InetAddress local, InetAddress remote, int mode) throws IOException {
        if (phone != null) return false;
        if (nearby != null) {
            if (mode != Wire.MAGIC || !nearby.accepts(local, remote)) return false;
            byte[] token = new byte[16];
            in.readFully(token);
            if (nearby.authorized(remote, token)) return true;
            reject(out, "주변 기기 연결이 만료됐습니다. 다시 연결하세요.");
            return false;
        }
        if (mode == Wire.TAIL_MAGIC) {
            try {
                TailAccess.check(tail, local, remote, true);
            } catch (IOException e) {
                String message = e.getClass() == IOException.class ? e.getMessage() : null;
                reject(out, message != null && message.length() <= 240 ? message : "Tailscale 기기를 확인할 수 없습니다.");
                return false;
            }
            out.writeByte(0);
            out.flush();
            return true;
        }
        if (mode != Wire.MAGIC || secret == null) return false;
        byte[] given = new byte[16];
        in.readFully(given);
        if (MessageDigest.isEqual(secret, given)) return true;
        reject(out, "접속 키가 다르거나 만료되었습니다. 새 키를 확인하세요.");
        return false;
    }

    void dispatch(Peer.Session session, int op, String path) throws IOException {
        DataInputStream in = session.in;
        DataOutputStream out = session.out;
        boolean streaming = false;
        try {
            Wire.path(path, op == Wire.LIST);
            if (phone != null && ((op != Wire.GET && op != Wire.LIST) || !phone.authorizeRead(session)))
                throw new IOException("등록한 휴대폰의 읽기 권한을 확인하세요.");
            if (readOnly && (op == Wire.MKDIR || op == Wire.PUT))
                throw new IOException("읽기 전용으로 공유된 폴더입니다.");
            switch (op) {
                case Wire.LIST: {
                    List<Entry> list = new ArrayList<>();
                    for (Entry item : store.list(path)) {
                        if (Wire.name(item.name)) list.add(item);
                        if (list.size() > Wire.MAX_ENTRIES) throw new IOException("한 폴더에 파일이 너무 많습니다.");
                    }
                    streaming = true;
                    out.writeByte(0);
                    out.writeUTF(deviceName);
                    out.writeBoolean(readOnly);
                    out.writeInt(list.size());
                    for (Entry entry : list) {
                        out.writeUTF(entry.name);
                        out.writeBoolean(entry.dir);
                        out.writeLong(entry.size);
                        out.writeLong(entry.modified);
                    }
                    break;
                }
                case Wire.GET: {
                    long length = store.size(path);
                    try (InputStream file = store.open(path)) {
                        streaming = true;
                        out.writeByte(0);
                        out.writeLong(length);
                        out.flush();
                        Wire.writeFile(file, out, length, null);
                    }
                    break;
                }
                case Wire.PUT: {
                    long size = in.readLong();
                    if (size < -1) throw new IOException("잘못된 파일 크기입니다.");
                    store.checkUpload(path);
                    out.writeByte(0);
                    out.flush();
                    store.save(path, new Wire.Frames(in, size), size);
                    out.writeByte(0);
                    break;
                }
                case Wire.MKDIR:
                    store.mkdir(path);
                    out.writeByte(0);
                    break;
                default:
                    throw new IOException("지원하지 않는 요청입니다.");
            }
            out.flush();
        } catch (IOException | RuntimeException e) {
            if (!streaming) {
                String msg = e.getClass() == IOException.class ? e.getMessage() : null;
                reject(out, msg != null && msg.length() <= 240 ? msg : "공유 폴더의 권한, 파일 이름과 남은 공간을 확인하세요.");
            }
        }
    }

    static void reject(DataOutputStream out, String message) throws IOException {
        out.writeByte(1);
        out.writeUTF(message);
        out.flush();
    }

    @Override public void close() {
        synchronized (this) {
            try { if (listener != null) listener.close(); } catch (IOException ignored) {}
            workers.shutdownNow();
        }
        unlink();
        for (Socket s : live) try { s.close(); } catch (IOException ignored) {}
    }
}
