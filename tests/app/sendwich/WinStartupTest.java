package app.sendwich;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Exercises the actual Windows command parsing with an in-memory Run key. */
public final class WinStartupTest {
    private static final String EXE = "C:\\센드위치 & $test\\앱 0.4.1\\Sendwich.exe";
    private static final String APP = "\"" + EXE + "\" --background";
    private static final String ID = "n7_Test-A12";
    private static final String DRIVES = APP + " --share-drives " + ID;
    private static final String MOCK = """
        class TestRunKey {
            [object] $Value
            [object] CreateSubKey([string] $name) { return $this }
            [object] OpenSubKey([string] $name, [bool] $write) { return $this }
            [object] GetValue([string] $name) { return $this.Value }
            [object] GetValue([string] $name, $fallback, $opts) { return $this.Value }
            [void] SetValue([string] $name, $target, $type) {
                if ($name -ne 'Sendwich' -or $type -ne 'String' -or $env:EXPECTED -ne 'write') { throw 'Unexpected write' }
                $this.Value = $target
            }
            [void] DeleteValue([string] $name, [bool] $missing) {
                if ($name -ne 'Sendwich' -or $env:EXPECTED -ne 'delete') { throw 'Unexpected delete' }
                $this.Value = $null
            }
        }
        $root = [TestRunKey]::new()
        $root.Value = $env:FIXTURE
        """;

    private static void check(String script, String action, String old, String target,
                              String expected, int code) throws Exception {
        Path powershell = Path.of(System.getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        ProcessBuilder builder = new ProcessBuilder(powershell.toString(), "-NoLogo", "-NoProfile",
                "-NonInteractive", "-WindowStyle", "Hidden", "-Command", script);
        builder.environment().put("SENDWICH_COMMAND", target);
        builder.environment().put("SENDWICH_EXE", EXE);
        builder.environment().put("SENDWICH_ACTION", action);
        builder.environment().put("EXPECTED", expected);
        builder.environment().put("FIXTURE", old);
        Process child = builder.redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            if (!child.waitFor(10, TimeUnit.SECONDS) || child.exitValue() != code)
                throw new AssertionError("Unexpected startup result for " + action + " " + old);
            String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            if (!output.equals(code == 20 ? target.substring(target.lastIndexOf(' ') + 1) : ""))
                throw new AssertionError("Unexpected device " + output);
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    public static void run() throws Exception {
        if (!WinStartup.validDevice(ID) || WinStartup.validDevice(null)) throw new AssertionError("Device check");
        for (String id : List.of("", "x".repeat(65), "x\n", "A B", "한글", "A\"B", "X|Y", "X;Y", "X&Y"))
            if (WinStartup.validDevice(id)) throw new AssertionError("Bad device accepted");
        if (!System.getProperty("os.name").startsWith("Windows")) return;
        Field field = WinStartup.class.getDeclaredField("SCRIPT");
        field.setAccessible(true);
        String source = (String) field.get(null);
        String script = source.replace("$root = [Microsoft.Win32.Registry]::CurrentUser", MOCK);
        if (script.equals(source) || script.contains("Registry") || script.contains("HKCU"))
            throw new AssertionError("Startup mock must be isolated");
        String previous = "\"C:\\Old version\\Sendwich.exe\" --background";
        String unrelated = APP + " --share-drives " + ID + " --unexpected";
        check(script, "read", APP, APP, "", 0);
        check(script, "read", DRIVES, DRIVES, "", 20);
        check(script, "enable", DRIVES, DRIVES + ",n2", "write", 20);
        check(script, "read", DRIVES + ",n2", DRIVES + ",n2", "", 20);
        check(script, "read", DRIVES + ",n2,n3", APP, "", 10);
        check(script, "read", previous, APP, "", 10);
        check(script, "enable", previous, DRIVES, "write", 20);
        check(script, "enable", DRIVES, APP, "write", 0);
        check(script, "disable", DRIVES, APP, "delete", 10);
        check(script, "disable", APP, APP, "delete", 10);
        check(script, "disable", previous, APP, "", 10);
        check(script, "enable", unrelated, DRIVES, "", 11);
        check(script, "disable", unrelated, APP, "", 10);
        System.out.println("PASS login app, per-device sharing, upgrade and unrelated startup entry protection");
    }

    public static void main(String[] args) throws Exception { run(); }
}
