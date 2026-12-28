package app.sendwich;

import java.io.IOException;
import java.nio.file.*;
import java.util.Comparator;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

/** Exercises user-login settings under a temporary home, without invoking launchd. */
public final class MacStartupTest {
    private static final String NODE = "n_Test-042";
    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static void refuses(MacStartup.Settings settings, boolean enable, String id) throws IOException {
        try {
            settings.set(enable, id);
            throw new AssertionError("Unexpected login item change");
        } catch (IOException expected) { /* must not alter the existing entry */ }
    }

    private static void exercise(Path home) throws Exception {
        Path app = home.resolve("Applications/Sendwich.app");
        Path launcher = app.resolve("Contents/MacOS/Sendwich");
        Path jar = app.resolve("Contents/Resources/Sendwich.jar");
        Path dir = home.resolve("Library/LaunchAgents");
        Path plist = dir.resolve("app.sendwich.desktop.plist");
        MacStartup.Settings settings = new MacStartup.Settings(home, app);
        check(!settings.isInstalled(), "missing bundle");
        Files.createDirectories(launcher.getParent());
        Files.createFile(launcher);
        if (!Files.isExecutable(launcher)) check(launcher.toFile().setExecutable(true, true), "launcher mode");
        Files.createDirectories(jar.getParent());
        Files.createFile(jar);
        check(settings.isInstalled(), "installed app");
        check(!new MacStartup.Settings(home, home.resolve("Downloads/Sendwich.app")).isInstalled(), "reject Downloads");
        check(!new MacStartup.Settings(home, home.resolve("x/../Applications/Sendwich.app")).isInstalled(), "reject traversal");
        check(settings.read() == null, "defaults off");
        settings.set(false, "");
        refuses(settings, true, "<fake/>");
        refuses(settings, true, "x".repeat(65));
        check(Files.notExists(dir), "no filesystem side effect before opt in");
        settings.set(true, "");
        check("".equals(settings.read()) && !Files.readString(plist).contains("--share-drives"), "app only");

        settings.set(true, NODE);
        check(NODE.equals(new MacStartup.Settings(home, app).read()), "restored target");
        String xml = Files.readString(plist);
        check(xml.contains("&amp;") && xml.contains("<key>RunAtLoad</key><true/>") &&
            xml.contains("<string>Aqua</string>") && !xml.contains("KeepAlive"), "Aqua login only");
        var factory = DocumentBuilderFactory.newInstance();
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        var parsed = factory.newDocumentBuilder().parse(plist.toFile());
        var args = parsed.getElementsByTagName("array").item(0).getChildNodes();
        var expected = new String[]{launcher.toString(), "--background", "--share-drives", NODE};
        int n = 0;
        for (int i = 0; i < args.getLength(); i++) {
            if ("string".equals(args.item(i).getNodeName()))
                check(n < expected.length && expected[n++].equals(args.item(i).getTextContent()), "argument order");
        }
        check(n == 4, "argument count");
        settings.set(true, NODE + ",n2");
        check((NODE + ",n2").equals(new MacStartup.Settings(home, app).read()), "two explicit peers persisted");
        refuses(settings, true, NODE + ",n2,n3");
        settings.set(true, NODE);
        refuses(settings, true, "a\nb");
        check(xml.equals(Files.readString(plist)), "invalid ID leaves previous share intact");
        settings.set(true, "n2");
        check("n2".equals(settings.read()), "device change");
        settings.set(true, "");
        check("".equals(settings.read()), "return to app only");
        settings.set(false, "");
        check(Files.notExists(plist) && settings.read() == null, "disable");

        String unrelated = xml.replace("--background", "--other");
        Files.writeString(plist, unrelated);
        refuses(settings, true, NODE);
        refuses(settings, false, "");
        check(unrelated.equals(Files.readString(plist)), "unrelated plist preserved");
        Files.delete(plist);
        Path elsewhere = Files.writeString(home.resolve("outside.plist"), xml);
        try { Files.createSymbolicLink(plist, elsewhere); }
        catch (UnsupportedOperationException | FileSystemException e) {
            System.out.println("Skipped macOS login symlink fixture on this host");
            return;
        }
        refuses(settings, true, NODE);
        refuses(settings, false, "");
        check(Files.isSymbolicLink(plist) && xml.equals(Files.readString(elsewhere)), "symlink preserved");
        Files.delete(plist);
        Files.delete(dir);
        Files.createSymbolicLink(dir, home);
        refuses(settings, true, NODE);
        check(Files.notExists(home.resolve(plist.getFileName())), "directory symlink refused");
    }

    public static void run() throws Exception {
        Path home = Files.createTempDirectory("Sendwich 한글 & Mac ");
        try { exercise(home); }
        finally {
            try (var paths = Files.walk(home)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
        System.out.println("PASS macOS login opt-in, per-device startup, XML round trip and unrelated file protection");
    }

    public static void main(String[] args) throws Exception { run(); }
}
