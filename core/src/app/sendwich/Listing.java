package app.sendwich;

import java.util.Collections;
import java.util.List;

public final class Listing {
    public final String device;
    public final boolean readOnly;
    public final boolean virtualRoot;
    public final List<Entry> entries;

    Listing(String device, boolean readOnly, List<Entry> entries) {
        this.device = device;
        this.readOnly = readOnly;
        boolean drives = !entries.isEmpty();
        for (Entry e : entries) {
            if (!e.dir || e.size != Entry.VOLUME) { drives = false; break; }
        }
        virtualRoot = drives;
        this.entries = Collections.unmodifiableList(entries);
    }
}
