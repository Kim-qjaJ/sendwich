package app.sendwich;

import android.app.AlertDialog;
import android.content.ContentResolver;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static app.sendwich.Screen.*;

final class FileBrowser {
    private final MainActivity ui;
    final Peer peer;
    final String path;
    private final Listing listing;
    private final List<Entry> entries;
    private final Set<String> selected = new LinkedHashSet<>();
    private Button get;
    private FileAdapter adapter;
    private LinearLayout pairPanel;

    FileBrowser(MainActivity ui, Peer peer, String path, Listing listing) {
        this.ui = ui;
        this.peer = peer;
        this.path = path;
        this.listing = listing;
        entries = new ArrayList<>(listing.entries);
        entries.sort((a, b) -> a.dir == b.dir ? a.name.compareToIgnoreCase(b.name) : a.dir ? -1 : 1);
    }

    String device() { return listing.device; }

    private static int icon(String kind) {
        switch (kind) {
            case "desktop": return R.drawable.shortcut_desktop;
            case "camera": return R.drawable.shortcut_camera;
            case "pictures": return R.drawable.shortcut_pictures;
            case "documents": return R.drawable.shortcut_documents;
            case "videos": return R.drawable.shortcut_videos;
            case "music": return R.drawable.shortcut_music;
            default: return R.drawable.shortcut_downloads;
        }
    }

    private void appendShortcuts(ListView list) {
        if (!listing.virtualRoot || !path.isEmpty()) return;
        List<FolderShortcuts.Shortcut> items = FolderShortcuts.forRoot(listing);
        if (items.isEmpty()) return;
        LinearLayout footer = ui.column();
        footer.setPadding(0, ui.dp(10), 0, ui.dp(20));
        LinearLayout title = ui.row();
        ui.flex(title, ui.label("바로가기", 18, INK, true), 0);
        if (ui.hasShortcutProfile(peer))
            title.addView(ui.link("사용자 변경", () -> ui.changeShortcutProfile(this, listing)));
        ui.add(footer, title, 0);
        for (int i = 0; i < items.size(); i += 3) {
            LinearLayout row = ui.row();
            for (int col = 0; col < 3 && i + col < items.size(); col++) {
                FolderShortcuts.Shortcut item = items.get(i + col);
                Button tile = ui.button(item.label, WHITE, () -> ui.shortcut(this, listing, item));
                tile.setTextSize(14);
                tile.setGravity(Gravity.CENTER);
                tile.setPadding(ui.dp(3), ui.dp(11), ui.dp(3), ui.dp(10));
                tile.setCompoundDrawablePadding(ui.dp(6));
                tile.setCompoundDrawablesWithIntrinsicBounds(0, icon(item.kind), 0, 0);
                ui.flex(row, tile, col == 0 ? 0 : 8);
            }
            ui.add(footer, row, 8);
        }
        list.addFooterView(footer, null, false);
    }

    void refreshLink() {
        if (pairPanel != null) ui.linkControls(pairPanel, this);
    }

