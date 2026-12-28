# Run synthetic storage, approval and device checks on the host, without a phone or SDK.
$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    $classes = 'build/storage-tests-' + [Guid]::NewGuid().ToString('N')
    New-Item -ItemType Directory -Path $classes -Force | Out-Null
    $core = (Get-ChildItem -LiteralPath '../core/src' -Filter '*.java' -File -Recurse).FullName
    javac --release 17 -encoding UTF-8 -d $classes @core src/app/sendwich/VolumeStore.java tests/VolumeTest.java src/app/sendwich/TailApproval.java tests/TailApprovalTest.java src/app/sendwich/DeviceBook.java tests/DeviceBookTest.java src/app/sendwich/AutoSharePolicy.java tests/AutoSharePolicyTest.java
    if ($LASTEXITCODE -ne 0) { throw 'Storage test compilation failed' }
    java '-Dstdout.encoding=UTF-8' -cp $classes app.sendwich.VolumeTest
    if ($LASTEXITCODE -ne 0) { throw 'Storage checks failed' }
    java '-Dstdout.encoding=UTF-8' -cp $classes app.sendwich.TailApprovalTest
    if ($LASTEXITCODE -ne 0) { throw 'Approval checks failed' }
    java '-Dstdout.encoding=UTF-8' -cp $classes app.sendwich.DeviceBookTest
    if ($LASTEXITCODE -ne 0) { throw 'Device checks failed' }
    java '-Dstdout.encoding=UTF-8' -cp $classes app.sendwich.AutoSharePolicyTest
    if ($LASTEXITCODE -ne 0) { throw 'Automatic share checks failed' }
    javac --release 17 -encoding UTF-8 -cp $classes -d $classes tests/LanDiscoveryTest.java
    if ($LASTEXITCODE -ne 0) { throw 'Discovery test compilation failed' }
    java '-Dstdout.encoding=UTF-8' -cp $classes app.sendwich.LanDiscoveryTest
    if ($LASTEXITCODE -ne 0) { throw 'Discovery checks failed' }
    javac --release 17 -encoding UTF-8 -cp $classes -d $classes src/app/sendwich/FolderShortcuts.java tests/FolderShortcutsTest.java
    if ($LASTEXITCODE -ne 0) { throw 'Folder shortcut test compilation failed' }
    java '-Dstdout.encoding=UTF-8' -cp $classes app.sendwich.FolderShortcutsTest
    if ($LASTEXITCODE -ne 0) { throw 'Folder shortcut checks failed' }
    javac --release 17 -encoding UTF-8 -cp $classes -d $classes tests/PhoneDiscoveryTest.java
    if ($LASTEXITCODE -ne 0) { throw 'Registered phone discovery test compilation failed' }
    java '-Dstdout.encoding=UTF-8' -cp $classes app.sendwich.PhoneDiscoveryTest
    if ($LASTEXITCODE -ne 0) { throw 'Registered phone discovery checks failed' }
    javac --release 17 -encoding UTF-8 -cp $classes -d $classes src/app/sendwich/PhoneRoutes.java tests/PhoneRoutesTest.java
    if ($LASTEXITCODE -ne 0) { throw 'Phone route test compilation failed' }
    java '-Dstdout.encoding=UTF-8' -cp $classes app.sendwich.PhoneRoutesTest
    if ($LASTEXITCODE -ne 0) { throw 'Phone route checks failed' }
} finally { Pop-Location }
