package app.sendwich;

import java.io.*;
import java.net.*;
import java.util.*;

/** Optional live Android UI test. Only synthetic, read-only entries. No filesystem access. */
public final class TailFixture implements Store {
    @Override public List<Entry> list(String path) throws IOException {
        if (path.equals("")) return List.of(new Entry("Sendwich-Test", true, 0, 0));
        if (path.equals("Sendwich-Test")) return List.of(new Entry("Tailscale-OK.txt", false, 0, 0));
        throw new IOException();
    }
    @Override public long size(String path) { return 0; }
    @Override public InputStream open(String path) { return InputStream.nullInputStream(); }
    @Override public void mkdir(String path) throws IOException { throw new IOException(); }
    @Override public void save(String path, InputStream data, long size) throws IOException { throw new IOException(); }

    public static void main(String[] args) throws Exception {
        DesktopTailAccess policy = new DesktopTailAccess();
        var state = policy.status();
        if (args.length != 1 || !state.require(args[0]).online()) throw new IOException("Test phone not online");
        var identity = Identity.create();
        try (ShareServer server = new ShareServer(identity.tls(), new TailFixture(), "Sendwich Test", true,
                ShareServer.newKey(identity.certificate()))) {
            server.setTailAccess((local, remote, incoming) -> {
                if (!remote.getHostAddress().equals(args[0])) throw new IOException();
                policy.verify(local, remote, incoming);
                System.out.println("PASS keyless Tailscale connection from expected phone");
            });
            int port = server.bind(new InetSocketAddress(state.ip(), 0));
            System.out.println("READY " + port);
            Thread.sleep(90000);
        }
    }
}
