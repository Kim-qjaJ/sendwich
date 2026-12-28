package app.sendwich;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import java.io.IOException;
import java.util.Arrays;

/** Only an explicit in-app choice enables future starts. No direct-boot storage access. */
public final class ShareStartup extends BroadcastReceiver {
    private static final String RECORD = "automatic.readOnly.v1";

    @Override public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            ShareService.resumeAutomatic(context);
            PhoneShareService.resume(context);
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("sendwich", Context.MODE_PRIVATE);
    }

    static AutoSharePolicy read(Context context) {
        try {
            String raw = prefs(context).getString(RECORD, "");
            if (raw == null || raw.isEmpty() || raw.length() > 47) return null;
            String[] ips = raw.split(",", -1);
            if (ips.length < 2 || ips.length > 3) return null;
            return new AutoSharePolicy(ips[0], Arrays.asList(ips).subList(1, ips.length));
        } catch (IOException | RuntimeException unavailable) { return null; }
    }

    static boolean save(Context context, AutoSharePolicy policy) {
        SharedPreferences.Editor editor = prefs(context).edit();
        if (policy == null) editor.remove(RECORD);
        else editor.putString(RECORD, policy.local + "," + String.join(",", policy.remotes));
        return editor.commit();
    }
}
