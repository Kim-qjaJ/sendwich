package app.sendwich;

import android.app.AlertDialog;
import android.os.Build;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static app.sendwich.Screen.*;

/** Only the explicit, confirmed selection is passed to the service. A bookmark is not a grant. */
final class AutoSharePanel {
    private final Set<String> selection = new LinkedHashSet<>();

    private static String ip(DeviceBook.Device d) {
        int split = d.address.lastIndexOf(':');
        return split > 0 ? d.address.substring(0, split) : "";
    }

    private static Map<String, String> eligible(DeviceBook devices) {
        Map<String, String> names = new LinkedHashMap<>();
        for (DeviceBook.Device d : devices.saved()) {
            String ip = ip(d);
            if (!d.keyed && !d.incoming && TailAccess.isTail(ip)) names.putIfAbsent(ip, d.name);
        }
        return names;
    }

    boolean isTarget(Screen ui, DeviceBook.Device device) {
        return ShareService.isAutomatic(ui) && ShareService.automaticPeers(ui).contains(ip(device));
    }

    boolean valid(DeviceBook devices, List<String> addresses) {
        return !addresses.isEmpty() && addresses.size() <= 2 && selection.size() == addresses.size()
                && selection.containsAll(addresses) && eligible(devices).keySet().containsAll(addresses);
    }

    private void storage(Screen ui, LinearLayout card, Runnable requestStorage) {
        ui.add(card, ui.caption("자동 공유를 사용하려면 휴대폰의 저장소 접근을 허용하세요."), 12);
        ui.add(card, ui.button(Build.VERSION.SDK_INT >= 30 ? "모든 파일 접근 설정" : "파일 접근 허용",
                SAND, requestStorage), 8);
    }

    void setup(Screen ui, LinearLayout page, DeviceBook devices, Runnable requestStorage,
               Consumer<List<String>> enable) {
        Map<String, String> options = eligible(devices);
        selection.retainAll(options.keySet());
        LinearLayout card = ui.card(page);
        ui.add(card, ui.label("전체 저장소 자동 공유", 19, INK, true), 0);
        ui.add(card, ui.label("Tailscale 전용  ·  읽기 전용", 14, GREEN, true), 6);
        if (options.isEmpty()) {
            ui.add(card, ui.caption("내 기기에서 컴퓨터의 Tailscale 주소를 먼저 등록하세요. 내 저장소를 읽을 기기를 최대 두 대까지 선택할 수 있어요."), 10);
            return;
        }
        if (!SharedVolumes.allowed(ui, false)) {
            storage(ui, card, requestStorage);
            return;
        }
        ui.add(card, ui.caption("사진, 다운로드, 숨김 파일까지 읽고 가져올 수 있는 기기를 최대 두 대까지 고르세요."), 10);
        Button start = ui.button("자동 공유 켜기", ORANGE, () -> confirm(ui, enable));
        start.setFilterTouchesWhenObscured(true);
        updateButton(start);
        for (Map.Entry<String, String> entry : options.entrySet()) {
            String ip = entry.getKey();
            CheckBox box = new CheckBox(ui);
            box.setText(entry.getValue() + "\n" + ip);
            box.setContentDescription(ip + " 자동 공유 허용");
            box.setTextColor(INK);
            box.setTextSize(15);
            box.setMinHeight(ui.dp(54));
            box.setFilterTouchesWhenObscured(true);
            box.setChecked(selection.contains(ip));
            box.setOnCheckedChangeListener((button, checked) -> {
                if (checked && selection.size() >= 2) {
                    button.setChecked(false);
                    ui.hint("최대 두 대까지 허용할 수 있어요.");
                    return;
                }
                if (checked) selection.add(ip);
                else selection.remove(ip);
                updateButton(start);
            });
            ui.add(card, box, 6);
        }
        ui.add(card, start, 12);
        ui.add(card, ui.caption("재부팅 후 잠금을 풀거나 앱을 다시 열거나 업데이트하면 Tailscale 연결을 기다렸다가 다시 공유해요."), 10);
    }

    private void updateButton(Button start) {
        start.setEnabled(!selection.isEmpty());
        start.setAlpha(selection.isEmpty() ? .5f : 1f);
    }

    private void confirm(Screen ui, Consumer<List<String>> enable) {
        if (selection.isEmpty() || selection.size() > 2) return;
        List<String> selected = new ArrayList<>(selection);
        AlertDialog dialog = new AlertDialog.Builder(ui)
                .setTitle("전체 저장소를 자동 공유할까요?")
                .setMessage("아래 Tailscale 주소에서 매번 승인 없이 숨김 파일을 포함한 전체 저장소를 읽고 가져올 수 있어요.\n\n"
                        + String.join("\n", selected)
                        + "\n\n각 기기의 주소를 확인하세요. 기기 재등록이나 주소 변경 전에는 자동 공유를 꺼주세요.")
                .setNegativeButton("취소", null)
                .setPositiveButton("켜기", (d, which) -> enable.accept(selected)).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
    }

    void status(Screen ui, LinearLayout page, DeviceBook devices, Runnable requestStorage) {
        selection.clear();
        if (!ShareService.isAutomatic(ui)) {
            ui.add(page, ui.caption("자동 공유를 끄고 있어요…"), 20);
            return;
        }
        ShareService.Session session = ShareService.session;
        boolean active = session != null && session.automatic && session.tailAddress != null;
        LinearLayout card = ui.card(page);
        ui.add(card, ui.label(active ? "자동 공유 중" : "자동 공유 대기 중", 21, active ? GREEN : BURNT, true), 0);
        ui.add(card, ui.strong("전체 저장소  ·  읽기 전용  ·  Tailscale 전용"), 8);
        if (active) {
            ui.add(card, ui.caption("컴퓨터의 내 기기에서 이 휴대폰을 열어보세요."), 12);
            TextView address = ui.strong(session.tailAddress + ":" + session.port);
            address.setTextIsSelectable(true);
            ui.add(card, address, 5);
        } else {
            ui.add(card, ui.caption(ShareService.error != null ? ShareService.error
                    : ShareService.starting ? "공유를 준비하고 있어요…" : "Tailscale이 연결되면 다시 시작해요."), 12);
            if (!SharedVolumes.allowed(ui, false)) storage(ui, card, requestStorage);
        }
        ui.add(card, ui.button("자동 공유 끄기", PEACH, () -> ShareService.disableAutomatic(ui)), 16);

        Map<String, String> names = eligible(devices);
        ui.add(page, ui.label("허용한 Tailscale 주소", 17, INK, true), 20);
        for (String ip : ShareService.automaticPeers(ui)) {
            ui.add(page, ui.strong(names.getOrDefault(ip, "등록한 기기")), 14);
            ui.add(page, ui.caption(ip), 3);
        }
        ui.add(page, ui.caption("이 주소에서만 숨김 파일을 포함해 Android가 허용한 파일을 읽고 가져올 수 있어요. 기기를 재등록하거나 주소를 바꾸기 전에 자동 공유를 꺼주세요."), 16);
    }
}
