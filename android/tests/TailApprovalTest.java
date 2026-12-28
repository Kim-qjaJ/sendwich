package app.sendwich;

import java.io.IOException;
import java.util.concurrent.*;

/** Host-side approval tests. No Android APIs, sockets or device needed. */
public final class TailApprovalTest {
    private static final String VPN = "17/100.90.1.1", OTHER_VPN = "42/100.90.1.1";
    private static final String PC = "100.90.1.2", MAC = "100.90.1.3";
    private static int checks;

    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
        checks++;
        System.out.println("PASS " + name);
    }

    private static boolean probe(TailApproval gate, String vpn, String ip) {
        try {
            gate.require(vpn, ip);
            return true;
        } catch (IOException expected) {
            return false;
        }
    }

    private static TailApproval.Request next(TailApproval gate, Semaphore events) throws InterruptedException {
        for (;;) {
            if (!events.tryAcquire(2, TimeUnit.SECONDS)) throw new AssertionError("No approval requested");
            TailApproval.Request request = gate.pending();
            if (request != null) return request;
        }
    }

    public static void main(String[] args) throws Exception {
        Semaphore events = new Semaphore(0);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        TailApproval gate = new TailApproval(events::release, 3000);
        try {
            check(!probe(gate, null, PC), "no VPN");
            Future<Boolean> first = worker.submit(() -> probe(gate, VPN, PC));
            TailApproval.Request request = next(gate, events);
            check(request.ip.equals(PC) && gate.approved().isEmpty(), "awaits approval for this IP");
            check(!probe(gate, VPN, MAC), "another request cannot displace pending approval");
            gate.decide(request, true);
            check(first.get(1, TimeUnit.SECONDS), "first explicit approval");
            check(probe(gate, VPN, PC) && gate.pending() == null, "same VPN and same IP reuse approval");
            check(!gate.allows(OTHER_VPN, PC) && !gate.allows(VPN, MAC)
                    && !gate.allows("17/100.90.1.4", PC), "approval scoped to both endpoint IPs and network");

            Future<Boolean> other = worker.submit(() -> probe(gate, VPN, MAC));
            TailApproval.Request second = next(gate, events);
            gate.decide(request, true);
            check(gate.pending() == second && !gate.approved().contains(MAC), "stale button cannot approve another IP");
            gate.decide(second, false);
            check(!other.get(1, TimeUnit.SECONDS) && gate.approved().equals(PC), "denial preserves earlier approval");

            Future<Boolean> again = worker.submit(() -> probe(gate, OTHER_VPN, PC));
            TailApproval.Request third = next(gate, events);
            check(gate.approved().isEmpty(), "new VPN handle requires a fresh approval");
            gate.decide(request, true);
            check(gate.pending() == third, "stale button cannot approve same IP on another VPN");
            gate.networkChanged(null);
            check(!again.get(1, TimeUnit.SECONDS), "VPN loss aborts pending request");

            Future<Boolean> last = worker.submit(() -> probe(gate, VPN, PC));
            TailApproval.Request fourth = next(gate, events);
            gate.close();
            gate.decide(fourth, true);
            check(!last.get(1, TimeUnit.SECONDS) && !probe(gate, VPN, PC), "share stop revokes and wakes waiters");
            TailApproval fresh = new TailApproval(() -> {}, 40);
            check(!probe(fresh, VPN, PC) && fresh.pending() == null && fresh.approved().isEmpty(),
                    "new share forgets approvals and times out safely");
        } finally {
            gate.close();
            worker.shutdownNow();
        }
        System.out.println("Approval tests: " + checks + " passed");
    }
}
