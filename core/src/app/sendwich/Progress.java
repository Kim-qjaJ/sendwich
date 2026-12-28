package app.sendwich;

import java.io.IOException;

public interface Progress {
    void update(long done, long total) throws IOException;
}
