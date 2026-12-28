package app.sendwich;

import java.io.Closeable;
import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * A short, opt-in discovery query. Replies are hints only. Address comes from the UDP
 * source, never from the packet body. Access still requires a separate TLS pairing.
 */
final class LanDiscovery implements Closeable {
    private static final int PORT = 47822;
    private static final int FIND = 0x53574601, OFFER = 0x53574f01;
    private static final int HEADER = 20;
    private static final int MAX_NAME = 240;
    private static final int MAX_PACKET = HEADER + 2 + MAX_NAME;
    private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);
    interface SocketRoute { void bind(DatagramSocket socket) throws IOException; }

    static final class Lan {
        final InetAddress local;
        final int prefix;
        private final int address, mask;
        final SocketRoute route;
        Lan(InetAddress local, int prefix) throws IOException {
            this(local, prefix, socket -> {});
        }
        Lan(InetAddress local, int prefix, SocketRoute route) throws IOException {
            if (!(local instanceof Inet4Address) || !local.isSiteLocalAddress() || prefix < 1 || prefix > 30)
                throw new IOException("같은 Wi-Fi에 연결된 기기끼리 사용할 수 있어요.");
            this.local = local;
            this.route = route;
            this.prefix = prefix;
            address = ByteBuffer.wrap(local.getAddress()).getInt();
            mask = -1 << (32 - prefix);
        }
        InetAddress broadcast() throws IOException {
            return InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(address | ~mask).array());
        }
        boolean other(InetAddress ip) {
            if (!(ip instanceof Inet4Address) || !ip.isSiteLocalAddress() || ip.equals(local)) return false;
            int candidate = ByteBuffer.wrap(ip.getAddress()).getInt();
            return ((candidate ^ address) & mask) == 0 && (candidate & ~mask) != 0 && (candidate | mask) != -1;
        }
    }

    static List<Lan> networks() throws IOException {
        List<Lan> result = new ArrayList<>();
        Enumeration<NetworkInterface> list = NetworkInterface.getNetworkInterfaces();
        while (list != null && list.hasMoreElements()) {
            NetworkInterface nic = list.nextElement();
            try {
                if (!nic.isUp() || nic.isLoopback() || nic.isPointToPoint()) continue;
                for (InterfaceAddress a : nic.getInterfaceAddresses()) {
                    if (a.getAddress() instanceof Inet4Address && a.getAddress().isSiteLocalAddress()
                            && a.getNetworkPrefixLength() > 0 && a.getNetworkPrefixLength() <= 30)
                        result.add(new Lan(a.getAddress(), a.getNetworkPrefixLength()));
                }
            } catch (SocketException | SecurityException ignored) { /* Disappeared during enumeration. */ }
        }
        return result;
    }

    static final class Found {
        final String address, name;
        Found(String address, String name) { this.address = address; this.name = name; }
    }

    private final DatagramSocket listener, reply;
    private static InetAddress group() throws IOException {
        return InetAddress.getByAddress(new byte[]{(byte)239,(byte)255,78,22});
    }

    private static byte[] deviceLabel(String name) {
        String clean = name == null ? "" : name.replaceAll("[\\p{C}\\p{Zl}\\p{Zp}]", " ").trim();
        byte[] bytes = clean.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > MAX_NAME || clean.length() > 80)
            return "Android".getBytes(StandardCharsets.UTF_8);
        return bytes;
    }

    LanDiscovery(Lan lan, int port, String name) throws IOException {
        if (port < 1 || port > 65535) throw new IOException("주변 공유 주소를 확인하세요.");
        byte[] label = deviceLabel(name);
        MulticastSocket socket = new MulticastSocket(null);
        try {
            lan.route.bind(socket);
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(PORT));
            try {
                NetworkInterface nic = NetworkInterface.getByInetAddress(lan.local);
                if (nic != null) socket.joinGroup(new InetSocketAddress(group(), PORT), nic);
            } catch (IOException | RuntimeException ignored) { /* Broadcast is independent of multicast. */ }
            listener = socket;
            DatagramSocket sender = new DatagramSocket(null);
            try {
                lan.route.bind(sender);
                sender.bind(new InetSocketAddress(lan.local, 0));
                reply = sender;
            } catch (IOException | RuntimeException e) {
                sender.close();
                throw e;
            }
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
        ShareServer.daemon("Sendwich discovery responder", () -> answer(lan, port, label)).start();
    }

    private void answer(Lan lan, int port, byte[] label) {
        byte[] data = new byte[HEADER + 1];
        long period = System.nanoTime();
        Set<InetAddress> recent = new HashSet<>();
        try {
            while (!listener.isClosed()) {
                DatagramPacket packet = new DatagramPacket(data, data.length);
                listener.receive(packet);
                if (packet.getLength() != HEADER || !lan.other(packet.getAddress())
                        || packet.getPort() < 1024 || ByteBuffer.wrap(data).getInt() != FIND) continue;
                long now = System.nanoTime();
                if (now - period >= 350 * MS) { period = now; recent.clear(); }
                if (recent.size() >= 32 || !recent.add(packet.getAddress())) continue;
                byte[] bytes = ByteBuffer.allocate(HEADER + 2 + label.length).putInt(OFFER)
                        .put(data, 4, HEADER - 4).putShort((short)port).put(label).array();
                try {
                    reply.send(new DatagramPacket(bytes, bytes.length, packet.getAddress(), packet.getPort()));
                } catch (IOException ignored) { /* Client left the network. */ }
            }
        } catch (IOException | SecurityException ignored) {
            // Local network permission or connectivity may be withdrawn.
        } finally { close(); }
    }

    static Found parse(Lan lan, DatagramPacket packet, UUID challenge) {
        int n = packet.getLength();
        if (n <= HEADER + 2 || n > MAX_PACKET || !lan.other(packet.getAddress())) return null;
        ByteBuffer data = ByteBuffer.wrap(packet.getData(), packet.getOffset(), n);
        if (data.getInt() != OFFER || data.getLong() != challenge.getMostSignificantBits()
                || data.getLong() != challenge.getLeastSignificantBits()) return null;
        int port = data.getShort() & 65535;
        if (port < 1024) return null;
        String name;
        try { name = StandardCharsets.UTF_8.newDecoder().decode(data).toString(); }
        catch (CharacterCodingException invalid) { return null; }
        if (name.trim().isEmpty() || name.length() > 80 || name.matches("(?s).*[\\p{C}\\p{Zl}\\p{Zp}].*")) return null;
        return new Found(packet.getAddress().getHostAddress() + ":" + port, name.trim());
    }

    static List<Found> find(Lan lan) throws IOException {
        UUID challenge = UUID.randomUUID();
        byte[] query = ByteBuffer.allocate(HEADER).putInt(FIND).putLong(challenge.getMostSignificantBits())
                .putLong(challenge.getLeastSignificantBits()).array();
        Map<String,Found> result = new LinkedHashMap<>();
        try (MulticastSocket socket = new MulticastSocket(null)) {
            lan.route.bind(socket);
            socket.bind(new InetSocketAddress(lan.local, 0));
            socket.setBroadcast(true);
            boolean multicast = false;
            try {
                NetworkInterface nic = NetworkInterface.getByInetAddress(lan.local);
                if (nic != null) {
                    socket.setNetworkInterface(nic);
                    socket.setTimeToLive(1);
                    multicast = true;
                }
            } catch (IOException | RuntimeException ignored) {}
            byte[] data = new byte[MAX_PACKET + 1];
            for (int round = 0; round < 2; round++) {
                if (Thread.currentThread().isInterrupted()) break;
                boolean sent = false;
                if (multicast) try {
                    socket.send(new DatagramPacket(query, query.length, group(), PORT));
                    sent = true;
                } catch (IOException ignored) {}
                try {
                    socket.send(new DatagramPacket(query, query.length, lan.broadcast(), PORT));
                } catch (IOException e) {
                    if (!sent) throw new IOException("기기 검색이 차단됐어요. 상대방이 알려준 주소로 연결하세요.", e);
                }
                long started = System.nanoTime();
                while (!Thread.currentThread().isInterrupted() && result.size() < 64) {
                    long remaining = 680 * MS - (System.nanoTime() - started);
                    if (remaining <= 0) break;
                    socket.setSoTimeout((int)(remaining / MS) + 1);
                    DatagramPacket incoming = new DatagramPacket(data, data.length);
                    try { socket.receive(incoming); }
                    catch (SocketTimeoutException done) { break; }
                    Found item = parse(lan, incoming, challenge);
                    if (item != null) result.putIfAbsent(incoming.getAddress().getHostAddress(), item);
                }
            }
        }
        return new ArrayList<>(result.values());
    }

    @Override public void close() { listener.close(); reply.close(); }
}
