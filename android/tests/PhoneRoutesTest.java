package app.sendwich;

import java.io.IOException;
import java.io.InterruptedIOException;

public final class PhoneRoutesTest {
    private static final String LAN = "192.168.43.21";
    private static final String VPN = "100.66.45.2";

    private static void check(boolean result) {
        if (!result) throw new AssertionError();
    }

    private static String unexpected(String address) {
        throw new AssertionError("Unexpected connection to " + address);
    }

    public static void main(String[] args) throws IOException {
        String legacy = LAN + "\n갤럭시";
        PhoneRoutes old = PhoneRoutes.read(legacy, null);
        check(old.legacy().equals(legacy) && old.tail.isEmpty() && old.preferred().equals(LAN));
        check(PhoneRoutes.read(null, VPN) == null);
        check(PhoneRoutes.read("invalid\nphone", VPN) == null);
        check(PhoneRoutes.read(legacy, "192.168.43.1").tail.isEmpty());
        check(PhoneRoutes.read(legacy, Integer.valueOf(1)).tail.isEmpty());
        for (String ip : new String[]{null, "", "10.2.3", "10.01.2.3", "10.256.7.8", "127.0.0.1",
                "172.15.1.2", "172.32.1.1", "192.167.1.1", "192.168.1.1:22", "100.100.100.100",
                "100.63.0.1", "100.128.0.1", "example.com", "10.1.2.3\nfoo"}) {
            check(PhoneRoutes.update(old, "phone", ip) == null);
        }
        for (String ip : new String[]{"10.0.0.1", "172.16.0.2", "172.31.255.254", LAN})
            check(PhoneRoutes.isLan(ip));
        PhoneRoutes added = PhoneRoutes.update(old, old.name, VPN);
        check(added.legacy().equals(legacy) && added.preferred().equals(VPN));
        PhoneRoutes both = PhoneRoutes.read(added.legacy(), added.tail);
        check(both.lan.equals(LAN) && both.tail.equals(VPN));
        PhoneRoutes moved = PhoneRoutes.update(both, "Phone\nA", "10.1.2.3");
        check(moved.name.equals("PhoneA") && moved.tail.equals(VPN) && moved.lan.equals("10.1.2.3"));
        PhoneRoutes changed = PhoneRoutes.update(moved, moved.name, "100.127.1.2");
        check(changed.tail.equals("100.127.1.2") && changed.lan.equals(moved.lan));
        PhoneRoutes only = PhoneRoutes.read(PhoneRoutes.update(null, "B", VPN).legacy(), null);
        check(only.lan.isEmpty() && only.tail.equals(VPN));
        check(PhoneRoutes.update(only, "B", LAN).tail.equals(VPN));

        check(both.open(true, ip -> ip, PhoneRoutesTest::unexpected).equals(VPN));
        check(both.open(false, PhoneRoutesTest::unexpected, ip -> ip).equals(LAN));
        check(old.open(true, PhoneRoutesTest::unexpected, ip -> ip).equals(LAN));
        StringBuilder order = new StringBuilder();
        both.open(true, ip -> {
            order.append(ip);
            throw new IOException("Offline");
        }, ip -> order.append("|").append(ip));
        check(order.toString().equals(VPN + "|" + LAN));
        check(only.open(false, PhoneRoutesTest::unexpected, ip -> ip).isEmpty());
        try {
            both.open(true, ip -> {
                Thread.currentThread().interrupt();
                throw new IOException("Cancelled");
            }, PhoneRoutesTest::unexpected);
            throw new AssertionError("Unexpected retry after cancellation");
        } catch (InterruptedIOException expected) {
            check(Thread.interrupted());
        }
        System.out.println("Phone routing checks passed");
    }
}
