package app.sendwich;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Keystore holds the private identity. Saved IPs are routing hints only, never proof of trust. */
final class PhoneBook {
    private static final String PAUSE = "paused";
    private static final String PREFIX = "certificate.";
    private static final String TAIL = "tailscale.";
    private PhoneBook() {}

    static final class Record {
        final String id, name, ip, lan, tail;
        private final PhoneRoutes routes;
        private Record(String id, PhoneRoutes routes) {
            this.id = id;
            this.routes = routes;
            name = routes.name;
            ip = routes.preferred();
            lan = routes.lan;
            tail = routes.tail;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("trusted-phones", Context.MODE_PRIVATE);
    }

    private static boolean valid(String id) {
        return id != null && id.matches("[0-9a-f]{64}");
    }

    private static Record record(String id, Map<String,?> entries) {
        if (!valid(id)) return null;
        PhoneRoutes routes = PhoneRoutes.read(entries.get(PREFIX + id), entries.get(TAIL + id));
        return routes == null ? null : new Record(id, routes);
    }

    static synchronized Record get(Context context, String id) {
        return record(id, prefs(context).getAll());
    }

    static synchronized List<Record> list(Context context) {
        List<Record> result = new ArrayList<>();
        Map<String,?> entries = prefs(context).getAll();
        for (String key : entries.keySet()) {
            if (!key.startsWith(PREFIX)) continue;
            Record r = record(key.substring(PREFIX.length()), entries);
            if (r != null) result.add(r);
        }
        Collections.sort(result, (a,b) -> a.name.equals(b.name) ? a.id.compareTo(b.id) : a.name.compareTo(b.name));
        return result;
    }

    static List<String> ids(Context context) {
        List<String> result = new ArrayList<>();
        for (Record r : list(context)) result.add(r.id);
        return result;
    }

    static synchronized boolean contains(Context context, String id) {
        return get(context, id) != null;
    }

    private static SharedPreferences.Editor write(SharedPreferences prefs, String id, PhoneRoutes routes) {
        SharedPreferences.Editor editor = prefs.edit().putString(PREFIX + id, routes.legacy());
        if (routes.tail.isEmpty() || routes.lan.isEmpty()) editor.remove(TAIL + id);
        else editor.putString(TAIL + id, routes.tail);
        return editor;
    }

    static synchronized boolean save(Context context, String id, String name, String ip) {
        if (!valid(id)) return false;
        Record old = get(context, id);
        PhoneRoutes item = PhoneRoutes.update(old == null ? null : old.routes, name, ip);
        if (item == null) return false;
        SharedPreferences prefs = prefs(context);
        SharedPreferences.Editor edit = write(prefs, id, item);
        if (list(context).isEmpty()) edit.remove(PAUSE);
        if (edit.commit()) return true;
        if (old == null) forget(context, id);
        else write(prefs, id, old.routes).commit();
        return false;
    }

    static synchronized void lastIp(Context context, String id, String ip) {
        Record old = get(context, id);
        if (old == null || old.tail.equals(ip) || old.lan.equals(ip)) return;
        PhoneRoutes routes = PhoneRoutes.update(old.routes, old.name, ip);
        if (routes != null) write(prefs(context), id, routes).apply();
    }

    static synchronized boolean forget(Context context, String id) {
        return valid(id) && prefs(context).edit().remove(PREFIX + id).remove(TAIL + id).commit();
    }

    static boolean paused(Context context) { return prefs(context).getBoolean(PAUSE, false); }

    static synchronized boolean setPaused(Context context, boolean pause) {
        return prefs(context).edit().putBoolean(PAUSE, pause).commit();
    }

    static boolean enabled(Context context) { return !paused(context) && !list(context).isEmpty(); }

    static final class Opened {
        final Peer peer;
        final Listing listing;
        final String path;
        Opened(Peer peer, String path, Listing listing) {
            this.peer = peer;
            this.path = path;
            this.listing = listing;
        }
    }

