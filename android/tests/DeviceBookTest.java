package app.sendwich;

import java.util.List;

/** State-only tests. No sockets are opened and no real device details are used. */
public final class DeviceBookTest {
    private static final TailAccess UNUSED = (a, b, c) -> { throw new AssertionError("unexpected socket"); };

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    public static void main(String[] args) throws Exception {
        DeviceBook book = new DeviceBook();
        Peer desktop = new Peer("100.84.0.1", "", UNUSED);
        Peer mac = new Peer("100.84.0.2", "", UNUSED);
        book.add(desktop.address, "Windows", false, true);
        book.add(desktop.address, "duplicate", false, true);
        book.add(mac.address, "Mac", false, true);
        for (String invalid : List.of("100.100.100.100:47821", "192.168.0.1:47821", "100.84.0.3:1",
                "100.84.0.3:47821#test", "host:47821", "100.84.0.3", "100.84.0.3:0", "100.84.0.3:65536")) {
            book.add(invalid, "bad", false, true);
        }
        check(book.saved().size() == 2 && book.count() == 0, "import validation or auto-connect");
        book.remember(desktop, "new name", "C:/Downloads");
        book.remember(mac, "new name", "Users");
        check(book.count() == 2 && book.find(desktop).name.equals("Windows"), "imported name");
        book.remember(desktop, "new name", "C:/Pictures");
        check(book.find(mac).path.equals("Users"), "switch lost folder");

        String key = Wire.encode(new byte[32]);
        Peer lan = new Peer("sendwich://Server.local:47821#" + key, "");
        book.remember(lan, key, "private");
        check(book.find(lan).name.equals("Server.local:47821") && book.find(lan).keyed, "key in bookmark");
        check(book.direct("server.LOCAL:47821") == book.find(lan), "address normalization");

        Peer back1 = new Duplex(null, "100.84.0.3", 0).back;
        Peer back2 = new Duplex(null, "100.84.0.4", 0).back;
        book.incoming(List.of(back1, back2));
        book.remember(back2, "Tablet", "Pictures");
        check(book.count() == 5 && book.saved().size() == 3, "reverse persisted or displaced direct");
        book.incoming(List.of(back2));
        check(book.find(back1) == null && book.find(back2).path.equals("Pictures"), "reverse removal");
        book.disconnect(back2);
        check(book.count() == 3 && book.find(mac).path.equals("Users"), "reverse disconnect");

        Peer renewed = new Peer(desktop.address, "", UNUSED);
        book.remember(renewed, "new name", "C:/Pictures");
        book.disconnect(desktop);
        check(book.find(renewed) != null && book.count() == 3, "stale disconnect");
        DeviceBook.Device pc = book.find(renewed);
        book.forget(pc);
        check(book.direct(pc.address) == pc, "deleted live session");
        book.disconnect(renewed);
        check(book.count() == 2 && book.saved().size() == 3 && book.find(mac).path.equals("Users"),
                "disconnect affected another peer");
        book.forget(pc);
        DeviceBook restarted = new DeviceBook();
        for (DeviceBook.Device d : book.saved()) restarted.add(d.address, d.name, d.keyed, false);
        check(restarted.saved().size() == 2 && restarted.count() == 0 && restarted.direct(pc.address) == null,
                "remembered forgotten or live state");
        check(restarted.direct(lan.address).keyed && !restarted.direct(mac.address).keyed, "lost mode");
        System.out.println("Android multi-device checks passed");
    }
}
