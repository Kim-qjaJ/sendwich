# Verify release archives, assemble source with an allowlist, and write checksums.
$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot '..')
try {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $jarHash = (Get-FileHash -LiteralPath 'dist/Sendwich-0.5.0/app/Sendwich.jar').Hash
    $expected = @{
        'Sendwich-Windows-x64.zip' = 'Sendwich/app/Sendwich.jar'
        'Sendwich-macOS-AppleSilicon.zip' = 'Sendwich/Sendwich.app/Contents/Resources/Sendwich.jar'
        'Sendwich-macOS-Intel.zip' = 'Sendwich/Sendwich.app/Contents/Resources/Sendwich.jar'
        'Sendwich-macOS-Combined.zip' = 'Sendwich/Sendwich.app/Contents/Resources/Sendwich.jar'
    }
    foreach ($filename in $expected.Keys) {
        $zip = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath ("dist/" + $filename)).Path)
        try {
            $s = $zip.GetEntry($expected[$filename]).Open()
            try {
                if ((Get-FileHash -Algorithm SHA256 -InputStream $s).Hash -ne $jarHash) {
                    throw "JAR differs in $filename"
                }
            } finally { $s.Dispose() }
            foreach ($entry in $zip.Entries) {
                if (!$entry.Name) { continue }
                $s = $entry.Open()
                try { $s.CopyTo([IO.Stream]::Null) } finally { $s.Dispose() }
            }
            Write-Output "PASS $filename ($($zip.Entries.Count) entries)"
        } finally { $zip.Dispose() }
    }
    if ((Get-FileHash -LiteralPath 'dist/Sendwich-Android.apk').Hash -ne (Get-FileHash -LiteralPath 'android/Sendwich.apk').Hash) {
        throw 'Android package mismatch'
    }
    jar --create --no-manifest --file dist/Sendwich-source.zip README.md .gitignore .gitattributes build.ps1 core/src desktop/src desktop/web packaging tests android/src android/res android/AndroidManifest.xml android/build.ps1 android/.gitignore android/tests android/test-storage.ps1
    if ($LASTEXITCODE -ne 0) { throw 'Could not build source archive' }
    $files = jar --list --file dist/Sendwich-source.zip
    if ($files -match '\.(p12|keystore|jks|apk)$|\.local/|build/') { throw 'Unexpected file in source archive' }
    Write-Output "PASS source archive, $($files.Count) entries"
    Get-ChildItem dist -File | Where-Object { $_.Extension -in @('.zip','.apk') } | Sort-Object Name | ForEach-Object {
        (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant() + '  ' + $_.Name
    } | Set-Content -LiteralPath 'dist/SHA256SUMS.txt' -Encoding ascii
    Get-Content -LiteralPath 'dist/SHA256SUMS.txt'
} finally { Pop-Location }
