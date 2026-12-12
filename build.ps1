# Build ReAllTrans on Windows.
#   .\build.ps1                       -> unit tests + debug APK
#   .\build.ps1 :app:assembleRelease  -> any Gradle tasks you pass
#
# Uses JDK 17 from ~/.gradle/jdks when present, a short temp folder next to the
# repo and no Gradle daemon. Without the short temp folder Gradle on Windows can
# fail with "Unable to establish loopback connection".
# 'Continue', not 'Stop': Gradle and Java write notes to stderr, which Windows
# PowerShell turns into errors when output is redirected. The exit code decides.
$ErrorActionPreference = 'Continue'
$root = $PSScriptRoot
$jdk = Get-ChildItem (Join-Path $env:USERPROFILE '.gradle\jdks') -Directory -Filter '*-17-*' -ErrorAction SilentlyContinue |
    Select-Object -First 1
if ($jdk) { $env:JAVA_HOME = $jdk.FullName }
$tmp = Join-Path (Split-Path $root -Parent) '.gradle-tmp'
New-Item -ItemType Directory -Force $tmp | Out-Null
$env:TMP = $tmp; $env:TEMP = $tmp
$env:JAVA_TOOL_OPTIONS = "-Djdk.net.unixdomain.tmpdir=$tmp -Djava.io.tmpdir=$tmp"
[string[]]$tasks = if ($args.Count) { $args } else { ':app:testDebugUnitTest', ':app:assembleDebug' }
Set-Location $root
& .\gradlew.bat --no-daemon --console=plain @tasks
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Get-ChildItem "$root\app\build\outputs\apk\*\*.apk" -ErrorAction SilentlyContinue |
    ForEach-Object { Write-Host "OUT: $($_.FullName)" }
