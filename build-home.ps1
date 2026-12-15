$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
. "$PSScriptRoot\resolve-android-toolchain.ps1"
$toolchain = Get-AndroidToolchain
$java = $toolchain.JavaBin
$tools = $toolchain.BuildTools
$android = $toolchain.AndroidJar
[xml]$manifest = Get-Content launcher-app\AndroidManifest.xml -Raw
$version = $manifest.manifest.GetAttribute('versionName', 'http://schemas.android.com/apk/res/android')
if ($version -notmatch '^\d+\.\d+(\.\d+)?$') { throw 'Invalid application version' }
$apk = "dist\BT-QuickLaunch-v$version.apk"
if ($env:CI -and !(Test-Path .keys\btquicklaunch.jks)) { throw 'CI requires the existing signing key; refusing to generate a replacement.' }

$sherpaDir = '.tools\sherpa-onnx'
$sherpaJar = "$sherpaDir\unpacked\classes.jar"
$sherpaSo = "$sherpaDir\unpacked\jni\arm64-v8a\libsherpa-onnx-jni.so"
$kotlinJar = "$sherpaDir\kotlin-stdlib.jar"
if (!(Test-Path $sherpaJar) -or !(Test-Path $sherpaSo)) {
  New-Item -ItemType Directory -Force $sherpaDir | Out-Null
  $aar = "$sherpaDir\sherpa-onnx.aar"
  Write-Output 'Downloading sherpa-onnx Android AAR...'
  Invoke-WebRequest -Uri 'https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar' -OutFile $aar
  Expand-Archive -Path $aar -DestinationPath "$sherpaDir\unpacked" -Force
}
if (!(Test-Path $kotlinJar)) {
  New-Item -ItemType Directory -Force $sherpaDir | Out-Null
  Write-Output 'Downloading kotlin-stdlib.jar...'
  Invoke-WebRequest -Uri 'https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/1.9.24/kotlin-stdlib-1.9.24.jar' -OutFile $kotlinJar
}

New-Item -ItemType Directory -Force launcher-app\build\classes,launcher-app\build\dex,launcher-app\build\native\lib\arm64-v8a,launcher-app\build\assets\voice-models\kws,launcher-app\build\assets\voice-models\asr,launcher-app\build\assets\voice-models\tts,dist,.keys | Out-Null
Copy-Item launcher-app\assets\* launcher-app\build\assets\ -Recurse -Force
if (Test-Path .tools\kws-model\tokens.txt) {
  Copy-Item .tools\kws-model\*int8*.onnx,.tools\kws-model\decoder*.onnx,.tools\kws-model\tokens.txt launcher-app\build\assets\voice-models\kws\ -Force
}
if (Test-Path .tools\asr-model\tokens.txt) {
  Copy-Item .tools\asr-model\* launcher-app\build\assets\voice-models\asr\ -Force
}
if (Test-Path .tools\tts-model\tokens.txt) {
  Copy-Item .tools\tts-model\* launcher-app\build\assets\voice-models\tts\ -Force
}
Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'launcher-app\build\classes') -Filter '*.class' -Recurse | ForEach-Object { Remove-Item -LiteralPath $_.FullName }
$sources=(Get-ChildItem launcher-app\src -Filter '*.java' -Recurse).FullName
$cp = "$android;$sherpaJar;$kotlinJar"
& "$java\javac.exe" -encoding UTF-8 -source 8 -target 8 -cp $cp -d launcher-app\build\classes $sources
if($LASTEXITCODE){throw 'Java compilation failed'}
$classes=(Get-ChildItem launcher-app\build\classes -Filter '*.class' -Recurse).FullName
& "$java\java.exe" -cp $toolchain.DexJar com.android.tools.r8.D8 --min-api 26 --lib $android --output launcher-app\build\dex $classes $sherpaJar $kotlinJar
if($LASTEXITCODE){throw 'DEX compilation failed'}
& "$tools\aapt.exe" package -f -M launcher-app\AndroidManifest.xml -S launcher-app\res -A launcher-app\build\assets -I $android -F launcher-app\build\unsigned.apk
if($LASTEXITCODE){throw 'Resource packaging failed'}
Copy-Item $sherpaSo launcher-app\build\native\lib\arm64-v8a\libsherpa-onnx-jni.so -Force
& "$java\jar.exe" uf launcher-app\build\unsigned.apk -C launcher-app\build\dex classes.dex
if($LASTEXITCODE){throw 'DEX packaging failed'}
& "$java\jar.exe" uf launcher-app\build\unsigned.apk -C launcher-app\build\native lib
if($LASTEXITCODE){throw 'Native library packaging failed'}
& "$tools\zipalign.exe" -f 4 launcher-app\build\unsigned.apk launcher-app\build\aligned.apk
if($LASTEXITCODE){throw 'APK alignment failed'}
if(!(Test-Path .keys\btquicklaunch.jks)){
  & "$java\keytool.exe" -genkeypair -keystore .keys\btquicklaunch.jks -storepass android -keypass android -alias btquicklaunch -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=BT QuickLaunch Local Development'
  if($LASTEXITCODE){throw 'Signing key creation failed'}
}
& "$java\java.exe" -jar "$tools\lib\apksigner.jar" sign --ks .keys\btquicklaunch.jks --ks-pass pass:android --ks-key-alias btquicklaunch --out $apk launcher-app\build\aligned.apk
if($LASTEXITCODE){throw 'APK signing failed'}
& "$java\java.exe" -jar "$tools\lib\apksigner.jar" verify --verbose $apk
if($LASTEXITCODE){throw 'APK signature verification failed'}
Write-Output "Built $apk"