    private static boolean canUseLan(Context app) {
        return Build.VERSION.SDK_INT < 37 || app.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static Record registered(Context app, String id) throws IOException {
        PhoneRoutes.checkCancelled();
        Record current = get(app, id);
        if (current == null) throw new IOException("등록이 해제된 휴대폰이에요.");
        return current;
    }

    private static DeviceKey device() throws IOException {
        try { return new DeviceKey(); }
        catch (Exception e) { throw new IOException("휴대폰 인증서를 준비할 수 없어요.", e); }
    }

    private static Nearby.SocketBinder lanBinding(Context app, String id, NearbyNetwork wifi,
                                                 boolean exchange) {
        return socket -> {
            PhoneRoutes.checkCancelled();
            if (!contains(app, id) || (exchange && paused(app)) || !canUseLan(app)
                    || !wifi.same(NearbyNetwork.forPhone(app)))
                throw new IOException("네트워크나 휴대폰 등록 상태가 변경됐어요. 내 기기에서 다시 여세요.");
            wifi.bind(socket);
        };
    }

    private static Opened verified(Context app, Peer peer, String id, String ip, String path) throws IOException {
        Listing root = peer.list("");
        if (!root.readOnly || !root.virtualRoot) throw new IOException("읽기 전용 저장소를 확인할 수 없어요.");
        registered(app, id);
        Opened result = new Opened(peer, "", root);
        if (path != null && !path.isEmpty()) {
            try { result = new Opened(peer, path, peer.list(path)); }
            catch (IOException removed) { /* The old directory may no longer exist. */ }
        }
        registered(app, id);
        lastIp(app, id, ip);
        return result;
    }

    private static Opened tryLan(Context app, NearbyNetwork wifi, DeviceKey device, String id, String ip,
                                 String path) throws IOException {
        String endpoint = ip + ":" + PhoneShareService.PORT;
        wifi.checkAddress(endpoint);
        Peer peer = PhoneLink.peer(device.managers, id, endpoint, lanBinding(app, id, wifi, false));
        return verified(app, peer, id, ip, path);
    }

    private static Opened local(Context app, DeviceKey device, String id, String saved, String path) throws IOException {
        registered(app, id);
        if (!canUseLan(app)) throw new IOException("Wi-Fi 연결을 사용하려면 로컬 네트워크 권한을 허용하세요.");
        NearbyNetwork wifi = NearbyNetwork.forPhone(app);
        if (!saved.isEmpty()) {
            try { return tryLan(app, wifi, device, id, saved, path); }
            catch (IOException stale) { registered(app, id); }
        }
        String current = PhoneDiscovery.locate(wifi.lan, PhoneLink.fingerprint(device.certificate), id);
        registered(app, id);
        if (current.isEmpty()) throw new IOException("같은 네트워크에서 등록한 휴대폰을 찾을 수 없어요.");
        return tryLan(app, wifi, device, id, current, path);
    }

    private static Opened tryTail(Context app, AndroidTailAccess.Vpn vpn, DeviceKey device, String id,
                                  String ip, String path) throws IOException {
        if (!TailAccess.isTail(ip)) throw new IOException("상대 휴대폰의 Tailscale IPv4 주소를 확인하세요.");
        if (vpn == null) throw new IOException("휴대폰에서 Tailscale을 켜고 다시 시도하세요.");
        if (ip.equals(vpn.local.getHostAddress())) throw new IOException("내 휴대폰이 아닌 상대의 주소를 입력하세요.");
        try {
            TailAccess route = AndroidTailAccess.phone(app, vpn, () -> contains(app, id));
            Peer peer = PhoneLink.tailPeer(device.managers, id, ip + ":" + PhoneShareService.PORT, route);
            return verified(app, peer, id, ip, path);
        } catch (SecurityException e) {
            throw new IOException("휴대폰의 Tailscale 연결 권한을 확인하세요.", e);
        }
    }

    // Explicit address edits never fall back. Only a successful read using the pinned identity
    // may replace the saved Tailscale endpoint.
    static Opened openTail(Context context, String id, String path, String tailIp) throws IOException {
        Context app = context.getApplicationContext();
        registered(app, id);
        return tryTail(app, AndroidTailAccess.active(app), device(), id, tailIp, path);
    }

    static Opened open(Context context, String id, String path) throws Exception {
        Context app = context.getApplicationContext();
        Record record = registered(app, id);
        DeviceKey device = device();
        AndroidTailAccess.Vpn vpn = record.tail.isEmpty() ? null : AndroidTailAccess.active(app);
        try {
            return record.routes.open(vpn != null,
                    ip -> tryTail(app, vpn, device, id, ip, path),
                    ip -> local(app, device, id, ip, path));
        } catch (IOException | SecurityException failure) {
            registered(app, id);
            if (!canUseLan(app))
                throw new IOException("Tailscale 연결을 확인하거나 Wi-Fi용 로컬 네트워크 권한을 허용하세요.", failure);
            throw new IOException("두 휴대폰에서 Tailscale을 켜거나 같은 Wi-Fi에 연결하고 상대의 자동 공유 상태를 확인하세요.", failure);
        }
    }

    /** Best-effort route synchronization over an authenticated, already-known LAN endpoint only. */
    static void exchange(Context context, String id) {
        Context app = context.getApplicationContext();
        try {
            Record current = registered(app, id);
            if (current.lan.isEmpty() || paused(app) || !canUseLan(app)) return;
            NearbyNetwork wifi = NearbyNetwork.forPhone(app);
            String endpoint = current.lan + ":" + PhoneShareService.PORT;
            wifi.checkAddress(endpoint);
            DeviceKey device = device();
            AndroidTailAccess.Vpn vpn = AndroidTailAccess.active(app);
            String mine = vpn == null ? "" : vpn.local.getHostAddress();
            String remote = PhoneLink.exchange(device.managers, id, endpoint,
                    lanBinding(app, id, wifi, true), mine);
            if (!TailAccess.isTail(remote) || remote.equals(mine) || !wifi.same(NearbyNetwork.forPhone(app))) return;
            synchronized (PhoneBook.class) {
                Record now = registered(app, id);
                if (!paused(app) && current.lan.equals(now.lan) && current.tail.equals(now.tail))
                    lastIp(app, id, remote);
            }
        } catch (Exception unavailable) {
            // Legacy versions, revocation, network changes or interruption leave existing hints alone.
        }
    }
}
