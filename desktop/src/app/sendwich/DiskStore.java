package app.sendwich;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

final class DiskStore implements Store {
    final Path root;
    private final boolean volume;
    private final Object rootId;

    DiskStore(Path directory) throws IOException {
        this(directory, false);
    }

    DiskStore(Path directory, boolean volume) throws IOException {
        this.volume = volume;
        root = directory.toRealPath();
        BasicFileAttributes a = attrs(root);
        if (!regular(a) || !a.isDirectory() || (!volume && root.getParent() == null))
            throw new IOException("하위 폴더를 선택하거나 전체 드라이브 공유를 사용하세요.");
        rootId = a.fileKey();
    }

    private static boolean regular(BasicFileAttributes a) {
        return !a.isOther() && !a.isSymbolicLink() && (a.isDirectory() || a.isRegularFile());
    }

    private static BasicFileAttributes attrs(Path p) throws IOException {
        return Files.readAttributes(p, BasicFileAttributes.class, NOFOLLOW_LINKS);
    }

    private boolean visible(Path item, String name) throws IOException {
        if (!volume) return !name.startsWith(".") && !Files.isHidden(item);
        // macOS mounted volumes are added individually at the virtual root.
        if (File.separatorChar == '/' && root.getParent() == null &&
                (item.equals(Path.of("/Volumes")) || item.equals(Path.of("/System/Volumes/Data/Volumes"))))
            return false;
        return true;
    }

    /** Never follow symbolic links, junctions, pipes or special files. */
    private Path existing(String path, boolean directory) throws IOException {
        Wire.path(path, directory);
        Path p = root;
        BasicFileAttributes base = attrs(p);
        if (!regular(base) || !base.isDirectory() || !Objects.equals(rootId, base.fileKey()) ||
            !p.toRealPath().equals(root)) throw new IOException("저장 위치가 바뀌었습니다. 공유를 다시 시작하세요.");
        if (path.isEmpty()) return p;
        for (String name : path.split("/")) {
            p = p.resolve(name);
            BasicFileAttributes a = attrs(p);
            if (!regular(a) || !visible(p, name))
                throw new IOException("이 항목은 공유되지 않습니다.");
        }
        Path actual = p.toRealPath();
        if (!actual.startsWith(root) || Files.isDirectory(actual, NOFOLLOW_LINKS) != directory)
            throw new IOException("대상 파일이나 폴더를 확인하세요.");
        return actual;
    }

    private Path target(String path) throws IOException {
        Wire.path(path, false);
        int last = path.lastIndexOf('/');
        Path parent = existing(last == -1 ? "" : path.substring(0, last), true);
        String name = path.substring(last + 1);
        if (!volume && name.startsWith(".")) throw new IOException("숨김 파일은 보낼 수 없습니다.");
        Path target = parent.resolve(name);
        if (Files.exists(target, NOFOLLOW_LINKS)) throw new IOException("같은 이름이 이미 있습니다. 이름을 바꿔 주세요.");
        return target;
    }

    @Override public List<Entry> list(String path) throws IOException {
        List<Entry> files = new ArrayList<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(existing(path, true))) {
            for (Path child : children) {
                String name = child.getFileName().toString();
                if (!Wire.name(name)) continue;
                try {
                    BasicFileAttributes a = attrs(child);
                    if (regular(a) && visible(child, name))
                        files.add(new Entry(name, a.isDirectory(), a.size(), a.lastModifiedTime().toMillis()));
                } catch (IOException | SecurityException ignored) {
                    // Disappearing, locked or protected system entries do not block the rest.
                }
                if (files.size() > Wire.MAX_ENTRIES) throw new IOException("폴더 하나에 항목이 5만 개를 넘습니다.");
            }
        }
        return files;
    }

    @Override public long size(String path) throws IOException {
        return attrs(existing(path, false)).size();
    }

    @Override public InputStream open(String path) throws IOException {
        return Files.newInputStream(existing(path, false), NOFOLLOW_LINKS);
    }

    @Override public synchronized void mkdir(String path) throws IOException {
        Files.createDirectory(target(path));
    }

    @Override public void checkUpload(String path) throws IOException {
        target(path);
    }

    @Override public void save(String path, InputStream data, long size) throws IOException {
        Path dest = target(path);
        Path temp = Files.createTempFile(dest.getParent(), Wire.PART, ".part");
        boolean committed = false;
        try {
            try (OutputStream file = Files.newOutputStream(temp, NOFOLLOW_LINKS, StandardOpenOption.WRITE)) {
                long bytes = data.transferTo(file);
                if (size >= 0 && bytes != size) throw new IOException("전송한 파일 크기가 다릅니다.");
            }
            synchronized (this) {
                if (!target(path).equals(dest)) throw new IOException("저장할 폴더가 변경되었습니다.");
                Files.move(temp, dest);
                committed = true;
            }
        } finally {
            if (!committed) Files.deleteIfExists(temp);
        }
    }
}
