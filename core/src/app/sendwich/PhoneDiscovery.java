package app.sendwich;

import java.io.Closeable;
import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Public discovery is limited to an explicit enrollment window. Paired probes use a fresh
 * nonce and public certificate fingerprints as discovery hints. No identifiers, IPs or
 * access tokens are included. Only the separate pinned TLS connection grants access.
 */
final class PhoneDiscovery implements Closeable {
    private static final int PORT = 47824;
    private static final int FIND = 0x53505001, OFFER = 0x53505002, LOCATE = 0x53505003, HERE = 0x53505004;
    private static final int HEADER = 20, TAG = 32, MAX_PACKET = HEADER + 240;
    private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final Pattern HEX = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern UNSAFE = Pattern.compile("[\\p{C}\\p{Zl}\\p{Zp}]");
    private static final SecureRandom RANDOM = new SecureRandom();

    static final class Found {
        final String name, ip;
        Found(String name, String ip) { this.name = name; this.ip = ip; }
    }

    private final MulticastSocket input;
    private final DatagramSocket output;

    private static InetAddress group() throws IOException {
        return InetAddress.getByAddress(new byte[]{(byte)239, (byte)255, 78, 24});
    }

    private static boolean valid(String fingerprint) {
        return fingerprint != null && HEX.matcher(fingerprint).matches();
    }

    private static IOException invalid() {
        return new IOException("등록한 휴대폰 정보를 확인하세요.");
    }

    // Order matters: a request from A looking for B cannot be reflected back to A.
    private static SecretKeySpec hint(String requester, String responder) throws IOException {
        if (!valid(requester) || !valid(responder) || requester.equals(responder)) throw invalid();
        try {
            byte[] token = MessageDigest.getInstance("SHA-256").digest(
                    ("Sendwich phone discovery 1\n" + requester + "\n" + responder)
                            .getBytes(StandardCharsets.US_ASCII));
            return new SecretKeySpec(token, "HmacSHA256");
        } catch (GeneralSecurityException e) { throw new IOException(e); }
    }

