package app.sendwich;

/** Optional smoke test. Only enumerate the virtual volume labels, never files or network shares. */
public final class DriveDiscovery {
    public static void main(String[] args) throws Exception {
        var entries = DriveStore.local().list("");
        if (entries.isEmpty() || !new Listing("test", true, entries).virtualRoot)
            throw new AssertionError("Expected a list of storage volumes");
        System.out.println("PASS local volume discovery (" + entries.size() + " drives)");
    }
}
