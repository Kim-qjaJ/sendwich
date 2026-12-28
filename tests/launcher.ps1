# Launch and stop only our own packaged app. No folder is shared.
$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot '..')
try {
    $path = (Resolve-Path -LiteralPath './dist/Sendwich-0.5.0/Sendwich.exe').Path
    $log = Join-Path (Resolve-Path -LiteralPath './build').Path ("launcher-" + [guid]::NewGuid() + ".out")
    $child = Start-Process -FilePath $path -ArgumentList '--no-browser' -WindowStyle Hidden -PassThru -RedirectStandardOutput $log -RedirectStandardError "$log.err"
    try {
        $address = $null
        for ($i = 0; $i -lt 50; $i++) {
            Start-Sleep -Milliseconds 150
            $address = Get-Content -LiteralPath $log -First 1
            if ($address -or $child.HasExited) { break }
        }
        if (!$address -or $address -notmatch '^(http://127\.0\.0\.1:[0-9]+/)#([a-zA-Z0-9_-]+)$') {
            throw "Application did not print its loopback URL (GUI launchers may have no stdout)."
        }
        $url = $Matches[1]
        $head = @{'X-Sendwich'=$Matches[2]}
        $status = Invoke-RestMethod -Uri ($url+'api/status') -Headers $head -TimeoutSec 15
        if (!$status.startupSupported -or $null -eq $status.startupEnabled) { throw "Missing startup switch" }
        Write-Output "PASS packaged startup switch available, enabled=$($status.startupEnabled), Tailscale available=$([bool]$status.tailIp)"
        if ($status.sharing -or $status.connected -or $status.folder -or $status.allDrives -ne $false) { throw "Unexpected launch state" }
        Write-Output "PASS Windows EXE launched with sharing off, no folder or connection"
        Invoke-RestMethod -Method Post -Uri ($url+'api/quit') -Headers $head -TimeoutSec 5 | Out-Null
        if (!$child.WaitForExit(5000) -or $child.ExitCode -ne 0) { throw "Quit failed" }
        Write-Output "PASS clean shutdown"
    } finally {
        if (!$child.HasExited) { $child.Kill() }
        if (Test-Path -LiteralPath $log) { Clear-Content -LiteralPath $log }
    }
} finally { Pop-Location }
