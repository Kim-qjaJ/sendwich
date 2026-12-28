package app.sendwich;

import android.app.AlertDialog;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static app.sendwich.Screen.*;

/** A temporary local exchange. Never modifies the user's regular share or grants. */
final class NearbyPanel {
    private final MainActivity ui;
    private final ExecutorService work = Executors.newFixedThreadPool(3);
    private final Handler main = new Handler(Looper.getMainLooper());
    private List<LanDiscovery.Found> results = Collections.emptyList();
    private String scanError, error, folderName, manual = "", code, destination;
    private boolean scanning, starting, closed;
    private AndroidFolder picked;
    private Store shared;
    private NearbyNetwork network;
    private LanDiscovery advertiser;
    private Nearby host;
    private Future<?> connecting;
    private long attempt, hostAttempt;

    NearbyPanel(MainActivity ui) { this.ui = ui; }
    boolean active() { return host != null; }
    boolean pending() { return host != null && host.pending() != null; }

    private void changed() {
        if (!closed && !ui.isFinishing() && !ui.isDestroyed()) ui.nearbyChanged();
    }

    private String message(Exception e, String fallback) {
        return e.getClass() == IOException.class && e.getMessage() != null ? e.getMessage() : fallback;
    }

    void scan() {
        if (closed || scanning) return;
        scanning = true;
        scanError = null;
        results = Collections.emptyList();
        changed();
        work.execute(() -> {
            try {
                NearbyNetwork wifi = NearbyNetwork.find(ui);
                List<LanDiscovery.Found> found = LanDiscovery.find(wifi.lan);
                main.post(() -> {
                    if (closed) return;
                    scanning = false;
                    results = found;
                    changed();
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (closed) return;
                    scanning = false;
                    scanError = message(e, "검색할 수 없어요. Wi-Fi와 로컬 네트워크 권한을 확인하세요.");
                    changed();
                });
            }
        });
    }

    void folder(Uri uri, boolean writable) {
        if (host != null || starting || closed) return;
        if (!writable) {
            ui.hint("파일을 주고받을 수 있는 폴더를 선택하세요.");
            return;
        }
        AndroidFolder folder = new AndroidFolder(ui.getContentResolver(), uri);
        ui.runTask("폴더 확인 중", folder::name, name -> {
            folderName = name;
            picked = folder;
            error = null;
            changed();
        });
    }

    void addFiles(List<Uri> files) {
        Store target = shared;
        if (closed || target == null || files.isEmpty()) return;
        ui.runTask("공유 폴더에 복사 중", () -> {
            int count = 0;
            for (Uri uri : files) {
                ui.checkCancellation();
                Entry file = AndroidFolder.metadata(ui.getContentResolver(), uri);
                if (!Wire.name(file.name)) throw new IOException("파일 이름을 확인하세요.");
                target.checkUpload(file.name);
                Progress progress = ui.progress(file.name);
                InputStream source = ui.getContentResolver().openInputStream(uri);
                if (source == null) throw new IOException("파일을 열 수 없어요.");
                try (InputStream in = new FilterInputStream(source) {
                    private long total;
                    @Override public int read(byte[] data, int off, int length) throws IOException {
                        int n = super.read(data, off, length);
                        if (n > 0) progress.update(total += n, file.size);
                        return n;
                    }
                }) { target.save(file.name, in, file.size); }
                count++;
            }
            return count;
        }, n -> ui.hint(n + "개를 복사했어요. 상대 휴대폰에서 새로고침하세요."));
    }

    private void start() {
        if (host != null || starting || closed) return;
        starting = true;
        long id = ++hostAttempt;
        error = null;
        AndroidFolder selected = picked;
        changed();
        work.execute(() -> {
            try {
                NearbyNetwork wifi = NearbyNetwork.find(ui);
                Store folder = selected == null ? new ExchangeFolder(ui) : selected;
                DeviceKey identity = new DeviceKey();
                Nearby server = new Nearby(identity.tls, identity.key, folder, Build.MODEL, false,
                        wifi.lan.local, wifi.lan.prefix, () -> main.post(this::changed));
                LanDiscovery discovery = null;
                try { discovery = new LanDiscovery(wifi.lan, server.port, Build.MODEL); }
                catch (IOException | RuntimeException ignored) { /* Manual address still works. */ }
                LanDiscovery ads = discovery;
                main.post(() -> {
                    if (closed || id != hostAttempt) {
                        if (ads != null) ads.close();
                        server.close();
                        return;
                    }
                    starting = false;
                    shared = folder;
                    network = wifi;
                    host = server;
                    advertiser = ads;
                    wifi.watch(ui.getApplicationContext(), () -> {
                        if (network == wifi) stop("네트워크가 바뀌어 주변 공유를 껐어요.");
                    });
                    changed();
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (closed || id != hostAttempt) return;
                    starting = false;
                    error = message(e, "주변 공유를 시작할 수 없어요. Wi-Fi와 폴더 권한을 확인하세요.");
                    changed();
                });
            }
        });
    }