    private static byte[] tag(SecretKeySpec token, int kind, byte[] nonce, InetAddress source) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(token);
            mac.update(ByteBuffer.allocate(4).putInt(kind).array());
            mac.update(nonce);
            // Bind to the UDP source observed at the other end, without a payload address.
            return mac.doFinal(source.getAddress());
        } catch (GeneralSecurityException e) { throw new IOException(e); }
    }

    private static byte[] packet(int kind, byte[] nonce, byte[] body) {
        return ByteBuffer.allocate(HEADER + body.length).putInt(kind).put(nonce).put(body).array();
    }

    private static ByteBuffer payload(LanDiscovery.Lan lan, DatagramPacket input) {
        int n = input.getLength();
        if (n < HEADER || n > MAX_PACKET || input.getPort() < 1024 || !lan.other(input.getAddress()))
            return null;
        return ByteBuffer.wrap(input.getData(), input.getOffset(), n);
    }

    static final class Probe {
        private final byte[] nonce = new byte[16];
        private final SecretKeySpec token;

        Probe() { token = null; RANDOM.nextBytes(nonce); }
        Probe(String requester, String responder) throws IOException {
            token = hint(requester, responder);
            RANDOM.nextBytes(nonce);
        }

        byte[] query(InetAddress local) throws IOException {
            // Padding ensures an enrollment response never exceeds its query.
            return token == null ? packet(FIND, nonce, new byte[MAX_PACKET - HEADER])
                    : packet(LOCATE, nonce, tag(token, LOCATE, nonce, local));
        }

        Found parse(LanDiscovery.Lan lan, DatagramPacket incoming) throws IOException {
            ByteBuffer data = payload(lan, incoming);
            if (data == null || data.getInt() != (token == null ? OFFER : HERE)) return null;
            byte[] echoed = new byte[nonce.length];
            data.get(echoed);
            if (!Arrays.equals(nonce, echoed)) return null;
            InetAddress ip = incoming.getAddress();
            if (token != null) {
                if (data.remaining() != TAG) return null;
                byte[] proof = new byte[TAG];
                data.get(proof);
                return MessageDigest.isEqual(proof, tag(token, HERE, nonce, ip))
                        ? new Found("", ip.getHostAddress()) : null;
            }
            String name;
            try { name = StandardCharsets.UTF_8.newDecoder().decode(data).toString(); }
            catch (CharacterCodingException invalid) { return null; }
            if (name.trim().isEmpty() || name.length() > 80 || UNSAFE.matcher(name).find()) return null;
            return new Found(name.trim(), ip.getHostAddress());
        }
    }

    static byte[] response(LanDiscovery.Lan lan, DatagramPacket incoming, String self, String name,
                           BooleanSupplier enrolling, Supplier<List<String>> trusted) throws IOException {
        ByteBuffer data = payload(lan, incoming);
        if (data == null) return null;
        int kind = data.getInt();
        byte[] nonce = new byte[16];
        data.get(nonce);
        if (kind == FIND && data.remaining() == MAX_PACKET - HEADER) {
            if (!enrolling.getAsBoolean()) return null;
            while (data.hasRemaining()) if (data.get() != 0) return null;
            String label = name == null ? "" : UNSAFE.matcher(name).replaceAll(" ").trim();
            if (label.isEmpty() || label.length() > 80) label = "Android";
            return packet(OFFER, nonce, label.getBytes(StandardCharsets.UTF_8));
        }
        if (kind != LOCATE || data.remaining() != TAG) return null;
        byte[] proof = new byte[TAG];
        data.get(proof);
        for (String other : trusted.get()) {
            if (!valid(other) || other.equals(self)) continue;
            SecretKeySpec token = hint(other, self);
            if (MessageDigest.isEqual(proof, tag(token, LOCATE, nonce, incoming.getAddress())))
                return packet(HERE, nonce, tag(token, HERE, nonce, lan.local));
        }
        return null;
    }

    PhoneDiscovery(LanDiscovery.Lan lan, String ownFingerprint, String name, BooleanSupplier enrolling,
                   Supplier<List<String>> trustedFingerprints) throws IOException {
        if (!valid(ownFingerprint)) throw invalid();
        input = new MulticastSocket(null);
        try {
            lan.route.bind(input);
            input.setReuseAddress(true);
            input.bind(new InetSocketAddress(PORT));
            try {
                NetworkInterface nic = NetworkInterface.getByInetAddress(lan.local);
                if (nic != null) input.joinGroup(new InetSocketAddress(group(), PORT), nic);
            } catch (IOException | RuntimeException ignored) { /* Directed broadcast remains available. */ }
            output = new DatagramSocket(null);
            try {
                lan.route.bind(output);
                output.bind(new InetSocketAddress(lan.local, 0));
            } catch (IOException | RuntimeException failure) {
                output.close();
                throw failure;
            }
        } catch (IOException | RuntimeException failure) {
            input.close();
            throw failure;
        }
        ShareServer.daemon("Sendwich phone discovery",
                () -> listen(lan, ownFingerprint, name, enrolling, trustedFingerprints)).start();
    }

    private void listen(LanDiscovery.Lan lan, String self, String name, BooleanSupplier enrolling,
                        Supplier<List<String>> trusted) {
        byte[] buf = new byte[MAX_PACKET + 1];
        long period = System.nanoTime();
        Map<InetAddress,Integer> requests = new HashMap<>();
        try {
            while (listening()) {
                DatagramPacket request = new DatagramPacket(buf, buf.length);
                input.receive(request);
                if (payload(lan, request) == null) continue;
                long now = System.nanoTime();
                if (now - period >= 350 * MS) { period = now; requests.clear(); }
                InetAddress ip = request.getAddress();
                if (requests.size() >= 32 || requests.merge(ip, 1, Integer::sum) > 4) continue;
                try {
                    byte[] answer = response(lan, request, self, name, enrolling, trusted);
                    if (answer != null) output.send(new DatagramPacket(answer, answer.length, ip, request.getPort()));
                } catch (IOException | RuntimeException ignored) { /* No reply on any lookup or transport failure. */ }
            }
        } catch (IOException | SecurityException ignored) {
            // The service monitors network changes and replaces failed listeners.
        } finally { close(); }
    }

    static List<Found> find(LanDiscovery.Lan lan) throws IOException {
        return search(lan, new Probe());
    }

    static String locate(LanDiscovery.Lan lan, String ownFingerprint, String expectedFingerprint) throws IOException {
        List<Found> result = search(lan, new Probe(ownFingerprint, expectedFingerprint));
        return result.isEmpty() ? "" : result.get(0).ip;
    }

    private static List<Found> search(LanDiscovery.Lan lan, Probe probe) throws IOException {
        byte[] query = probe.query(lan.local);
        Map<String,Found> found = new LinkedHashMap<>();
        try (MulticastSocket socket = new MulticastSocket(null)) {
            lan.route.bind(socket);
            socket.bind(new InetSocketAddress(lan.local, 0));
            socket.setBroadcast(true);
            boolean multicast = false;
            try {
                NetworkInterface nic = NetworkInterface.getByInetAddress(lan.local);
                if (nic != null) {
                    socket.setNetworkInterface(nic);
                    socket.setTimeToLive(1);
                    multicast = true;
                }
            } catch (IOException | RuntimeException ignored) {}
            byte[] buf = new byte[MAX_PACKET + 1];
            for (int pass = 0; pass < 2 && !Thread.currentThread().isInterrupted(); pass++) {
                boolean sent = false;
                if (multicast) try {
                    socket.send(new DatagramPacket(query, query.length, group(), PORT));
                    sent = true;
                } catch (IOException ignored) {}
                try { socket.send(new DatagramPacket(query, query.length, lan.broadcast(), PORT)); }
                catch (IOException failure) {
                    if (!sent) throw new IOException("휴대폰 검색이 차단됐어요. Wi-Fi와 권한을 확인하세요.", failure);
                }
                long started = System.nanoTime();
                while (!Thread.currentThread().isInterrupted() && found.size() < 64) {
                    long left = 680 * MS - (System.nanoTime() - started);
                    if (left <= 0) break;
                    socket.setSoTimeout((int)(left / MS) + 1);
                    DatagramPacket incoming = new DatagramPacket(buf, buf.length);
                    try { socket.receive(incoming); }
                    catch (SocketTimeoutException done) { break; }
                    Found item = probe.parse(lan, incoming);
                    if (item == null) continue;
                    if (probe.token != null) return Collections.singletonList(item);
                    found.putIfAbsent(item.ip, item);
                }
            }
        }
        return new ArrayList<>(found.values());
    }

    boolean listening() { return !input.isClosed() && !output.isClosed(); }
    @Override public void close() { input.close(); output.close(); }
}
