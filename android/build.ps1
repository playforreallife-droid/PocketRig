# Builds PocketRig.apk without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
#
# Needs: Android SDK (build-tools 34.0.0, platforms;android-34), JDK 17, Python 3 with Pillow (for the icon).
#   $env:ANDROID_HOME  SDK folder            (default: %LOCALAPPDATA%\Android\Sdk)
#   $env:JAVA_HOME     JDK 17 folder         (default: java on PATH)
# Signing: a local debug key is created in build\debug.keystore on the first run.
# For a release build set $env:POCKETRIG_KEYSTORE, $env:POCKETRIG_KEY_ALIAS and $env:POCKETRIG_KEY_PASS.
$ErrorActionPreference = 'Continue'   # tools print notes to stderr; failures are caught by $LASTEXITCODE
$Src = $PSScriptRoot
$Sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$BT  = "$Sdk\build-tools\34.0.0"
$Jar = "$Sdk\platforms\android-34\android.jar"
if ($env:JAVA_HOME) { $env:PATH = "$env:JAVA_HOME\bin;$env:PATH" }
foreach ($need in "$BT\aapt2.exe", $Jar) { if (-not (Test-Path $need)) { throw "missing $need (set ANDROID_HOME)" } }

# work in an ASCII-only temp folder: the build tools dislike non-ASCII paths
$B = Join-Path ([IO.Path]::GetTempPath()) 'pocketrig-build'
if (Test-Path $B) { Remove-Item $B -Recurse -Force }
New-Item -ItemType Directory -Force "$B\res", "$B\classes", "$B\dex" | Out-Null
Copy-Item "$Src\AndroidManifest.xml" $B
Copy-Item "$Src\src" "$B\src" -Recurse

python "$Src\make_icon.py" "$B\res"
& "$BT\aapt2.exe" compile --dir "$B\res" -o "$B\res.zip"
& "$BT\aapt2.exe" link -I $Jar --manifest "$B\AndroidManifest.xml" -o "$B\unsigned.apk" "$B\res.zip"
if ($LASTEXITCODE) { throw 'aapt2 link failed' }

$java = @(Get-ChildItem "$B\src" -Recurse -Filter *.java | ForEach-Object FullName)
& javac -encoding UTF-8 --release 11 -classpath $Jar -nowarn -d "$B\classes" $java
if ($LASTEXITCODE) { throw 'javac failed' }

$classes = @(Get-ChildItem "$B\classes" -Recurse -Filter *.class | ForEach-Object FullName)
& "$BT\d8.bat" --release --min-api 26 --lib $Jar --output "$B\dex" $classes
if ($LASTEXITCODE) { throw 'd8 failed' }

python -c "import zipfile,sys; z=zipfile.ZipFile(sys.argv[1],'a'); z.write(sys.argv[2],'classes.dex'); z.close()" "$B\unsigned.apk" "$B\dex\classes.dex"
& "$BT\zipalign.exe" -f -p 4 "$B\unsigned.apk" "$B\aligned.apk"

if ($env:POCKETRIG_KEYSTORE) {
    $ks, $alias, $pass = $env:POCKETRIG_KEYSTORE, $env:POCKETRIG_KEY_ALIAS, $env:POCKETRIG_KEY_PASS
} else {
    New-Item -ItemType Directory -Force "$Src\build" | Out-Null
    $ks, $alias, $pass = "$Src\build\debug.keystore", 'debug', 'android'
    if (-not (Test-Path $ks)) {
        & keytool -genkeypair -keystore $ks -alias $alias -keyalg RSA -keysize 2048 -validity 10000 `
            -storepass $pass -keypass $pass -dname "CN=PocketRig debug"
    }
}
$out = "$Src\build\PocketRig.apk"
New-Item -ItemType Directory -Force "$Src\build" | Out-Null
& "$BT\apksigner.bat" sign --ks $ks --ks-key-alias $alias --ks-pass "pass:$pass" --key-pass "pass:$pass" --out $out "$B\aligned.apk"
if ($LASTEXITCODE) { throw 'apksigner failed' }
& "$BT\apksigner.bat" verify $out
Write-Host "OK: $out"
