package app.sendwich;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.function.BooleanSupplier;

/** Android hides the VPN owner's identity. Never trust CGNAT address space alone. */
final class AndroidTailAccess implements TailAccess {
    static final class Vpn {
        final Network network;
        final InetAddress local;
        final String identity;
        private final LinkProperties links;

        Vpn(Network network, InetAddress local, LinkProperties links) {
            this.network = network;
            this.local = local;
            this.links = links;
            identity = network.getNetworkHandle() + "/" + local.getHostAddress();
        }

        boolean same(Vpn other) {
            String iface = links.getInterfaceName();
            return other != null && identity.equals(other.identity) && iface != null &&
                    !iface.isEmpty() && iface.equals(other.links.getInterfaceName());
        }

        boolean routesTo(InetAddress remote) {
            if (!TailAccess.isTail(remote) || local.equals(remote)) return false;
            RouteInfo best = null;
            for (RouteInfo route : links.getRoutes()) {
                if (route.matches(remote) && (best == null ||
                        route.getDestination().getPrefixLength() > best.getDestination().getPrefixLength()))
                    best = route;
            }
            return best != null && (Build.VERSION.SDK_INT < 33 || best.getType() == RouteInfo.RTN_UNICAST);
        }
    }

    private final Context app;
    private final TailApproval approval;
    private volatile String bound;

    AndroidTailAccess(Context context, TailApproval approval) {
        app = context.getApplicationContext();
        this.approval = approval;
    }

    // PhoneLink checks the paired certificate separately. Never accept a CGNAT
    // source over another interface, or silently switch VPNs during a read.
    static TailAccess phone(Context context, Vpn expected, BooleanSupplier allowed) {
        Context app = context.getApplicationContext();
        return new TailAccess() {
            private Vpn current(InetAddress remote) throws IOException {
                Vpn vpn = active(app);
                if (vpn == null || expected == null || !vpn.same(expected) ||
                        !vpn.routesTo(remote) || !allowed.getAsBoolean()) throw unavailable();
                return vpn;
            }

            @Override public void bind(Socket socket, InetAddress remote) throws IOException {
                current(remote).network.bindSocket(socket);
            }

            @Override public void verify(InetAddress local, InetAddress remote, boolean incoming) throws IOException {
                if (!current(remote).local.equals(local)) throw unavailable();
            }
        };
    }

    /** Automatic sharing never falls back to manual approval, a LAN key or a different VPN. */
    static TailAccess restricted(Context context, Vpn expected, AutoSharePolicy policy) {
        Context app = context.getApplicationContext();
        return policy.incomingOnly(expected.identity, (local, remote) -> {
            Vpn current = active(app);
            if (current == null || !current.local.equals(local) || !current.routesTo(remote)
                    || !current.network.equals(expected.network)) return null;
            String iface = current.links.getInterfaceName();
            if (iface == null || iface.isEmpty() || !iface.equals(expected.links.getInterfaceName())) return null;
            return current.identity;
        });
    }

    static Vpn active(Context context) {
        try {
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            Network current = manager.getActiveNetwork();
            if (current == null) return null;
            NetworkCapabilities caps = manager.getNetworkCapabilities(current);
            if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null;
            ApplicationInfo tailscale = context.getPackageManager().getApplicationInfo("com.tailscale.ipn", 0);
            if (!tailscale.enabled) return null;
            if (Build.VERSION.SDK_INT >= 30 && caps.getOwnerUid() >= 0 && caps.getOwnerUid() != tailscale.uid)
                return null;
            LinkProperties links = manager.getLinkProperties(current);
            if (links == null) return null;
            InetAddress local = null;
            boolean marker = false;
            for (LinkAddress link : links.getLinkAddresses()) {
                InetAddress address = link.getAddress();
                if (TailAccess.isTail(address)) local = address;
                if (address.getHostAddress().startsWith("fd7a:115c:a1e0:")) marker = true;
            }
            for (InetAddress dns : links.getDnsServers()) {
                if ("100.100.100.100".equals(dns.getHostAddress())) marker = true;
            }
            if (local != null && marker && current.equals(manager.getActiveNetwork()))
                return new Vpn(current, local, links);
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            // The package, network or its properties can disappear during inspection.
        }
        return null;
    }

    private static IOException unavailable() {
        return new IOException("Tailscale 연결을 확인할 수 없어요. 두 기기에서 Tailscale을 켜고 상대의 100.x 주소를 확인하세요.");
    }

    @Override public synchronized void bind(Socket socket, InetAddress remote) throws IOException {
        Vpn vpn = active(app);
        if (approval != null || vpn == null || !vpn.routesTo(remote)
                || (bound != null && !bound.equals(vpn.identity))) throw unavailable();
        vpn.network.bindSocket(socket);
        bound = vpn.identity;
    }

    @Override public void verify(InetAddress local, InetAddress remote, boolean incoming) throws IOException {
        Vpn vpn = active(app);
        if (vpn == null || !vpn.local.equals(local) || !vpn.routesTo(remote)) throw unavailable();
        if (!incoming) {
            if (approval != null || !vpn.identity.equals(bound)) throw unavailable();
            return;
        }
        if (approval == null) throw unavailable();
        String ip = remote.getHostAddress();
        approval.require(vpn.identity, ip);
        // The VPN may have been disconnected or replaced while the screen was waiting.
        Vpn after = active(app);
        if (after == null || !vpn.identity.equals(after.identity) || !after.routesTo(remote)
                || !approval.allows(vpn.identity, ip)) throw unavailable();
    }
}
