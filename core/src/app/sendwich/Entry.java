package app.sendwich;

/** Metadata for one direct child. A size of -1 means the provider cannot tell. */
public final class Entry {
    /** Reserved directory size for a drive shown at the virtual storage root. */
    public static final long VOLUME = -2L;
    public final String name;
    public final boolean dir;
    public final long size;
    public final long modified;

    public Entry(String name, boolean dir, long size, long modified) {
        this.name = name;
        this.dir = dir;
        this.size = size;
        this.modified = modified;
    }
}
