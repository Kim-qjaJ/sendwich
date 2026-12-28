package app.sendwich;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Manual shares are transient. Only an explicitly saved, read-only VPN share may resume. */
public final class ShareService extends Service {
    private static final String CHANNEL = "sharing";
    private static final String STOP = "app.sendwich.STOP";
    private static final String AUTO = "app.sendwich.AUTO";
    static final String READ_ONLY = "readOnly";
    static final String ALL = "allStorage";
    private static final int PORT = 47821;

    static final class Session {
        final String name, key;
        final boolean readOnly, all, automatic;
        final int port;
        final TailApproval approval;
        final Runnable refresh;
        List<String> addresses;
        String tailAddress;
        private final ShareServer server;
        private final Handler main;
        private final Runnable changed;
        private static final class Attempt { volatile boolean cancelled; }
        private final Map<Peer, Attempt> pending = new LinkedHashMap<>();
        private final Map<Peer, String> failures = new WeakHashMap<>();
        private final List<Peer> outgoing = new ArrayList<>();
        boolean duplexOnConnect = true;

        Session(String name, String key, boolean readOnly, boolean all, int port, List<String> addresses,
                ShareServer server, Handler main, Runnable changed, TailApproval approval, Runnable refresh,
                boolean automatic) {
            this.name = name;
            this.automatic = automatic;
            duplexOnConnect = !automatic;
            this.key = key;
            this.readOnly = readOnly;
            this.all = all;
            this.port = port;
            this.addresses = addresses;
            this.server = server;
            this.main = main;
            this.changed = changed;
            this.approval = approval;
            this.refresh = refresh;
        }

        String scope() { return name + (readOnly ? " · 읽기 전용" : " · 파일 추가 허용"); }

        List<Peer> incoming() { return server.incomingPeers(); }

        List<Peer> connections() {
            outgoing.removeIf(peer -> !server.linkedTo(peer));
            List<Peer> all = new ArrayList<>(incoming());
            all.addAll(outgoing);
            return all;
        }

        boolean linked(Peer peer) {
            return peer.isReverse() ? server.isIncoming(peer) : server.linkedTo(peer);
        }

        boolean linking(Peer peer) { return pending.containsKey(peer); }
        String error(Peer peer) { return failures.get(peer); }

        // One independent attempt per peer. A late result cannot revoke a different device.
        void link(Peer peer) {
            if (automatic || session != this || linking(peer) || linked(peer) || peer.isReverse() || key.equals(peer.key)) return;
            Attempt attempt = new Attempt();
            pending.put(peer, attempt);
            failures.remove(peer);
            changed.run();
            new Thread(() -> {
                String failure = null;
                try {
                    if (!attempt.cancelled) server.link(peer);
                } catch (IOException | RuntimeException e) {
                    failure = e instanceof IOException && e.getMessage() != null ?
                            e.getMessage() : "두 기기의 앱 버전과 연결 상태를 확인하세요.";
                }
                String message = failure;
                main.post(() -> {
                    pending.remove(peer, attempt);
                    if (session != this || attempt.cancelled) {
                        server.unlink(peer);
                    } else if (!server.linkedTo(peer)) {
                        failures.put(peer, "단방향 연결을 유지해요. " + (message == null ? "다시 시도하세요." : message));
                    } else if (!outgoing.contains(peer)) {
                        outgoing.add(peer);
                    }
                    if (session == this) changed.run();
                });
            }, "sendwich-pair").start();
        }

        void unlink(Peer peer) {
            Attempt attempt = pending.get(peer);
            if (attempt != null) attempt.cancelled = true;
            failures.remove(peer);
            outgoing.remove(peer);
            server.unlink(peer);
            if (session == this) changed.run();
        }
    }

    // The activity and service share one process. State changes and observer calls run on the main thread.
    static Session session;
    static boolean starting;
    static String error;
    static Runnable observer;
    private static ShareService automaticService;

    static boolean isAutomatic(Context context) { return ShareStartup.read(context) != null; }
    static List<String> automaticPeers(Context context) {
        AutoSharePolicy policy = ShareStartup.read(context);
        return policy == null ? Collections.emptyList() : policy.remotes;
    }

