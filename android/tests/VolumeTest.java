package app.sendwich;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

public final class VolumeTest {
    interface Job { void run() throws IOException; }
    static int checks;
    static void check(boolean ok, String description) {
        if (!ok) throw new AssertionError(description);
        checks++;
        System.out.println("PASS " + description);
    }

    static void rejects(String description, Job job) {
        try { job.run(); }
        catch (IOException e) { check(true, description); return; }
        throw new AssertionError("Expected refusal: " + description);
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "volumes-");
        try {
            Path internal = Files.createDirectory(base.resolve("internal"));
            Path card = Files.createDirectory(base.resolve("external"));
            Files.createDirectories(internal.resolve("Android/data"));
            Files.createDirectories(internal.resolve("Android/obb"));
            Files.createDirectories(internal.resolve("Android/media"));
            Files.writeString(internal.resolve("Android/data/file"), "private");
            Files.writeString(internal.resolve(".note"), "test");
            Map<String, Path> roots = new LinkedHashMap<>();
            roots.put("내부 저장소", internal);
            roots.put("SD card", card);
            AtomicBoolean readable = new AtomicBoolean(true);
            AtomicBoolean writable = new AtomicBoolean(false);
            VolumeStore store = new VolumeStore(roots, write -> {
                if (!readable.get() || (write && !writable.get())) throw new IOException("denied");
            });
            List<Entry> drives = store.list("");
            check(drives.size() == 2 && new Listing("host",true,drives).virtualRoot, "two drives");
            check(store.list("내부 저장소").stream().anyMatch(entry -> entry.name.equals(".note")), "dot file visible");
            check(store.size("내부 저장소/.note") == 4, "dot file size");
            var sub = store.list("내부 저장소/Android");
            check(sub.size() == 1 && sub.get(0).name.equals("media"), "Android media only");
            rejects("read only", () -> store.mkdir("SD card/photos"));
            writable.set(true);
            for (String s : List.of("내부 저장소/Android/data/file", "내부 저장소/Android/obb/a", "내부 저장소/aNdroid/daTa/foo",
                    "내부 저장소/../file", "SD card//file", "/foo", "내부 저장소\\h", "other/file", "SD card/.sendwich-hidden")) {
                rejects("blocked " + s, () -> store.checkUpload(s));
            }
            rejects("direct private access", () -> store.open("내부 저장소/Android/data/file"));
            rejects("virtual root is not writable", () -> store.mkdir("test"));
            store.mkdir("SD card/photos");
            String target = "SD card/photos/기록.bin";
            byte[] sample = new byte[166000];
            new Random(1).nextBytes(sample);
            store.save(target, new ByteArrayInputStream(sample), -1);
            try (InputStream in = store.open(target)) {
                check(Arrays.equals(in.readAllBytes(),sample), "upload / open / compare");
            }
            rejects("duplicate name", () -> store.save(target,InputStream.nullInputStream(), 0));
            rejects("incomplete file", () -> store.save("SD card/photos/missing",InputStream.nullInputStream(),22));
            try (Stream<Path> files = Files.list(card.resolve("photos"))) {
                check(files.count() == 1, "temporary file removed");
            }
            Path link = card.resolve("outside");
            try { Files.createSymbolicLink(link, internal); }
            catch (IOException | UnsupportedOperationException e) {
                if (File.separatorChar == '\\') {
                    // Windows may permit junctions even when the account cannot create symlinks.
                    new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", "external\\outside", "internal")
                            .directory(base.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
                }
            }
            if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    rejects("link read", () -> store.open("SD card/outside/.note"));
                    rejects("link write", () -> store.mkdir("SD card/outside/folder"));
                } finally { Files.delete(link); }
            } else System.out.println("SKIP link fixture unavailable");
            readable.set(false);
            rejects("revoked permission", () -> store.list(""));
            System.out.println("Storage tests: " + checks + " passed");
        } finally {
            try (Stream<Path> paths = Files.walk(base)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
