package app.sendwich;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/** Loopback only. No LAN broadcasts, user directories or previously installed shares. */
public final class NearbyTest {
    private static final int WAIT = 8;
    private interface Attempt { void run() throws IOException; }

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    private static void waitFor(BooleanSupplier done, String label) throws InterruptedException {
        long start = System.nanoTime();
        while (!done.getAsBoolean()) {
            if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(WAIT)) throw new AssertionError(label);
            Thread.sleep(10);
        }
    }

    private static void refused(Attempt task, String label) {
        try { task.run(); throw new AssertionError(label); }
        catch (IOException expected) {}
    }

    private static void refused(Future<Peer> task, String label) throws Exception {
        try { task.get(WAIT, TimeUnit.SECONDS); throw new AssertionError(label); }
        catch (ExecutionException failed) {
            if (!(failed.getCause() instanceof IOException)) throw failed;
        }
    }

    private static final class Client {
        final String name;
        final AtomicReference<String> code = new AtomicReference<>();
        final AtomicInteger routed = new AtomicInteger();
        final Future<Peer> result;
        Client(ExecutorService pool, Nearby share, String name) {
            this(pool, share, name, true);
        }
        Client(ExecutorService pool, Nearby share, String name, boolean useBinder) {
            this.name = name;
            String endpoint = "127.0.0.1:" + share.port;
            result = pool.submit(() -> !useBinder ? Nearby.connect(endpoint, name, code::set)
                    : Nearby.connect(endpoint, name, code::set, socket -> {
                routed.incrementAndGet();
                socket.bind(new InetSocketAddress(share.local, 0));
            }));
        }
        Nearby.Request request(Nearby share) throws Exception {
            waitFor(() -> share.pending() != null && code.get() != null, "pairing UI did not appear");
            Nearby.Request r = share.pending();
            check(r.name.equals(name) && r.ip.equals("127.0.0.1"), "unexpected requester");
            check(code.get().matches("[0-9]{8}") && r.code.equals(code.get()), "screen digits differ");
            return r;
        }
        Peer allow(Nearby share) throws Exception {
            share.decide(request(share).id, true);
            Peer p = result.get(WAIT, TimeUnit.SECONDS);
            check(p.isNearby() && !p.isKeyless() && !p.isReverse(), "session type");
            return p;
        }
    }

    static void run(Path root) throws Exception {
        Identity identity = Identity.create();
        String oldKey = ShareServer.newKey(identity.certificate());
        Path room = Files.createTempDirectory(root, "nearby-");
        DiskStore store = new DiskStore(room);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        AtomicInteger events = new AtomicInteger();
        try (Nearby share = new Nearby(identity.tls(), oldKey, store, "Test", false,
                InetAddress.getByName("127.0.0.1"), 24, events::incrementAndGet);
             ShareServer manual = new ShareServer(identity.tls(), store, "Manual", true, oldKey)) {
            String address = "127.0.0.1:" + share.port;
            check(!share.accepts(share.local, InetAddress.getByName("127.0.1.2")), "unrelated subnet");
            check(!share.accepts(share.local, InetAddress.getByName("100.72.10.2")), "Tailscale ingress");
            check(!share.accepts(InetAddress.getByName("127.0.0.2"), share.local), "wrong interface");
            int normalPort = manual.bind(new InetSocketAddress("127.0.0.1", 0));
            String normal = "127.0.0.1:" + normalPort;
            for (String value : Arrays.asList("localhost:47821", "0.0.0.0:1", "100.64.0.2:8", "192.168.1.1:65536",
                    "8.8.8.8:443", "10.1.2.300:8", "10.1.2.3:0", "127.0.0.1", "127.0.0.1:1#abc")) {
                refused(() -> Nearby.connect(value, "Bad", d -> {}), "endpoint validation");
            }
            refused(() -> Nearby.connect(normal, "Bad", d -> {}), "pairing on ordinary server");
            refused(() -> new Peer(address, oldKey).list(""), "ordinary key opened nearby share");
            check(new Peer(normal, oldKey).list("").readOnly, "ordinary auth changed");

            Client denied = new Client(pool, share, "Denied");
            Nearby.Request first = denied.request(share);
            share.decide(first.id, false);
            refused(denied.result, "denied peer approved");
            check(share.approvedCount() == 0, "denial created a grant");

            Client firstClient = new Client(pool, share, "Phone A");
            Nearby.Request next = firstClient.request(share);
            share.decide(first.id, true);
            check(share.pending() == next && !firstClient.result.isDone(), "stale approval won");
            Client secondClient = new Client(pool, share, "Phone B");
            waitFor(() -> secondClient.code.get() != null, "second client blocked");
            check(share.pending() == next, "pending request replaced");
            Thread.sleep(950); // exercise cancellable heartbeat before accepting
            Peer a = firstClient.allow(share), b = secondClient.allow(share);
            check(!a.key.equals(b.key) && !a.key.equals(oldKey) && share.approvedCount() == 2, "grant isolation");
            refused(() -> new Peer(normal, a.key).list(""), "nearby grant opened manual share");
            refused(() -> manual.link(a), "nearby outgoing link");
            refused(() -> manual.link(new Peer(a.address, a.key)), "nearby incoming link");
            byte[] body = new byte[150000];
            new Random(3).nextBytes(body);
            a.upload("test.bin", new ByteArrayInputStream(body), body.length, null);
            check(!a.list("").readOnly && b.list("").entries.size() == 1, "file visibility");
            List<Future<byte[]>> transfers = new ArrayList<>();
            for (Peer p : List.of(a, b)) transfers.add(pool.submit(() -> {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                p.download("test.bin", out, null);
                return out.toByteArray();
            }));
            for (Future<byte[]> task : transfers)
                check(Arrays.equals(body, task.get(WAIT, TimeUnit.SECONDS)), "simultaneous downloads");
            check(firstClient.routed.get() >= 3 && secondClient.routed.get() >= 3, "paired route reused");
            refused(() -> b.upload("test.bin", new ByteArrayInputStream(body), body.length, null), "overwrite");
            refused(() -> b.list("../"), "unsafe path accepted");

            Client cancelled = new Client(pool, share, "Cancelled");
            cancelled.request(share);
            cancelled.result.cancel(true);
            waitFor(() -> share.pending() == null, "cancelled request remained pending");
            check(share.approvedCount() == 2, "unexpected credential after cancellation");
            Client stopped = new Client(pool, share, "Stopped");
            stopped.request(share);
            share.close();
            refused(stopped.result, "stop failed to cancel");
            check(share.approvedCount() == 0 && share.pending() == null && events.get() > 0, "close state");
            refused(() -> a.list(""), "access after stop");
            try (Nearby nextRoom = new Nearby(identity.tls(), oldKey, store, "Next", true,
                    share.local, 24, null)) {
                refused(() -> new Peer("127.0.0.1:" + nextRoom.port, b.key).list(""), "old token reused");
                Peer read = new Client(pool, nextRoom, "PC", false).allow(nextRoom);
                check(read.list("").readOnly, "read-only listing");
                refused(() -> read.mkdir("blocked"), "read-only mutation");
            }
            System.out.println("PASS nearby pairing, cancellation, concurrent transfers, scope and revocation");
        } finally {
            pool.shutdownNow();
            Files.deleteIfExists(room.resolve("test.bin"));
            Files.deleteIfExists(room);
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("sendwich-nearby-");
        try { run(root); } finally { Files.deleteIfExists(root); }
    }
}
