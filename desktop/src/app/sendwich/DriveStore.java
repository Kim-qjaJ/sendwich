package app.sendwich;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Each session gets an explicit set of drives. A peer can never supply a native root path. */
final class DriveStore implements Store {
    private final Map<String, DiskStore> disks = new LinkedHashMap<>();

    DriveStore(Map<String, Path> roots) throws IOException {
        for (var pair : roots.entrySet()) {
            if (!Wire.name(pair.getKey())) throw new IOException("잘못된 저장소 이름입니다.");
            try {
                disks.put(pair.getKey(), new DiskStore(pair.getValue(), true));
            } catch (IOException | SecurityException ignored) {
                // A removable disk might have been removed during discovery.
            }
        }
        if (disks.isEmpty()) throw new IOException("공유할 수 있는 드라이브를 찾지 못했습니다.");
    }

    static DriveStore local() throws IOException {
        Map<String, Path> roots = new TreeMap<>();
        if (File.separatorChar == '\\') {
            windowsRoots(roots);
        } else {
            roots.put("Mac", Path.of("/"));
            Path volumes = Path.of("/Volumes");
            if (Files.isDirectory(volumes, NOFOLLOW_LINKS)) {
                try (DirectoryStream<Path> volumesList = Files.newDirectoryStream(volumes)) {
                    for (Path dir : volumesList) {
                        try {
                            if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) continue;
                            String type = Files.getFileStore(dir).type().toLowerCase(Locale.ROOT);
                            if (!Set.of("apfs", "hfs", "hfsplus", "msdos", "exfat", "ntfs", "udf", "cd9660").contains(type))
                                continue;
                            String base = dir.getFileName().toString();
                            if (!Wire.name(base) || base.length() > 210) base = "외장 드라이브";
                            String label = base;
                            for (int i = 2; roots.containsKey(label); i++) label = base + " (" + i + ")";
                            roots.put(label, dir);
                        } catch (IOException | SecurityException ignored) {}
                    }
                } catch (IOException | SecurityException ignored) {}
            }
        }
        return new DriveStore(roots);
    }

    private static void windowsRoots(Map<String, Path> roots) throws IOException {
        // File.listRoots also returns mapped SMB drives. Ask Windows for local drive types only.
        Path system = Path.of(System.getenv().getOrDefault("SystemRoot", "C:\\Windows"));
        Path powershell = system.resolve("System32\\WindowsPowerShell\\v1.0\\powershell.exe");
        String query = "foreach($disk in [System.IO.DriveInfo]::GetDrives()) {"
            + "if ([int]$disk.DriveType -in 2,3,5,6 -and $disk.IsReady) { $disk.Name.Substring(0,1) } }";
        try {
            Process child = new ProcessBuilder(powershell.toString(), "-NoLogo", "-NonInteractive",
                    "-NoProfile", "-WindowStyle", "Hidden", "-Command", query)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try {
                if (child.waitFor(8, TimeUnit.SECONDS) && child.exitValue() == 0) {
                    String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                    for (String letter : output.split("\\s+")) {
                        if (letter.matches("[A-Z]")) roots.put(letter, Path.of(letter + ":\\"));
                    }
                }
            } finally { child.destroy(); }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("드라이브 검색이 중단되었습니다.", e);
        } catch (IOException | SecurityException ignored) {
            // Environments that disable PowerShell can still expose their system drive.
        }
        if (roots.isEmpty() && system.getRoot() != null)
            roots.put(system.getRoot().toString().substring(0, 1), system.getRoot());
    }

    private record Resolved(DiskStore disk, String path) {}

    private Resolved resolve(String path, boolean allowDrive) throws IOException {
        Wire.path(path, false);
        int delimiter = path.indexOf('/');
        String label = delimiter == -1 ? path : path.substring(0, delimiter);
        DiskStore disk = disks.get(label);
        if (disk == null) throw new IOException("해당 드라이브가 없습니다. 공유를 다시 시작하세요.");
        if (!allowDrive && delimiter < 0) throw new IOException("먼저 드라이브를 열어 주세요.");
        return new Resolved(disk, delimiter == -1 ? "" : path.substring(delimiter + 1));
    }

    @Override public List<Entry> list(String path) throws IOException {
        if (path.isEmpty()) {
            List<Entry> result = new ArrayList<>();
            for (String label : disks.keySet()) result.add(new Entry(label, true, Entry.VOLUME, 0));
            return result;
        }
        Resolved r = resolve(path, true);
        return r.disk.list(r.path);
    }

    @Override public long size(String path) throws IOException {
        Resolved r = resolve(path, false);
        return r.disk.size(r.path);
    }
    @Override public InputStream open(String path) throws IOException {
        Resolved r = resolve(path, false);
        return r.disk.open(r.path);
    }
    @Override public void mkdir(String path) throws IOException {
        Resolved r = resolve(path, false);
        r.disk.mkdir(r.path);
    }
    @Override public void checkUpload(String path) throws IOException {
        Resolved r = resolve(path, false);
        r.disk.checkUpload(r.path);
    }
    @Override public void save(String path, InputStream data, long size) throws IOException {
        Resolved r = resolve(path, false);
        r.disk.save(r.path, data, size);
    }
}
