package app.sendwich;

import java.io.*;
import java.net.Socket;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A return path over connections opened only by the original client. The client
 * authenticates the server on every connection. Its own share key stays local.
 * Control messages only request one data channel; all file commands still pass
 * through the regular read-only, path and store checks on the sharing device.
 */
final class Duplex implements Closeable {
    private static final int CONTROL_TIMEOUT = 45000;
    private static final int MAX_PENDING = 6;
    private final ShareServer owner;
    final Peer direct;
    final Peer back;
    private final int authMode;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<Peer.Session> active = new HashSet<>();
    private final Map<String, Slot> pending = new HashMap<>();
    private final Semaphore available = new Semaphore(MAX_PENDING);
    private volatile Peer.Session control;
    private volatile Thread heartbeat;
    volatile boolean ready;

    private static final class Slot {
        final CountDownLatch assigned = new CountDownLatch(1);
        Peer.Session channel;
        boolean abandoned;
    }

    Duplex(ShareServer owner, Peer direct) {
        this.owner = owner;
        this.direct = direct;
        back = null;
        authMode = 0;
    }

    Duplex(ShareServer owner, String address, int authMode) {
        this.owner = owner;
        this.authMode = authMode;
        direct = null;
        back = new Peer(address, this);
    }

    // The request UUID selects the session even if two clients share a source IP.
    // A data socket must also use its control connection's route and authentication.
    boolean matches(Socket raw, int mode) {
        Peer.Session session = control;
        return session != null && ready && !closed.get() && back != null && mode == authMode
            && raw.getInetAddress().equals(session.tcp.getInetAddress())
            && raw.getLocalAddress().equals(session.tcp.getLocalAddress());
    }

    private static IOException ended() { return new IOException("양방향 연결이 끝났습니다. 다시 연결하세요."); }

    private synchronized void register(Peer.Session session) throws IOException {
        if (closed.get()) {
            session.abort();
            throw ended();
        }
        active.add(session);
    }

    private synchronized void remove(Peer.Session session) { active.remove(session); }

    private synchronized void markReady() throws IOException {
        if (closed.get()) throw ended();
        ready = true;
    }

    // Initiator side. The control channel is opened synchronously, before reporting success.
    void connect() throws IOException {
        if (closed.get()) throw ended();
        control = direct.request(Wire.LINK, "return", 0);
        register(control);
        control.socket.setSoTimeout(CONTROL_TIMEOUT);
        markReady();
        ShareServer.daemon("Sendwich return requests", this::serveRequests).start();
    }

    private void serveRequests() {
        try {
            while (!closed.get()) {
                String token = control.in.readUTF();
                if (token.isEmpty()) {
                    answer("");
                    continue;
                }
                if (token.length() != 36 || !Wire.name(token)) break;
                if (!available.tryAcquire()) { answer(token); continue; }
                try {
                    owner.execute(() -> provide(token));
                } catch (RejectedExecutionException e) {
                    available.release();
                    answer(token);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // End the return session but keep the independently shared folder available.
        } finally { close(); }
    }

    private void answer(String token) throws IOException {
        synchronized (control.out) {
            control.out.writeUTF(token);
            control.out.flush();
        }
    }

    private void provide(String token) {
        Peer.Session session = null;
        try {
            if (closed.get()) return;
            session = direct.request(Wire.CHANNEL, token, 0);
            register(session);
            int op = session.in.readUnsignedByte();
            String path = session.in.readUTF();
            if (!closed.get()) owner.dispatch(session, op, path);
        } catch (IOException | RuntimeException e) {
            if (session == null && !closed.get()) {
                try { answer(token); } catch (IOException ignored) { close(); }
            }
        } finally {
            if (session != null) { session.close(); remove(session); }
            available.release();
        }
    }

    // Listener side. Keep the control socket free of file data, even during long transfers.
    void accept(Peer.Session session) throws IOException {
        control = session;
        register(session);
        session.socket.setSoTimeout(CONTROL_TIMEOUT);
        synchronized (session.out) {
            session.out.writeByte(0);
            markReady();
            session.out.flush();
        }
        heartbeat = ShareServer.daemon("Sendwich keepalive", () -> {
            try {
                while (!closed.get()) {
                    Thread.sleep(15000);
                    requestChannel("");
                }
            } catch (IOException | InterruptedException ignored) { close(); }
        });
        heartbeat.start();
        owner.changed();
        while (!closed.get()) {
            String failedToken = session.in.readUTF();
            if (failedToken.isEmpty()) continue;
            synchronized (this) {
                Slot slot = pending.remove(failedToken);
                if (slot != null) slot.assigned.countDown();
            }
        }
    }

    private void requestChannel(String token) throws IOException {
        synchronized (control.out) {
            if (closed.get()) throw ended();
            control.out.writeUTF(token);
            control.out.flush();
        }
    }

    Peer.Session open() throws IOException {
        Slot slot = new Slot();
        String token;
        synchronized (this) {
            if (closed.get() || !ready || back == null) throw ended();
            if (pending.size() >= MAX_PENDING) throw new IOException("진행 중인 전송이 많습니다. 잠시 후 다시 시도하세요.");
            token = owner.reserveChannel(this);
            pending.put(token, slot);
        }
        boolean handedOff = false;
        try {
            try { requestChannel(token); }
            catch (IOException e) { close(); throw ended(); }
            if (!slot.assigned.await(22, TimeUnit.SECONDS))
                throw new IOException("상대 기기의 응답이 늦습니다. 다시 시도하세요.");
            synchronized (this) {
                if (closed.get()) throw ended();
                if (slot.channel == null) throw new IOException("전송 연결을 열지 못했습니다. 잠시 후 다시 시도하세요.");
                handedOff = true;
                return slot.channel;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ended();
        } finally {
            owner.releaseChannel(token, this);
            synchronized (this) {
                pending.remove(token);
                if (!handedOff) {
                    slot.abandoned = true;
                    if (slot.channel != null) slot.channel.abort();
                }
            }
        }
    }

    void attach(Peer.Session channel, String token) throws IOException {
        Slot slot;
        synchronized (this) {
            if (closed.get() || !ready || back == null) throw ended();
            slot = pending.remove(token);
            if (slot == null) throw ended();
            register(channel);
        }
        try {
            channel.out.writeByte(0);
            channel.out.flush();
            synchronized (this) {
                if (closed.get() || slot.abandoned) throw ended();
                slot.channel = channel;
                slot.assigned.countDown();
            }
            // Keep the listener's socket owner alive until Peer finishes with this channel.
            channel.finished.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            slot.assigned.countDown();
            remove(channel);
        }
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        Thread clock = heartbeat;
        if (clock != null) clock.interrupt();
        List<Peer.Session> sessions;
        synchronized (this) {
            ready = false;
            for (Map.Entry<String, Slot> entry : pending.entrySet()) {
                owner.releaseChannel(entry.getKey(), this);
                entry.getValue().assigned.countDown();
            }
            pending.clear();
            sessions = new ArrayList<>(active);
            active.clear();
        }
        for (Peer.Session session : sessions) session.abort();
        owner.release(this);
    }
}
