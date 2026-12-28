package app.sendwich;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Headless Windows launcher tests. Uses java.exe and a temporary profile, never the real Run entry. */
public final class WinTests {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        System.out.println("OK " + name);
    }

    public static void run() throws Exception {
        if (!System.getProperty("os.name").startsWith("Windows")) return;
        Path profile = Files.createTempDirectory("Sendwich 한글 테스트 ");
        try {
            child(profile, "owner", 0);
            child(profile, "disable", 1);
        } finally {
            Files.deleteIfExists(profile.resolve("Sendwich/desktop.lock"));
            Files.deleteIfExists(profile.resolve("Sendwich"));
            Files.deleteIfExists(profile);
        }
    }

    private static void child(Path profile, String role, int expected) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
        ProcessBuilder command = new ProcessBuilder(java, "-Djava.awt.headless=true", "-cp",
            System.getProperty("java.class.path"), WinTests.class.getName(), role, profile.toString());
        command.environment().put("LOCALAPPDATA", profile.toString());
        command.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        if (expected == 0) command.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process process = command.start();
        try {
            check(process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() == expected,
                "Windows launcher " + role + " exit " + expected);
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }

    private static void owner(Path profile) throws Exception {
        check(!WinStartup.enabled(), "startup unavailable under java.exe");
        try {
            WinStartup.setEnabled(false);
            throw new AssertionError("unpackaged startup change accepted");
        } catch (IOException expected) { /* unsupported launchers must not touch HKCU */ }
        try {
            DesktopApp.main(new String[]{"--disable-startup", "--no-browser"});
            throw new AssertionError("combined startup command accepted");
        } catch (IllegalArgumentException expected) { /* standalone switch only */ }

        AtomicInteger opens = new AtomicInteger();
        Path file = profile.resolve("Sendwich/desktop.lock");
        try (WinInstance first = WinInstance.acquire(true, opens::incrementAndGet)) {
            check(first != null, "background launcher acquired lock");
            try (FileChannel ch = FileChannel.open(file)) {
                ByteBuffer port = ByteBuffer.allocate(4);
                ch.read(port, 1); // Byte zero is reserved for the Windows file lock.
                try (Socket client = new Socket(InetAddress.getLoopbackAddress(), port.flip().getInt())) {
                    client.setSoTimeout(3000);
                    client.getOutputStream().write(new byte[32]);
                    check(client.getInputStream().read() == -1 && opens.get() == 0, "invalid reopen token ignored");
                }
            }
            child(profile, "background", 0);
            check(opens.get() == 0, "second background launch stayed silent");
            child(profile, "foreground", 0);
            check(opens.get() == 1, "foreground launch opened existing window once");
        }
        check(Files.size(file) <= 1, "reopen secret removed on shutdown");
        try (WinInstance next = WinInstance.acquire(false, opens::incrementAndGet)) {
            check(next != null, "instance lock released for next launch");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) { run(); return; }
        Path profile = Path.of(args[1]);
        if (WinStartup.supported() || !profile.equals(Path.of(System.getenv("LOCALAPPDATA"))))
            throw new AssertionError("expected java.exe and isolated test profile");
        switch (args[0]) {
            case "owner" -> owner(profile);
            case "background", "foreground" -> {
                try (WinInstance second = WinInstance.acquire(args[0].equals("background"), () -> {})) {
                    check(second == null, "second process deferred to original owner");
                }
            }
            case "disable" -> {
                DesktopApp.main(new String[]{"--disable-startup"});
                System.exit(2); // Unsupported launcher should already have exited with 1.
            }
            default -> throw new IllegalArgumentException(args[0]);
        }
    }
}