    static void enableAutomatic(Context context, List<String> ips) throws IOException {
        if (session != null || starting || isAutomatic(context))
            throw new IOException("현재 공유를 먼저 꺼 주세요.");
        if (!SharedVolumes.allowed(context, false)) throw new IOException("전체 저장소 접근을 먼저 허용하세요.");
        AndroidTailAccess.Vpn vpn = AndroidTailAccess.active(context);
        if (vpn == null) throw new IOException("Tailscale을 켠 뒤 다시 시도하세요.");
        AutoSharePolicy selection = new AutoSharePolicy(vpn.local.getHostAddress(), ips);
        if (!ShareStartup.save(context, selection)) {
            ShareStartup.save(context, null);
            throw new IOException("자동 공유 설정을 저장할 수 없어요.");
        }
        error = null;
        resumeAutomatic(context);
    }

    static void resumeAutomatic(Context context) {
        if (!isAutomatic(context)) return;
        if (automaticService != null) {
            automaticService.refresh.run();
        } else if (!starting && session == null) {
            try {
                context.startForegroundService(new Intent(context, ShareService.class).setAction(AUTO));
            } catch (RuntimeException e) {
                error = "자동 공유 시작이 제한됐어요. 앱을 열고 배터리 설정을 확인하세요.";
                notifyActivity();
            }
        }
    }

    static void disableAutomatic(Context context) {
        boolean saved = ShareStartup.save(context, null);
        error = saved ? null : "설정을 저장하지 못했어요. 기기를 다시 시작하기 전에 저장 공간을 확인하세요.";
        if (automaticService != null) automaticService.closeListener();
        context.stopService(new Intent(context, ShareService.class));
        notifyActivity();
    }

    private static void notifyActivity() {
        if (observer != null) observer.run();
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final TailApproval approval = new TailApproval(() -> main.post(this::linkChanged), 45000);
    private final Runnable refresh = this::refreshAddresses;
    private final ConnectivityManager.NetworkCallback watcher = new ConnectivityManager.NetworkCallback() {
        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            main.removeCallbacks(refresh);
            main.postDelayed(refresh, 300);
        }
        @Override public void onLost(Network network) {
            if (listeningVpn != null && listeningVpn.network.equals(network)) {
                closeListener();
                waiting("Tailscale이 다시 연결되면 자동으로 공유해요.");
            }
            main.removeCallbacks(refresh);
            main.post(refresh);
        }
    };
    private boolean watching;
    private volatile boolean stopped;
    private ShareServer server;
    private AutoSharePolicy policy;
    private AndroidTailAccess.Vpn listeningVpn;
    private long generation;

    private void watchNetwork() {
        if (watching) return;
        try {
            getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(watcher, main);
            watching = true;
        } catch (RuntimeException ignored) {
            // Also retry automatically. Each connection independently checks the current VPN.
        }
    }

    private void closeListener() {
        generation++;
        if (server != null) server.close();
        server = null;
        session = null;
        listeningVpn = null;
    }

    private void waiting(String reason) {
        if (stopped || policy == null) return;
        boolean changed = !Objects.equals(error, reason) || session != null || starting;
        closeListener();
        starting = false;
        error = reason;
        if (changed) {
            getSystemService(NotificationManager.class).notify(1, notification("자동 공유 대기 중 · " + reason));
            notifyActivity();
        }
    }

    // The main thread owns the listener. Keystore and filesystem work stay off it.
    private void refreshAutomatic() {
        main.removeCallbacks(refresh);
        if (!isAutomatic(this)) {
            closeListener();
            stopSelf();
            return;
        }
        AndroidTailAccess.Vpn vpn = AndroidTailAccess.active(this);
        if (vpn == null) waiting("Tailscale이 다시 연결되면 자동으로 공유해요.");
        else if (!policy.local.equals(vpn.local.getHostAddress()))
            waiting("휴대폰 주소가 바뀌었어요. 자동 공유를 끄고 기기를 다시 선택하세요.");
        else if (!SharedVolumes.allowed(this, false))
            waiting("전체 저장소 접근 권한을 확인하세요.");
        else if (!starting && (server == null || !server.listening() || listeningVpn == null
                || !listeningVpn.identity.equals(vpn.identity))) {
            closeListener();
            starting = true;
            error = null;
            notifyActivity();
            long attempt = generation;
            worker.execute(() -> prepareAutomatic(vpn, attempt));
        }
        // A passive fallback, without alarms or wake locks, for missed network callbacks.
        main.postDelayed(refresh, server == null ? 15000 : 90000);
    }

