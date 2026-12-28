package app.sendwich;

import android.app.AlertDialog;
import android.os.Build;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static app.sendwich.Screen.*;

/** Registration is interactive on both phones and is never inferred from an exchange-folder connection. */
final class PhonePanel {
    private final MainActivity ui;
    private final ExecutorService worker = Executors.newFixedThreadPool(2);
    private Future<?> request;
    private long round, attempt;
    private boolean searching;
    private String error, remote, digits;
    private List<PhoneDiscovery.Found> found = Collections.emptyList();
    private Decision decision;

    private static final class Decision {
        final CountDownLatch wait = new CountDownLatch(1);
        volatile boolean approved;

        void reply(boolean yes) {
            approved = yes;
            wait.countDown();
        }
        boolean answer() {
            try { return wait.await(90, TimeUnit.SECONDS) && approved; }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
    }

    PhonePanel(MainActivity ui) { this.ui = ui; }

    boolean completed() { return round > 0 && PhoneShareService.completed == round; }

    private void stopRequest() {
        attempt++;
        if (decision != null) decision.reply(false);
        if (request != null) request.cancel(true);
        decision = null;
        request = null;
        digits = remote = null;
        PhoneShareService.setOutgoing(false);
    }

    void cancel() {
        stopRequest();
        round = 0;
        error = null;
        searching = false;
        found = Collections.emptyList();
        if (PhoneShareService.adding()) PhoneShareService.finishAdding();
    }

    void close() { cancel(); worker.shutdownNow(); }

    private Button secure(String label, int color, Runnable action) {
        Button button = ui.button(label, color, action);
        button.setFilterTouchesWhenObscured(true);
        return button;
    }

    void entry(LinearLayout page) {
        List<PhoneBook.Record> members = PhoneBook.list(ui);
        if (members.isEmpty()) {
            ui.add(page, ui.button("휴대폰 등록", MINT, ui::showPhones), 12);
            return;
        }
        boolean paused = PhoneBook.paused(ui);
        LinearLayout bar = ui.row();
        ui.flex(bar, ui.button("휴대폰 등록", MINT, ui::showPhones), 0);
        ui.flex(bar, secure(paused ? "공유 재개" : "공유 일시정지", SAND, () -> {
            if (!paused) PhoneShareService.pause(ui, true);
            else resume();
        }), 6);
        ui.add(page, bar, 10);
        String state = paused ? "내 휴대폰 공유 일시정지" :
                PhoneShareService.ready() ? PhoneShareService.transports() + " 자동 공유 중 · 읽기 전용" : "휴대폰 자동 공유 대기 중";
        ui.add(page, ui.label(state, 13, paused ? MUTED : GREEN, true), 8);
        if (PhoneShareService.tailReady())
            ui.add(page, ui.caption("내 Tailscale 주소  " + PhoneShareService.tailAddress()), 3);
        if (!paused && !PhoneShareService.status.isEmpty())
            ui.add(page, ui.caption(PhoneShareService.status), 4);
        if (!PhoneShareService.permitted(ui) || !PhoneShareService.localAllowed(ui))
            ui.add(page, ui.link("공유 권한 확인", this::resume), 4);
    }

    private void resume() {
        if (!SharedVolumes.allowed(ui, false)) ui.requestReadStorage();
        else ui.phonePermission(() -> PhoneShareService.pause(ui, false));
    }

    private void start() {
        ui.phonePermission(() -> {
            PhoneShareService.begin(ui);
            round = PhoneShareService.window();
            if (PhoneShareService.adding()) search();
        });
    }

    private void search() {
        if (searching || request != null || !PhoneShareService.adding() || !PhoneShareService.localAllowed(ui)) return;
        long id = round;
        error = null;
        searching = true;
        found = Collections.emptyList();
        ui.phonesChanged();
        worker.execute(() -> {
            try {
                List<PhoneDiscovery.Found> matches = PhoneDiscovery.find(NearbyNetwork.forPhone(ui).lan);
                ui.runOnUiThread(() -> {
                    if (round != id) return;
                    found = matches;
                    searching = false;
                    ui.phonesChanged();
                });
            } catch (Exception e) {
                ui.runOnUiThread(() -> {
                    if (round != id) return;
                    searching = false;
                    if (PhoneShareService.lanReady()) error = "Wi-Fi 검색이 어려워요. 주소로 등록하세요.";
                    ui.phonesChanged();
                });
            }
        });
    }

