package app.sendwich;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

public final class MainActivity extends Screen {
    private static final int SHARE_TREE = 1, GET_TREE = 2, SEND_FILES = 3, NETWORK = 4, STORAGE = 5,
            NEARBY_TREE = 6, NEARBY_FILES = 7;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private DeviceBook devices;
    private final NearbyPanel nearby = new NearbyPanel(this);
    private final PhonePanel phones = new PhonePanel(this);
    private final Runnable phoneObserver = this::phonesChanged;
    private boolean showingPhones;
    private boolean showingNearby;
    private Button nearbyTab;
    private final AutoSharePanel autoShare = new AutoSharePanel();
    private final ExecutorService navigation = Executors.newFixedThreadPool(2);
    private Future<?> listingJob;
    private String pendingPath;
    private Peer pendingPeer;
    private ShareService.Session shownSession;
    private Button shareTab, formConnect;
    private Switch formMode, formDuplex;
    private boolean adding;
    private DeviceBook.Device opening;
    private String formError;
    private long listingId;
    private SharedPreferences prefs;
    private Uri tree;
    private String treeName, address = "", key = "";
    private boolean sharing, writable = true, allStorage, allWritable, keyed;
    private EditText addressInput, keyInput;
    private TextView status;
    private FileBrowser browser, pickerOwner;
    // A profile is a choice for this live connection only. Never save remote account names to disk.
    private final Map<Peer, FolderShortcuts.Choice> profiles = new WeakHashMap<>();
    private final Map<Peer, String> shortcutRoots = new WeakHashMap<>();
    private Runnable afterPermission;
    private AlertDialog busy;
    private TextView transferText;
    private ProgressBar bar;
    private volatile boolean cancelled;
    private final Runnable observer = this::updateStatus;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("sendwich", MODE_PRIVATE);
        Object previous = getLastNonConfigurationInstance();
        devices = previous instanceof DeviceBook ? (DeviceBook) previous : SavedDevices.load(this, prefs);
        syncPeers();
        if (prefs.contains("tree")) tree = Uri.parse(prefs.getString("tree", ""));
        treeName = prefs.getString("treeName", "");
        sharing = "app.sendwich.SHOW_SHARE".equals(getIntent().getAction());
        if (state != null && state.getBoolean("allSetup")) {
            sharing = true;
            allStorage = true;
        }
        if (ShareService.session != null) allStorage = ShareService.session.all;
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0, this::back);
        }
        render();
    }

    @Override public Object onRetainNonConfigurationInstance() { return devices; }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("allSetup", sharing && allStorage);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if ("app.sendwich.SHOW_SHARE".equals(intent.getAction()) && busy == null) tab(true);
        if (PhoneShareService.SHOW.equals(intent.getAction()) && busy == null && !showingPhones) myDevices();
    }

    @Override protected void onResume() {
        super.onResume();
        ShareService.observer = observer;
        PhoneShareService.observer = phoneObserver;
        PhoneShareService.resume(this);
        if (ShareService.isAutomatic(this)) ShareService.resumeAutomatic(this);
        else if (ShareService.session != null) ShareService.session.refresh.run();
        updateStatus();
    }

    @Override protected void onPause() {
        if (PhoneShareService.observer == phoneObserver) PhoneShareService.observer = null;
        if (ShareService.observer == observer) ShareService.observer = null;
        super.onPause();
    }

    @Override protected void onStop() {
        if (showingPhones && PhoneShareService.adding()) phones.cancel();
        super.onStop();
    }

    @Override protected void onDestroy() {
        cancelled = true;
        phones.close();
        nearby.close();
        cancelBrowse();
        navigation.shutdownNow();
        worker.shutdownNow();
        if (busy != null) busy.dismiss();
        super.onDestroy();
    }

    @Override public void onBackPressed() { back(); }
    private void back() {
        if (busy != null) return;
        if (listingJob != null) {
            cancelBrowse();
            if (browser == null && !adding) render();
            return;
        }
        if (showingPhones) myDevices();
        else if (showingNearby && nearby.cancelPair()) render();
        else if (sharing || showingNearby) tab(false);
        else if (browser != null && !browser.path.isEmpty()) {
            if (browser.path.equals(shortcutRoots.get(browser.peer))) browse(browser, "");
            else browser.up();
        }
        else if (browser != null || adding) myDevices();
        else moveTaskToBack(true);
    }

    private void tab(boolean toShare) {
        if (!toShare) { myDevices(); return; }
        leavePhonePanel();
        nearby.cancelPair();
        cancelBrowse();
        rememberDraft();
        hideKeyboard();
        showingNearby = false;
        sharing = true;
        render();
    }

    void myDevices() {
        leavePhonePanel();
        nearby.cancelPair();
        cancelBrowse();
        hideKeyboard();
        showingNearby = sharing = adding = keyed = false;
        address = key = "";
        formError = null;
        browser = null;
        syncPeers();
        render();
    }

    private void hideKeyboard() {
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(), 0);
    }

    private void rememberDraft() {
        if (addressInput != null) {
            address = addressInput.getText().toString();
            key = keyInput.getText().toString();
        }
    }

    private void syncPeers() {
        List<String> ids = new ArrayList<>();
        for (PhoneBook.Record phone : PhoneBook.list(this)) {
            ids.add(phone.id);
            devices.phone(phone.id, phone.name, phone.ip + ":" + PhoneShareService.PORT);
        }
        devices.retainPhones(ids);
        ShareService.Session local = ShareService.session;
        devices.incoming(local == null ? Collections.emptyList() : local.incoming());
        // If Android recreated the activity, recover still-live service-side peers.
        if (local != null) for (Peer peer : local.connections()) {
            DeviceBook.Device saved = devices.direct(peer.address);
            if (!peer.isReverse() && saved != null && saved.peer == null)
                devices.remember(peer, peer.address, "");
        }
    }

    private String statusText() {
        if (nearby.pending()) return "●  주변 연결 요청";
        if (pendingApproval()) return "●  연결 요청";
        if (nearby.active()) return "●  주변 공유 중";
        int count = devices.count();
        if (count > 0) return "●  " + count + "대 연결";
        if (ShareService.isAutomatic(this))
            return ShareService.session == null ? "●  자동 공유 대기" : "●  자동 공유 중";
        return ShareService.session == null ? "" : "●  공유 중";
    }

    private static boolean pendingApproval() {
        ShareService.Session local = ShareService.session;
        return local != null && !local.automatic && local.approval.pending() != null;
    }

    private static boolean available(Peer peer) {
        ShareService.Session local = ShareService.session;
        return !peer.isReverse() || (local != null && local.linked(peer));
    }

    private void updateStatus() {
        if (busy != null || isDestroyed() || isFinishing()) return;
        ShareService.Session local = ShareService.session;
        syncPeers();
        if (pendingPeer != null && !available(pendingPeer)) cancelBrowse();
        if (browser != null && !available(browser.peer)) {
            cancelBrowse();
            browser = null;
            render();
            hint("이 기기의 양방향 연결이 종료됐어요.");
            return;
        }
        if (showingPhones || showingNearby || sharing || (browser == null && (!adding || local != shownSession))) {
            rememberDraft();
            render();
        } else {
            if (status != null) status.setText(statusText());
            if (shareTab != null) shareTab.setText(pendingApproval() ? "연결 요청 확인" : "내 폴더 공유");
            if (browser != null) browser.refreshLink();
        }
    }

    private void render() {
        root.removeAllViews();
        shownSession = ShareService.session;
        formConnect = null;
        formMode = formDuplex = null;
        addressInput = keyInput = null;
        LinearLayout head = row();
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.badge);
        head.addView(logo, dp(34), dp(34));
        flex(head, label("센드위치", 21, INK, true), 9);
        status = label(statusText(), 13, GREEN, true);
        head.addView(status);
        add(root, head, 12);

        LinearLayout tabs = row();
        tabs.setBackground(surface(SAND, 16, false));
        tabs.setPadding(dp(4), dp(4), dp(4), dp(4));
        flex(tabs, button("내 기기",
                sharing || showingNearby ? SAND : INK, () -> tab(false)), 0);
        nearbyTab = button(nearby.pending() ? "요청 확인" : "주변 기기",
                showingNearby ? INK : SAND, this::showNearby);
        flex(tabs, nearbyTab, 4);
        shareTab = button(pendingApproval() ? "연결 요청 확인" : "내 폴더 공유", sharing ? INK : SAND, () -> tab(true));
        flex(tabs, shareTab, 4);
        for (int i = 0; i < tabs.getChildCount(); i++) {
            Button tab = (Button) tabs.getChildAt(i);
            tab.setTextSize(14);
            tab.setPadding(dp(4), dp(8), dp(4), dp(8));
        }
        add(root, tabs, 12);

        if (showingPhones) phones.render();
        else if (showingNearby) nearby.render();
        else if (sharing) sharePage();
        else if (browser != null) browser.show();
        else if (adding) connectPage();
        else devicesPage();
    }

    void showPhones() {
        if (busy != null || showingPhones) return;
        nearby.cancelPair();
        cancelBrowse();
        hideKeyboard();
        browser = null;
        showingNearby = sharing = adding = false;
        showingPhones = true;
        render();
    }

    private void leavePhonePanel() {
        if (!showingPhones) return;
        showingPhones = false;
        phones.cancel();
    }

    void phonesChanged() {
        if (isDestroyed() || isFinishing() || busy != null) return;
        if (showingPhones && phones.completed()) {
            myDevices();
            hint("등록했어요. 내 기기에서 바로 열 수 있어요.");
            return;
        }
        syncPeers();
        if (showingPhones || (browser == null && !adding && !sharing && !showingNearby)) render();
    }

    void phonePermission(Runnable action) {
        networkAccess(true, true, () -> {
            if (!isDestroyed() && !isFinishing() && busy == null && PhoneShareService.permitted(this)) action.run();
        });
    }

    private void showNearby() {
        leavePhonePanel();
        cancelBrowse();
        rememberDraft();
        hideKeyboard();
        browser = null;
        sharing = adding = false;
        showingNearby = true;
        render();
        nearbyAccess(nearby::scan);
    }

    void nearbyAccess(Runnable action) {
        networkAccess(false, true, () -> {
            if (!isDestroyed() && !isFinishing() && showingNearby && busy == null) action.run();
        });
    }

    void nearbyChanged() {
        if (isDestroyed() || isFinishing()) return;
        if (showingNearby && busy == null) render();
        else {
            if (status != null) status.setText(statusText());
            if (nearbyTab != null) nearbyTab.setText(nearby.pending() ? "요청 확인" : "주변 기기");
        }
    }

    DeviceBook.Device nearbyDevice(String endpoint) { return devices.nearby(endpoint); }

    void nearbyOpen(String endpoint) {
        DeviceBook.Device device = devices.nearby(endpoint);
        if (device == null) return;
        myDevices();
        openDevice(device, false);
    }

    void pickNearbyFolder() { pickTree(NEARBY_TREE); }

    void pickNearbyFiles() { pickFiles(NEARBY_FILES); }

    private void addDevice(String endpoint, boolean lan) {
        cancelBrowse();
        adding = true;
        sharing = false;
        browser = null;
        address = endpoint;
        key = "";
        formError = null;
        keyed = lan;
        render();
    }

    private void devicesPage() {
        LinearLayout page = scrollBody();
        LinearLayout heading = row();
        flex(heading, title("등록한 기기"), 0);
        heading.addView(button("기기 추가", ORANGE, () -> addDevice("", false)));
        add(page, heading, 16);
        phones.entry(page);
        List<DeviceBook.Device> items = devices.all();
        if (items.isEmpty()) {
            add(page, caption("Android끼리는 휴대폰 등록을 이용하세요. PC나 Mac은 기기 추가에서 Tailscale 주소를 입력하세요."), 12);
            return;
        }
        add(page, caption("다른 기기를 열어도 기존 연결과 마지막 폴더가 유지돼요."), 8);
        for (DeviceBook.Device device : items) deviceCard(page, device);
        add(page, caption("등록한 휴대폰은 앱을 다시 열어도 남아요. 임시 주변 공유는 연결이 끝나면 사라져요."), 18);
    }

    private void deviceCard(LinearLayout page, DeviceBook.Device device) {
        Peer peer = device.peer;
        boolean opened = opening == device;
        ShareService.Session local = ShareService.session;
        boolean both = peer != null && local != null && local.linked(peer);
        LinearLayout card = card(page);
        LinearLayout top = row();
        LinearLayout description = column();
        TextView title = label(device.name, 18, INK, true);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        add(description, title, 0);
        boolean phone = !device.phoneId.isEmpty();
        add(description, caption(phone ? "Android  ·  전체 저장소  ·  읽기 전용" : device.address), 3);
        flex(top, description, 0);
        Button open = button(opened ? "연결 중…" : "열기", peer != null ? MINT : INK,
                () -> openDevice(device, false));
        open.setEnabled(!opened);
        open.setContentDescription(device.name + " 열기");
        top.addView(open);
        add(card, top, 0);
        String mode = phone ? "휴대폰" : device.incoming ? "상대가 연결함" : peer != null && peer.isNearby() ? "주변 기기"
                : device.keyed ? "내부망" : "Tailscale";
        if (phone && peer != null) mode = phoneTransport(peer);
        String state = both ? "양방향 연결" : peer == null ? "등록됨" : "연결됨";
        LinearLayout details = row();
        flex(details, label(mode + " · " + state, 13, peer == null ? MUTED : GREEN, true), 0);
        if (opened) {
            details.addView(link("취소", () -> { cancelBrowse(); render(); }));
        } else if (peer != null) {
            Button end = link("연결 해제", () -> disconnect(peer));
            end.setContentDescription(device.name + " 연결 해제");
            details.addView(end);
        } else if (!phone) {
            Button remove = link("삭제", () -> forgetDevice(device));
            remove.setContentDescription(device.name + " 등록 삭제");
            details.addView(remove);
        }
        add(card, details, 4);
        if (phone) {
            PhoneBook.Record saved = PhoneBook.get(this, device.phoneId);
            String vpn = saved == null ? "" : saved.tail;
            if (!vpn.isEmpty()) add(card, caption("Tailscale  " + vpn), 2);
            LinearLayout actions = row();
            flex(actions, link(vpn.isEmpty() ? "Tailscale 주소 추가" : "주소 변경",
                    () -> phoneAddress(device, vpn)), 0);
            actions.addView(link("휴대폰 등록 해제", () -> {
                new AlertDialog.Builder(this).setTitle("휴대폰 등록 해제")
                    .setMessage(device.name + "에서 이 휴대폰을 더 이상 열 수 없게 됩니다. 다시 연결하려면 두 기기에서 등록하세요.")
                    .setNegativeButton("취소", null).setPositiveButton("등록 해제", (dialog, which) -> {
                        cancelBrowse();
                        PhoneShareService.remove(this, device.phoneId);
                        myDevices();
                    }).show();
            }));
            add(card, actions, 0);
        }
        if (!device.incoming && autoShare.isTarget(this, device))
            add(card, label("휴대폰 자동 공유 허용  ·  읽기 전용", 13, GREEN, false), 3);
        if (!device.path.isEmpty()) {
            TextView last = caption("최근 폴더  ·  " + device.path);
            last.setSingleLine();
            last.setEllipsize(android.text.TextUtils.TruncateAt.START);
            add(card, last, 2);
        }
        if (device.error != null && !opened) {
            add(card, label(device.error, 13, BURNT, false), 6);
            if (peer != null && peer.isNearby())
                add(card, link("주변 기기 다시 찾기", this::showNearby), 2);
            else if (peer != null && !peer.isReverse())
                add(card, link("새로 연결", () -> openDevice(device, true)), 2);
        }
    }

    private void forgetDevice(DeviceBook.Device device) {
        if (autoShare.isTarget(this, device)) {
            hint("자동 공유를 허용한 기기예요. 내 폴더 공유에서 자동 공유를 먼저 꺼주세요.");
            return;
        }
        new AlertDialog.Builder(this).setTitle("기기 목록에서 삭제")
                .setMessage(device.name + " 등록을 삭제할까요? 상대 기기의 파일은 그대로 유지돼요.")
                .setNegativeButton("취소", null).setPositiveButton("삭제", (dialog, which) -> {
                    if (device.peer != null || autoShare.isTarget(this, device)) return;
                    devices.forget(device);
                    SavedDevices.write(devices, prefs.edit());
                    render();
                }).show();
    }

    static String phoneTransport(Peer peer) {
        return TailAccess.isTail(peer.address.split(":", 2)[0]) ? "Tailscale" : "Wi-Fi";
    }

    private void phoneAddress(DeviceBook.Device device, String current) {
        if (busy != null || opening != null) return;
        LinearLayout box = column();
        box.setPadding(dp(20), dp(10), dp(20), 0);
        add(box, caption("상대 휴대폰의 ‘내 기기’에 표시된 100.x 주소를 입력하세요. 등록된 휴대폰과 연결되면 양쪽에 자동으로 저장돼요."), 0);
        EditText field = input("예) 100.84.10.12", current, false);
        add(box, field, 10);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("휴대폰 Tailscale 주소").setView(box)
                .setNegativeButton("취소", null).setPositiveButton("연결 후 저장", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            String ip = field.getText().toString().trim();
            if (!TailAccess.isTail(ip) || ip.equals(PhoneShareService.tailAddress())) {
                field.setError("상대 휴대폰의 Tailscale IPv4 주소를 확인하세요.");
                return;
            }
            dialog.dismiss();
            if (busy == null && devices.all().contains(device))
                connect(device, device.address, "", null, true, ip);
        });
    }

    private void openDevice(DeviceBook.Device device, boolean renew) {
        if (busy != null || opening == device) return;
        if ((renew || device.peer == null) && device.keyed) {
            addDevice(device.address, true);
            return;
        }
        boolean needLan = device.keyed || (!device.phoneId.isEmpty() && needsLocalPermission()
                && AndroidTailAccess.active(this) == null);
        networkAccess(false, needLan, () -> {
            if (isDestroyed() || isFinishing() || busy != null || browser != null || sharing || adding || showingNearby || showingPhones) return;
            if (!devices.all().contains(device)) return;
            connect(device, device.address, "", null, renew);
        });
    }

    private void connectPage() {
        LinearLayout page = scrollBody();
        ShareService.Session local = shownSession;
        add(page, title("다른 기기 열기"), 22);
        add(page, caption("두 기기에서 Tailscale을 켜고 상대의 100.x 주소를 입력하세요. 접속 키는 필요 없어요."), 7);
        LinearLayout card = card(page);
        add(card, strong("기기 주소 또는 연결 링크"), 0);
        addressInput = input("예) 100.84.10.12:47821", address, false);
        add(card, addressInput, 7);
        Switch useKey = formMode = new Switch(this);
        useKey.setText("내부망 · 접속 키 사용");
        useKey.setTextColor(INK);
        useKey.setMinHeight(dp(48));
        useKey.setChecked(keyed);
        add(card, useKey, 8);
        keyInput = input("공유 기기에 표시된 접속 키", key, true);
        keyInput.setVisibility(keyed ? View.VISIBLE : View.GONE);
        if (keyed) addressInput.setHint("예) 192.168.0.10:47821");
        add(card, keyInput, 7);
        useKey.setOnCheckedChangeListener((v, checked) -> {
            keyed = checked;
            if (!checked) keyInput.setText("");
            keyInput.setVisibility(checked ? View.VISIBLE : View.GONE);
            addressInput.setHint(checked ? "예) 192.168.0.10:47821" : "예) 100.84.10.12:47821");
        });
        addressInput.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(Editable s) {
                String link = s.toString().trim();
                int split = link.indexOf('#');
                if (split > 0) {
                    useKey.setChecked(true);
                    keyInput.setText(link.substring(split + 1).trim());
                    s.replace(0, s.length(), link.substring(0, split).replaceFirst("^sendwich://", ""));
                } else if (link.startsWith("sendwich://") && link.length() > 11) {
                    useKey.setChecked(false);
                    s.replace(0, s.length(), link.substring(11));
                }
            }
        });
        Switch duplex = formDuplex = new Switch(this);
        if (local != null && !local.automatic) {
            duplex.setText("양방향 연결");
            duplex.setTextColor(INK);
            duplex.setMinHeight(dp(48));
            duplex.setChecked(local.duplexOnConnect);
            duplex.setOnCheckedChangeListener((v, checked) -> local.duplexOnConnect = checked);
            add(card, duplex, 12);
            add(card, caption("켜면 상대 기기에서도 내 공유 항목을 열 수 있어요.\n" + local.scope()), 2);
        } else if (ShareService.isAutomatic(this)) {
            add(card, caption("자동 공유를 허용한 기기는 이 휴대폰의 Tailscale 주소로 접속할 수 있어요."), 14);
        } else {
            add(card, caption("양쪽에서 탐색하려면 내 폴더 공유를 먼저 시작하세요. 연결한 뒤에도 설정할 수 있어요."), 14);
        }
        formConnect = button(opening == null && listingJob == null ? "연결하기" : "연결 중…", ORANGE, () -> {
            address = addressInput.getText().toString();
            key = keyInput.getText().toString();
            if (address.trim().isEmpty()) {
                addressInput.setError("공유 기기의 주소를 입력하세요.");
                return;
            }
            if (keyed && key.trim().isEmpty()) {
                keyInput.setError("내부망으로 연결하려면 접속 키를 입력하세요.");
                return;
            }
            String endpoint = address, secret = keyed ? key : "";
            boolean both = local != null && !local.automatic && duplex.isChecked();
            networkAccess(false, keyed, () -> {
                if (busy != null || isDestroyed() || sharing || !adding) return;
                connect(null, endpoint, secret, both ? local : null, false);
            });
        });
        formEnabled(listingJob == null);
        add(card, formConnect, 20);
        if (formError != null) add(card, label(formError, 14, BURNT, false), 10);
        add(page, link("내 기기로 돌아가기", this::myDevices), 4);
        add(page, strong("연결 정보는 어디에 있나요?"), 24);
        add(page, caption("상대 기기의 ‘내 폴더 공유’에서 주소나 연결 링크를 복사하세요. Android에서 수동으로 공유할 때는 상대 기기에서 요청을 한 번 허용하세요."), 6);
    }

    private void formEnabled(boolean enabled) {
        formConnect.setEnabled(enabled);
        formConnect.setText(enabled ? "연결하기" : "연결 중…");
        formMode.setEnabled(enabled);
        formDuplex.setEnabled(enabled);
        addressInput.setEnabled(enabled);
        keyInput.setEnabled(enabled);
    }

    // No directory-opening dialog and no implicit change to the other peers.
    private void connect(DeviceBook.Device device, String endpoint, String secret, ShareService.Session offer, boolean renew) {
        connect(device, endpoint, secret, offer, renew, null);
    }

    private void connect(DeviceBook.Device device, String endpoint, String secret, ShareService.Session offer,
                         boolean renew, String tailIp) {
        cancelBrowse();
        long id = listingId;
        hideKeyboard();
        opening = device;
        Peer existing = device == null || renew ? null : device.peer;
        pendingPeer = existing;
        String path = device == null ? "" : device.path;
        if (device != null) {
            device.error = null;
            render();
        } else if (formConnect != null) {
            formEnabled(false);
        }
        listingJob = navigation.submit(() -> {
            try {
                PhoneBook.Opened phone = device == null || device.phoneId.isEmpty() ? null
                        : tailIp == null ? PhoneBook.open(this, device.phoneId, path)
                        : PhoneBook.openTail(this, device.phoneId, path, tailIp);
                Peer peer = phone != null ? phone.peer : existing != null ? existing :
                        new Peer(endpoint, secret, new AndroidTailAccess(this, null));
                FileBrowser next;
                if (phone != null) next = new FileBrowser(this, peer, phone.path, phone.listing);
                else try {
                    next = new FileBrowser(this, peer, path, peer.list(path));
                } catch (IOException error) {
                    if (path.isEmpty() || Thread.currentThread().isInterrupted()) throw error;
                    next = new FileBrowser(this, peer, "", peer.list(""));
                }
                FileBrowser result = next;
                runOnUiThread(() -> {
                    if (id != listingId || isDestroyed() || sharing || browser != null) return;
                    if (!available(peer)) { cancelBrowse(); updateStatus(); return; }
                    if (peer.isPhone() && !PhoneBook.contains(this, peer.phoneId())) { cancelBrowse(); render(); return; }
                    if (peer.isPhone() && !TailAccess.isTail(peer.address.split(":", 2)[0]))
                        PhoneShareService.exchange(peer.phoneId());
                    if (!peer.isReverse() && !peer.isNearby() && !peer.isPhone()) {
                        DeviceBook.Device previous = devices.direct(peer.address);
                        if (previous != null && previous.peer != null && previous.peer != peer) {
                            ShareService.Session local = ShareService.session;
                            Peer prior = previous.peer;
                            devices.disconnect(prior);
                            if (local != null) local.unlink(prior);
                        }
                    }
                    openBrowser(result);
                    if (offer != null && !offer.automatic && offer == ShareService.session) offer.link(peer);
                    if (!path.equals(result.path)) hint("이전 폴더를 열 수 없어 처음 위치로 돌아왔어요.");
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (id != listingId || isDestroyed()) return;
                    cancelBrowse();
                    String message = error instanceof IOException && error.getMessage() != null ?
                            error.getMessage() : "상대 기기의 주소와 연결 상태를 확인하세요.";
                    if (device != null) {
                        // Phone opens authenticate afresh. Don't show the previous session as
                        // connected after a failed check, but keep its bookmark and last path.
                        if (!device.phoneId.isEmpty()) device.peer = null;
                        device.error = message;
                    } else formError = message;
                    render();
                });
            }
        });
    }

    void linkControls(LinearLayout parent, FileBrowser remote) {
        parent.removeAllViews();
        ShareService.Session local = ShareService.session;
        Peer peer = remote.peer;
        if (peer.isPhone() || peer.isNearby() || local == null || local.automatic || local.key.equals(peer.key)) {
            parent.setVisibility(View.GONE);
            return;
        }
        parent.setVisibility(View.VISIBLE);
        LinearLayout line = row();
        line.setBackground(surface(SAND, 12, false));
        line.setPadding(dp(10), dp(4), dp(4), dp(4));
        if (local.linked(peer)) {
            flex(line, caption("양방향 연결 중  ·  " + local.scope()), 0);
            line.addView(link("양방향 해제", () -> local.unlink(peer)));
        } else if (local.linking(peer)) {
            flex(line, caption("양방향 연결 중…"), 0);
            line.addView(link("취소", () -> local.unlink(peer)));
        } else if (!peer.isReverse()) {
            flex(line, caption("상대에게 공유할 범위\n" + local.scope()), 0);
            line.addView(link("양방향 연결", () -> {
                if (browser == remote) local.link(peer);
            }));
        }
        add(parent, line, 0);
        if (local.error(peer) != null) add(parent, label(local.error(peer), 13, BURNT, false), 6);
    }

    private void sharePage() {
        LinearLayout page = scrollBody();
        ShareService.Session current = ShareService.session;
        if (ShareService.isAutomatic(this) || (current != null && current.automatic)) {
            autoShare.status(this, page, devices, this::requestReadStorage);
            return;
        }
        if (current != null) {
            LinearLayout header = row();
            flex(header, title(current.name), 0);
            header.addView(button("공유 중지", PEACH, () -> stopService(new Intent(this, ShareService.class))));
            add(page, header, 16);
            add(page, caption(current.readOnly ? "읽기 전용으로 공유 중" : "파일 가져오기와 보내기 허용 중"), 4);
            TailApproval.Request pending = current.approval.pending();
            if (pending != null) {
                LinearLayout request = card(page);
                request.setBackground(surface(PEACH, 20, false));
                add(request, strong("Tailscale 연결 요청"), 0);
                add(request, label(pending.ip, 21, INK, true), 6);
                add(request, caption(current.scope()), 6);
                add(request, caption("연결을 요청한 기기의 Tailscale IP와 일치할 때만 허용하세요. 이번 공유 동안 이 주소에서 접근할 수 있어요."), 8);
                LinearLayout actions = row();
                flex(actions, button("거절", WHITE, () -> current.approval.decide(pending, false)), 0);
                Button allow = button("허용", INK, () -> current.approval.decide(pending, true));
                allow.setFilterTouchesWhenObscured(true);
                flex(actions, allow, 8);
                add(request, actions, 12);
            }
            List<Peer> connected = current.connections();
            if (!connected.isEmpty()) {
                add(page, strong("양방향 연결  ·  " + connected.size() + "대"), 14);
                for (Peer peer : connected) {
                    LinearLayout line = row();
                    DeviceBook.Device entry = devices.find(peer);
                    flex(line, caption(entry == null ? peer.address : entry.name + "\n" + peer.address), 0);
                    line.addView(link("양방향 해제", () -> current.unlink(peer)));
                    add(page, line, 4);
                }
                add(page, button("내 기기에서 열기", SAND, this::myDevices), 4);
                add(page, caption("한 기기의 양방향 연결을 해제해도 다른 연결과 내 공유는 유지돼요."), 6);
            }
            if (browser != null && !current.linked(browser.peer)) {
                LinearLayout controls = column();
                linkControls(controls, browser);
                add(page, controls, 14);
            } else if (connected.isEmpty()) {
                add(page, caption("내 기기에서 연결할 기기를 열고 양방향 연결을 켜세요."), 10);
            }
            LinearLayout tail = card(page);
            LinearLayout options = row();
            flex(options, strong("Tailscale · 기본 연결"), 0);
            options.addView(link("새로고침", current.refresh));
            add(tail, options, 0);
            if (current.tailAddress != null) {
                shareAddress(tail, current.tailAddress + ":" + current.port, "");
                add(tail, caption("접속 키 없이 주소로 연결해요. 처음 접근하는 기기는 여기에서 허용하세요."), 10);
            } else {
                add(tail, caption("Tailscale 앱에서 연결을 켠 뒤 새로고침하세요. VPN을 확인할 수 없으면 접속 키가 필요해요."), 4);
            }
            String approved = current.approval.approved();
            if (!approved.isEmpty()) {
                add(tail, label("허용한 주소 · " + approved, 14, GREEN, true), 12);
                add(tail, caption("공유를 중지하면 연결과 접근 허용이 모두 종료돼요."), 4);
            }
            LinearLayout info = card(page);
            add(info, strong("내부망 · 접속 키 사용"), 0);
            boolean hasLan = false;
            for (String ip : current.addresses) {
                if (ip.equals(current.tailAddress)) continue;
                if (TailAccess.isTail(ip)) add(info, caption("VPN 미확인 · 접속 키 필요"), 8);
                shareAddress(info, ip + ":" + current.port, "#" + current.key);
                hasLan = true;
            }
            if (!hasLan) add(info, caption("내부망 주소가 없어요. Wi-Fi에 연결한 뒤 새로고침하세요."), 8);
            LinearLayout secret = row();
            flex(secret, strong("접속 키"), 0);
            TextView value = label("••••••••••••••••", 15, MUTED, false);
            value.setTextIsSelectable(true);
            Button toggle = link("보기", () -> {});
            toggle.setOnClickListener(v -> {
                boolean reveal = !current.key.contentEquals(value.getText());
                value.setText(reveal ? current.key : "••••••••••••••••");
                toggle.setText(reveal ? "숨기기" : "보기");
            });
            secret.addView(toggle);
            secret.addView(link("키 복사", () -> copy("접속 키", current.key)));
            add(info, secret, 12);
            add(info, value, 0);
            add(info, caption("내부망 링크에는 접속 키가 포함돼요. 신뢰하는 기기에만 전달하세요. 공유를 중지하면 키가 만료돼요."), 12);
            return;
        }
        if (ShareService.starting) {
            add(page, caption("공유를 준비하고 있어요…"), 24);
            return;
        }
        autoShare.setup(this, page, devices, this::requestReadStorage, this::enableAutomatic);
        add(page, title("수동 공유"), 20);
        LinearLayout choices = row();
        flex(choices, button("폴더 하나", allStorage ? WHITE : PEACH, () -> chooseMode(false)), 0);
        flex(choices, button("전체 저장소", allStorage ? PEACH : WHITE, () -> chooseMode(true)), 8);
        add(page, choices, 14);
        if (ShareService.error != null) add(page, label(ShareService.error, 14, BURNT, true), 12);
        LinearLayout settings = card(page);
        if (allStorage) {
            add(settings, strong("내부 저장소와 연결된 외장 저장소"), 0);
            add(settings, caption("허용한 Tailscale 기기와 접속 키를 가진 기기에서 사진, 다운로드, 숨김 파일 등을 열 수 있어요. Android가 보호하는 앱 전용 데이터는 제외돼요."), 8);
        } else {
            add(settings, strong("공유할 폴더"), 0);
            if (tree != null) add(settings, label(treeName, 18, INK, true), 8);
            add(settings, button(tree == null ? "폴더 선택" : "다른 폴더 선택", SAND,
                    () -> pickTree(SHARE_TREE)), 12);
        }
        Switch allowWrites = new Switch(this);
        allowWrites.setText("파일 보내기 허용");
        allowWrites.setTextColor(INK);
        allowWrites.setMinHeight(dp(48));
        allowWrites.setChecked(allStorage ? allWritable : writable);
        allowWrites.setOnCheckedChangeListener((v, checked) -> {
            if (allStorage) {
                allWritable = checked;
                if (Build.VERSION.SDK_INT < 30) render();
            } else writable = checked;
        });
        add(settings, allowWrites, 16);
        add(settings, caption("끄면 읽기 전용으로 공유해요. 기존 파일은 덮어쓰지 않습니다."), 2);
        if (allStorage && !SharedVolumes.allowed(this, allWritable)) {
            add(settings, caption(Build.VERSION.SDK_INT >= 30
                    ? "설정에서 센드위치의 모든 파일 접근을 허용한 뒤, 여기로 돌아와 공유를 시작하세요."
                    : "전체 저장소를 공유하려면 파일 접근을 허용하세요."), 16);
            add(settings, button(Build.VERSION.SDK_INT >= 30 ? "모든 파일 접근 설정" : "파일 접근 허용",
                    ORANGE, this::requestStorage), 12);
        } else {
            if (allStorage) add(settings, label("저장소 접근 허용됨", 13, GREEN, true), 16);
            add(settings, button("공유 시작", ORANGE, this::startShare), 18);
        }
        add(page, caption("공유 중에는 앱을 닫아도 알림에서 공유를 중지할 수 있어요. Android가 백그라운드 실행 시간을 제한할 수 있습니다."), 18);
    }

    void requestReadStorage() {
        allWritable = false;
        requestStorage();
    }

    private void enableAutomatic(List<String> addresses) {
        networkAccess(true, false, () -> {
            if (isDestroyed() || isFinishing() || !sharing || ShareService.starting ||
                    ShareService.session != null || ShareService.isAutomatic(this)) return;
            if (!SharedVolumes.allowed(this, false) || !autoShare.valid(devices, addresses)) {
                hint("저장소 권한과 허용할 기기를 다시 확인하세요.");
                render();
                return;
            }
            try {
                ShareService.enableAutomatic(this, addresses);
                allWritable = false;
                render();
            } catch (IOException | RuntimeException e) {
                hint(e instanceof IOException && e.getMessage() != null ? e.getMessage()
                        : "자동 공유를 시작할 수 없어요. Tailscale 연결과 앱 권한을 확인하세요.");
            }
        });
    }

    private void shareAddress(LinearLayout parent, String host, String fragment) {
        LinearLayout line = row();
        TextView address = strong(host);
        address.setTextIsSelectable(true);
        flex(line, address, 0);
        line.addView(link("주소 복사", () -> copy("기기 주소", host)));
        add(parent, line, 0);
        add(parent, button(fragment.isEmpty() ? "Tailscale 링크 복사" : "키 포함 링크 복사",
                fragment.isEmpty() ? ORANGE : SAND,
                () -> copy("연결 링크", "sendwich://" + host + fragment)), 0);
    }

    private void chooseMode(boolean all) {
        if (allStorage == all) return;
        ShareService.error = null;
        allStorage = all;
        allWritable = false;
        render();
    }

    private void requestStorage() {
        if (Build.VERSION.SDK_INT < 30) {
            requestPermissions(allWritable
                    ? new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}
                    : new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, STORAGE);
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (android.content.ActivityNotFoundException | SecurityException noList) {
                hint("설정에서 ‘모든 파일 접근’을 검색해 센드위치를 허용하세요.");
            }
        }
    }

    private void startShare() {
        if (!allStorage && tree == null) {
            pickTree(SHARE_TREE);
            return;
        }
        if (allStorage && !SharedVolumes.allowed(this, allWritable)) {
            render();
            return;
        }
        final Intent intent = new Intent(this, ShareService.class)
                .putExtra(ShareService.ALL, allStorage)
                .putExtra(ShareService.READ_ONLY, !(allStorage ? allWritable : writable));
        if (!allStorage) intent.setData(tree);
        networkAccess(true, true, () -> {
            try {
                startForegroundService(intent);
                allWritable = false;
            } catch (RuntimeException e) {
                hint("공유를 시작할 수 없어요. Android 앱 권한을 확인하세요.");
            }
        });
    }

    private void copy(String label, String value) {
        ClipData clip = ClipData.newPlainText(label, value);
        if (Build.VERSION.SDK_INT >= 33) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        if (Build.VERSION.SDK_INT < 33) hint(label + " 복사 완료");
    }

    private boolean needsLocalPermission() {
        return Build.VERSION.SDK_INT >= 37 &&
                checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED;
    }

    private void networkAccess(boolean share, boolean lan, Runnable action) {
        List<String> permissions = new ArrayList<>();
        if (lan && needsLocalPermission()) permissions.add(Manifest.permission.ACCESS_LOCAL_NETWORK);
        if (share && Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (permissions.isEmpty()) action.run();
        else {
            afterPermission = () -> {
                if (lan && needsLocalPermission()) {
                    hint("내부망을 사용하려면 설정에서 로컬 네트워크 접근을 허용하세요.");
                    if (!share) return;
                }
                action.run();
            };
            requestPermissions(permissions.toArray(new String[0]), NETWORK);
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == STORAGE) {
            if (!SharedVolumes.allowed(this, allWritable)) hint("전체 저장소 접근이 허용되지 않았어요.");
            render();
            return;
        }
        if (code != NETWORK || afterPermission == null) return;
        Runnable action = afterPermission;
        afterPermission = null;
        action.run();
    }

    boolean hasShortcutProfile(Peer peer) { return profiles.containsKey(peer); }

    void changeShortcutProfile(FileBrowser source, Listing rootListing) {
        lookupShortcut(source, rootListing, null);
    }

    void shortcut(FileBrowser source, Listing rootListing, FolderShortcuts.Shortcut item) {
        lookupShortcut(source, rootListing, item);
    }

    private void lookupShortcut(FileBrowser source, Listing rootListing, FolderShortcuts.Shortcut item) {
        if (busy != null || browser != source || showingNearby || sharing || !rootListing.virtualRoot) return;
        cancelBrowse();
        long id = listingId;
        Peer peer = source.peer;
        pendingPeer = peer;
        FolderShortcuts.Choice selected = profiles.get(peer);
        boolean switchOnly = item == null;
        FolderShortcuts.Shortcut requested = switchOnly ? FolderShortcuts.forRoot(rootListing).get(0) : item;
        String profile = switchOnly || selected == null ? "" : selected.profile;
        root.postDelayed(() -> {
            if (id == listingId && browser == source) source.loading(true);
        }, 400);
        listingJob = navigation.submit(() -> {
            try {
                List<FolderShortcuts.Choice> found = FolderShortcuts.resolve(rootListing, requested, profile, peer::list);
                runOnUiThread(() -> {
                    if (id != listingId || browser != source || isFinishing() || isDestroyed()) return;
                    cancelBrowse();
                    if (!available(peer)) { updateStatus(); return; }
                    if (found.isEmpty()) {
                        hint("해당 폴더가 없거나 접근할 수 없어요. 드라이브에서 위치를 확인하세요.");
                        return;
                    }
                    boolean choosingUser = found.get(0).path.isEmpty();
                    if (switchOnly && !choosingUser) {
                        profiles.remove(peer);
                        render();
                        hint("사용할 수 있는 사용자 폴더가 하나예요.");
                        return;
                    }
                    if (!choosingUser && found.size() == 1) {
                        openShortcut(source, found.get(0));
                        return;
                    }
                    String[] labels = new String[found.size()];
                    for (int i = 0; i < labels.length; i++) labels[i] = found.get(i).label;
                    new AlertDialog.Builder(this)
                            .setTitle(choosingUser ? "사용자 폴더 선택" : requested.label + " 위치 선택")
                            .setItems(labels, (dialog, which) -> {
                                if (source != browser || !available(peer)) return;
                                FolderShortcuts.Choice chosen = found.get(which);
                                if (choosingUser) {
                                    profiles.put(peer, chosen);
                                    render();
                                    if (!switchOnly) lookupShortcut(source, rootListing, item);
                                } else openShortcut(source, chosen);
                            }).setNegativeButton("취소", null).show();
                });
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> {
                    if (id != listingId || browser != source) return;
                    cancelBrowse();
                    hint(e.getClass() == IOException.class && e.getMessage() != null ? e.getMessage()
                            : "바로가기를 열 수 없어요. 연결과 폴더 권한을 확인하세요.");
                });
            }
        });
    }

    private void openShortcut(FileBrowser source, FolderShortcuts.Choice choice) {
        shortcutRoots.put(source.peer, choice.path);
        browse(source, choice.path);
    }

    // Directory navigation never takes over the screen. Keep the current list scrollable
    // and apply only the most recent response while it still belongs to this browser.
    void browse(FileBrowser source, String path) {
        loadFolder(source, source.peer, path);
    }

    private void loadFolder(FileBrowser source, Peer peer, String path) {
        if (busy != null || browser != source || sharing || path.equals(pendingPath)) return;
        cancelBrowse();
        long id = listingId;
        pendingPath = path;
        pendingPeer = peer;
        root.postDelayed(() -> {
            if (id == listingId && browser == source && !sharing) {
                source.loading(true);
            }
        }, 450);
        listingJob = navigation.submit(() -> {
            try {
                FileBrowser next = new FileBrowser(this, peer, path, peer.list(path));
                runOnUiThread(() -> {
                    if (id != listingId || browser != source || sharing) return;
                    if (!available(peer)) { cancelBrowse(); updateStatus(); return; }
                    openBrowser(next);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (id != listingId || browser != source) return;
                    cancelBrowse();
                    hint(e instanceof IOException && e.getMessage() != null ?
                            e.getMessage() : "폴더를 열 수 없어요. 접근 권한과 연결을 확인하세요.");
                });
            }
        });
    }

    void cancelBrowse() {
        listingId++;
        pendingPath = null;
        pendingPeer = null;
        opening = null;
        if (listingJob != null) {
            listingJob.cancel(true);
            listingJob = null;
            if (browser != null) browser.loading(false);
            if (formConnect != null) formEnabled(true);
        }
    }

    void openBrowser(FileBrowser next) {
        cancelBrowse();
        if (!available(next.peer)) {
            updateStatus();
            return;
        }
        DeviceBook.Device old = devices.find(next.peer);
        devices.remember(next.peer, next.device(), next.path);
        if (!next.peer.isReverse() && !next.peer.isNearby() && !next.peer.isPhone() && old == null)
            SavedDevices.write(devices, prefs.edit());
        if (next.path.isEmpty()) shortcutRoots.remove(next.peer);
        browser = next;
        address = key = "";
        showingNearby = keyed = adding = sharing = false;
        formError = null;
        hideKeyboard();
        render();
    }

    void disconnect() {
        if (browser != null) disconnect(browser.peer);
    }

    private void disconnect(Peer peer) {
        if (busy != null || devices.find(peer) == null) return;
        cancelBrowse();
        if (browser != null && browser.peer == peer) browser = null;
        devices.disconnect(peer);
        ShareService.Session local = ShareService.session;
        if (local != null) local.unlink(peer);
        myDevices();
    }

    void pickUploads() {
        cancelBrowse();
        pickerOwner = browser;
        pickFiles(SEND_FILES);
    }

    private void pickFiles(int purpose) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(intent, purpose);
    }

    void pickDownloadFolder() { pickTree(GET_TREE); }

    private void pickTree(int purpose) {
        cancelBrowse();
        if (purpose == GET_TREE) pickerOwner = browser;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (purpose == SHARE_TREE) intent.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, purpose);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        FileBrowser owner = pickerOwner;
        pickerOwner = null;
        if (resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (requestCode == SHARE_TREE && uri != null) {
            sharing = true;
            int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            runTask("폴더 확인 중", () -> {
                String name = new AndroidFolder(getContentResolver(), uri).name();
                getContentResolver().takePersistableUriPermission(uri, flags);
                if (tree != null && !tree.equals(uri)) {
                    try { getContentResolver().releasePersistableUriPermission(tree,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION); }
                    catch (SecurityException ignored) { /* May already have been revoked. */ }
                }
                return name;
            }, name -> {
                tree = uri;
                treeName = name;
                prefs.edit().putString("tree", uri.toString()).putString("treeName", name).apply();
                if ((flags & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0) writable = false;
                render();
            });
        } else if (requestCode == NEARBY_TREE && uri != null && showingNearby) {
            nearby.folder(uri, (data.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0);
        } else if (requestCode == NEARBY_FILES && showingNearby) {
            nearby.addFiles(selectedFiles(data));
        } else if (browser == null || owner != browser || !available(browser.peer)) {
            hint("공유 기기에 다시 연결하세요.");
        } else if (requestCode == GET_TREE && uri != null) {
            browser.download(uri);
        } else if (requestCode == SEND_FILES) {
            List<Uri> files = selectedFiles(data);
            if (!files.isEmpty()) browser.upload(files);
        }
    }

    private static List<Uri> selectedFiles(Intent data) {
        List<Uri> files = new ArrayList<>();
        if (data.getClipData() != null) {
            ClipData clip = data.getClipData();
            for (int i = 0; i < clip.getItemCount(); i++) files.add(clip.getItemAt(i).getUri());
        } else if (data.getData() != null) files.add(data.getData());
        return files;
    }

    interface Job<T> { T run() throws Exception; }

    <T> void runTask(String title, Job<T> task, Consumer<T> done) {
        if (busy != null || isDestroyed()) return;
        cancelBrowse();
        cancelled = false;
        LinearLayout body = column();
        body.setPadding(dp(24), dp(12), dp(24), 0);
        transferText = caption("");
        transferText.setVisibility(View.GONE);
        add(body, transferText, 0);
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        add(body, bar, 8);
        busy = new AlertDialog.Builder(this).setTitle(title).setView(body).setCancelable(false)
                .setNegativeButton("취소", null).show();
        busy.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
            cancelled = true;
            busy.setTitle("취소하는 중…");
            v.setEnabled(false);
        });
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        worker.execute(() -> {
            try {
                T result = task.run();
                runOnUiThread(() -> {
                    if (!endTask()) return;
                    done.accept(result);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (!endTask()) return;
                    String detail = e instanceof IOException && e.getMessage() != null ?
                            e.getMessage() : "폴더 접근 권한과 기기 연결 상태를 확인하세요.";
                    new AlertDialog.Builder(this).setTitle(title + " · 실패")
                            .setMessage(detail).setPositiveButton("확인", null).show();
                });
            }
        });
    }

    private boolean endTask() {
        if (isDestroyed() || isFinishing()) return false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        busy.dismiss();
        busy = null;
        root.post(this::updateStatus);
        if (cancelled) hint("작업을 중지했어요. 전송이 끝난 파일은 유지됩니다.");
        return !cancelled;
    }

    void checkCancellation() throws IOException {
        if (cancelled) throw new IOException("작업 취소");
    }

    Progress progress(String name) throws IOException {
        checkCancellation();
        return new Progress() {
            long next;
            @Override public void update(long done, long total) throws IOException {
                checkCancellation();
                long now = android.os.SystemClock.elapsedRealtime();
                if (now < next && done != total) return;
                next = now + 120;
                runOnUiThread(() -> {
                    if (busy == null || isDestroyed()) return;
                    transferText.setVisibility(View.VISIBLE);
                    transferText.setText(name + "\n" + FileBrowser.size(done)
                            + (total > 0 ? " / " + FileBrowser.size(total) : ""));
                    bar.setIndeterminate(total <= 0);
                    if (total > 0) bar.setProgress((int) (done * 100.0 / total));
                });
            }
        };
    }
}
