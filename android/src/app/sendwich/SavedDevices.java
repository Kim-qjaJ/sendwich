package app.sendwich;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Private preferences contain a name, canonical endpoint and login mode only. */
final class SavedDevices {
    private static final String BOOKMARKS = "devices.v1";
    private static final String IMPORTED = "devices.imported.v1";

    static DeviceBook load(Context app, SharedPreferences prefs) {
        DeviceBook book = new DeviceBook();
        try {
            read(book, prefs.getString(BOOKMARKS, "[]"), false);
        } catch (JSONException ignored) { /* Discard malformed local data. */ }
        if (!prefs.getBoolean(IMPORTED, false)) {
            // Optional personal installer. Only validated numeric Tailscale addresses
            // are imported, once. Import never initiates a connection or a share.
            try (InputStream in = app.getAssets().open("devices.json")) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[2048];
                for (int n; (n = in.read(buf)) != -1;) {
                    if (out.size() + n > 32768) throw new IOException("Device list too large");
                    out.write(buf, 0, n);
                }
                read(book, new String(out.toByteArray(), StandardCharsets.UTF_8), true);
                write(book, prefs.edit().putBoolean(IMPORTED, true));
            } catch (IOException | JSONException ignored) { /* Public APK has no presets. */ }
        }
        return book;
    }

    private static void read(DeviceBook book, String json, boolean imported) throws JSONException {
        if (json.startsWith("\ufeff")) json = json.substring(1);
        JSONArray items = new JSONArray(json);
        for (int i = 0; i < items.length(); i++) {
            JSONObject obj = items.optJSONObject(i);
            if (obj == null) continue;
            String address = obj.optString("address", "");
            book.add(address, obj.optString("name", address), !imported && obj.optBoolean("keyed", true), imported);
        }
    }

    static void write(DeviceBook book, SharedPreferences.Editor editor) {
        JSONArray items = new JSONArray();
        for (DeviceBook.Device device : book.saved()) {
            try {
                items.put(new JSONObject().put("address", device.address)
                        .put("name", device.name).put("keyed", device.keyed));
            } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
        }
        editor.putString(BOOKMARKS, items.toString()).apply();
    }
}
