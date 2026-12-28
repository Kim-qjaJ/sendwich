package app.sendwich;

import java.io.IOException;
import java.net.*;

/** Platform authentication on the actual transport. The address range alone never grants access. */
public interface TailAccess {
    void verify(InetAddress local, InetAddress remote, boolean incoming) throws IOException;
    default void bind(Socket socket, InetAddress remote) throws IOException {}

    static boolean isTail(InetAddress ip) {
        if (!(ip instanceof Inet4Address)) return false;
        byte[] b = ip.getAddress();
        return b[0] == 100 && (b[1] & 192) == 64 &&
            !(b[1] == 100 && b[2] == 100 && b[3] == 100);
    }

    static boolean isTail(String ip) {
        if (ip == null || "100.100.100.100".equals(ip) || !ip.matches("100(\\.(0|[1-9][0-9]{0,2})){3}"))
            return false;
        String[] parts = ip.split("\\.");
        int subnet = Integer.parseInt(parts[1]);
        return subnet >= 64 && subnet < 128 && Integer.parseInt(parts[2]) < 256 && Integer.parseInt(parts[3]) < 256;
    }

    static void check(TailAccess access, InetAddress local, InetAddress remote, boolean incoming) throws IOException {
        if (access == null || !isTail(local) || !isTail(remote) || local.equals(remote))
            throw new IOException("기기 간 Tailscale 연결을 확인하세요. 내부망에서는 접속 키가 필요합니다.");
        access.verify(local, remote, incoming);
    }
}