    private void connect(String ip) {
        if (request != null || PhoneShareService.pending() != null ||
                !PhoneShareService.ready() || !PhoneShareService.adding()) return;
        final long id = ++attempt, window = round;
        PhoneShareService.setOutgoing(true);
        error = null;
        remote = ip;
        request = worker.submit(() -> {
            try {
                String address = ip + ":" + PhoneShareService.PORT;
                DeviceKey key = new DeviceKey();
                PhoneLink.Confirm confirm = (code, name) -> {
                    Decision prompt = new Decision();
                    ui.runOnUiThread(() -> {
                        if (attempt != id || round != window || !PhoneShareService.adding()) {
                            prompt.reply(false);
                            return;
                        }
                        remote = name + " · " + ip;
                        digits = code;
                        decision = prompt;
                        ui.phonesChanged();
                    });
                    return prompt.answer();
                };
                PhoneLink.Result result;
                boolean same;
                if (TailAccess.isTail(ip)) {
                    AndroidTailAccess.Vpn vpn = AndroidTailAccess.active(ui);
                    if (vpn == null) throw new IOException("이 휴대폰에서 Tailscale을 켜세요.");
                    TailAccess route = AndroidTailAccess.phone(ui, vpn, () ->
                            PhoneShareService.adding() && window == PhoneShareService.window());
                    result = PhoneLink.registerTail(key.managers, key.certificate, Build.MODEL, address, route, confirm);
                    same = vpn.same(AndroidTailAccess.active(ui));
                } else {
                    if (!PhoneShareService.localAllowed(ui)) throw new IOException("Wi-Fi 등록에는 로컬 네트워크 접근이 필요해요.");
                    NearbyNetwork wifi = NearbyNetwork.forPhone(ui);
                    wifi.checkAddress(address);
                    result = PhoneLink.register(key.managers, key.certificate, Build.MODEL, address, wifi::bind, confirm);
                    same = wifi.same(NearbyNetwork.forPhone(ui));
                }
                if (Thread.currentThread().isInterrupted() || !same ||
                        !PhoneShareService.record(ui, window, result.fingerprint, result.name, result.ip))
                    throw new IOException("등록을 저장하지 못했어요. 두 기기에서 다시 등록하세요.");
            } catch (Exception e) {
                ui.runOnUiThread(() -> {
                    if (attempt != id || round != window) return;
                    stopRequest();
                    error = e instanceof IOException && e.getMessage() != null ? e.getMessage()
                            : "상대의 등록 대기 상태와 네트워크를 확인하세요.";
                    ui.phonesChanged();
                });
            }
        });
        ui.phonesChanged();
    }

