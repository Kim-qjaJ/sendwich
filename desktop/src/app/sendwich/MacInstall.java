package app.sendwich;

import java.io.IOException;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Copy only the running bundle, preserving macOS metadata and never replacing another install. */
final class MacInstall {
    private MacInstall() {}

    private static Path source() throws IOException {
        if (!Startup.MAC || MacStartup.supported()) throw new IOException("Mac 설치가 필요하지 않습니다.");
        Path app = Path.of(System.getProperty("sendwich.app", ""));
        if (!app.isAbsolute() || !app.getFileName().toString().equals("Sendwich.app")
                || !Files.isDirectory(app, NOFOLLOW_LINKS)
                || !Files.isExecutable(app.resolve("Contents/MacOS/Sendwich")))
            throw new IOException("Mac용 Sendwich.app을 실행하세요.");
        try {
            Path jar = Path.of(MacInstall.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!Files.isSameFile(app.resolve("Contents/Resources/Sendwich.jar"), jar))
                throw new IOException("현재 실행 중인 앱의 위치를 확인할 수 없습니다.");
        } catch (java.net.URISyntaxException e) { throw new IOException(e); }
        return app;
    }

    static boolean available() {
        if (!Startup.MAC || MacStartup.supported()) return false;
        try { source(); return true; }
        catch (IOException | RuntimeException e) { return false; }
    }

    static synchronized void install() throws IOException {
        Path original = source();
        Path home = Path.of(System.getProperty("user.home"));
        Path apps = home.resolve("Applications");
        if (Files.notExists(apps, NOFOLLOW_LINKS)) Files.createDirectory(apps);
        if (!Files.isDirectory(apps, NOFOLLOW_LINKS)) throw new IOException("사용자 응용 프로그램 폴더를 확인하세요.");
        Path target = apps.resolve("Sendwich.app");
        if (Files.exists(target, NOFOLLOW_LINKS))
            throw new IOException("~/Applications에 센드위치가 이미 있습니다. 기존 앱을 확인하세요.");
        Path staging = Files.createTempDirectory(apps, ".sendwich-install-");
        Path copy = staging.resolve("Sendwich.app");
        try {
            Process child = new ProcessBuilder("/usr/bin/ditto", original.toString(), copy.toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            try {
                if (!child.waitFor(120, TimeUnit.SECONDS) || child.exitValue() != 0)
                    throw new IOException("앱을 복사하지 못했습니다. 응용 프로그램 폴더 권한과 여유 공간을 확인하세요.");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("설치가 중단되었습니다.", e);
            } finally { if (child.isAlive()) child.destroyForcibly(); }
            for (String part : new String[]{"Contents/Resources/Sendwich.jar", "Contents/MacOS/Sendwich", "Contents/Info.plist"}) {
                if (!Files.isRegularFile(copy.resolve(part), NOFOLLOW_LINKS)
                        || Files.mismatch(original.resolve(part), copy.resolve(part)) != -1)
                    throw new IOException("복사한 앱을 확인하지 못했습니다.");
            }
            if (!Files.isExecutable(copy.resolve("Contents/MacOS/Sendwich")))
                throw new IOException("앱을 실행할 권한이 없습니다.");
            Files.move(copy, target);
        } finally {
            // Staging is a new, private directory. Never follow links or touch the destination.
            try (var files = Files.walk(staging)) {
                for (Path p : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            } catch (IOException ignored) {}
        }
    }
}
