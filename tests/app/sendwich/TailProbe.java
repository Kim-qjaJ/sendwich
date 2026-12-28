package app.sendwich;

import java.net.InetAddress;

/** Optional live CLI integration check. Does not open a share or contact a peer. */
public class TailProbe {
    public static void main(String[] args) throws Exception {
        DesktopTailAccess tail = new DesktopTailAccess();
        DesktopTailAccess.State state = tail.status();
        if (state.ip().isEmpty()) throw new AssertionError("Missing active Tailscale interface or CLI status");
        int verified = 0;
        int online = 0;
        for (var device : state.devices().values()) {
            tail.verify(InetAddress.getByName(state.ip()), InetAddress.getByName(device.ip()), true);
            verified++;
            if (device.online()) online++;
        }
        System.out.println("PASS active Tailscale adapter, same-owner status and whois matches: " + verified + ", online: " + online);
    }
}