    private void prepareAutomatic(AndroidTailAccess.Vpn vpn, long attempt) {
        try {
            Store store = SharedVolumes.open(this, true);
            DeviceKey device = new DeviceKey();
            ShareServer next = ShareServer.automatic(device.tls, store, Build.MODEL,
                    AndroidTailAccess.restricted(this, vpn, policy));
            main.post(() -> {
                if (stopped || generation != attempt || !isAutomatic(this)) { next.close(); return; }
                AndroidTailAccess.Vpn current = AndroidTailAccess.active(this);
                if (current == null || !current.identity.equals(vpn.identity) || !SharedVolumes.allowed(this, false)) {
                    next.close();
                    starting = false;
                    refreshAutomatic();
                    return;
                }
                try {
                    next.setOnLinkChanged(() -> main.post(this::linkChanged));
                    next.bind(new InetSocketAddress(vpn.local, PORT));
                } catch (IOException | RuntimeException ex) {
                    next.close();
                    waiting("공유 포트 47821을 열 수 없어요. 잠시 후 다시 시도해요.");
                    return;
                }
                server = next;
                listeningVpn = vpn;
                starting = false;
                error = null;
                session = new Session("전체 저장소", "", true, true, PORT, Collections.emptyList(), next,
                        main, this::linkChanged, approval, refresh, true);
                session.tailAddress = policy.local;
                linkChanged();
            });
        } catch (Exception e) {
            main.post(() -> {
                if (generation == attempt) waiting("저장소를 준비하지 못했어요. 잠시 후 다시 시도해요.");
            });
        }
    }

