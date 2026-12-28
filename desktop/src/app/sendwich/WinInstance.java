package app.sendwich;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import static java.nio.file.StandardOpenOption.*;

/** A second desktop launch can ask the original process to open its own browser.
 * Neither the control URL nor any file-sharing capability crosses this channel. */
final class WinInstance implements Closeable {
    private static final int SECRET_SIZE = 32;
    private final byte[] secret = new byte[SECRET_SIZE];
    private final FileChannel state;
    private final ServerSocket server;

    /** Returns null when another instance is already serving this user. */
    static WinInstance acquire(boolean background, Runnable open) throws IOException {
        Path directory;
        if (Startup.MAC) {
            directory = Path.of(System.getProperty("user.home"), "Library", "Application Support", "Sendwich");
            Files.createDirectories(directory, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("앱 설정 경로를 확인하세요.");
        } else {
            directory = Path.of(System.getenv("LOCALAPPDATA"), "Sendwich");
            Files.createDirectories(directory);
        }
        FileChannel state = FileChannel.open(directory.resolve("desktop.lock"), CREATE, READ, WRITE, LinkOption.NOFOLLOW_LINKS);
        boolean owner = false;
        try {
            // Only byte zero is locked. Windows allows another process to read
            // the rendezvous data beyond it while the owner holds that lock.
            for (int i = 0; i < 30; i++) {
                if (state.tryLock(0, 1, false) != null) {
                    WinInstance instance = new WinInstance(state, open);
                    owner = true;
                    return instance;
                }
                if (background || requestOpen(state)) return null;
                try { Thread.sleep(100); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
            throw new IOException("실행 중인 센드위치에 연결할 수 없습니다.");
        } finally {
            if (!owner) state.close();
        }
    }

    private WinInstance(FileChannel state, Runnable open) throws IOException {
        this.state = state;
        new SecureRandom().nextBytes(secret);
        server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        try {
            ByteBuffer info = ByteBuffer.allocate(4 + SECRET_SIZE).putInt(server.getLocalPort()).put(secret).flip();
            state.truncate(1).position(1);
            while (info.hasRemaining()) state.write(info);
        } catch (IOException e) {
            server.close();
            throw e;
        }
        Thread listener = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(1000);
                    if (MessageDigest.isEqual(secret, socket.getInputStream().readNBytes(SECRET_SIZE))) {
                        open.run();
                        socket.getOutputStream().write(1);
                    }
                } catch (IOException ignored) {}
            }
        }, "Sendwich reopen");
        listener.setDaemon(true);
        listener.start();
    }

    private static boolean requestOpen(FileChannel state) throws IOException {
        ByteBuffer info = ByteBuffer.allocate(4 + SECRET_SIZE);
        if (state.read(info, 1) != info.capacity()) return false;
        int port = info.flip().getInt();
        if (port < 1 || port > 65535) return false;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 300);
            socket.setSoTimeout(1000);
            socket.getOutputStream().write(info.array(), 4, SECRET_SIZE);
            return socket.getInputStream().read() == 1;
        } catch (IOException e) { return false; }
    }

    @Override public void close() throws IOException {
        try (state; server) { state.truncate(1); }
    }
}
