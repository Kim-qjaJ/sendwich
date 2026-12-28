package app.sendwich;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** One instance per share. A decision is valid only for that VPN, local IP and remote IP. */
final class TailApproval {
    static final class Request {
        final String ip;
        private final long deadline;
        private boolean allowed;

        Request(String ip, long timeout) {
            this.ip = ip;
            deadline = System.nanoTime() + timeout;
        }
    }

    private final Set<String> accepted = new LinkedHashSet<>();
    private final Runnable changed;
    private final long timeout;
    private String vpn;
    private Request pending;
    private boolean closed;

    TailApproval(Runnable changed, long timeoutMillis) {
        this.changed = changed;
        timeout = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    }

    synchronized Request pending() { return pending; }
    synchronized String approved() { return String.join(", ", accepted); }
    synchronized boolean allows(String current, String remote) {
        return !closed && current != null && current.equals(vpn) && accepted.contains(remote);
    }

    private void reset() {
        pending = null;
        accepted.clear();
        notifyAll();
        changed.run();
    }

    synchronized void close() {
        closed = true;
        reset();
    }

    synchronized void networkChanged(String current) {
        if (closed || java.util.Objects.equals(current, vpn)) return;
        vpn = current;
        reset();
    }

    // A button captured for an expired request must never authorize a later one.
    synchronized void decide(Request request, boolean allow) {
        if (closed || request == null || request != pending) return;
        request.allowed = allow && request.deadline - System.nanoTime() > 0;
        if (request.allowed) accepted.add(request.ip);
        pending = null;
        notifyAll();
        changed.run();
    }

    synchronized void require(String current, String remote) throws IOException {
        if (closed || current == null) throw new IOException("공유가 종료되었거나 Tailscale이 끊겼어요.");
        networkChanged(current);
        if (accepted.contains(remote)) return;
        if (pending != null) throw new IOException("휴대폰에서 다른 연결 요청을 확인 중이에요.");
        Request request = new Request(remote, timeout);
        pending = request;
        changed.run();
        try {
            while (pending == request) {
                long left = request.deadline - System.nanoTime();
                if (left <= 0) break;
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
            if (!request.allowed || !allows(current, remote))
                throw new IOException("휴대폰에서 연결을 허용하지 않았어요. 다시 연결한 뒤 ‘내 폴더 공유’에서 요청을 확인하세요.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("연결 요청이 취소됐어요.", e);
        } finally {
            if (pending == request) decide(request, false);
        }
    }
}
