package app.sendwich;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Main-thread device list. Only direct bookmarks are durable. Paths and peers stay in memory. */
final class DeviceBook {
    static final class Device {
        String address;
        String phoneId = "";
        final boolean incoming;
        String name;
        boolean keyed;
        Peer peer;
        String path = "", error;
        Device(String address, String name, boolean keyed, boolean incoming) {
            this.address = address;
            this.name = label(name, address);
            this.keyed = keyed;
            this.incoming = incoming;
        }

        void clear() {
            peer = null;
            path = "";
            error = null;
        }
    }

    private final Map<String, Device> saved = new LinkedHashMap<>();
    private final Map<String, Device> phones = new LinkedHashMap<>();
    private final Map<Peer, Device> incoming = new LinkedHashMap<>();
    // Nearby addresses refer to temporary invitation ports. Only keep these in memory.
    private final Map<String, Device> nearby = new LinkedHashMap<>();

    static boolean validAddress(String address, boolean imported) {
        if (address == null || !address.matches("[a-zA-Z0-9._-]{1,253}:[0-9]{1,5}")) return false;
        int split = address.indexOf(':');
        int port = Integer.parseInt(address.substring(split + 1));
        return port > 0 && port <= 65535 && (!imported ||
                (port == 47821 && TailAccess.isTail(address.substring(0, split))));
    }

    private static String label(String name, String fallback) {
        if (name == null) return fallback;
        String clean = name.replaceAll("[\\p{Cntrl}\\u202a-\\u202e\\u2066-\\u2069]", " ").trim();
        return clean.isEmpty() || clean.length() > 100 || clean.indexOf('#') >= 0
                || clean.matches(".*S[A-Za-z0-9_-]{43}.*") ? fallback : clean;
    }

    private static String key(String address) { return address.toLowerCase(Locale.ROOT); }

    void add(String address, String name, boolean keyed, boolean imported) {
        if (!validAddress(address, imported)) return;
        String index = key(address);
        if (!saved.containsKey(index)) saved.put(index, new Device(address, name, keyed, false));
    }

    List<Device> saved() { return new ArrayList<>(saved.values()); }
    void phone(String id, String name, String address) {
        Device d = phones.get(id);
        if (d == null) {
            d = new Device(address, name, false, false);
            d.phoneId = id;
            phones.put(id, d);
        }
        d.name = label(name, address);
        d.address = address;
    }
    void retainPhones(List<String> ids) { phones.keySet().retainAll(ids); }
    List<Device> all() {
        List<Device> devices = new ArrayList<>(incoming.values());
        devices.addAll(nearby.values());
        devices.addAll(phones.values());
        devices.addAll(saved.values());
        return devices;
    }

    int count() {
        int n = incoming.size() + nearby.size();
        for (Device device : phones.values()) if (device.peer != null) n++;
        for (Device device : saved.values()) if (device.peer != null) n++;
        return n;
    }

    Device direct(String address) { return saved.get(key(address)); }

    Device nearby(String address) { return nearby.get(key(address)); }

    Device find(Peer peer) {
        if (peer == null) return null;
        if (peer.isReverse()) return incoming.get(peer);
        Device direct = peer.isPhone() ? phones.get(peer.phoneId()) :
                peer.isNearby() ? nearby(peer.address) : direct(peer.address);
        return direct != null && direct.peer == peer ? direct : null;
    }

    void incoming(List<Peer> live) {
        incoming.keySet().retainAll(live);
        for (Peer peer : live) {
            if (!peer.isReverse() || incoming.containsKey(peer)) continue;
            Device device = new Device(peer.address, "상대 기기", false, true);
            device.peer = peer;
            incoming.put(peer, device);
        }
    }

    void remember(Peer peer, String name, String path) {
        Device device;
        if (peer.isReverse()) {
            device = incoming.get(peer);
            if (device == null) return;
            device.name = label(name, peer.address);
        } else if (peer.isPhone()) {
            device = phones.get(peer.phoneId());
            if (device == null) return;
            device.address = peer.address;
            device.peer = peer;
        } else if (peer.isNearby()) {
            device = nearby(peer.address);
            if (device == null || device.peer != peer) device = new Device(peer.address, name, true, false);
            device.peer = peer;
            nearby.put(key(peer.address), device);
        } else {
            add(peer.address, name, !peer.isKeyless(), false);
            device = direct(peer.address);
            if (device == null) throw new IllegalArgumentException("Invalid peer address");
            device.keyed = !peer.isKeyless();
            device.peer = peer;
        }
        device.path = path;
        device.error = null;
    }

    void disconnect(Peer peer) {
        Device device = find(peer);
        if (device != null) {
            if (device.incoming) incoming.remove(peer);
            if (peer.isNearby()) nearby.remove(key(peer.address));
            device.clear();
        }
    }

    void forget(Device target) {
        if (target.peer == null && !target.incoming) saved.remove(key(target.address), target);
    }
}
