package app.sendwich;

import java.net.*;
import java.nio.file.*;
import java.io.*;
import java.util.*;
import java.nio.charset.StandardCharsets;

/** An isolated loopback-only share for the Android emulator (host 10.0.2.2). */
public class Interop {
    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            Peer peer = new Peer(args[0], "");
            Listing listing = peer.list("");
            System.out.println("Connected with Android: " + listing.entries.size() + " fixture files.");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            peer.download("Generated.txt", out, null);
            if (!out.toString(StandardCharsets.UTF_8).trim().equals("Android-to-Windows-test-only"))
                throw new IOException("Fixture mismatch");
            System.out.println("PASS Android-generated data -> Windows memory");
            String dir = "Test-" + UUID.randomUUID().toString().substring(0,8);
            peer.mkdir(dir);
            String path = dir + "/test-file.bin";
            byte[] bytes = new byte[1024*1024 + 123];
            new Random(6).nextBytes(bytes);
            peer.upload(path, new ByteArrayInputStream(bytes), bytes.length, null);
            if (peer.list(dir).entries.size() != 1) throw new IOException("Upload mismatch");
            out.reset();
            peer.download(path, out, null);
            if (!Arrays.equals(bytes,out.toByteArray())) throw new IOException("Round trip mismatch");
            System.out.println("PASS Windows -> Android -> Windows synthetic 1MiB+123 byte roundtrip");
            try { peer.upload(path, new ByteArrayInputStream(bytes), bytes.length, null); }
            catch (IOException expected) {
                System.out.println("PASS Duplicate rejected: "+expected.getMessage());
                return;
            }
            throw new IOException("Duplicate accepted");
        }
        Identity id = Identity.create();
        String key = ShareServer.newKey(id.certificate());
        try (var s = new ShareServer(id.tls(),new DiskStore(Path.of("build/interop")), "Desktop test",false,key)) {
            int port = s.bind(new InetSocketAddress("127.0.0.1",47821));
            System.out.println("sendwich://10.0.2.2:"+port+"#"+key);
            Thread.sleep(1200000);
        }
    }
}
