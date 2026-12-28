package app.sendwich;

import java.io.*;
import java.net.*;
import java.security.*;
import java.security.cert.Certificate;
import java.util.*;
import java.util.regex.Pattern;
import javax.net.ssl.SSLSocket;

final class Wire {
    private Wire() {}
    static final int MAGIC = 0x53570101, TAIL_MAGIC = 0x53570102;
    static final int LIST = 1, GET = 2, PUT = 3, MKDIR = 4;
    static final int LINK = 5, CHANNEL = 6;
    static final int CHUNK = 65536, MAX_ENTRIES = 50000, TIMEOUT = 90000;
    static final String PART = ".sendwich-";
    private static final Pattern INVALID = Pattern.compile("[\\x00-\\x1f\\x7f/\\\\:*?\"<>|\\u202a-\\u202e\\u2066-\\u2069]");
    private static final Pattern DEVICE = Pattern.compile("(?i)(con|prn|aux|nul|com[0-9¹²³]|lpt[0-9¹²³]|conin\\$|conout\\$) *(\\..*)?");

    static void path(String path, boolean rootOk) throws IOException {
        if (rootOk && path.isEmpty()) return;
        String[] parts = path.split("/", -1);
        if (path.length() > 4096 || parts.length > 128) throw new IOException("폴더 경로가 너무 깁니다.");
        for (String s : parts) if (!name(s)) throw new IOException("사용할 수 없는 파일 또는 폴더 이름입니다.");
    }

    static boolean name(String s) {
        return s != null && !s.isEmpty() && s.length() <= 255 && !s.endsWith(".") && !s.endsWith(" ")
            && !INVALID.matcher(s).find() && !DEVICE.matcher(s).matches()
            && !s.toLowerCase(Locale.ROOT).startsWith(PART);
    }

    static boolean local(InetAddress ip) {
        byte[] b = ip.getAddress();
        return b.length == 4 && (ip.isSiteLocalAddress() || ip.isLoopbackAddress()
            || ip.isLinkLocalAddress() || (b[0] == 100 && (b[1] & 192) == 64));
    }

    static void secure(SSLSocket socket) {
        List<String> enabled = new ArrayList<>();
        for (String version : socket.getSupportedProtocols()) {
            if (version.equals("TLSv1.2") || version.equals("TLSv1.3")) enabled.add(version);
        }
        socket.setEnabledProtocols(enabled.toArray(new String[0]));
    }

    static byte[] pin(Certificate cert) {
        try {
            return Arrays.copyOf(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()), 16);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("인증서를 읽을 수 없습니다.", e);
        }
    }

    static String encode(byte[] bytes) {
        return "S" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static byte[] parse(String key) throws IOException {
        if (key.length() == 44 && key.startsWith("S")) {
            try {
                byte[] decoded = Base64.getUrlDecoder().decode(key.substring(1));
                if (decoded.length == 32 && encode(decoded).equals(key)) return decoded;
            } catch (IllegalArgumentException ignored) {}
        }
        throw new IOException("공유 기기에 표시된 접속 키를 빠짐없이 입력해 주세요.");
    }

    static void check(DataInputStream in) throws IOException {
        if (in.readUnsignedByte() != 0) {
            String message = in.readUTF();
            throw new IOException(message.length() <= 240 ? message : "상대 기기에서 요청을 거절했습니다.");
        }
    }

    static void writeFile(InputStream in, DataOutputStream out, long length, Progress progress) throws IOException {
        byte[] buf = new byte[CHUNK];
        long sent = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (n == 0) continue;
            sent += n;
            if (length >= 0 && sent > length) throw new IOException("전송 중 파일 크기가 변경되었습니다.");
            out.writeInt(n);
            out.write(buf, 0, n);
            if (progress != null) progress.update(sent, length);
        }
        if (length >= 0 && sent != length) throw new IOException("원본 파일을 끝까지 읽지 못했습니다.");
        out.writeInt(0);
        out.flush();
    }

    /** A clean final frame distinguishes even a size-unknown document from a truncated upload. */
    static final class Frames extends InputStream {
        private final DataInputStream in;
        private final long expected;
        private int remaining;
        private long total;
        private boolean ended;

        Frames(DataInputStream in, long expected) {
            this.in = in;
            this.expected = expected;
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (ended) return -1;
            if (remaining == 0) {
                remaining = in.readInt();
                if (remaining < 0 || remaining > CHUNK || (expected >= 0 && total + remaining > expected))
                    throw new IOException("잘못된 파일 크기입니다.");
                if (remaining == 0) {
                    if (expected >= 0 && total != expected) throw new IOException("파일 전송이 중단됐습니다.");
                    ended = true;
                    return -1;
                }
            }
            int n = Math.min(remaining, len);
            in.readFully(b, off, n);
            remaining -= n;
            total += n;
            return n;
        }
    }
}
