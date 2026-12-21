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

$kotlincCmd = Get-Command kotlinc -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty Source
$kotlincDir = '.tools\kotlinc'
$localKotlinc = "$kotlincDir\kotlinc\bin\kotlinc.bat"
if (!$kotlincCmd) {
  if (!(Test-Path $localKotlinc)) {
    New-Item -ItemType Directory -Force $kotlincDir | Out-Null
    $kcZip = "$kotlincDir\kotlin-compiler-1.9.24.zip"
    Write-Output 'Downloading Kotlin compiler 1.9.24...'
    Invoke-WebRequest -Uri 'https://github.com/JetBrains/kotlin/releases/download/v1.9.24/kotlin-compiler-1.9.24.zip' -OutFile $kcZip
    Expand-Archive -Path $kcZip -DestinationPath $kotlincDir -Force
  }
  $kotlincCmd = (Resolve-Path $localKotlinc).Path
}
$kotlinHome = Split-Path (Split-Path $kotlincCmd -Parent) -Parent
$kotlinJar = @(
  (Join-Path $kotlinHome 'lib\kotlin-stdlib.jar'),
  (Join-Path $kotlinHome 'libexec\lib\kotlin-stdlib.jar')
) | Where-Object { Test-Path $_ } | Select-Object -First 1
if (!$kotlinJar) { throw "kotlin-stdlib.jar not found under $kotlinHome" }

if (Test-Path launcher-app\build\assets) { Remove-Item launcher-app\build\assets -Recurse -Force }
if (Test-Path launcher-app\build\native) { Remove-Item launcher-app\build\native -Recurse -Force }
New-Item -ItemType Directory -Force launcher-app\build\classes,launcher-app\build\dex,launcher-app\build\assets,dist,.keys | Out-Null
Copy-Item launcher-app\assets\* launcher-app\build\assets\ -Recurse -Force
if (Test-Path .keys\local-config.properties) {
  Copy-Item .keys\local-config.properties launcher-app\build\assets\local-defaults.properties -Force
  Write-Output 'Bundled local-defaults.properties from .keys\local-config.properties'
}
Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'launcher-app\build\classes') -Filter '*.class' -Recurse | ForEach-Object { Remove-Item -LiteralPath $_.FullName }
$ktSources = @(Get-ChildItem launcher-app\src -Filter '*.kt' -Recurse).FullName
$javaSources = @(Get-ChildItem launcher-app\src -Filter '*.java' -Recurse).FullName
if ($ktSources.Count -gt 0) {
  $env:JAVA_HOME = Split-Path $java -Parent
  & $kotlincCmd -jvm-target 1.8 -cp $android -d launcher-app\build\classes $ktSources $javaSources
  if ($LASTEXITCODE) { throw 'Kotlin compilation failed' }
}
$cp = "$android;launcher-app\build\classes"
& "$java\javac.exe" -encoding UTF-8 -source 8 -target 8 -cp $cp -d launcher-app\build\classes $javaSources
if($LASTEXITCODE){throw 'Java compilation failed'}
$classes=(Get-ChildItem launcher-app\build\classes -Filter '*.class' -Recurse).FullName
& "$java\java.exe" -cp $toolchain.DexJar com.android.tools.r8.D8 --min-api 26 --lib $android --output launcher-app\build\dex $classes $kotlinJar
if($LASTEXITCODE){throw 'DEX compilation failed'}
& "$tools\aapt.exe" package -f -M launcher-app\AndroidManifest.xml -S launcher-app\res -A launcher-app\build\assets -I $android -F launcher-app\build\unsigned.apk
if($LASTEXITCODE){throw 'Resource packaging failed'}
& "$java\jar.exe" uf launcher-app\build\unsigned.apk -C launcher-app\build\dex classes.dex
if($LASTEXITCODE){throw 'DEX packaging failed'}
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