    void show() {
        ListView list = new ListView(ui);
        list.setDivider(null);
        list.setItemsCanFocus(true);
        LinearLayout head = ui.column();
        LinearLayout connection = ui.row();
        String route = peer.isPhone() ? MainActivity.phoneTransport(peer) + " · " : "";
        TextView name = ui.label(route + listing.device + (listing.readOnly ? " · 읽기 전용" : " · 연결됨"), 14, GREEN, true);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.END);
        ui.flex(connection, name, 0);
        connection.addView(ui.link("연결 해제", ui::disconnect));
        ui.add(head, connection, 0);
        pairPanel = ui.column();
        refreshLink();
        ui.add(head, pairPanel, 0);
        LinearLayout tools = ui.row();
        if (!path.isEmpty()) tools.addView(ui.link("‹ 상위", this::up));
        TextView location = ui.label(listing.virtualRoot ? "전체 저장소" : path.isEmpty() ? "공유 폴더" : path, 18, INK, true);
        location.setEllipsize(TextUtils.TruncateAt.START);
        location.setSingleLine();
        ui.flex(tools, location, 0);
        if (!listing.readOnly && !listing.virtualRoot) tools.addView(ui.link("새 폴더", this::createFolder));
        tools.addView(ui.link("새로고침", () -> browse(path)));
        ui.add(head, tools, 0);
        EditText query = ui.input("이 폴더에서 검색", "", false);
        query.setInputType(InputType.TYPE_CLASS_TEXT);
        ui.add(head, query, 4);
        TextView count = ui.caption("");
        ui.add(head, count, 12);
        head.setPadding(0, 0, 0, ui.dp(8));
        list.addHeaderView(head, null, false);
        appendShortcuts(list);
        adapter = new FileAdapter(count);
        query.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int n, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int n) {}
            public void afterTextChanged(Editable s) { adapter.filter(s.toString()); }
        });
        list.setAdapter(adapter);
        adapter.filter("");
        list.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos <= 0 || pos > adapter.getCount()) return;
            Entry row = adapter.getItem(pos - 1);
            if (row.dir) browse(join(row.name));
            else {
                ui.cancelBrowse();
                if (!selected.remove(row.name)) selected.add(row.name);
                updateGetButton();
                adapter.notifyDataSetChanged();
            }
        });
        ui.flex(ui.root, list, 4);
        if (listing.virtualRoot) return;
        LinearLayout controls = ui.row();
        controls.setPadding(0, ui.dp(8), 0, ui.dp(10));
        if (!listing.readOnly) ui.flex(controls, ui.button("파일 보내기", WHITE, ui::pickUploads), 0);
        get = ui.button("가져오기", ORANGE, ui::pickDownloadFolder);
        ui.flex(controls, get, listing.readOnly ? 0 : 8);
        updateGetButton();
        ui.add(ui.root, controls, 0);
    }

    private void updateGetButton() {
        get.setText(selected.isEmpty() ? "가져오기" : selected.size() + "개 가져오기");
        get.setEnabled(!selected.isEmpty());
        get.setAlpha(selected.isEmpty() ? .55f : 1);
    }

    private String join(String name) { return path.isEmpty() ? name : path + "/" + name; }

    void up() {
        int i = path.lastIndexOf('/');
        browse(i < 0 ? "" : path.substring(0, i));
    }

    private void browse(String newPath) {
        ui.browse(this, newPath);
    }

    void loading(boolean active) {
        if (adapter != null) adapter.count.setText(active ? "목록을 불러오는 중…" : adapter.summary);
    }

    private void createFolder() {
        ui.cancelBrowse();
        LinearLayout body = ui.column();
        body.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), 0);
        EditText field = ui.input("폴더 이름", "", false);
        field.setInputType(InputType.TYPE_CLASS_TEXT);
        ui.add(body, field, 0);
        new AlertDialog.Builder(ui).setTitle("새 폴더").setView(body).setNegativeButton("취소", null)
                .setPositiveButton("만들기", (dialog, which) -> {
                    String name = field.getText().toString().trim();
                    if (!Wire.name(name)) {
                        ui.hint("사용할 수 없는 폴더 이름이에요.");
                        return;
                    }
                    ui.runTask("폴더 만들기", () -> {
                        peer.mkdir(join(name));
                        return new FileBrowser(ui, peer, path, peer.list(path));
                    }, ui::openBrowser);
                }).show();
    }

    void download(Uri uri) {
        List<String> wanted = new ArrayList<>(selected);
        ui.runTask("가져오는 중", () -> {
            AndroidFolder folder = new AndroidFolder(ui.getContentResolver(), uri);
            int n = 0;
            for (String name : wanted) {
                Progress progress = ui.progress(++n + " / " + wanted.size() + "    " + name);
                folder.writeFile(name, out -> peer.download(join(name), out, progress));
                ui.runOnUiThread(() -> {
                    selected.remove(name);
                    updateGetButton();
                    adapter.notifyDataSetChanged();
                });
            }
            return n;
        }, n -> {
            ui.hint(n + "개 파일을 저장했어요.");
            ui.openBrowser(this);
        });
    }

    void upload(List<Uri> files) {
        ui.runTask("보내는 중", () -> {
            ContentResolver resolver = ui.getContentResolver();
            int n = 0;
            for (Uri uri : files) {
                ui.checkCancellation();
                if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) throw new IOException("잘못된 파일 주소입니다.");
                Entry item = AndroidFolder.metadata(resolver, uri);
                if (!Wire.name(item.name)) throw new IOException("사용할 수 없는 파일 이름이에요. " + item.name);
                Progress progress = ui.progress(++n + " / " + files.size() + "    " + item.name);
                try (InputStream in = resolver.openInputStream(uri)) {
                    if (in == null) throw new IOException("파일을 열 수 없어요. " + item.name);
                    peer.upload(join(item.name), in, item.size, progress);
                }
            }
            return new FileBrowser(ui, peer, path, peer.list(path));
        }, updated -> {
            ui.hint(files.size() + "개 파일을 보냈어요.");
            ui.openBrowser(updated);
        });
    }

    static String size(long bytes) {
        if (bytes < 0) return "크기 미상";
        if (bytes < 1024) return bytes + " B";
        String[] units = { "KB", "MB", "GB", "TB", "PB", "EB" };
        int unit = 0;
        double value = bytes / 1024.0;
        while (value >= 1024 && unit < units.length - 1) { value /= 1024; unit++; }
        return String.format(Locale.KOREA, "%.1f %s", value, units[unit]);
    }

    private final class FileAdapter extends BaseAdapter {
        final TextView count;
        String summary;
        final java.text.DateFormat dates = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM);
        final List<Entry> visible = new ArrayList<>();
        FileAdapter(TextView count) { this.count = count; }

        void filter(String query) {
            visible.clear();
            String text = query.trim().toLowerCase(Locale.ROOT);
            for (Entry item : entries) {
                if (text.isEmpty() || item.name.toLowerCase(Locale.ROOT).contains(text)) visible.add(item);
            }
            summary = visible.isEmpty() ? text.isEmpty() ? "비어 있는 폴더예요." : "검색 결과가 없어요."
                    : listing.virtualRoot ? "저장소 " + visible.size() + "개"
                    : visible.size() + "개 항목  ·  가져올 파일을 선택하세요.";
            count.setText(summary);
            notifyDataSetChanged();
        }

        @Override public int getCount() { return visible.size(); }
        @Override public Entry getItem(int i) { return visible.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int i, View recycled, ViewGroup parent) {
            LinearLayout row;
            if (recycled == null) {
                row = ui.row();
                row.setPadding(ui.dp(2), ui.dp(8), 0, ui.dp(8));
                TextView type = ui.label("", 11, INK, true);
                type.setGravity(Gravity.CENTER);
                row.addView(type, ui.dp(44), ui.dp(44));
                LinearLayout meta = ui.column();
                TextView title = ui.label("", 15, INK, true);
                title.setMaxLines(2);
                title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                ui.add(meta, title, 0);
                ui.add(meta, ui.label("", 12, MUTED, false), 2);
                ui.flex(row, meta, 12);
                CheckBox check = new CheckBox(ui);
                check.setClickable(false);
                check.setFocusable(false);
                row.addView(check);
                TextView arrow = ui.label("›", 24, MUTED, false);
                arrow.setGravity(Gravity.CENTER);
                row.addView(arrow, ui.dp(36), ui.dp(44));
            } else row = (LinearLayout) recycled;
            Entry file = getItem(i);
            TextView type = (TextView) row.getChildAt(0);
            int dot = file.name.lastIndexOf('.');
            String ext = dot > 0 ? file.name.substring(dot + 1).toUpperCase(Locale.ROOT) : "";
            type.setText(listing.virtualRoot ? "저장소" : file.dir ? "폴더" : ext.isEmpty() || ext.length() > 4 ? "파일" : ext);
            type.setTextColor(file.dir ? BURNT : GREEN);
            type.setBackground(ui.surface(file.dir ? PEACH : MINT, 12, false));
            LinearLayout meta = (LinearLayout) row.getChildAt(1);
            ((TextView) meta.getChildAt(0)).setText(file.name);
            TextView details = (TextView) meta.getChildAt(1);
            String secondary = file.dir ? "" : size(file.size);
            if (file.modified > 0) secondary += (file.dir ? "" : "  ·  ") + dates.format(new Date(file.modified));
            details.setText(secondary);
            details.setVisibility(secondary.isEmpty() ? View.GONE : View.VISIBLE);
            CheckBox check = (CheckBox) row.getChildAt(2);
            check.setVisibility(file.dir ? View.GONE : View.VISIBLE);
            check.setChecked(selected.contains(file.name));
            row.getChildAt(3).setVisibility(file.dir ? View.VISIBLE : View.GONE);
            return row;
        }
    }
}
