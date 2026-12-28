package app.sendwich;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Certificate-pinned phone sharing. Wi-Fi and VPN sockets have separate lifetimes. */
public final class PhoneShareService extends Service {
    static final int PORT = 47823;
    private static final String STOP = "app.sendwich.PAUSE_PHONES";
    private static final String CHANNEL = "registered-phones";
    static final String SHOW = "app.sendwich.SHOW_PHONES";
    private static final int NOTICE = 3;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable expire = () -> {
        if (!adding()) finishAdding();
    };
    private static volatile long until;
    private static volatile long enrollment;
    static volatile long completed = -1;
    private static volatile boolean outgoing;
    static Runnable observer;
    static String status = "";
    private static PhoneShareService active;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Runnable refresh = this::refreshListener;
    private volatile Route lan, tail;
    private DeviceKey key;
    private Store store;
    private boolean stopped, starting, watching;
    private final Runnable exchangeAll = () -> {
        if (!lanReady() || !PhoneBook.enabled(this)) return;
        for (String id : PhoneBook.ids(this)) exchange(id);
    };
    private final ConnectivityManager.NetworkCallback watcher = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network n) { schedule(); }
        @Override public void onLost(Network n) { schedule(); }
        @Override public void onLinkPropertiesChanged(Network n, android.net.LinkProperties links) { schedule(); }
        private void schedule() {
            if (!stopped) {
                MAIN.removeCallbacks(refresh);
                MAIN.postDelayed(refresh, 250);
            }
        }
    };

    static boolean permitted(Context c) { return SharedVolumes.allowed(c, false); }

    static boolean localAllowed(Context c) {
        return Build.VERSION.SDK_INT < 37 ||
                c.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean adding() { return until > SystemClock.elapsedRealtime(); }
    static long window() { return enrollment; }
    static boolean lanReady() { return active != null && active.lan != null && active.lan.link.listening(); }
    static boolean tailReady() { return active != null && active.tail != null && active.tail.link.listening(); }
    static boolean ready() { return lanReady() || tailReady(); }
    static String address() { return lanReady() ? active.lan.link.local.getHostAddress() : ""; }
    static String tailAddress() { return tailReady() ? active.tail.link.local.getHostAddress() : ""; }
    static String transports() {
        return tailReady() ? (lanReady() ? "Tailscale · Wi-Fi" : "Tailscale") : (lanReady() ? "Wi-Fi" : "");
    }

    static PhoneLink.Request pending() {
        if (!adding() || confirming()) return null;
        PhoneLink.Request vpn = tailReady() ? active.tail.link.pending() : null;
        return vpn != null ? vpn : lanReady() ? active.lan.link.pending() : null;
    }
    static boolean confirming() {
        return (tailReady() && active.tail.link.confirming()) || (lanReady() && active.lan.link.confirming());
    }

    static void decide(String id, boolean allow) {
        if (!adding()) return;
        PhoneLink.Request r = pending();
        if (r == null || !r.id.equals(id)) return;
        boolean vpn = TailAccess.isTail(r.ip);
        PhoneLink link = vpn ? active.tail.link : active.lan.link;
        link.decide(id, allow);
        Route other = vpn ? active.lan : active.tail;
        if (allow && other != null) other.link.cancelPending();
    }

    private void cancelPending() {
        if (lan != null) lan.link.cancelPending();
        if (tail != null) tail.link.cancelPending();
    }

    // Only exchange hints with known, certificate-pinned peers. Never scan the tailnet.
    static void exchange(String id) {
        PhoneShareService service = active;
        if (service == null || !lanReady() || !PhoneBook.enabled(service)) return;
        service.worker.execute(() -> {
            PhoneBook.Record before = PhoneBook.get(service, id);
            if (before == null || before.lan.isEmpty() || Thread.currentThread().isInterrupted()) return;
            PhoneBook.exchange(service, id);
            PhoneBook.Record after = PhoneBook.get(service, id);
            if (after != null && !before.tail.equals(after.tail)) MAIN.post(PhoneShareService::changed);
        });
    }

    static void begin(Context context) {
        if (adding() || !permitted(context) || PhoneBook.paused(context)) return;
        synchronized (PhoneShareService.class) {
            enrollment++;
            outgoing = false;
            until = SystemClock.elapsedRealtime() + 180000;
        }
        MAIN.removeCallbacks(expire);
        MAIN.postDelayed(expire, 180100);
        status = "";
        resume(context);
        changed();
    }

    static void setOutgoing(boolean sending) {
        outgoing = sending;
        if (sending && active != null) active.cancelPending();
    }

    static void finishAdding() {
        synchronized (PhoneShareService.class) {
            until = 0;
            outgoing = false;
            enrollment++;
        }
        MAIN.removeCallbacks(expire);
        if (active != null) {
            active.cancelPending();
            active.refreshListener();
            if (active != null) active.update();
        }
        changed();
    }

    static synchronized boolean record(Context c, long round, String id, String name, String ip) {
        if (!adding() || round != enrollment || !permitted(c) || PhoneBook.paused(c)) return false;
        if (!PhoneBook.save(c, id, name, ip)) return false;
        completed = round;
        until = 0;
        MAIN.post(() -> {
            if (round == enrollment) finishAdding();
            else changed();
            if (!TailAccess.isTail(ip)) MAIN.postDelayed(() -> exchange(id), 650);
        });
        return true;
    }

    static void resume(Context context) {
        if (!adding() && !PhoneBook.enabled(context)) return;
        if (active != null) { active.refreshListener(); return; }
        try {
            context.startForegroundService(new Intent(context, PhoneShareService.class));
        } catch (RuntimeException e) {
            status = "백그라운드 시작이 제한됐어요. 앱을 다시 열어 주세요.";
            changed();
        }
    }

    static void pause(Context context, boolean pause) {
        boolean saved = PhoneBook.setPaused(context, pause);
        if (pause) {
            finishAdding();
            if (active != null) active.shutdown();
        } else resume(context);
        if (!saved) status = "설정 저장에 실패했어요. 저장 공간을 확인하세요.";
        changed();
    }

    static void remove(Context context, String id) {
        boolean ok = PhoneBook.forget(context, id);
        if (active != null) {
            // Drop outstanding requests immediately, including any in-flight reads.
            active.closeListener();
            active.refreshListener();
        }
        if (!ok) status = "등록 삭제를 저장할 수 없어요. 저장 공간을 확인하세요.";
        changed();
    }

    private static void changed() {
        if (observer != null) observer.run();
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "휴대폰 자동 공유", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, NOTICE,
                new Intent(this, MainActivity.class).setAction(SHOW), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent pause = PendingIntent.getService(this, NOTICE,
                new Intent(this, PhoneShareService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        String line = adding() ? (pending() != null ? "휴대폰 등록 요청을 확인하세요" : "새 휴대폰 등록 대기 중")
                : ready() ? transports() + " · 등록한 휴대폰 " + PhoneBook.list(this).size() + "대 · 읽기 전용"
                : "휴대폰 자동 공유 대기 중";
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.status)
                .setContentTitle("센드위치 · 휴대폰 자동 공유").setContentText(line).setContentIntent(open)
                .setOngoing(true).setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_PRIVATE)
                .addAction(new Notification.Action.Builder(null, "휴대폰 공유 중지", pause).build()).build();
    }

    private void update() {
        if (stopped) return;
        getSystemService(NotificationManager.class).notify(NOTICE, notification());
        changed();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            if (PhoneBook.list(this).isEmpty()) finishAdding(); else pause(this, true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!adding() && !PhoneBook.enabled(this)) { stopSelf(); return START_NOT_STICKY; }
        try {
            if (Build.VERSION.SDK_INT >= 29)
                startForeground(NOTICE, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            else startForeground(NOTICE, notification());
        } catch (RuntimeException e) {
            status = "휴대폰 자동 공유를 시작할 수 없어요. 앱 실행 권한을 확인하세요.";
            changed();
            stopSelf();
            return START_NOT_STICKY;
        }
        active = this;
        if (!watching) try {
            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build();
            getSystemService(ConnectivityManager.class).registerNetworkCallback(request, watcher, MAIN);
            watching = true;
        } catch (RuntimeException ignored) { /* Periodic fallback below. */ }
        refreshListener();
        return START_STICKY;
    }

    private void closeListener() {
        MAIN.removeCallbacks(exchangeAll);
        if (lan != null) { Route old = lan; lan = null; old.close(); }
        if (tail != null) { Route old = tail; tail = null; old.close(); }
    }

    private void shutdown() {
        stopped = true;
        if (active == this) active = null;
        MAIN.removeCallbacks(refresh);
        closeListener();
        stopSelf();
    }

    private void waiting(String message) {
        boolean notify = ready() || !message.equals(status);
        closeListener();
        status = message;
        if (notify) update();
        MAIN.removeCallbacks(refresh);
        MAIN.postDelayed(refresh, 16000);
    }

    private void refreshListener() {
        MAIN.removeCallbacks(refresh);
        if (stopped) return;
        if (!adding() && !PhoneBook.enabled(this)) { shutdown(); return; }
        if (!permitted(this)) { waiting("전체 저장소 접근을 허용하세요."); return; }
        if (key == null || store == null) {
            if (starting) return;
            starting = true;
            status = "저장소를 준비하고 있어요.";
            changed();
            worker.execute(() -> {
                try {
                    DeviceKey device = new DeviceKey();
                    Store volumes = SharedVolumes.open(this, true);
                    MAIN.post(() -> {
                        if (stopped) return;
                        starting = false;
                        key = device;
                        store = volumes;
                        refreshListener();
                    });
                } catch (Exception e) {
                    MAIN.post(() -> {
                        starting = false;
                        if (!stopped) waiting("전체 저장소 접근을 확인하세요.");
                    });
                }
            });
            return;
        }
        AndroidTailAccess.Vpn vpn = AndroidTailAccess.active(this);
        NearbyNetwork wifi = null;
        if (localAllowed(this)) {
            try { wifi = NearbyNetwork.forPhone(this); } catch (IOException | RuntimeException ignored) {}
        }
        if (vpn == null && wifi == null) {
            waiting(localAllowed(this) ? "Tailscale 또는 Wi-Fi 연결을 기다리고 있어요."
                    : "Tailscale을 켜거나 Wi-Fi용 로컬 네트워크 접근을 허용하세요.");
            return;
        }

        // Losing Wi-Fi does not stop a working mobile VPN transfer, or vice versa.
        boolean switched = false;
        if (tail != null && (!tail.vpn.same(vpn) || !tail.link.listening())) {
            Route old = tail; tail = null; old.close(); switched = true;
        }
        if (lan != null && (wifi == null || !lan.wifi.same(wifi) || !lan.link.listening())) {
            Route old = lan; lan = null; old.close(); switched = true;
        }
        String message = "";
        if (tail == null && vpn != null) {
            try { tail = new Route(null, vpn); switched = true; }
            catch (IOException | RuntimeException e) { message = "Tailscale 공유를 열 수 없어요. VPN 연결을 확인하세요."; }
        }
        if (lan == null && wifi != null) {
            try { lan = new Route(wifi, null); switched = true; }
            catch (IOException | RuntimeException e) { message += " Wi-Fi 공유를 열 수 없어요."; }
        }
        if (lan != null && lan.discovery == null) message += " Wi-Fi 검색이 제한됐어요. IP 주소로 등록하세요.";
        boolean refreshStatus = switched || !status.equals(message.trim());
        status = message.trim();
        if (switched && lan != null && PhoneBook.enabled(this)) {
            MAIN.removeCallbacks(exchangeAll);
            MAIN.postDelayed(exchangeAll, 1200);
        }
        if (refreshStatus || adding()) update();
        MAIN.postDelayed(refresh, (vpn != null && tail == null) || (wifi != null && lan == null) ? 16000 : 90000);
    }

    private final class Route implements PhoneLink.Trust {
        final NearbyNetwork wifi;
        final AndroidTailAccess.Vpn vpn;
        final PhoneLink link;
        final String own = PhoneLink.fingerprint(key.certificate);
        PhoneDiscovery discovery;

        Route(NearbyNetwork wifi, AndroidTailAccess.Vpn vpn) throws IOException {
            this.wifi = wifi;
            this.vpn = vpn;
            Runnable onChange = () -> MAIN.post(() -> { if (live()) update(); });
            if (vpn != null) {
                TailAccess access = AndroidTailAccess.phone(PhoneShareService.this, vpn, this::live);
                link = PhoneLink.overTail(key.managers, key.certificate, store, Build.MODEL, vpn.local,
                        PORT, access, this, onChange);
            } else {
                link = new PhoneLink(key.managers, key.certificate, store, Build.MODEL, wifi.lan, PORT, this, onChange);
                try {
                    discovery = new PhoneDiscovery(wifi.lan, own, Build.MODEL, this::enrolling, () ->
                            live() ? PhoneBook.ids(PhoneShareService.this) : Collections.emptyList());
                } catch (IOException | RuntimeException ignored) { /* Manual IP remains available. */ }
                wifi.watch(getApplicationContext(), () -> {
                    if (lan != this || stopped) return;
                    lan = null;
                    close();
                    refreshListener();
                });
            }
        }

        private boolean live() {
            return (vpn == null ? lan == this && localAllowed(PhoneShareService.this) : tail == this)
                    && permitted(PhoneShareService.this) && !PhoneBook.paused(PhoneShareService.this);
        }
        @Override public boolean enrolling() { return live() && adding() && !outgoing; }

        @Override public boolean trusted(String id) {
            return live() && !own.equals(id) && PhoneBook.contains(PhoneShareService.this, id);
        }

        @Override public boolean remember(String id, String name, String ip) {
            return !own.equals(id) && enrolling() && record(PhoneShareService.this, enrollment, id, name, ip);
        }

        @Override public void seen(String id, String ip) {
            if (trusted(id) && (vpn != null) == TailAccess.isTail(ip)) rememberAddress(id, ip);
        }

        private void rememberAddress(String id, String ip) {
            PhoneBook.Record r = PhoneBook.get(PhoneShareService.this, id);
            if (r == null || ip.equals(r.tail) || ip.equals(r.lan)) return;
            PhoneBook.lastIp(PhoneShareService.this, id, ip);
            MAIN.post(PhoneShareService::changed);
        }

        @Override public String exchange(String id, String ip) throws IOException {
            if (wifi == null || !trusted(id)) throw new IOException("등록한 휴대폰을 확인하세요.");
            AndroidTailAccess.Vpn activeVpn = AndroidTailAccess.active(PhoneShareService.this);
            String address = activeVpn == null ? "" : activeVpn.local.getHostAddress();
            if (TailAccess.isTail(ip) && !ip.equals(address)) rememberAddress(id, ip);
            return address;
        }

        void close() {
            if (discovery != null) discovery.close();
            link.close();
            if (wifi != null) wifi.close();
        }
    }

    @Override public void onDestroy() {
        stopped = true;
        if (active == this) active = null;
        MAIN.removeCallbacks(refresh);
        if (watching) try { getSystemService(ConnectivityManager.class).unregisterNetworkCallback(watcher); }
        catch (RuntimeException ignored) {}
        closeListener();
        worker.shutdownNow();
        changed();
        super.onDestroy();
    }
}
