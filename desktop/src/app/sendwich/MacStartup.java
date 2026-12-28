package app.sendwich;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.function.Consumer;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Opt-in, per-user login item. The current app handles changes to a running share. */
final class MacStartup {
    private static final String LABEL = "app.sendwich.desktop";
    private static final Settings installed = findInstallation();
    private static Consumer<Boolean> listener;

    private static Settings findInstallation() {
        if (!System.getProperty("os.name").startsWith("Mac")) return null;
        try {
            Settings settings = new Settings(Path.of(System.getProperty("user.home")),
                Path.of(System.getProperty("sendwich.app", "")));
            return settings.isInstalled() ? settings : null;
        } catch (InvalidPathException | SecurityException e) { return null; }
    }

    static boolean supported() { return installed != null; }

    private static String current() {
        if (installed == null) return null;
        try { return installed.read(); }
        catch (IOException | SecurityException e) { return null; }
    }

    static synchronized boolean enabled() { return current() != null; }
    static synchronized String device() {
        String id = current();
        return id == null ? "" : id;
    }

    static synchronized void onChange(Consumer<Boolean> action) {
        listener = action;
        action.accept(enabled());
    }

    static synchronized void setEnabled(boolean enable, String device) throws IOException {
        if (!supported()) throw new IOException("센드위치 앱을 응용 프로그램 폴더로 옮겨서 다시 실행하세요.");
        installed.set(enable, device);
        if (listener != null) listener.accept(enable);
    }

    /** Paths are explicit so tests can exercise the file operations in a temporary home. */
    static final class Settings {
        private static final String DRIVE_ARG = "<string>--share-drives</string><string>";
        private final Path home, app, launcher, library, directory, file;

        Settings(Path home, Path app) {
            this.home = home;
            this.app = app;
            launcher = app.resolve("Contents/MacOS/Sendwich");
            library = home.resolve("Library");
            directory = library.resolve("LaunchAgents");
            file = directory.resolve(LABEL + ".plist");
        }

        boolean isInstalled() {
            if (!home.isAbsolute() || !home.normalize().equals(home) || !app.isAbsolute()
                    || app.toString().chars().anyMatch(c -> c < 32)) return false;
            if (!app.equals(home.resolve("Applications/Sendwich.app"))
                    && !app.equals(home.getRoot().resolve("Applications/Sendwich.app"))) return false;
            return Files.isDirectory(home, NOFOLLOW_LINKS)
                && Files.isDirectory(app.getParent(), NOFOLLOW_LINKS) && Files.isDirectory(app, NOFOLLOW_LINKS)
                && Files.isDirectory(app.resolve("Contents"), NOFOLLOW_LINKS)
                && Files.isDirectory(launcher.getParent(), NOFOLLOW_LINKS)
                && Files.isRegularFile(launcher, NOFOLLOW_LINKS) && Files.isExecutable(launcher)
                && Files.isDirectory(app.resolve("Contents/Resources"), NOFOLLOW_LINKS)
                && Files.isRegularFile(app.resolve("Contents/Resources/Sendwich.jar"), NOFOLLOW_LINKS);
        }

        private String plist(String id) {
            String path = launcher.toString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
            return """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0">
                <dict>
                  <key>Label</key><string>%s</string>
                  <key>ProgramArguments</key>
                  <array>
                    <string>%s</string>
                    <string>--background</string>%s
                  </array>
                  <key>LimitLoadToSessionType</key><string>Aqua</string>
                  <key>RunAtLoad</key><true/>
                </dict>
                </plist>
                """.formatted(LABEL, path, id.isEmpty() ? "" : "\n    " + DRIVE_ARG + id + "</string>");
        }

        private static IOException conflict() {
            return new IOException("센드위치 로그인 항목의 파일이나 경로를 확인하세요. 기존 항목을 변경하지 않았습니다.");
        }

        private boolean directoryReady(boolean create) throws IOException {
            if (!isInstalled()) throw conflict();
            for (Path folder : new Path[]{library, directory}) {
                if (Files.notExists(folder, NOFOLLOW_LINKS)) {
                    if (!create) return false;
                    Files.createDirectory(folder);
                }
                if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) throw conflict();
            }
            return true;
        }

        // Null means absent, an empty ID means launch the app without a share.
        // Only accept the exact generated document. Never parse external XML or
        // treat a differently configured agent with the same filename as ours.
        String read() throws IOException {
            if (!directoryReady(false) || Files.notExists(file, NOFOLLOW_LINKS)) return null;
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw conflict();
            String data;
            try (InputStream in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                byte[] bytes = in.readNBytes(16385);
                if (bytes.length > 16384) throw conflict();
                data = new String(bytes, UTF_8);
            }
            String id = "";
            int pos = data.indexOf(DRIVE_ARG);
            if (pos >= 0) {
                int start = pos + DRIVE_ARG.length(), end = data.indexOf("</string>", start);
                if (end < 0 || !Startup.validSelection(id = data.substring(start, end))) throw conflict();
            }
            if (!data.equals(plist(id))) throw conflict();
            return id;
        }

        void set(boolean enable, String id) throws IOException {
            if (id == null || (!id.isEmpty() && !Startup.validSelection(id)))
                throw new IOException("자동 공유할 Tailscale 기기를 다시 선택하세요.");
            String previous = read();
            if (!enable) {
                if (previous != null) Files.delete(file);
                return;
            }
            if (id.equals(previous)) return;
            directoryReady(true);
            Path temporary = Files.createTempFile(directory, ".sendwich-", ".tmp");
            try {
                Files.writeString(temporary, plist(id), UTF_8, StandardOpenOption.WRITE, NOFOLLOW_LINKS);
                if (previous == null) Files.move(temporary, file);
                else {
                    if (!previous.equals(read())) throw conflict();
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                }
                if (!id.equals(read())) throw new IOException("로그인 시 자동 실행 설정을 확인할 수 없습니다.");
            } finally { Files.deleteIfExists(temporary); }
        }
    }
}
