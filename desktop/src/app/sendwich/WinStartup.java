package app.sendwich;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Current user's Windows logon setting, only for the packaged desktop launcher. */
final class WinStartup {
    private record Registration(boolean enabled, String device) {}
    private static final Registration OFF = new Registration(false, "");
    private static final String DEVICE_ID = "[A-Za-z0-9_-]{1,64}";
    private static final Path launcher = findLauncher();
    private static Registration registered;
    private static Consumer<Boolean> listener;

    private static Path findLauncher() {
        if (!System.getProperty("os.name").startsWith("Windows")) return null;
        Path exe = ProcessHandle.current().info().command().map(Path::of).orElse(null);
        if (exe == null || !exe.isAbsolute() || !exe.getFileName().toString().equalsIgnoreCase("Sendwich.exe")
                || !Files.isRegularFile(exe.resolveSibling("app").resolve("Sendwich.jar"))) return null;
        return exe;
    }

    static boolean supported() { return launcher != null; }
    static boolean validDevice(String id) { return id != null && id.matches(DEVICE_ID); }

    // The control page polls status frequently. Read the registry once per launch, then
    // keep the tray and control page in sync on each successful settings change.
    private static Registration current() {
        if (!supported()) return OFF;
        if (registered == null) {
            try { registered = registry("read", ""); }
            catch (IOException ignored) { return OFF; }
        }
        return registered;
    }

    static synchronized boolean enabled() { return current().enabled(); }
    static synchronized String device() { return current().device(); }

    static synchronized void onChange(Consumer<Boolean> action) {
        listener = action;
        action.accept(enabled());
    }

    static synchronized void setEnabled(boolean enable) throws IOException {
        setEnabled(enable, "");
    }

    static synchronized void setEnabled(boolean enable, String deviceId) throws IOException {
        if (!supported()) throw new IOException("Windows용 Sendwich.exe에서 설정하세요.");
        if (deviceId == null || (!deviceId.isEmpty() && !Startup.validSelection(deviceId)))
            throw new IOException("자동 공유할 Tailscale 기기를 다시 선택하세요.");
        String target = enable ? deviceId : "";
        registered = null;
        registered = registry(enable ? "enable" : "disable", target);
        if (listener != null) listener.accept(registered.enabled());
        if (enable != registered.enabled() || !target.equals(registered.device()))
            throw new IOException("자동 실행 설정을 적용할 수 없습니다.");
    }

    // Pass the Unicode command line strictly as data, including spaces and quotes.
    // No part of the installation path becomes PowerShell source.
    private static final String SCRIPT = """
        $ErrorActionPreference = 'Stop'
        $path = 'Software\\Microsoft\\Windows\\CurrentVersion\\Run'
        $root = [Microsoft.Win32.Registry]::CurrentUser
        $action = $env:SENDWICH_ACTION
        $target = $env:SENDWICH_COMMAND
        $pattern = '\\A\\x22(?<exe>[^\\x22\\r\\n]*\\\\(?i:Sendwich\\.exe))\\x22 --background(?: --share-drives (?<id>%s))?\\z'
        if ($action -eq 'enable') { $key = $root.CreateSubKey($path) }
        else { $key = $root.OpenSubKey($path, ($action -eq 'disable')) }
        if ($null -eq $key) { exit 10 }
        $old = $key.GetValue('Sendwich', $null, 'DoNotExpandEnvironmentNames')
        if ($null -ne $old) {
            $entry = [regex]::Match([string]$old, $pattern)
            $exe = $entry.Groups['exe'].Value
            if (!($old -is [string]) -or !$entry.Success -or ![IO.Path]::IsPathRooted($exe)) {
                if ($action -eq 'enable') { exit 11 }
                exit 10
            }
            if ($action -ne 'enable' -and !$exe.Equals($env:SENDWICH_EXE, [StringComparison]::OrdinalIgnoreCase)) {
                exit 10
            }
        }
        if ($action -eq 'read') {
            if ($null -eq $old) { exit 10 }
        } elseif ($action -eq 'enable') {
            $key.SetValue('Sendwich', $target, 'String')
            $saved = $key.GetValue('Sendwich', $null, 'DoNotExpandEnvironmentNames')
            if (![string]::Equals($saved, $target, [StringComparison]::Ordinal)) { exit 12 }
            $entry = [regex]::Match($saved, $pattern)
            if (!$entry.Success) { exit 12 }
        } elseif ($action -eq 'disable') {
            if ($null -eq $old) { exit 10 }
            $key.DeleteValue('Sendwich', $false)
            if ($null -ne $key.GetValue('Sendwich')) { exit 12 }
            exit 10
        } else { exit 12 }
        $id = $entry.Groups['id'].Value
        if ($id.Length -gt 0) {
            [Console]::Out.Write($id)
            exit 20
        }
        exit 0
        """.formatted(DEVICE_ID + "(?:," + DEVICE_ID + ")?");

    private static Registration registry(String action, String deviceId) throws IOException {
        String command = "\"" + launcher + "\" --background" +
            (deviceId.isEmpty() ? "" : " --share-drives " + deviceId);
        if (action.equals("enable") && command.length() > 260)
            throw new IOException("자동 실행 경로가 너무 깁니다. 앱을 더 짧은 경로에 옮겨 주세요.");
        Path powershell = Path.of(System.getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        ProcessBuilder builder = new ProcessBuilder(powershell.toString(),
            "-NoLogo", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", SCRIPT);
        builder.environment().put("SENDWICH_COMMAND", command);
        builder.environment().put("SENDWICH_EXE", launcher.toString());
        builder.environment().put("SENDWICH_ACTION", action);
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw new IOException("Windows 자동 실행 설정 시간이 초과되었습니다.");
            return switch (process.exitValue()) {
                case 0 -> new Registration(true, "");
                case 10 -> OFF;
                case 11 -> throw new IOException("다른 프로그램이 Sendwich 시작 항목을 사용하고 있습니다.");
                case 20 -> {
                    String id = new String(process.getInputStream().readNBytes(130), StandardCharsets.US_ASCII);
                    if (!Startup.validSelection(id)) throw new IOException("자동 공유 기기 설정을 확인할 수 없습니다.");
                    yield new Registration(true, id);
                }
                default -> throw new IOException("Windows 자동 실행 설정에 접근할 수 없습니다.");
            };
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("자동 실행 설정이 취소되었습니다.", e);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
