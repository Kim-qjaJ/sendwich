package app.sendwich;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Optional loopback check for the idle heartbeat and simultaneous folder navigation. */
public final class DuplexSoak {
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Path.of("build"), "duplex-idle-");
        try {
            Identity id = Identity.create();
            String keyA = ShareServer.newKey(id.certificate()), keyB = ShareServer.newKey(id.certificate());
            try (ShareServer a = new ShareServer(id.tls(), new DiskStore(dir), "A", true, keyA);
                 ShareServer b = new ShareServer(id.tls(), new DiskStore(dir), "B", true, keyB)) {
                var loop = new InetSocketAddress("127.0.0.1", 0);
                a.bind(loop);
                Peer direct = new Peer("127.0.0.1:" + b.bind(loop), keyB);
                direct.list("");
                a.link(direct);
                Peer reverse = b.incoming();
                if (reverse == null || !"A".equals(reverse.list("").device)) throw new AssertionError("no reverse");
                Thread.sleep(49000);
                if (reverse != b.incoming() || !a.linkedTo(direct)) throw new AssertionError("idle link lost");
                System.out.println("PASS idle connection survived 49 seconds");
                ExecutorService pool = Executors.newFixedThreadPool(4);
                try {
                    List<Future<Boolean>> results = new ArrayList<>();
                    for (int i = 0; i < 48; i++) results.add(pool.submit(() -> reverse.list("").entries.isEmpty()));
                    for (Future<Boolean> f : results) if (!f.get(12, TimeUnit.SECONDS)) throw new AssertionError();
                    System.out.println("PASS 48 parallelized reverse listings");
                } finally { pool.shutdownNow(); }
            }
        } finally { Files.deleteIfExists(dir); }
    }
}
