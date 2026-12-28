package app.sendwich;

import java.io.IOException;
import java.util.function.Consumer;

final class Startup {
    private Startup() {}
    static final boolean MAC = System.getProperty("os.name").startsWith("Mac");
    // Automatic drive sharing uses an explicit allowlist, never all account devices.
    static boolean validSelection(String ids) {
        if (ids == null) return false;
        String[] parts = ids.split(",", -1);
        return (parts.length == 1 || (parts.length == 2 && !parts[0].equals(parts[1])))
            && java.util.Arrays.stream(parts).allMatch(WinStartup::validDevice);
    }
    static boolean selected(String ids, String id) {
        return validSelection(ids) && java.util.Arrays.asList(ids.split(",")).contains(id);
    }
    static String platform() { return MAC ? "macOS" : "Windows"; }
    static boolean supported() { return MAC ? MacStartup.supported() : WinStartup.supported(); }
    static boolean enabled() { return MAC ? MacStartup.enabled() : WinStartup.enabled(); }
    static String device() { return MAC ? MacStartup.device() : WinStartup.device(); }
    static void onChange(Consumer<Boolean> action) {
        if (MAC) MacStartup.onChange(action);
        else WinStartup.onChange(action);
    }
    static void setEnabled(boolean enabled, String device) throws IOException {
        if (MAC) MacStartup.setEnabled(enabled, device);
        else WinStartup.setEnabled(enabled, device);
    }
}
