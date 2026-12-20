param(
    [Parameter(Mandatory)][string]$HhPython,
    [string]$TeslaPython = '../python-tesla-fleet-api-cn/.venv/Scripts/python.exe'
)
$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    $out = Join-Path ([IO.Path]::GetTempPath()) ("hh-loopback-" + [guid]::NewGuid())
    $jdk = (Get-ChildItem .tools/jdk/*/bin/javac.exe | Select-Object -First 1).DirectoryName
    $java = Join-Path $jdk 'java.exe'
    $android = '.tools/android-platform/android-11/android.jar'
    $kotlin = '.tools/kotlinc/kotlinc'
    $ktFiles = @(Get-ChildItem launcher-app/src -Filter '*.kt' -Recurse).FullName
    $javaFiles = @(Get-ChildItem launcher-app/src -Filter '*.java' -Recurse).FullName
    & $TeslaPython -I -B -S -X utf8 mcpserver/test_tesla_bridge.py
    if ($LASTEXITCODE) { throw 'Bridge unit tests failed' }
    & $java "-Dkotlin.home=$kotlin" -cp "$kotlin/lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -jvm-target 1.8 -cp $android -d $out $ktFiles $javaFiles
    if ($LASTEXITCODE) { throw 'Kotlin compilation failed' }
    & "$jdk/javac.exe" -encoding UTF-8 -source 8 -target 8 -cp "$android;$out" -d $out $javaFiles launcher-app/test/VoiceAssistantChecks.java launcher-app/test/TeslaLoopback.java
    if ($LASTEXITCODE) { throw 'Java compilation failed' }
    $cp = "$out;.tools/release-qa/json.jar;$kotlin/lib/kotlin-stdlib.jar;$android"
    & $java -cp $cp com.benbenyu.btquicklaunch.VoiceAssistantChecks
    if ($LASTEXITCODE) { throw 'Voice assistant checks failed' }
    & $TeslaPython -I -B -u -X utf8 mcpserver/simulate_tesla.py $HhPython $java $cp
    if ($LASTEXITCODE) { throw 'Tesla loopback failed' }
} finally {
    Pop-Location
}