    private void manual() {
        LinearLayout box = ui.column();
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), 0);
        EditText field = ui.input("예) 100.84.10.12", "", false);
        ui.add(box, ui.caption("상대 등록 화면의 Tailscale 주소(100.x)를 입력하세요. 같은 Wi-Fi라면 Wi-Fi 주소도 사용할 수 있어요."), 0);
        ui.add(box, field, 10);
        new AlertDialog.Builder(ui).setTitle("주소로 등록").setView(box)
                .setNegativeButton("취소", null).setPositiveButton("등록 요청", (dialog, which) ->
                    connect(field.getText().toString().trim())).show();
    }

    private void prompt(LinearLayout page, String name, String code, Runnable allow, Runnable deny) {
        LinearLayout card = ui.card(page);
        ui.add(card, ui.strong(name), 0);
        ui.add(card, ui.label(code.substring(0,4) + " " + code.substring(4), 31, GREEN, true), 10);
        ui.add(card, ui.caption("두 화면의 숫자 8자리가 같을 때만 양쪽에서 허용하세요. 등록 후 Tailscale 또는 같은 Wi-Fi에서 서로 사진과 숨김 파일을 포함한 전체 저장소를 승인 없이 읽을 수 있어요."), 12);
        LinearLayout actions = ui.row();
        ui.flex(actions, ui.button("거절", SAND, deny), 0);
        ui.flex(actions, secure("등록 허용", ORANGE, allow), 8);
        ui.add(card, actions, 14);
    }

    void render() {
        LinearLayout page = ui.scrollBody();
        LinearLayout heading = ui.row();
        ui.flex(heading, ui.title("휴대폰 등록"), 0);
        heading.addView(ui.link("닫기", ui::myDevices));
        ui.add(page, heading, 12);
        if (!PhoneShareService.adding()) {
            ui.add(page, ui.strong("Tailscale 또는 Wi-Fi로 휴대폰 연결"), 16);
            ui.add(page, ui.caption("두 기기에서 등록 대기를 시작하세요. 다른 네트워크에서는 양쪽 Tailscale을 켜고 한쪽에서 ‘주소로 등록’을 누르세요. 같은 Wi-Fi라면 목록에서 찾을 수 있어요."), 12);
            LinearLayout info = ui.card(page);
            ui.add(info, ui.label("읽기 전용 · 자동 공유", 16, GREEN, true), 0);
            ui.add(info, ui.caption("등록한 휴대폰은 재부팅 후에도 Android가 허용한 파일을 읽고 가져올 수 있어요. 권한은 내 기기에서 언제든 해제할 수 있어요."), 8);
            if (PhoneBook.paused(ui)) {
                ui.add(info, ui.caption("새 휴대폰을 등록하려면 기존 휴대폰 공유를 재개하세요."), 10);
                ui.add(info, secure("공유 재개", MINT, this::resume), 12);
            } else if (!SharedVolumes.allowed(ui, false)) {
                ui.add(info, ui.caption("두 기기에서 전체 저장소 접근이 필요해요."), 10);
                ui.add(info, ui.button(Build.VERSION.SDK_INT >= 30 ? "모든 파일 접근 설정" : "파일 접근 허용",
                        ORANGE, ui::requestReadStorage), 12);
            } else {
                if (round > 0) ui.add(info, ui.caption("등록 대기가 끝났어요. 다시 시작하세요."), 8);
                ui.add(info, secure("등록 대기 시작", ORANGE, this::start), 12);
            }
            return;
        }
        PhoneLink.Request incoming = PhoneShareService.pending();
        if (incoming != null) {
            prompt(page, incoming.name + " · " + incoming.ip, incoming.code,
                    () -> PhoneShareService.decide(incoming.id, true),
                    () -> PhoneShareService.decide(incoming.id, false));
        } else if (decision != null && !decision.approved) {
            Decision q = decision;
            prompt(page, remote, digits, () -> { q.reply(true); ui.phonesChanged(); },
                    () -> { stopRequest(); ui.phonesChanged(); });
        } else if (request != null || PhoneShareService.confirming()) {
            ui.add(page, ui.strong(request != null && decision == null ? "상대 휴대폰에 연결 중…" : "상대방의 등록 허용을 기다리고 있어요."), 16);
            if (digits != null) ui.add(page, ui.label(digits.substring(0,4) + " " + digits.substring(4), 26, GREEN, true), 8);
        } else {
            boolean ready = PhoneShareService.ready();
            ui.add(page, ui.label(ready ? "등록 대기 중 · 3분" : "등록 준비 중", 15, GREEN, true), 8);
            if (PhoneShareService.tailReady())
                ui.add(page, ui.strong("Tailscale  " + PhoneShareService.tailAddress()), 8);
            if (PhoneShareService.lanReady())
                ui.add(page, ui.caption("Wi-Fi  " + PhoneShareService.address() + " · 주변에 기기 이름 표시 중"), 6);
            if (ready) {
                ui.add(page, ui.caption("한쪽에서만 상대의 100.x 주소를 입력하거나 Wi-Fi 목록에서 등록을 요청하세요."), 8);
                ui.add(page, ui.button("주소로 등록", MINT, this::manual), 10);
            }
            if (!PhoneShareService.status.isEmpty()) ui.add(page, ui.caption(PhoneShareService.status), 8);
            if (error != null) ui.add(page, ui.label(error, 14, BURNT, true), 12);
            for (PhoneDiscovery.Found item : found) {
                LinearLayout card = ui.card(page);
                ui.add(card, ui.strong(item.name), 0);
                ui.add(card, ui.caption(item.ip), 4);
                Button invite = ui.button("등록 요청", ORANGE, () -> connect(item.ip));
                invite.setEnabled(ready);
                ui.add(card, invite, 10);
            }
            if (PhoneShareService.lanReady()) {
                if (found.isEmpty() && !searching)
                    ui.add(page, ui.caption("같은 Wi-Fi에서 상대가 보이지 않으면 다시 찾아보세요."), 14);
                Button refresh = ui.button(searching ? "찾는 중…" : "다시 찾기", MINT, this::search);
                refresh.setEnabled(!searching);
                ui.add(page, refresh, 14);
            }
        }
        ui.add(page, ui.link("등록 취소", ui::myDevices), 12);
    }
}
