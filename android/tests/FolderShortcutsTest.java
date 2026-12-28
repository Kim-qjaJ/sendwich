package app.sendwich;

import java.io.IOException;
import java.text.Normalizer;
import java.util.*;

import static app.sendwich.FolderShortcuts.*;

/** In-memory protocol fixtures only, no account, files or device required. */
public final class FolderShortcutsTest {
    private static int checks;
    private static void check(boolean valid, String reason) {
        if (!valid) throw new AssertionError(reason);
        ++checks;
    }

    private static Listing listing(long size, String... names) {
        List<Entry> entries = new ArrayList<>();
        for (String name : names) entries.add(new Entry(name, true, size, 0));
        return new Listing("test", true, entries);
    }

    private static Listing root(String... names) { return listing(Entry.VOLUME, names); }
    private static Listing folders(String... names) { return listing(0, names); }

    private static final class Tree implements Reader {
        final Map<String, Listing> values = new HashMap<>();
        final List<String> requests = new ArrayList<>();

        Tree add(String path, String... children) {
            values.put(path, folders(children));
            return this;
        }

        @Override public Listing list(String path) throws IOException {
            requests.add(path);
            Listing value = values.get(path);
            if (value == null) throw new IOException("unavailable");
            return value;
        }
    }

    private static List<String> kinds(Listing root) {
        return forRoot(root).stream().map(s -> s.kind).toList();
    }

    public static void main(String[] args) throws Exception {
        Listing windows = root("D", "C", "E"), mac = root("Mac", "C"), phone = root("내부 저장소", "외장 저장소");
        List<String> expected = List.of("downloads", "desktop", "documents", "pictures", "videos", "music");
        check(kinds(windows).equals(expected) && kinds(mac).equals(expected), "computer shortcuts");
        check(kinds(phone).equals(List.of("downloads", "camera", "documents", "pictures", "videos", "music")),
                "phone shortcuts");
        for (Listing other : Arrays.asList(null, folders("C", "Mac"), root(), root("C:"), root("D/.."), root("USB")))
            check(forRoot(other).isEmpty(), "ordinary or invalid root");

        Tree tree = new Tree().add("C/Users", "Default", "PUBLIC", "All Users", "Default User", "Shared",
                "defaultuser0", "desktop.ini/..", "../admin", ".private", "bad\\segment", "AUX", "bad:name",
                "bad.", "공용", "Guest", "Beta", "Alpha");
        List<Shortcut> shortcuts = forRoot(windows);
        List<Choice> choose = resolve(windows, shortcuts.get(0), null, tree);
        check(choose.size() == 2 && choose.get(0).label.equals("Alpha") && choose.get(1).label.equals("Beta"),
                "filtered accounts");
        check(choose.get(0).path.isEmpty() && choose.get(0).profile.equals("C/Users/Alpha"), "profile choice state");
        check(tree.requests.equals(List.of("C/Users")), "no account scan");
        resolve(windows, shortcuts.get(0), "C/Users/../invalid", tree);
        check(tree.requests.equals(List.of("C/Users", "C/Users")), "preferred profile must be from listing");

        tree.add("C/Users/Alpha", "DOWNLOADS", "Desktop", "OneDrive - Work", "OneDrive", "OneDrive - ../bad")
                .add("C/Users/Alpha/OneDrive - Work", "바탕 화면", "문서", "Pictures")
                .add("C/Users/Alpha/OneDrive", "Desktop");
        String preferred = choose.get(0).profile;
        check(resolve(windows, shortcuts.get(0), preferred, tree).get(0).path.equals("C/Users/Alpha/DOWNLOADS"),
                "case-preserving path");
        List<Choice> desktops = resolve(windows, shortcuts.get(1), preferred, tree);
        check(desktops.size() == 3 && desktops.get(0).path.equals(preferred + "/Desktop")
                && desktops.get(1).path.equals(preferred + "/OneDrive - Work/바탕 화면")
                && desktops.get(2).path.equals(preferred + "/OneDrive/Desktop"), "OneDrive variants");
        check(resolve(windows, shortcuts.get(2), preferred, tree).get(0).path.endsWith("/OneDrive - Work/문서"),
                "localized redirect");
        check(resolve(windows, shortcuts.get(5), preferred, tree).isEmpty(), "missing directory");
        check(tree.requests.stream().noneMatch(p -> p.contains("Beta") || p.contains("..") || p.startsWith("D/")),
                "never query other profiles or invalid names");

        Tree secondary = new Tree().add("D/Users", "Only").add("D/Users/Only", "Downloads");
        check(resolve(windows, shortcuts.get(0), null, secondary).get(0).path.equals("D/Users/Only/Downloads")
                && secondary.requests.equals(List.of("C/Users", "D/Users", "D/Users/Only")), "secondary boot drive");
        Tree noAccount = new Tree().add("C/Users", "Public", "Default");
        check(resolve(windows, shortcuts.get(0), null, noAccount).isEmpty()
                && noAccount.requests.equals(List.of("C/Users")), "no guessing across drives");

        String decomposed = Normalizer.normalize("문서", Normalizer.Form.NFD);
        Tree apple = new Tree().add("Mac/Users", "Shared", "Guest", ".localized", "User")
                .add("Mac/Users/User", "Movies", decomposed, "OneDrive");
        check(resolve(mac, shortcuts.get(4), null, apple).get(0).path.equals("Mac/Users/User/Movies"), "Mac movies");
        check(resolve(mac, shortcuts.get(2), null, apple).get(0).path.equals("Mac/Users/User/" + decomposed),
                "Korean NFD path retained");
        check(!apple.requests.contains("Mac/Users/User/OneDrive"), "do not probe unrelated Mac paths");
        Tree android = new Tree().add("내부 저장소", "Download", "Documents", "Pictures", "Movies", "Music")
                .add("내부 저장소/DCIM", "Camera");
        String[] paths = {"Download", "DCIM/Camera", "Documents", "Pictures", "Movies", "Music"};
        for (int i = 0; i < paths.length; ++i) {
            Choice item = resolve(phone, forRoot(phone).get(i), preferred, android).get(0);
            check(item.path.equals("내부 저장소/" + paths[i]) && item.profile.isEmpty(), "Android " + paths[i]);
        }
        check(resolve(mac, forRoot(phone).get(1), null, android).isEmpty(), "wrong shortcut rejected");
        try {
            resolve(mac, shortcuts.get(0), null, new Tree());
            throw new AssertionError("access failure lost");
        } catch (IOException expectedFailure) { checks++; }
        System.out.println("Folder shortcuts: " + checks + " checks passed");
    }
}
