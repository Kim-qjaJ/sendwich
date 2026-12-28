package app.sendwich;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Snapshot only the current profile's mounted shared storage when the user starts sharing. */
final class SharedVolumes {
    private SharedVolumes() {}

    static boolean allowed(Context context, boolean write) {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED && (!write ||
                context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        == PackageManager.PERMISSION_GRANTED);
    }

    static Store open(Context context, boolean readOnly) throws IOException {
        if (!allowed(context, !readOnly)) throw new IOException("전체 저장소 접근을 먼저 허용하세요.");
        Map<String, Path> volumes = new LinkedHashMap<>();
        if (Build.VERSION.SDK_INT >= 30) {
            for (StorageVolume vol : context.getSystemService(StorageManager.class).getStorageVolumes()) {
                String state = vol.getState();
                if (!Environment.MEDIA_MOUNTED.equals(state)
                        && !Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)) continue;
                add(volumes, vol.getDirectory(), vol.isPrimary() ? "내부 저장소" : vol.getDescription(context));
            }
        } else {
            add(volumes, Environment.getExternalStorageDirectory(), "내부 저장소");
            // StorageVolume.getDirectory() was added in API 30. Only accept the exact package suffix.
            for (File folder : context.getExternalFilesDirs(null)) {
                if (folder == null) continue;
                Path p = folder.toPath();
                if (!p.endsWith("Android/data/" + context.getPackageName() + "/files")) continue;
                add(volumes, p.getParent().getParent().getParent().getParent().toFile(), "외장 저장소");
            }
        }
        if (volumes.isEmpty()) throw new IOException("접근 가능한 저장소가 없어요. 권한과 저장소 상태를 확인하세요.");
        return new VolumeStore(volumes, write -> {
            if (!allowed(context, write)) throw new IOException("전체 저장소 접근 권한을 확인하세요.");
            if (write && readOnly) throw new IOException("읽기 전용으로 공유 중입니다.");
        });
    }

    private static void add(Map<String, Path> volumes, File directory, String label) {
        if (directory == null) return;
        try {
            Path root = directory.toPath().toRealPath();
            if (root.getParent() == null || !Files.isDirectory(root) || !Files.isReadable(root)
                    || volumes.containsValue(root)) return;
            if (!Wire.name(label) || label.length() > 64) label = "외장 저장소";
            String name = label;
            int counter = 2;
            while (volumes.containsKey(name)) name = label + " (" + counter++ + ")";
            volumes.put(name, root);
        } catch (IOException | SecurityException ignored) {
            // Removable media can disappear or be unavailable to this profile.
        }
    }
}
