package app.sendwich;

import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** On-demand shortcuts for virtual drive listings. No profile is guessed or persisted. */
final class FolderShortcuts {
    private FolderShortcuts() {}

    interface Reader {
        Listing list(String path) throws IOException;
    }

    static final class Shortcut {
        final String kind, label;
        private final String[] names;

        private Shortcut(String kind, String label, String... names) {
            this.kind = kind;
            this.label = label;
            this.names = names;
        }
    }

    static final class Choice {
        final String profile, path, label;

        // Empty path denotes a profile choice. Resolve again with its profile.
        private Choice(String profile, String path, String label) {
            this.profile = profile;
            this.path = path;
            this.label = label;
        }
    }

    private static final Shortcut DOWNLOADS = new Shortcut("downloads", "다운로드", "Downloads", "Download", "다운로드");
    private static final Shortcut DESKTOP = new Shortcut("desktop", "바탕화면", "Desktop", "바탕 화면", "바탕화면", "데스크탑", "데스크톱");
    private static final Shortcut DOCUMENTS = new Shortcut("documents", "문서", "Documents", "문서", "내 문서", "My Documents");
    private static final Shortcut PICTURES = new Shortcut("pictures", "사진", "Pictures", "사진", "그림", "내 사진", "My Pictures");
    private static final Shortcut VIDEOS = new Shortcut("videos", "동영상", "Videos", "Movies", "동영상", "비디오", "내 비디오", "My Videos");
    private static final Shortcut MUSIC = new Shortcut("music", "음악", "Music", "음악", "내 음악", "My Music");
    private static final Shortcut CAMERA = new Shortcut("camera", "카메라", "Camera", "카메라");

    private static final List<Shortcut> COMPUTER = Collections.unmodifiableList(
            Arrays.asList(DOWNLOADS, DESKTOP, DOCUMENTS, PICTURES, VIDEOS, MUSIC));
    private static final List<Shortcut> PHONE = Collections.unmodifiableList(
            Arrays.asList(DOWNLOADS, CAMERA, DOCUMENTS, PICTURES, VIDEOS, MUSIC));

    private static boolean drive(Entry e) {
        return e.name.length() == 1 && e.name.charAt(0) >= 'A' && e.name.charAt(0) <= 'Z';
    }

    private static boolean volume(Listing root, String name) {
        for (Entry e : root.entries) if (name.equals(e.name)) return true;
        return false;
    }

    static List<Shortcut> forRoot(Listing root) {
        if (root == null || !root.virtualRoot) return Collections.emptyList();
        if ("Mac".equals(root.entries.get(0).name)) return COMPUTER;
        if (volume(root, "내부 저장소")) return PHONE;
        if (volume(root, "Mac")) return COMPUTER;
        for (Entry e : root.entries) if (!drive(e)) return Collections.emptyList();
        return COMPUTER;
    }

    private static String normalized(String name) {
        return Normalizer.normalize(name, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    private static boolean directory(Entry entry) {
        return entry.dir && Wire.name(entry.name) && !entry.name.startsWith(".");
    }

    private static boolean account(Entry entry) {
        if (!directory(entry)) return false;
        switch (normalized(entry.name)) {
            case "public": case "default": case "default user": case "defaultuser0":
            case "all users": case "shared": case "guest": case "wdagutilityaccount":
            case "공용": case "공유": case "모든 사용자": case "기본 사용자":
            case "deleted users": case "삭제된 사용자": case "localized":
                return false;
            default:
                return true;
        }
    }

    private static Listing read(Reader reader, String path) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
        Wire.path(path, false);
        return reader.list(path);
    }

    private static List<Choice> profiles(Listing root, Reader reader, boolean mac) throws IOException {
        List<String> drives = new ArrayList<>();
        if (mac) drives.add("Mac");
        else {
            if (volume(root, "C")) drives.add("C");
            for (Entry e : root.entries) if (drive(e) && !"C".equals(e.name)) drives.add(e.name);
        }
        IOException firstFailure = null;
        for (String drive : drives) {
            String users = drive + "/Users";
            Listing list;
            try {
                list = read(reader, users);
            } catch (IOException ex) {
                if (Thread.currentThread().isInterrupted()) throw ex;
                if (firstFailure == null) firstFailure = ex;
                continue;
            }
            List<Choice> profiles = new ArrayList<>();
            for (Entry e : list.entries)
                if (account(e)) profiles.add(new Choice(users + "/" + e.name, "", e.name));
            profiles.sort((a, b) -> a.label.compareToIgnoreCase(b.label));
            return profiles;
        }
        if (firstFailure != null) throw firstFailure;
        return Collections.emptyList();
    }

    private static void append(List<Choice> choices, String profile, String parent, Listing listing,
                               Shortcut shortcut) {
        for (Entry e : listing.entries) {
            if (!directory(e)) continue;
            String name = normalized(e.name);
            for (String alias : shortcut.names) {
                if (!name.equals(normalized(alias))) continue;
                String path = parent + "/" + e.name;
                choices.add(new Choice(profile, path, path));
                break;
            }
        }
    }

    static List<Choice> resolve(Listing root, Shortcut shortcut, String preferredProfile, Reader reader)
            throws IOException {
        List<Shortcut> supported = forRoot(root);
        if (!supported.contains(shortcut)) return Collections.emptyList();
        List<Choice> folders = new ArrayList<>();
        if (supported == PHONE) {
            String base = "내부 저장소";
            if (shortcut == CAMERA) base += "/DCIM";
            append(folders, "", base, read(reader, base), shortcut);
            return folders;
        }

        boolean mac = volume(root, "Mac");
        List<Choice> profiles = profiles(root, reader, mac);
        if (profiles.isEmpty()) return profiles;
        String profile = null;
        for (Choice candidate : profiles) {
            if (candidate.profile.equals(preferredProfile)) profile = candidate.profile;
        }
        if (profile == null) {
            if (profiles.size() > 1) return profiles;
            profile = profiles.get(0).profile;
        }
        Listing home = read(reader, profile);
        append(folders, profile, profile, home, shortcut);
        if (mac) return folders;

        // A redirected Desktop/Documents/Pictures may coexist with its original folder.
        int checked = 0;
        IOException failure = null;
        for (Entry e : home.entries) {
            if (!directory(e)) continue;
            String name = normalized(e.name);
            if (!name.equals("onedrive") && !name.startsWith("onedrive - ")
                    && !name.equals("원드라이브") && !name.startsWith("원드라이브 - ")) continue;
            if (++checked > 8) break;
            String redirect = profile + "/" + e.name;
            try {
                append(folders, profile, redirect, read(reader, redirect), shortcut);
            } catch (IOException e1) {
                if (Thread.currentThread().isInterrupted()) throw e1;
                failure = e1;
            }
        }
        if (folders.isEmpty() && failure != null) throw failure;
        return folders;
    }
}
