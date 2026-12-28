package app.sendwich;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Persistent endpoints are distinct from the live VPN identity of a single listener. */
final class AutoSharePolicy {
    final String local;
    final List<String> remotes;

    AutoSharePolicy(String local, List<String> remotes) throws IOException {
        if (!TailAccess.isTail(local) || remotes == null) throw invalid();
        List<String> checked = new ArrayList<>(2);
        for (String ip : remotes) {
            if (checked.size() == 2 || !TailAccess.isTail(ip) || local.equals(ip) || checked.contains(ip))
                throw invalid();
            checked.add(ip);
        }
        if (checked.isEmpty()) throw invalid();
        this.local = local;
        this.remotes = Collections.unmodifiableList(checked);
    }

    private static IOException invalid() {
        return new IOException("자동 공유할 다른 Tailscale 기기를 한 대 또는 두 대 선택하세요.");
    }

    interface LiveRoute {
        // Return null unless the current VPN owns this local address and routes to the remote.
        String identity(InetAddress local, InetAddress remote);
    }

    TailAccess incomingOnly(String expected, LiveRoute route) {
        return new TailAccess() {
            @Override public void bind(Socket socket, InetAddress remote) throws IOException {
                throw denied();
            }

            @Override public void verify(InetAddress here, InetAddress remote, boolean incoming) throws IOException {
                if (!incoming || !TailAccess.isTail(here) || !TailAccess.isTail(remote)
                        || !local.equals(here.getHostAddress()) || !remotes.contains(remote.getHostAddress())
                        || expected == null || expected.isEmpty() || !expected.equals(route.identity(here, remote)))
                    throw denied();
            }
        };
    }

    private static IOException denied() {
        return new IOException("휴대폰에서 자동 공유를 허용한 Tailscale 기기와 연결 상태를 확인하세요.");
    }
}
