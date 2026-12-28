// Run from the project root after building the jar and PNGs:
// java packaging/mac/BuildMac.java
// Uses JDK 17+ on any host. No macOS signing credentials required for local test builds.
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.jar.JarFile;
import java.util.zip.*;

import static java.nio.charset.StandardCharsets.*;

public class BuildMac {
    private static final Path SOURCE = Path.of("packaging/mac"), CACHE = Path.of("build/mac");
    private static final Path JAR = Path.of("build/Sendwich.jar");
    private static final String APP = "Sendwich/Sendwich.app/Contents/";
    private static final String RELEASE = "jdk-21.0.13.1+2";
    private static final String BASE = "https://github.com/adoptium/temurin21-binaries/releases/download/"
            + RELEASE.replace("+", "%2B") + "/OpenJDK21U-jre_";

    // Pinned to the tarballs and SHA-256 digests published by Eclipse Adoptium.
    private record Runtime(String arch, String label, String checksum) {
        Path get() throws Exception {
            var file = CACHE.resolve("temurin-mac-" + arch + ".tar.gz");
            byte[] archive;
            if (Files.exists(file)) {
                archive = Files.readAllBytes(file);
            } else {
                System.out.println("Downloading macOS JRE for " + label);
                var request = HttpRequest.newBuilder(URI.create(BASE + arch + "_mac_hotspot_21.0.13.1_2.tar.gz"))
                        .timeout(Duration.ofMinutes(5)).build();
                var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
                var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() != 200) throw new IOException("JRE download HTTP " + response.statusCode());
                archive = response.body();
            }
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(archive));
            if (!checksum.equals(digest)) throw new IOException("JRE checksum mismatch: " + file);
            if (!Files.exists(file)) Files.write(file, archive, StandardOpenOption.CREATE_NEW);
            return file;
        }
    }

    private static byte[] icon() throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeBytes("icns");
        out.writeInt(0);
        String[] types = {"icp4", "icp5", "icp6", "ic07", "ic08", "ic09", "ic10"};
        int size = 16;
        for (String type : types) {
            byte[] data = Files.readAllBytes(Path.of("build/icon-" + size + ".png"));
            out.writeBytes(type);
            out.writeInt(data.length + 8);
            out.write(data);
            size *= 2;
        }
        byte[] result = bytes.toByteArray();
        ByteBuffer.wrap(result).putInt(4, result.length);
        return result;
    }

    private final Map<String, Integer> modes = new LinkedHashMap<>();
    private final ZipOutputStream zip;
    private BuildMac(ZipOutputStream zip) { this.zip = zip; }

    private void begin(String name, int mode) throws IOException {
        if (modes.putIfAbsent(name, mode) != null) throw new IOException("Duplicate ZIP entry " + name);
        zip.putNextEntry(new ZipEntry(name));
    }

    private void add(String name, int mode, byte[] data) throws IOException {
        begin(name, 0100000 | mode);
        zip.write(data);
        zip.closeEntry();
    }

    // Only these two checksum-verified archives are accepted. They use short paths and
    // contain only regular files and directories. Reject other types instead of losing links.
    private void addRuntime(Path file, String root) throws IOException {
        try (var in = new GZIPInputStream(Files.newInputStream(file), 65536)) {
            byte[] buffer = new byte[65536];
            String prefix = RELEASE + "-jre/";
            while (true) {
                byte[] header = in.readNBytes(512);
                if (header.length < 512) throw new EOFException();
                if (header[0] == 0) break;
                String name = new String(header, 0, 100, US_ASCII).trim();
                int perm = Integer.parseInt(new String(header, 100, 8, US_ASCII).trim(), 8) & 0777;
                long size = Long.parseLong(new String(header, 124, 12, US_ASCII).trim(), 8);
                boolean dir = header[156] == '5';
                if (!name.startsWith(prefix) || name.contains("..") || header[345] != 0
                        || (!dir && header[156] != '0') || (dir && size != 0))
                    throw new IOException("Unsupported JRE archive entry " + name);
                begin(APP + root + "/" + name.substring(prefix.length()), perm | (dir ? 0040000 : 0100000));
                for (long remaining = size; remaining > 0;) {
                    int count = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (count < 0) throw new EOFException();
                    zip.write(buffer, 0, count);
                    remaining -= count;
                }
                zip.closeEntry();
                in.skipNBytes((512 - size % 512) % 512);
            }
        }
        for (String bin : List.of("bin/java", "bin/keytool", "lib/jspawnhelper")) {
            int mode = modes.getOrDefault(APP + root + "/Contents/Home/" + bin, 0);
            if ((mode & 0111) != 0111) throw new IOException("Missing JRE executable " + bin);
        }
    }

    // ZipOutputStream has no public POSIX permissions API. Set the UNIX host byte and
    // external attributes in the central directory, preserving all Java ZIP data and CRCs.
    private void setPermissions(Path output) throws IOException {
        try (var channel = java.nio.channels.FileChannel.open(output, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            var data = channel.map(java.nio.channels.FileChannel.MapMode.READ_WRITE, 0, channel.size())
                    .order(ByteOrder.LITTLE_ENDIAN);
            int end = data.limit() - 22;
            if (data.getInt(end) != 0x06054b50) throw new IOException("Missing ZIP end");
            int offset = data.getInt(end + 16);
            for (var file : modes.entrySet()) {
                if (data.getInt(offset) != 0x02014b50) throw new IOException("Invalid central directory");
                byte[] name = new byte[data.getChar(offset + 28)];
                data.get(offset + 46, name);
                if (!new String(name, UTF_8).equals(file.getKey())) throw new IOException("ZIP entry mismatch");
                data.put(offset + 5, (byte) 3);
                data.putInt(offset + 38, (file.getValue() << 16) | (file.getKey().endsWith("/") ? 16 : 0));
                offset += 46 + name.length + data.getChar(offset + 30) + data.getChar(offset + 32);
            }
            if (offset != end) throw new IOException("Wrong ZIP entry count");
        }
    }

    private static byte[] text(String name) throws IOException {
        return Files.readString(SOURCE.resolve(name)).replace("\r\n", "\n").getBytes(UTF_8);
    }

    private static void build(String label, Runtime... runtimes) throws Exception {
        boolean combined = runtimes.length == 2;
        Path output = Path.of("dist/Sendwich-macOS-" + label + ".zip");
        BuildMac bundle;
        try (var zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(output)))) {
            bundle = new BuildMac(zip);
            String platform = combined ? "Apple Silicon · Intel 공용" : label.equals("AppleSilicon") ? "Apple Silicon" : label;
            String readme = Files.readString(SOURCE.resolve("README.ko.txt")).replace("@PLATFORM@", platform);
            if (combined) {
                readme = readme.replaceFirst("(?m)^1\\. [^\\r\\n]*", "1. 이 앱은 Mac에서 실행할 때 칩에 맞는 Java를 자동으로 선택합니다.")
                    .replace("Contents/runtime/Contents/Home", "Contents/runtime-arm64/Contents/Home 및 Contents/runtime-x64/Contents/Home");
            }
            bundle.add("Sendwich/README.ko.txt", 0644, readme.getBytes(UTF_8));
            bundle.add(APP + "Info.plist", 0644, text("Info.plist"));
            bundle.add(APP + "MacOS/Sendwich", 0755, text(combined ? "Sendwich-combined" : "Sendwich"));
            bundle.add(APP + "Resources/Sendwich.icns", 0644, icon());
            bundle.add(APP + "Resources/Sendwich.jar", 0644, Files.readAllBytes(JAR));
            for (Runtime runtime : runtimes) {
                String root = combined ? (runtime.arch.equals("aarch64") ? "runtime-arm64" : "runtime-x64") : "runtime";
                bundle.addRuntime(runtime.get(), root);
            }
        }
        bundle.setPermissions(output);
        System.out.println(output + " (" + Files.size(output) + " bytes)");
    }

    public static void main(String[] args) throws Exception {
        Files.createDirectories(CACHE);
        Files.createDirectories(Path.of("dist"));
        try (JarFile app = new JarFile(JAR.toFile())) {
            String main = app.getManifest().getMainAttributes().getValue("Main-Class");
            if (main == null || app.getEntry(main.replace('.', '/') + ".class") == null)
                throw new IOException("JAR has no valid main class");
        }
        Runtime arm = new Runtime("aarch64", "AppleSilicon", "848feb1906c7de79de4f8391636042193fbd46eff86e26299506c4656f62c260");
        Runtime intel = new Runtime("x64", "Intel", "10cee6ba4cd83fd4613a3f0bb3ef9dddd68c68d5f3ccfcc7e456707c9e1eafe0");
        if (Arrays.equals(args, new String[]{"--combined"})) build("Combined", arm, intel);
        else {
            build(arm.label, arm);
            build(intel.label, intel);
            build("Combined", arm, intel);
        }
    }
}
