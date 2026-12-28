package app.sendwich;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Per-user bookmarks. Only display names, normalized endpoints and the login mode are recorded. */
final class DeviceBook {
    private record Bookmark(String address, String name, boolean keyless) {}
    private final Map<String, Bookmark> entries = new LinkedHashMap<>();
    private final Path file;
    private boolean initialized;
    private boolean readable = true;

    static DeviceBook local() {
        Path folder;
        if (Startup.MAC) folder = Path.of(System.getProperty("user.home"), "Library", "Application Support", "Sendwich");
        else if (System.getenv("LOCALAPPDATA") != null) folder = Path.of(System.getenv("LOCALAPPDATA"), "Sendwich");
        else folder = Path.of(System.getProperty("user.home"), ".sendwich");
        return new DeviceBook(folder.resolve("devices.json"));
    }

    DeviceBook(Path file) {
        this.file = file;
        if (file == null || Files.notExists(file, NOFOLLOW_LINKS)) return;
        initialized = true;
        try {
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > 2097152) throw new IOException();
            Map<?,?> root = JsonReader.read(Files.readString(file, UTF_8));
            if (!(root.get("devices") instanceof List<?> devices)) throw new IOException();
            for (Object item : devices) {
                if (!(item instanceof Map<?,?> row) || !(row.get("address") instanceof String address)
                        || !(row.get("name") instanceof String name) || !(row.get("keyless") instanceof Boolean mode)
                        || !address.matches("[A-Za-z0-9._-]{1,253}:[0-9]{1,5}") || name.length() > 256)
                    throw new IOException();
                entries.put(canonical(address), new Bookmark(address, name, mode));
            }
        } catch (IOException | RuntimeException invalid) {
            entries.clear();
            readable = false;
        }
    }

    private static String canonical(String address) { return address.toLowerCase(Locale.ROOT); }
    private static String display(String name, String address) {
        String value = name.replaceAll("[\\p{Cntrl}\\u202a-\\u202e\\u2066-\\u2069]", "").strip();
        if (value.isEmpty()) return address;
        return value.length() <= 256 ? value : value.substring(0, 256);
    }
    String json() {
        StringJoiner rows = new StringJoiner(",", "[", "]");
        for (Bookmark b : entries.values()) rows.add("{\"name\":" + Json.text(b.name)
            + ",\"address\":" + Json.text(b.address) + ",\"keyless\":" + b.keyless + "}");
        return rows.toString();
    }

    // At first migration, offer already selected Tailscale devices without connecting to them.
    void seed(DesktopTailAccess.State network, String ids) {
        if (initialized || file == null || !Startup.validSelection(ids) || network.ip().isEmpty()) return;
        for (DesktopTailAccess.Device d : network.devices().values()) {
            if (!Startup.selected(ids, d.id())) continue;
            String address = d.ip() + ":47821";
            entries.put(address, new Bookmark(address, display(d.name(), address), true));
        }
        if (!entries.isEmpty()) try { save(); } catch (IOException ignored) {}
    }

    void remember(Peer peer, String name) throws IOException {
        if (peer.isReverse()) return;
        String id = canonical(peer.address);
        Bookmark b = new Bookmark(peer.address, display(name, peer.address), peer.isKeyless());
        if (b.equals(entries.get(id)) && readable) return;
        entries.put(id, b);
        save();
    }

    void forget(String address) throws IOException {
        String id = canonical(address);
        Bookmark old = entries.remove(id);
        if (old == null) return;
        try { save(); }
        catch (IOException failure) {
            entries.put(id, old);
            throw failure;
        }
    }

    private void save() throws IOException {
        if (file == null) return;
        Path folder = file.getParent();
        if (!readable) throw new IOException("기기 목록 파일을 읽을 수 없습니다.");
        Files.createDirectories(folder);
        if (!Files.isDirectory(folder, NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) throw new IOException();
        Path temp = Files.createTempFile(folder, ".sendwich-devices-", ".tmp");
        try {
            byte[] data = ("{\"devices\":" + json() + "}").getBytes(UTF_8);
            if (data.length > 2097152) throw new IOException("저장한 기기가 너무 많습니다.");
            Files.write(temp, data, StandardOpenOption.WRITE, NOFOLLOW_LINKS);
            try { Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING); }
            initialized = true;
        } finally { Files.deleteIfExists(temp); }
    }
}
