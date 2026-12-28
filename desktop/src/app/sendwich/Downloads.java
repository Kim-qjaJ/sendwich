package app.sendwich;

import com.sun.net.httpserver.HttpExchange;
import java.io.*;
import java.net.URLEncoder;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;
import static java.nio.charset.StandardCharsets.UTF_8;

final class Downloads {
    private record Ticket(Peer peer, List<String> paths, boolean zip, long expires) {}
    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>();

    synchronized String create(Peer peer, List<String> paths, boolean zip) throws IOException {
        if (paths.isEmpty() || paths.size() > 10000) throw new IOException("파일을 1개에서 1만 개까지 선택하세요.");
        for (String path : paths) Wire.path(path, false);
        long now = System.nanoTime();
        tickets.values().removeIf(t -> t.expires < now);
        if (tickets.size() >= 64) throw new IOException("잠시 후에 다시 시도하세요.");
        String token = Identity.random();
        tickets.put(token, new Ticket(peer, List.copyOf(paths), zip || paths.size() > 1, now + 60000000000L));
        return "{\"url\":\"/get/" + token + "\"}";
    }

    void clear() { tickets.clear(); }
    void clear(Peer peer) { tickets.values().removeIf(t -> t.peer == peer); }

    static String name(String path) { return path.substring(path.lastIndexOf('/') + 1); }
    static String parent(String path) { return path.substring(0, Math.max(path.lastIndexOf('/'), 0)); }

    private static void headers(HttpExchange x, String filename, long length) throws IOException {
        String escaped = URLEncoder.encode(filename, UTF_8).replace("+", "%20");
        x.getResponseHeaders().set("Content-Type", "application/octet-stream");
        x.getResponseHeaders().set("Content-Disposition", "attachment; filename*=UTF-8''" + escaped);
        if (length == 0) x.getResponseHeaders().set("Content-Length", "0");
        x.sendResponseHeaders(200, length < 0 ? 0 : length == 0 ? -1 : length);
    }

    void send(HttpExchange x, String token, java.util.function.Predicate<Peer> alive) throws IOException {
        Ticket t = tickets.remove(token);
        if (t == null || t.expires < System.nanoTime() || !alive.test(t.peer))
            throw new IOException("다운로드 링크가 만료되었습니다. 다시 선택하세요.");
        String first = t.paths.get(0);
        if (!t.zip) {
            try (Peer.Download file = t.peer.open(first)) {
                headers(x, name(first), file.size);
                file.stream.transferTo(x.getResponseBody());
            }
            return;
        }
        String parent = parent(first);
        Map<String, Entry> entries = new HashMap<>();
        Listing listing = t.peer.list(parent);
        if (listing.virtualRoot) throw new IOException("저장소를 연 뒤 필요한 파일이나 폴더를 선택하세요.");
        for (Entry entry : listing.entries) entries.put(entry.name, entry);
        for (String path : t.paths) {
            if (!parent(path).equals(parent) || !entries.containsKey(name(path)))
                throw new IOException("선택한 항목을 찾지 못했습니다. 새로고침 후 다시 선택하세요.");
        }
        headers(x, t.paths.size() == 1 ? name(first) + ".zip" : "Sendwich.zip", -1);
        // Stream without a staging directory. Do not write a central directory on failure.
        BufferedOutputStream sink = new BufferedOutputStream(x.getResponseBody(), 128 * 1024);
        try (ZipOutputStream zip = new ZipOutputStream(sink, UTF_8) {
                @Override public void close() { def.end(); }
             }) {
            zip.setLevel(Deflater.NO_COMPRESSION);
            int[] count = {0};
            for (String path : new LinkedHashSet<>(t.paths))
                append(t.peer, path, name(path), entries.get(name(path)), zip, count);
            zip.finish();
            sink.flush();
        }
    }

    private static void append(Peer peer, String path, String relative, Entry e,
                               ZipOutputStream zip, int[] count) throws IOException {
        if (++count[0] > 200000) throw new IOException("한 번에 받을 수 있는 항목 수를 초과했습니다.");
        Wire.path(relative, false);
        ZipEntry item = new ZipEntry(e.dir ? relative + "/" : relative);
        if (e.modified > 0) item.setTime(e.modified);
        zip.putNextEntry(item);
        if (!e.dir) peer.download(path, zip, null);
        zip.closeEntry();
        if (e.dir) {
            for (Entry child : peer.list(path).entries)
                append(peer, path + "/" + child.name, relative + "/" + child.name, child, zip, count);
        }
    }
}