    private void stop(String reason) {
        ++hostAttempt;
        starting = false;
        if (network != null) network.close();
        if (advertiser != null) advertiser.close();
        if (host != null) host.close();
        advertiser = null;
        network = null;
        host = null;
        shared = null;
        error = reason;
        changed();
    }

    private void pair(String address) {
        if (connecting != null || closed) return;
        long id = ++attempt;
        destination = address;
        error = code = null;
        connecting = work.submit(() -> {
            try {
                NearbyNetwork wifi = NearbyNetwork.find(ui);
                wifi.checkAddress(address);
                Peer peer = Nearby.connect(address, Build.MODEL, digits -> main.post(() -> {
                    if (closed || id != attempt) return;
                    code = digits;
                    changed();
                }), wifi::bind);
                if (Thread.currentThread().isInterrupted()) return;
                if (!wifi.same(NearbyNetwork.find(ui))) throw new IOException("네트워크가 바뀌었어요. 다시 연결하세요.");
                FileBrowser browser = new FileBrowser(ui, peer, "", peer.list(""));
                main.post(() -> {
                    if (closed || id != attempt) return;
                    connecting = null;
                    ui.openBrowser(browser);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (closed || id != attempt) return;
                    connecting = null;
                    error = message(e, "상대가 주변 공유를 켰는지 확인하고 다시 연결하세요.");
                    changed();
                });
            }
        });
        changed();
    }

    boolean cancelPair() {
        if (connecting == null) return false;
        ++attempt;
        connecting.cancel(true);
        connecting = null;
        return true;
    }

    void close() {
        closed = true;
        cancelPair();
        stop(null);
        work.shutdownNow();
    }

