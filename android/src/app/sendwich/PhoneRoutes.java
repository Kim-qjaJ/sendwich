package app.sendwich;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.regex.Pattern;

/** Routing hints for one certificate. Neither an address nor a device name grants access. */
final class PhoneRoutes {
    private static final Pattern PRIVATE = Pattern.compile(
            "(?:10\\.(?:0|[1-9][0-9]{0,2})|172\\.(?:1[6-9]|2[0-9]|3[01])|192\\.168)"
                    + "(?:\\.(?:0|[1-9][0-9]{0,2})){2}");

    final String name, lan, tail;

    private PhoneRoutes(String name, String lan, String tail) {
        this.name = name;
        this.lan = lan;
        this.tail = tail;
    }

    static boolean isLan(String ip) {
        if (ip == null || ip.length() > 15 || !PRIVATE.matcher(ip).matches()) return false;
        for (String part : ip.split("\\.")) if (Integer.parseInt(part) > 255) return false;
        return true;
    }

    static PhoneRoutes read(Object raw, Object extraTail) {
        // 0.8 records are "address\nname". A second preference can never create a registration.
        if (!(raw instanceof String)) return null;
        String value = (String)raw;
        int split = value.indexOf('\n');
        if (split < 7 || split > 15 || value.length() > 109) return null;
        String ip = value.substring(0, split);
        String name = value.substring(split + 1);
        String tail = extraTail instanceof String && TailAccess.isTail((String)extraTail) ? (String)extraTail : "";
        if (isLan(ip)) return new PhoneRoutes(label(name), ip, tail);
        if (TailAccess.isTail(ip)) return new PhoneRoutes(label(name), "", ip);
        return null;
    }

    private static String label(String name) {
        String clean = name == null ? "" : name.replaceAll("[\\p{C}\\p{Zl}\\p{Zp}]", "").trim();
        return clean.isEmpty() || clean.length() > 80 ? "Android" : clean;
    }

    static PhoneRoutes update(PhoneRoutes previous, String name, String ip) {
        if (TailAccess.isTail(ip))
            return new PhoneRoutes(label(name), previous == null ? "" : previous.lan, ip);
        if (isLan(ip))
            return new PhoneRoutes(label(name), ip, previous == null ? "" : previous.tail);
        return null;
    }

    String legacy() { return (lan.isEmpty() ? tail : lan) + "\n" + name; }
    String preferred() { return tail.isEmpty() ? lan : tail; }

    interface Attempt<T> { T run(String address) throws IOException; }

    static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("연결을 취소했어요.");
    }

    /** The Wi-Fi attempt also performs LAN rediscovery when there is no saved LAN hint. */
    <T> T open(boolean vpnReady, Attempt<T> viaTail, Attempt<T> viaLan) throws IOException {
        checkCancelled();
        if (vpnReady && !tail.isEmpty()) {
            try { return viaTail.run(tail); }
            catch (IOException unavailable) { checkCancelled(); }
        }
        return viaLan.run(lan);
    }
}