    private void refreshAddresses() {
        if (stopped) return;
        if (policy != null) { refreshAutomatic(); return; }
        Session active = session;
        if (stopped || active == null || active.server != server) return;
        worker.execute(() -> {
            AndroidTailAccess.Vpn vpn = AndroidTailAccess.active(this);
            String ip = vpn == null ? null : vpn.local.getHostAddress();
            List<String> ips = ShareServer.addresses();
            main.post(() -> {
                if (stopped || session != active) return;
                approval.networkChanged(vpn == null ? null : vpn.identity);
                if (Objects.equals(ip, active.tailAddress) && ips.equals(active.addresses)) return;
                active.tailAddress = ip;
                active.addresses = ips;
                notifyActivity();
            });
        });
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private Notification notification(String message) {
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(
                CHANNEL, "폴더 공유", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).setAction("app.sendwich.SHOW_SHARE"),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, ShareService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.status).setContentIntent(open)
                .setContentTitle("센드위치").setContentText(message)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, policy == null ? "공유 중지" : "자동 공유 끄기", stop).build())
                .setOngoing(true).build();
    }

    private void linkChanged() {
        Session active = session;
        if (stopped || active == null || active.server != server) return;
        int count = active.connections().size();
        String state = count == 0 ? "" : " · 양방향 " + count + "대";
        TailApproval.Request request = approval.pending();
        String message = request != null ? "Tailscale 연결 요청 · " + request.ip + " · 눌러서 확인"
                : (active.all ? "전체 저장소" : "선택한 폴더")
                  + (active.readOnly ? " · 읽기 전용" : " · 파일 추가 허용") + state;
        if (active.automatic) message = "전체 저장소 자동 공유 · 읽기 전용 · Tailscale " + policy.remotes.size() + "대";
        getSystemService(NotificationManager.class).notify(1, notification(message));
        notifyActivity();
    }

    private boolean showForeground(boolean automatic) {
        try {
            Notification preparing = notification("공유를 준비하고 있어요.");
            if (Build.VERSION.SDK_INT >= 29) {
                // The persistent connection to selected network devices is separate from a manual transfer.
                startForeground(1, preparing, automatic ? ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                        : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else startForeground(1, preparing);
            return true;
        } catch (RuntimeException e) {
            error = "Android에서 공유를 시작할 수 없어요. 앱을 열고 다시 시도하세요.";
            stopSelf();
            return false;
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            if (policy != null || isAutomatic(this)) disableAutomatic(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (policy != null) {
            refreshAddresses();
            return START_STICKY;
        }
        if (session != null || starting) return START_NOT_STICKY;
        // A sticky restart receives a null intent. Only persisted user choices may restore a share.
        if (intent == null || AUTO.equals(intent.getAction()) || isAutomatic(this)) {
            policy = ShareStartup.read(this);
            if (policy == null || !showForeground(true)) {
                stopSelf();
                return START_NOT_STICKY;
            }
            automaticService = this;
            error = null;
            watchNetwork();
            refreshAutomatic();
            return START_STICKY;
        }
        boolean all = intent.getBooleanExtra(ALL, false);
        if ((all && intent.getData() != null) || (!all && intent.getData() == null)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        error = null;
        starting = true;
        notifyActivity();
        if (!showForeground(false)) return START_NOT_STICKY;
        Uri tree = intent.getData();
        boolean readOnly = intent.getBooleanExtra(READ_ONLY, true);
        worker.execute(() -> startSharing(tree, readOnly, all));
        return START_NOT_STICKY;
    }

    private void startSharing(Uri tree, boolean readOnly, boolean all) {
        try {
            Store folder;
            String name;
            if (all) {
                folder = SharedVolumes.open(this, readOnly);
                name = "전체 저장소";
            } else {
                AndroidFolder selected = new AndroidFolder(getContentResolver(), tree);
                folder = selected;
                name = selected.name();
            }
            DeviceKey identity = new DeviceKey();
            List<String> ips = ShareServer.addresses();
            AndroidTailAccess.Vpn vpn = AndroidTailAccess.active(this);
            approval.networkChanged(vpn == null ? null : vpn.identity);
            int port;
            synchronized (this) {
                if (stopped) return;
                server = new ShareServer(identity.tls, folder, Build.MODEL, readOnly, identity.key);
                server.setTailAccess(new AndroidTailAccess(this, approval));
                server.setOnLinkChanged(() -> main.post(this::linkChanged));
                port = server.start(PORT);
            }
            main.post(() -> {
                if (stopped) return;
                starting = false;
                session = new Session(name, identity.key, readOnly, all, port, ips, server, main,
                        this::linkChanged, approval, refresh, false);
                session.tailAddress = vpn == null ? null : vpn.local.getHostAddress();
                watchNetwork();
                linkChanged();
            });
        } catch (Exception e) {
            main.post(() -> {
                if (stopped) return;
                if (e.getCause() instanceof java.net.BindException) error = "포트 47821을 이미 사용 중이에요.";
                else if (all && e.getClass() == java.io.IOException.class) error = e.getMessage();
                else if (all && e instanceof SecurityException) error = "전체 저장소 접근 권한을 확인하세요.";
                else if (e instanceof SecurityException || e instanceof java.io.FileNotFoundException)
                    error = "폴더 접근 권한을 확인하고 폴더를 다시 선택하세요.";
                else error = "공유 시작 실패 (" + e.getClass().getSimpleName() + ")";
                stopSelf();
            });
        }
    }

    @Override public void onTimeout(int startId, int fgsType) {
        error = "Android 백그라운드 실행 시간이 끝나 공유를 중지했어요.";
        stopSelf();
    }

    @Override public void onDestroy() {
        if (automaticService == this) automaticService = null;
        if (watching) getSystemService(ConnectivityManager.class).unregisterNetworkCallback(watcher);
        main.removeCallbacks(refresh);
        worker.shutdownNow();
        approval.close();
        synchronized (this) {
            stopped = true;
            closeListener();
        }
        starting = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        notifyActivity();
        super.onDestroy();
    }
}
