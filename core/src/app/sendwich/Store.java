package app.sendwich;

import java.io.*;
import java.util.List;

/** Implementations confine access to one tree and never replace existing data. */
public interface Store {
    List<Entry> list(String path) throws IOException;
    long size(String path) throws IOException;
    InputStream open(String path) throws IOException;
    void mkdir(String path) throws IOException;
    default void checkUpload(String path) throws IOException {}
    /** Read through EOF before committing. On exception, discard the partial file. */
    void save(String path, InputStream data, long size) throws IOException;
}
