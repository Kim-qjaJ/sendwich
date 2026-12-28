# Run from PowerShell with JDK 21. No external dependencies for Windows.
[CmdletBinding()]
param([switch]$Windows, [switch]$Mac, [switch]$Android, [switch]$Test)
$ErrorActionPreference = "Stop"
function Invoke-SendwichTool {
    $program = $args[0]
    $arguments = @($args | Select-Object -Skip 1)
    & $program @arguments
    if ($LASTEXITCODE -ne 0) { throw "$program failed ($LASTEXITCODE)" }
}
Push-Location $PSScriptRoot
try {
    $work = "build/desktop-" + [Guid]::NewGuid().ToString('N')
    New-Item -ItemType Directory -Path "$work/classes","$work/input",dist -Force | Out-Null
    Invoke-SendwichTool java "-Djava.awt.headless=true" packaging/Icon.java
    $src = Get-ChildItem core/src,desktop/src -Filter *.java -File -Recurse
    $sources = $src.FullName
    Invoke-SendwichTool javac --release 17 -encoding UTF-8 -d "$work/classes" @sources
    Invoke-SendwichTool jar --create --file build/Sendwich.jar --main-class app.sendwich.DesktopApp -C "$work/classes" . -C desktop web -C build icon-64.png
    Copy-Item -LiteralPath build/Sendwich.jar -Destination "$work/input/Sendwich.jar"
    if ($Test) {
        $ts = (Get-ChildItem tests -Filter *.java -Recurse).FullName
        Invoke-SendwichTool javac --release 17 -encoding UTF-8 -cp build/Sendwich.jar -d "$work/tests" @ts
        Invoke-SendwichTool java "-Dstdout.encoding=UTF-8" "-Djava.awt.headless=true" -cp "build/Sendwich.jar;$work/tests" app.sendwich.Integration
        Invoke-SendwichTool java "-Dstdout.encoding=UTF-8" "-Djava.awt.headless=true" -cp "build/Sendwich.jar;$work/tests" app.sendwich.PhoneLinkTest virtual
    }
    if ($Windows) {
        $modules = 'java.base,java.desktop,java.net.http,jdk.crypto.ec,jdk.httpserver,jdk.charsets,jdk.localedata'
        Invoke-SendwichTool jlink --add-modules $modules --include-locales 'en,ko' --strip-debug --no-header-files --no-man-pages --compress=zip-6 --output "$work/runtime"
        if (!(Test-Path -LiteralPath "$work/runtime/bin/keytool.exe")) { throw "Missing keytool" }
        Invoke-SendwichTool jpackage --name Sendwich --app-version 0.5.0 --type app-image --dest "$work/app" --input "$work/input" --main-jar Sendwich.jar --main-class app.sendwich.DesktopApp --runtime-image "$work/runtime" --icon build/Sendwich.ico --java-options "-Dfile.encoding=UTF-8"
        if ($Test) {
            Invoke-SendwichTool "$work/app/Sendwich/runtime/bin/java.exe" "-Dstdout.encoding=UTF-8" "-Djava.awt.headless=true" -cp "$work/app/Sendwich/app/Sendwich.jar;$work/tests" app.sendwich.Integration
        }
        Copy-Item -LiteralPath packaging/windows/README.ko.txt -Destination "$work/app/Sendwich"
        Invoke-SendwichTool jar --create --no-manifest --file dist/Sendwich-Windows-x64.zip -C "$work/app" Sendwich
        # Keep the previous release available during a running session.
        New-Item -ItemType Directory -Path 'dist/Sendwich-0.5.0' -Force | Out-Null
        Get-ChildItem -LiteralPath "$work/app/Sendwich" | Copy-Item -Destination 'dist/Sendwich-0.5.0' -Recurse -Force
    }
    if ($Mac) { Invoke-SendwichTool java packaging/mac/BuildMac.java }
    if ($Android) {
        & ./android/build.ps1
        Copy-Item -LiteralPath android/Sendwich.apk -Destination dist/Sendwich-Android.apk
    }
} finally {
    Pop-Location
}
