# Offline Android build. Requires JDK 17+ and Android SDK platform 37.
param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$Platform = 'android-37.0',
    [string]$BuildTools = '36.0.0',
    [string]$InitialDevices = ''
)
$ErrorActionPreference = 'Stop'
if (-not $Sdk) { $Sdk = Join-Path $env:USERPROFILE 'AppData\Local\Android\Sdk' }
$tools = Join-Path $Sdk "build-tools\$BuildTools"
$platformJar = Join-Path $Sdk "platforms\$Platform\android.jar"
$aapt = Join-Path $tools 'aapt2.exe'
$align = Join-Path $tools 'zipalign.exe'
$sign = Join-Path $tools 'lib\apksigner.jar'
$d8 = Join-Path $tools 'lib\d8.jar'
$lambdas = Join-Path $tools 'core-lambda-stubs.jar'
function Invoke-AndroidBuildTool {
    $program, $arguments = $args
    & $program @arguments
    if ($LASTEXITCODE -ne 0) { throw "$program failed ($LASTEXITCODE)" }
}
Push-Location $PSScriptRoot
try {
    $apk = if ($InitialDevices) { '.local/Sendwich-personal.apk' } else { 'Sendwich.apk' }
    if (-not (Test-Path -LiteralPath $platformJar)) { throw "Missing $platformJar" }
    $build = 'build/' + [Guid]::NewGuid().ToString('N')
    New-Item -ItemType Directory -Path "$build/gen","$build/classes","$build/dex",'.local' -Force | Out-Null
    Invoke-AndroidBuildTool $aapt compile --dir res -o "$build/res.zip"
    Invoke-AndroidBuildTool $aapt link -I $platformJar --manifest AndroidManifest.xml --java "$build/gen" -o "$build/unsigned.apk" "$build/res.zip"
    $sources = Get-ChildItem -LiteralPath src,../core/src,"$build/gen" -Filter '*.java' -File -Recurse
    $javaFiles = $sources.FullName
    Invoke-AndroidBuildTool javac -source 8 -target 8 '-Xlint:-options' -encoding UTF-8 -bootclasspath "$platformJar;$lambdas" -d "$build/classes" @javaFiles
    Invoke-AndroidBuildTool jar cf "$build/classes.jar" -C "$build/classes" .
    Invoke-AndroidBuildTool java -cp $d8 com.android.tools.r8.D8 --release --lib $platformJar --min-api 28 --output "$build/dex" "$build/classes.jar"
    Invoke-AndroidBuildTool jar uf "$build/unsigned.apk" -C "$build/dex" classes.dex
    if ($InitialDevices) {
        # Only place bookmarks in a private sideload build. Release artifacts never contain addresses.
        $provided = @(Get-Content -LiteralPath $InitialDevices -Raw -Encoding utf8 | ConvertFrom-Json)
        $clean = @(foreach ($device in $provided) {
            if ($device.address -notmatch '^100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.[0-9]{1,3}\.[0-9]{1,3}:47821$' -or
                !$device.name -or $device.name.Length -gt 128) {throw 'Invalid device entry'}
            [ordered]@{ name=[string]$device.name; address=[string]$device.address }
        })
        New-Item -ItemType Directory -Path "$build/assets" -Force | Out-Null
        [IO.File]::WriteAllText((Join-Path (Resolve-Path "$build/assets").Path "devices.json"),
            (ConvertTo-Json -InputObject $clean -Compress), [Text.UTF8Encoding]::new($false))
        Invoke-AndroidBuildTool jar uf "$build/unsigned.apk" -C "$build" assets/devices.json
    }
    Invoke-AndroidBuildTool $align -f 4 "$build/unsigned.apk" "$build/aligned.apk"
    # A project-local test key. Keep this directory out of source and distributable archives.
    $store = '.local/sendwich-debug.p12'
    if (-not (Test-Path -LiteralPath $store)) {
        Invoke-AndroidBuildTool keytool -genkeypair -storetype PKCS12 -keystore $store -storepass android -keypass android -alias sendwich -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=Sendwich Test'
    }
    Invoke-AndroidBuildTool java -jar $sign sign --ks $store --ks-pass pass:android --v4-signing-enabled false --out $apk "$build/aligned.apk"
    Invoke-AndroidBuildTool java -jar $sign verify --verbose --print-certs $apk
    Invoke-AndroidBuildTool $align -c 4 $apk
    Get-FileHash -LiteralPath $apk
} finally {
    Pop-Location
}
