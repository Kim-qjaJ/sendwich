package app.sendwich;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

/** Virtual root of Android shared volumes. Never resolve client input as a filesystem root. */
final class VolumeStore implements Store {
    interface Access { void check(boolean write) throws IOException; }
    private final Map<String, Path> volumes = new LinkedHashMap<>();
    private final Access access;

    VolumeStore(Map<String, Path> mounted, Access access) throws IOException {
        this.access = access;
        for (Map.Entry<String, Path> entry : mounted.entrySet()) {
            Path root = entry.getValue().toRealPath();
            if (!Wire.name(entry.getKey()) || root.getParent() == null || !Files.isDirectory(root, NOFOLLOW_LINKS))
                throw new IOException("저장소를 열 수 없어요.");
            volumes.put(entry.getKey(), root);
        }
    }

    private static BasicFileAttributes attrs(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
    }

    private static boolean ordinary(BasicFileAttributes a) {
        return !a.isSymbolicLink() && !a.isOther() && (a.isRegularFile() || a.isDirectory());
    }

    private static boolean privateName(String folder) {
        return "data".equalsIgnoreCase(folder) || "obb".equalsIgnoreCase(folder)
                || "sandbox".equalsIgnoreCase(folder);
    }

    private static void pathCheck(String path) throws IOException {
        Wire.path(path, false);
        String[] parts = path.split("/", 4);
        if (parts.length > 2 && "Android".equalsIgnoreCase(parts[1]) && privateName(parts[2]))
            throw new IOException("Android가 보호하는 폴더는 공유할 수 없어요.");
    }

    private Path existing(String path, boolean folder) throws IOException {
        pathCheck(path);
        String[] parts = path.split("/");
        Path root = volumes.get(parts[0]);
        if (root == null || !root.toRealPath().equals(root) || !Files.isDirectory(root, NOFOLLOW_LINKS))
            throw new IOException("저장소를 찾을 수 없어요. 공유를 다시 시작하세요.");
        Path file = root;
        for (int i = 1; i < parts.length; i++) {
            file = file.resolve(parts[i]);
            BasicFileAttributes a = attrs(file);
            if (!ordinary(a) || (i < parts.length - 1 && !a.isDirectory()))
                throw new IOException("링크와 특수 파일은 열 수 없어요.");
        }
        Path real = file.toRealPath();
        if (!real.startsWith(root) || !real.equals(file) ||
                (folder ? !Files.isDirectory(real, NOFOLLOW_LINKS) : !Files.isRegularFile(real, NOFOLLOW_LINKS)))
            throw new IOException("파일 또는 폴더에 접근할 수 없어요.");
        return real;
    }

    private Path target(String path) throws IOException {
        access.check(true);
        pathCheck(path);
        int split = path.lastIndexOf('/');
        if (split < 1) throw new IOException("저장소를 먼저 열어 주세요.");
        Path parent = existing(path.substring(0, split), true);
        Path file = parent.resolve(path.substring(split + 1));
        if (Files.exists(file, NOFOLLOW_LINKS)) throw new IOException("같은 이름이 이미 있어요. 다른 이름을 사용하세요.");
        // Some Android providers report inaccurate access bits. CREATE_NEW is authoritative.
        return file;
    }

    @Override public List<Entry> list(String path) throws IOException {
        access.check(false);
        List<Entry> entries = new ArrayList<>();
        if (path.isEmpty()) {
            for (Map.Entry<String, Path> e : volumes.entrySet()) {
                if (Files.isDirectory(e.getValue(), NOFOLLOW_LINKS))
                    entries.add(new Entry(e.getKey(), true, Entry.VOLUME, 0));
            }
            if (entries.isEmpty()) throw new IOException("저장소가 분리됐어요. 공유를 다시 시작하세요.");
            return entries;
        }
        Path parent = existing(path, true);
        String[] parts = path.split("/");
        boolean android = parts.length == 2 && "Android".equalsIgnoreCase(parts[1]);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(parent)) {
            for (Path child : files) {
                String name = child.getFileName().toString();
                if (!Wire.name(name) || (android && privateName(name))) continue;
                try {
                    BasicFileAttributes a = attrs(child);
                    if (ordinary(a) && Files.isReadable(child))
                        entries.add(new Entry(name, a.isDirectory(), a.size(), a.lastModifiedTime().toMillis()));
                } catch (IOException | SecurityException ignored) {
                    // Entries may disappear or be inaccessible on removable or restricted volumes.
                }
                if (entries.size() > Wire.MAX_ENTRIES) throw new IOException("이 폴더에 항목이 너무 많아요.");
            }
        }
        return entries;
    }

    @Override public long size(String path) throws IOException {
        access.check(false);
        return attrs(existing(path, false)).size();
    }

    @Override public InputStream open(String path) throws IOException {
        access.check(false);
        return Files.newInputStream(existing(path, false), NOFOLLOW_LINKS);
    }

    @Override public synchronized void mkdir(String path) throws IOException {
        Files.createDirectory(target(path));
    }

    @Override public void checkUpload(String path) throws IOException { target(path); }

    @Override public void save(String path, InputStream data, long size) throws IOException {
        Path file = target(path);
        Path temp = file.resolveSibling(Wire.PART + UUID.randomUUID() + ".part");
        boolean created = false;
        try {
            try (OutputStream out = Files.newOutputStream(temp, WRITE, CREATE_NEW, NOFOLLOW_LINKS)) {
                created = true;
                byte[] bytes = new byte[Wire.CHUNK];
                long written = 0;
                int n;
                while ((n = data.read(bytes)) != -1) {
                    written += n;
                    if (size >= 0 && written > size) throw new IOException("예상보다 큰 파일이에요.");
                    out.write(bytes, 0, n);
                }
                if (size >= 0 && written != size) throw new IOException("전송이 중단됐어요.");
            }
            synchronized (this) {
                if (!target(path).equals(file) || !attrs(temp).isRegularFile())
                    throw new IOException("저장 위치가 변경됐어요.");
                Files.move(temp, file);
                created = false;
            }
        } finally {
            if (created && temp.getParent().equals(temp.getParent().toRealPath()))
                Files.deleteIfExists(temp);
        }
    }
}
