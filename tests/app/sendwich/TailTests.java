package app.sendwich;

import java.io.*;
import java.net.*;
import java.util.*;
import static app.sendwich.Integration.*;

final class TailTests {
    private static final String USER = "9007199254740993";
    private static final String OTHER = "9007199254740992";
    private static final String LOCAL = "100.64.0.15";
    private static final String REMOTE = "100.127.11.45";
    private static final String STATUS = """
        {"BackendState":"Running","Self":{"ID":"local","UserID":9007199254740993,
        "TailscaleIPs":["100.64.0.15","fd7a::1"]},"Peer":{
        "k":{"ID":"remote","UserID":9007199254740993,"PublicKey":"nodekey:1","InNetworkMap":true,
        "HostName":"<테스트> \\"Phone\\"","Online":true,"TailscaleIPs":["100.127.11.45"]},
        "q":{"ID":"other","UserID":9007199254740992,"PublicKey":"nodekey:2","InNetworkMap":true,
        "HostName":"unrelated","Online":true,"TailscaleIPs":["100.87.0.1"]}}}
        """;
    private static final String WHO = """
        {"Node":{"User":9007199254740993,"StableID":"remote","Key":"nodekey:1",
        "Addresses":["100.127.11.45/32"]},"UserProfile":{"ID":9007199254740993}}
        """;

    private static boolean handshake(ShareServer server, String local, String remote) throws IOException {
        ByteArrayOutputStream hello = new ByteArrayOutputStream(), reply = new ByteArrayOutputStream();
        new DataOutputStream(hello).writeInt(Wire.TAIL_MAGIC);
        boolean accepted = server.authenticate(new DataInputStream(new ByteArrayInputStream(hello.toByteArray())),
            new DataOutputStream(reply), InetAddress.getByName(local), InetAddress.getByName(remote));
        try {
            Wire.check(new DataInputStream(new ByteArrayInputStream(reply.toByteArray())));
            if (!accepted) throw new AssertionError("inconsistent accept");
        } catch (IOException denied) {
            if (accepted) throw new AssertionError("inconsistent deny");
        }
        return accepted;
    }

    static void run() throws Exception {
        for (String ip : List.of("100.64.0.1", "100.127.255.254", LOCAL, REMOTE))
            check(TailAccess.isTail(ip) && TailAccess.isTail(InetAddress.getByName(ip)), "candidate " + ip);
        for (String ip : List.of("100.100.100.100", "100.63.255.255", "100.128.0.0", "192.168.0.4",
                "100.100.000.4", "100.80.0.256", "100.64.0", "100.64.0.1.example", "::1"))
            check(!TailAccess.isTail(ip), "exclude " + ip);
        var state = DesktopTailAccess.parse(JsonReader.read(STATUS));
        state.confirm(LOCAL, REMOTE, JsonReader.read(WHO));
        check(LOCAL.equals(state.ip()) && state.devices().size() == 1 && !state.peersJson().contains("<")
                && !state.peersJson().contains("unrelated") && !state.peersJson().contains("nodekey"),
            "device picker filters foreign devices and escapes names");
        rejects("missing CLI status", () -> DesktopTailAccess.parse(JsonReader.read("{}")));
        rejects("Tailscale off", () -> DesktopTailAccess.parse(JsonReader.read(STATUS.replace("Running", "Stopped"))));
        rejects("malformed JSON", () -> JsonReader.read(STATUS + "[]"));
        rejects("duplicate identity", () -> JsonReader.read("{\"ID\":null,\"ID\":5}"));
        rejects("malformed field", () -> JsonReader.read("{\"x\":\"\\q\"}"));
        rejects("foreign peer", () -> state.require("100.87.0.1"));
        rejects("wrong adapter", () -> state.confirm("100.64.0.16", REMOTE, JsonReader.read(WHO)));
        for (String bad : List.of(WHO.replace(USER, OTHER), WHO.replace("nodekey:1", "nodekey:2"),
                WHO.replace("remote", "new"), WHO.replace("/32", "/24"),
                WHO.replace("\"Node\":{", "\"Node\":{\"Tags\":[\"tag:test\"],"),
                WHO.replace("\"Node\":{", "\"Node\":{\"KeyExpiry\":\"2001-01-01T00:00:00Z\","),
                WHO.replace("\"Node\":{", "\"Node\":{\"MachineAuthorized\":false,"),
                WHO.replace("UserProfile", "missing")))
            rejects("nonmatching whois identity", () -> state.confirm(LOCAL, REMOTE, JsonReader.read(bad)));
        for (String invalid : List.of("\"Expired\":true", "\"Tags\":[\"tag:router\"]", "\"ShareeNode\":true",
                "\"KeyExpiry\":\"invalid\"","\"KeyExpiry\":\"2020-01-01T00:00:00Z\"")) {
            var rejected = DesktopTailAccess.parse(JsonReader.read(STATUS.replace("\"ID\":\"remote\"", invalid + ",\"ID\":\"remote\"")));
            rejects("ineligible device " + invalid, () -> rejected.require(REMOTE));
        }
        TailAccess policy = (local, remote, incoming) -> {
            if (!incoming) throw new AssertionError("wrong direction");
            state.confirm(local.getHostAddress(), remote.getHostAddress(), JsonReader.read(WHO));
        };
        Peer keyless = new Peer("sendwich://" + REMOTE + ":47821", "", policy);
        check(keyless.isKeyless() && keyless.key.isEmpty(), "Tailscale link contains no secret");
        rejects("no policy client", () -> new Peer(REMOTE, ""));
        rejects("LAN address without key", () -> new Peer("192.168.22.3", "", policy).list(""));
        String key = Wire.encode(new byte[32]);
        check(!new Peer("sendwich://" + REMOTE + "#" + key, "", policy).isKeyless(), "legacy keyed link");
        try (ShareServer server = new ShareServer(null, null, "test", true, key)) {
            check(!handshake(server, LOCAL, REMOTE), "no policy server denies keyless");
            server.setTailAccess(policy);
            check(handshake(server, LOCAL, REMOTE), "keyless approval before file commands");
            check(!handshake(server, LOCAL, "100.70.5.2"), "CGNAT address alone denied");
            server.setTailAccess((l, r, incoming) -> { throw new AssertionError("bad endpoint reached policy"); });
            check(!handshake(server, "127.0.0.1", REMOTE) && !handshake(server, LOCAL, "192.168.0.2")
                && !handshake(server, LOCAL, LOCAL), "LAN, loopback and self denied before authorization");
            server.setTailAccess((l, r, incoming) -> { throw new IOException("rejected"); });
            check(!handshake(server, LOCAL, REMOTE), "recheck approval on each request");
        }
    }
}