    private void manualAddress() {
        LinearLayout body = ui.column();
        body.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), 0);
        EditText field = ui.input("예) 192.168.0.10:52341", manual, false);
        ui.add(body, ui.caption("상대 휴대폰의 주변 공유 화면에 표시된 주소와 포트를 입력하세요."), 0);
        ui.add(body, field, 12);
        new AlertDialog.Builder(ui).setTitle("주소로 연결").setView(body)
                .setNegativeButton("취소", null).setPositiveButton("연결", (dialog, which) -> {
                    manual = field.getText().toString().trim();
                    ui.nearbyAccess(() -> pair(manual));
                }).show();
    }

    private void pendingCard(LinearLayout page, Nearby server, Nearby.Request request) {
        LinearLayout card = ui.card(page);
        card.setBackground(ui.surface(PEACH, 20, true));
        ui.add(card, ui.label("주변 기기 연결 요청", 19, INK, true), 0);
        ui.add(card, ui.strong(request.name + "  ·  " + request.ip), 8);
        ui.add(card, ui.label(request.code, 29, INK, true), 6);
        ui.add(card, ui.caption("상대 화면의 숫자 8자리가 같을 때만 허용하세요. 공유를 끌 때까지 아래 폴더의 파일을 읽고 추가할 수 있어요."), 6);
        LinearLayout actions = ui.row();
        ui.flex(actions, ui.button("거절", WHITE, () -> server.decide(request.id, false)), 0);
        Button allow = ui.button("요청 허용", INK, () -> server.decide(request.id, true));
        allow.setFilterTouchesWhenObscured(true);
        ui.flex(actions, allow, 8);
        ui.add(card, actions, 12);
    }

    void render() {
        LinearLayout page = ui.scrollBody();
        Nearby.Request request = host == null ? null : host.pending();
        if (request != null) pendingCard(page, host, request);
        if (connecting != null) {
            LinearLayout card = ui.card(page);
            ui.add(card, ui.strong("내가 보낸 연결 요청  ·  " + destination), 0);
            ui.add(card, ui.label(code == null ? "연결 중…" : code, 29, GREEN, true), 8);
            ui.add(card, ui.caption("두 화면에 같은 숫자가 표시되면 상대 휴대폰에서 요청을 허용하세요."), 8);
            ui.add(card, ui.button("연결 요청 취소", SAND, () -> { cancelPair(); changed(); }), 12);
        }
        if (error != null) ui.add(page, ui.label(error, 14, BURNT, true), 14);
        if (host == null && connecting == null)
            ui.add(page, ui.button("내 휴대폰끼리 등록하기", MINT, ui::showPhones), 12);
        LinearLayout header = ui.row();
        ui.flex(header, ui.title("같은 네트워크"), 0);
        Button refresh = ui.button(scanning ? "검색 중…" : "다시 찾기", SAND, () -> ui.nearbyAccess(this::scan));
        refresh.setEnabled(!scanning);
        header.addView(refresh);
        ui.add(page, header, 16);
        ui.add(page, ui.caption("같은 Wi-Fi에 연결하고 상대 휴대폰에서 ‘주변 공유 켜기’를 누르세요. 한 번 연결하면 파일을 보내고 가져올 수 있어요."), 8);
        if (scanError != null) ui.add(page, ui.label(scanError, 14, BURNT, false), 10);
        int visible = 0;
        for (LanDiscovery.Found item : results) {
            if (host != null && item.address.equals(host.local.getHostAddress() + ":" + host.port)) continue;
            visible++;
            LinearLayout card = ui.card(page);
            LinearLayout row = ui.row();
            LinearLayout desc = ui.column();
            TextView name = ui.label(item.name, 17, INK, true);
            name.setMaxLines(2);
            ui.add(desc, name, 0);
            ui.add(desc, ui.caption(item.address), 2);
            ui.flex(row, desc, 0);
            DeviceBook.Device live = ui.nearbyDevice(item.address);
            boolean resume = live != null && live.error == null;
            Button join = ui.button(resume ? "열기" : "연결", MINT, () -> {
                if (resume) ui.nearbyOpen(item.address);
                else ui.nearbyAccess(() -> pair(item.address));
            });
            join.setEnabled(connecting == null);
            row.addView(join);
            ui.add(card, row, 0);
        }
        if (!scanning && visible == 0 && scanError == null)
            ui.add(page, ui.strong("아직 주변 공유 중인 기기가 없어요."), 14);
        if (connecting == null) ui.add(page, ui.link("주소로 연결", this::manualAddress), 2);
        hostCard(page);
    }

    private void hostCard(LinearLayout page) {
        LinearLayout card = ui.card(page);
        boolean direct = SharedVolumes.allowed(ui, true);
        String scope = picked != null ? folderName : "다운로드/Sendwich";
        if (host != null) {
            ui.add(card, ui.label("내 주변 공유 중", 19, GREEN, true), 0);
            ui.add(card, ui.strong(host.local.getHostAddress() + ":" + host.port), 8);
            ui.add(card, ui.caption(scope + "  ·  읽기 및 파일 추가  ·  허용 " + host.approvedCount() + "건"), 6);
            if (advertiser == null) ui.add(card, ui.caption("자동 검색이 어려워요. 위 주소로 연결하세요."), 6);
            ui.add(card, ui.button("공유할 파일 추가", MINT, ui::pickNearbyFiles), 12);
            ui.add(card, ui.button("주변 공유 끄기", PEACH, () -> stop(null)), 8);
            ui.add(card, ui.caption("전송이 끝날 때까지 앱을 열어 두세요. 공유를 끄면 모든 주변 연결 권한이 만료됩니다."), 10);
        } else {
            ui.add(card, ui.label("내 휴대폰에서 공유", 19, INK, true), 0);
            if (starting) {
                ui.add(card, ui.caption("공유 폴더를 준비하고 있어요…"), 8);
                ui.add(card, ui.button("취소", SAND, () -> stop(null)), 10);
                return;
            }
            ui.add(card, ui.caption("주변에 기기 이름이 표시돼요. 직접 허용한 상대만 이 폴더의 기존 파일을 읽거나 새 파일을 추가할 수 있어요."), 8);
            if (direct || picked != null) {
                ui.add(card, ui.strong(scope), 10);
                Button start = ui.button("주변 공유 켜기", ORANGE, () -> ui.nearbyAccess(this::start));
                start.setFilterTouchesWhenObscured(true);
                ui.add(card, start, 12);
            }
            ui.add(card, ui.link(picked != null || direct ? "다른 폴더 선택" : "공유할 폴더 선택", ui::pickNearbyFolder), 0);
            if (picked != null && direct)
                ui.add(card, ui.link("다운로드/Sendwich 사용", () -> { picked = null; changed(); }), 0);
        }
        ui.add(page, ui.caption("서로의 폴더를 각각 열려면 두 휴대폰에서 주변 공유를 켜세요. Tailscale 자동 공유는 그대로 유지됩니다."), 12);
    }
}
