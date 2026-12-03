# Builds the Video Downloader Android app without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
#   .\build.ps1          build bin\VideoDownloader.apk
#   .\build.ps1 -Test    also run the host-side tests of the pure-Java core first
#   .\build.ps1 -Install also install on a connected device / emulator (adb)
param([switch]$Test, [switch]$Install)

$ErrorActionPreference = "Stop"

$AppDir = $PSScriptRoot
$Src = "$AppDir\app\src\main"
$Build = "$AppDir\build"
$Bin = "$AppDir\bin"

# --- Android SDK: C:\android (as for the other app), else the one Android Studio installed
$SdkRoot = "C:\android"
if (-not (Test-Path "$SdkRoot\platforms")) { $SdkRoot = "$env:LOCALAPPDATA\Android\Sdk" }
$Platform = Get-ChildItem "$SdkRoot\platforms" -Directory | Where-Object { Test-Path "$($_.FullName)\android.jar" } |
    Sort-Object { [int](($_.Name -replace '[^0-9]', '') | Select-Object -First 1) } -Descending | Select-Object -First 1
$BuildToolsDir = Get-ChildItem "$SdkRoot\build-tools" -Directory | Where-Object { $_.Name -notmatch 'rc' } | Sort-Object Name -Descending | Select-Object -First 1
if (-not $Platform -or -not $BuildToolsDir) { Write-Error "Android platform / build-tools not found in $SdkRoot" }
$PlatformJar = "$($Platform.FullName)\android.jar"
$BT = $BuildToolsDir.FullName
$Aapt2 = "$BT\aapt2.exe"; $D8 = "$BT\d8.bat"; $Zipalign = "$BT\zipalign.exe"; $ApkSigner = "$BT\apksigner.bat"
Write-Host "[0/6] SDK: $SdkRoot  ($($Platform.Name), build-tools $($BuildToolsDir.Name))"

# --- optional: host tests of the pure-Java core (HLS / DASH parsing, retries, AES, junk trimming)
if ($Test) {
    Write-Host "[T] Running core tests on the PC..."
    $T = "$Build\test"
    New-Item -ItemType Directory -Path $T -Force | Out-Null
    $core = "Util", "Http", "Hls", "Segments", "Dash", "Adblock", "FilterLists", "Links" | ForEach-Object { "$Src\java\com\ytdl\mobile\$_.java" }
    javac -encoding UTF-8 --release 8 -d $T @core "$AppDir\test\CoreTest.java" "$AppDir\test\AdblockTest.java" "$AppDir\test\LinksTest.java" 2>&1 | Where-Object { $_ -notmatch 'warning|^Note' }
    java -cp $T com.ytdl.mobile.CoreTest
    if ($LASTEXITCODE -ne 0) { Write-Error "Core tests failed" }
    java -cp $T com.ytdl.mobile.AdblockTest
    if ($LASTEXITCODE -ne 0) { Write-Error "Ad blocker tests failed" }
    java -cp $T com.ytdl.mobile.LinksTest
    if ($LASTEXITCODE -ne 0) { Write-Error "Link tests failed" }
}

# --- clean
if (Test-Path "$Build\apk") { Remove-Item "$Build\apk" -Recurse -Force }
foreach ($d in "apk\classes", "apk\dex") { New-Item -ItemType Directory -Path "$Build\$d" -Force | Out-Null }
New-Item -ItemType Directory -Path $Bin -Force | Out-Null

# --- keystore (created once; keep it, updates must be signed with the same key)
$Keystore = "$AppDir\release.keystore"
if (-not (Test-Path $Keystore)) {
    Write-Host "Generating signing key..."
    keytool -genkeypair -keystore $Keystore -storepass ytdlmobile -keypass ytdlmobile -alias ytdl -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=VideoDownloader" | Out-Null
}

# --- resources + manifest + assets
Write-Host "[1/6] Compiling resources..."
& $Aapt2 compile --dir "$Src\res" -o "$Build\apk\res.zip"
if ($LASTEXITCODE -ne 0) { Write-Error "aapt2 compile failed" }
Write-Host "[2/6] Linking manifest, resources and assets..."
& $Aapt2 link -o "$Build\apk\base.apk" -I $PlatformJar --manifest "$Src\AndroidManifest.xml" -A "$Src\assets" `
    --min-sdk-version 29 --target-sdk-version 34 --version-code 1 --version-name 1.0 -0 arsc --auto-add-overlay "$Build\apk\res.zip"
if ($LASTEXITCODE -ne 0) { Write-Error "aapt2 link failed" }

# --- java
Write-Host "[3/6] Compiling Java..."
$Java = Get-ChildItem "$Src\java" -Recurse -Filter *.java | Select-Object -ExpandProperty FullName
javac -encoding UTF-8 --release 8 -Xlint:-options -cp $PlatformJar -d "$Build\apk\classes" $Java
if ($LASTEXITCODE -ne 0) { Write-Error "javac failed" }

# --- dex
Write-Host "[4/6] Converting to DEX..."
$Classes = Get-ChildItem "$Build\apk\classes" -Recurse -Filter *.class | Select-Object -ExpandProperty FullName
& $D8 --release --min-api 29 --lib $PlatformJar --output "$Build\apk\dex" @Classes
if ($LASTEXITCODE -ne 0) { Write-Error "d8 failed" }

# --- package, align, sign
Write-Host "[5/6] Packaging and signing..."
$JarTool = (Get-Command jar -ErrorAction SilentlyContinue).Source
if (-not $JarTool) { $JarTool = "$env:JAVA_HOME\bin\jar.exe" }
Copy-Item "$Build\apk\base.apk" "$Build\apk\unsigned.apk"
Push-Location "$Build\apk\dex"
& $JarTool -uf "$Build\apk\unsigned.apk" classes.dex
Pop-Location
& $Zipalign -p -f 4 "$Build\apk\unsigned.apk" "$Build\apk\aligned.apk"
if ($LASTEXITCODE -ne 0) { Write-Error "zipalign failed" }
$Out = "$Bin\VideoDownloader.apk"
& $ApkSigner sign --ks $Keystore --ks-pass "pass:ytdlmobile" --out $Out "$Build\apk\aligned.apk"
if ($LASTEXITCODE -ne 0) { Write-Error "apksigner failed" }
& $ApkSigner verify $Out
if ($LASTEXITCODE -ne 0) { Write-Error "signature check failed" }

$mb = (Get-Item $Out).Length / 1MB
Write-Host "[6/6] Done: $Out  ($([math]::Round($mb, 2)) MB)" -ForegroundColor Green

if ($Install) {
    $adb = "$SdkRoot\platform-tools\adb.exe"
    if (-not (Test-Path $adb)) { $adb = "adb" }
    & $adb install -r $Out
}
