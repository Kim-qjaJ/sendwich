package app.sendwich;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;

/** Select a physical IPv4 LAN even while Tailscale is the app's default network. */
final class NearbyNetwork {
    final LanDiscovery.Lan lan;
    private final Network network;
    private final ConnectivityManager manager;
    private final boolean systemRoute;
    private ConnectivityManager.NetworkCallback callback;
    private WifiManager.MulticastLock multicast;

    private NearbyNetwork(ConnectivityManager manager, Network network, LanDiscovery.Lan lan) {
        this(manager, network, lan, false);
    }

    private NearbyNetwork(ConnectivityManager manager, Network network, LanDiscovery.Lan lan, boolean systemRoute) {
        this.manager = manager;
        this.network = network;
        this.lan = lan;
        this.systemRoute = systemRoute;
    }

    // Some VPNs prohibit selecting a different Android Network even for split-tunnel
    // destinations. Keep the Wi-Fi source and subnet checks, and let Android route them.
    static NearbyNetwork forPhone(Context app) throws IOException {
        NearbyNetwork wifi = find(app);
        Network active = wifi.manager.getActiveNetwork();
        NetworkCapabilities caps = active == null ? null : wifi.manager.getNetworkCapabilities(active);
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return wifi;
        return new NearbyNetwork(wifi.manager, wifi.network,
                new LanDiscovery.Lan(wifi.lan.local, wifi.lan.prefix), true);
    }

    static NearbyNetwork find(Context app) throws IOException {
        ConnectivityManager manager = app.getSystemService(ConnectivityManager.class);
        for (Network network : manager.getAllNetworks()) {
            NetworkCapabilities caps = manager.getNetworkCapabilities(network);
            if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    || !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) continue;
            LinkProperties properties = manager.getLinkProperties(network);
            if (properties == null) continue;
            for (LinkAddress address : properties.getLinkAddresses()) {
                if (!address.getAddress().isSiteLocalAddress()) continue;
                try {
                    LanDiscovery.Lan lan = new LanDiscovery.Lan(address.getAddress(), address.getPrefixLength(),
                            network::bindSocket);
                    return new NearbyNetwork(manager, network, lan);
                } catch (IOException ignored) { /* Try the next address. */ }
            }
        }
        // Some devices only show the VPN to ConnectivityManager.
        for (LanDiscovery.Lan item : LanDiscovery.networks()) {
            NetworkInterface nic = NetworkInterface.getByInetAddress(item.local);
            if (nic != null && nic.getName().matches("(wlan|eth)[0-9]+"))
                return new NearbyNetwork(manager, null, item);
        }
        throw new IOException("Wi-Fi 또는 유선 네트워크에 연결하고 다시 찾아보세요.");
    }

    boolean same(NearbyNetwork other) {
        return systemRoute == other.systemRoute && lan.local.equals(other.lan.local) && lan.prefix == other.lan.prefix
                && (network == null || network.equals(other.network));
    }

    void checkAddress(String address) throws IOException {
        if (!address.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}:[0-9]{1,5}"))
            throw new IOException("상대 화면에 표시된 주소와 포트를 입력하세요.");
        int split = address.indexOf(':');
        String host = address.substring(0, split);
        byte[] bytes = new byte[4];
        String[] parts = host.split("\\.");
        for (int i = 0; i < 4; ++i) bytes[i] = (byte)Integer.parseInt(parts[i]);
        InetAddress ip = InetAddress.getByAddress(bytes);
        int port = Integer.parseInt(address.substring(split + 1));
        if (!ip.getHostAddress().equals(host) || !lan.other(ip) || port < 1024 || port > 65535)
            throw new IOException("같은 네트워크의 다른 기기에서 주소와 포트를 확인하세요.");
    }

    void bind(Socket socket) throws IOException {
        if (network != null && !systemRoute) network.bindSocket(socket);
        socket.bind(new InetSocketAddress(lan.local, 0));
    }

    void watch(Context app, Runnable lost) {
        try {
            WifiManager wifi = app.getSystemService(WifiManager.class);
            if (wifi != null) {
                multicast = wifi.createMulticastLock("Sendwich:nearby");
                multicast.acquire();
            }
        } catch (RuntimeException ignored) { multicast = null; }
        try {
            callback = new ConnectivityManager.NetworkCallback() {
                @Override public void onLost(Network previous) {
                    if (network == null || previous.equals(network)) lost.run();
                }
                @Override public void onLinkPropertiesChanged(Network changed, LinkProperties properties) {
                    if (!changed.equals(network)) return;
                    for (LinkAddress link : properties.getLinkAddresses())
                        if (link.getAddress().equals(lan.local) && link.getPrefixLength() == lan.prefix) return;
                    lost.run();
                }
            };
            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build();
            manager.registerNetworkCallback(request, callback, new Handler(Looper.getMainLooper()));
        } catch (RuntimeException ignored) { callback = null; }
    }

    void close() {
        if (callback != null) {
            try { manager.unregisterNetworkCallback(callback); } catch (RuntimeException ignored) {}
            callback = null;
        }
        if (multicast != null) {
            try { if (multicast.isHeld()) multicast.release(); } catch (RuntimeException ignored) {}
            multicast = null;
        }
    }
}
