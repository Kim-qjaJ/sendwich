package app.sendwich;

import java.util.*;

final class Json {
    private Json() {}

    static String text(String value) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 32 || c == '<' || c == '>' || Character.isSurrogate(c))
                b.append(String.format("\\u%04x", (int)c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    static String addresses() {
        StringJoiner j = new StringJoiner(",", "[", "]");
        for (String addr : ShareServer.addresses()) j.add(text(addr));
        return j.toString();
    }

    static String listing(Peer peer, String path, Listing listing, String duplex, String warning) {
        StringJoiner j = new StringJoiner(",", "[", "]");
        for (Entry entry : listing.entries)
            j.add("{\"name\":" + text(entry.name) + ",\"dir\":" + entry.dir
                + ",\"size\":" + entry.size + ",\"modified\":" + entry.modified + "}");
        return "{\"device\":" + text(listing.device) + ",\"readOnly\":" + listing.readOnly
            + ",\"duplex\":" + text(duplex) + ",\"peerId\":" + text(peer.id) + ",\"warning\":" + text(warning)
            + ",\"virtualRoot\":" + listing.virtualRoot
            + ",\"address\":" + text(peer.address) + ",\"path\":" + text(path)
            + ",\"entries\":" + j + "}";
    }
}
