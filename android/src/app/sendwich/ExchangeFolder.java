package app.sendwich;

import android.content.Context;
import android.os.Environment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Expose only the exchange folder, without the virtual volume level of the all-storage view. */
final class ExchangeFolder implements Store {
    private final VolumeStore volume;

    ExchangeFolder(Context context) throws IOException {
        Context app = context.getApplicationContext();
        if (!SharedVolumes.allowed(app, true)) throw new IOException("공유할 폴더를 선택하세요.");
        Path root = Environment.getExternalStorageDirectory().toPath().toRealPath();
        Path downloads = directory(root.resolve(Environment.DIRECTORY_DOWNLOADS));
        Path exchange = directory(downloads.resolve("Sendwich"));
        volume = new VolumeStore(Collections.singletonMap("Sendwich", exchange), write -> {
            if (!SharedVolumes.allowed(app, write)) throw new IOException("저장소 권한을 확인하세요.");
        });
    }

    private static Path directory(Path path) throws IOException {
        if (Files.notExists(path, NOFOLLOW_LINKS)) Files.createDirectory(path);
        if (!Files.isDirectory(path, NOFOLLOW_LINKS) || !path.equals(path.toRealPath()))
            throw new IOException("다운로드의 Sendwich 폴더를 확인하세요.");
        return path;
    }

    @Override public List<Entry> list(String path) throws IOException {
        return volume.list(path.isEmpty() ? "Sendwich" : "Sendwich/" + path);
    }

    @Override public long size(String path) throws IOException { return volume.size("Sendwich/" + path); }
    @Override public InputStream open(String path) throws IOException { return volume.open("Sendwich/" + path); }
    @Override public void mkdir(String path) throws IOException { volume.mkdir("Sendwich/" + path); }
    @Override public void checkUpload(String path) throws IOException { volume.checkUpload("Sendwich/" + path); }
    @Override public void save(String path, InputStream data, long size) throws IOException {
        volume.save("Sendwich/" + path, data, size);
    }
}
