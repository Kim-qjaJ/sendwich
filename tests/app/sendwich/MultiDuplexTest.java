package app.sendwich;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static app.sendwich.Integration.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Multiple peers on the same IP deliberately force session-level channel routing. */
final class MultiDuplexTest {
    private static final class Device implements AutoCloseable {
        final ShareServer server;
        final String address, key;
        final Path root;
        Device(Identity identity, Path dir, String name, boolean readOnly) throws IOException {
            root = Files.createDirectory(dir.resolve(name));
            Files.writeString(root.resolve("marker"), name);
            key = ShareServer.newKey(identity.certificate());
            server = new ShareServer(identity.tls(), new DiskStore(root), name, readOnly, key);
            address = "127.0.0.1:" + server.bind(new InetSocketAddress("127.0.0.1", 0));
        }
        Peer peer() throws IOException { return new Peer(address, key); }
        @Override public void close() { server.close(); }
    }

    static void run(Path dir) throws Exception {
        Identity identity = Identity.create();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try (Device phone = new Device(identity, dir, "Phone", false);
             Device pc = new Device(identity, dir, "PC", true);
             Device mac = new Device(identity, dir, "Mac", false);
             Device tablet = new Device(identity, dir, "Tablet", true)) {
            Peer windows = pc.peer(), mini = mac.peer(), tabletToPC = pc.peer(), pcToMac = mac.peer();
            phone.server.link(windows);
            Peer pcToPhone = pc.server.incoming();
            phone.server.link(mini);
            Peer macToPhone = mac.server.incoming();
            tablet.server.link(tabletToPC);
            pc.server.link(pcToMac);
            check(phone.server.linkedTo(windows) && phone.server.linkedTo(mini)
                && pc.server.linkedTo(pcToMac) && pc.server.isIncoming(pcToPhone),
                "one device keeps multiple outgoing and simultaneous incoming links");
            check(pc.server.incomingPeers().size() == 2 && mac.server.incomingPeers().size() == 2
                && pc.server.incoming() == pcToPhone && mac.server.incoming() == macToPhone,
                "incoming snapshots preserve order and the first active peer");
            Peer pcToTablet = pc.server.incomingPeers().get(1), macToPC = mac.server.incomingPeers().get(1);
            check(pcToTablet.address.equals(pcToPhone.address) && !pcToTablet.id.equals(pcToPhone.id)
                && pc.server.isIncoming(pcToTablet) && !pc.server.isIncoming(macToPC),
                "same-IP return peers retain separate identities");
            phone.server.link(windows);
            rejects("duplicate endpoint on one initiator", () -> phone.server.link(pc.peer()));
            check(pc.server.incomingPeers().size() == 2, "duplicate login leaves both sessions intact");

            Map<Peer, String> routes = Map.of(windows, "PC", mini, "Mac", pcToPhone, "Phone",
                macToPhone, "Phone", pcToTablet, "Tablet", macToPC, "PC");
            List<Future<Boolean>> transfers = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                for (var route : routes.entrySet()) {
                    transfers.add(pool.submit(() -> {
                        Peer p = route.getKey();
                        return p.list("").device.equals(route.getValue())
                            && new String(read(p, "marker"), UTF_8).equals(route.getValue());
                    }));
                }
            }
            for (Future<Boolean> transfer : transfers)
                if (!transfer.get(30, TimeUnit.SECONDS)) throw new AssertionError("crossed peer data");
            check(true, "concurrent same-path downloads and listings route to the correct peer");
            pcToPhone.mkdir("sent");
            rejects("second return route stays read-only", () -> pcToTablet.mkdir("sent"));
            check(Files.isDirectory(phone.root.resolve("sent")) && Files.notExists(tablet.root.resolve("sent")),
                "per-device permissions and writes remain independent");

            phone.server.unlink(windows);
            await("one outgoing disconnect removes only its own return pair",
                () -> !pc.server.isIncoming(pcToPhone) && pc.server.incoming() == pcToTablet);
            rejects("disconnected reverse peer is invalid", () -> pcToPhone.list(""));
            check(phone.server.linkedTo(mini) && "Phone".equals(macToPhone.list("").device)
                && "Tablet".equals(pcToTablet.list("").device) && windows.list("").readOnly,
                "unrelated sessions and direct access remain available");
            phone.server.link(windows);
            Peer reopened = pc.server.incomingPeers().get(1);
            pc.server.unlink(pcToPhone);
            check(reopened != pcToPhone && pc.server.isIncoming(reopened), "late disconnect cannot remove a new pair");
            pc.server.unlink(pcToTablet);
            await("selective receiver disconnect preserves other connections",
                () -> !tablet.server.linkedTo(tabletToPC) && pc.server.incoming() == reopened
                    && pc.server.linkedTo(pcToMac));

            // Stall an incoming handshake, unlink it locally before acceptance, then allow
            // it to finish. It must never give the remote endpoint a working return path.
            CountDownLatch waiting = new CountDownLatch(1), proceed = new CountDownLatch(1);
            tablet.server.setCanReceive(() -> {
                waiting.countDown();
                try { return proceed.await(8, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            });
            Peer pending = tablet.peer();
            Future<Boolean> attempt = pool.submit(() -> {
                try { phone.server.link(pending); return false; }
                catch (IOException expected) { return true; }
            });
            check(waiting.await(8, TimeUnit.SECONDS), "new link reaches handshake alongside two existing ones");
            phone.server.unlink(pending);
            proceed.countDown();
            check(attempt.get(8, TimeUnit.SECONDS) && !phone.server.linkedTo(pending),
                "pending outgoing link can be individually cancelled");
            await("late receiver grant is revoked", () -> tablet.server.incoming() == null);
            check(phone.server.linkedTo(windows) && phone.server.linkedTo(mini),
                "pending cancellation does not affect established links");

            pc.close();
            await("stopping a share closes its incoming and outgoing connections",
                () -> !phone.server.linkedTo(windows) && !mac.server.isIncoming(macToPC));
            check(phone.server.linkedTo(mini) && mac.server.isIncoming(macToPhone)
                && macToPhone.list("sent").entries.isEmpty(), "third device remains connected after shutdown");
            phone.server.unlink();
            await("unlink all releases remaining sessions", () -> mac.server.incomingPeers().isEmpty());
        } finally { pool.shutdownNow(); }
    }
}
