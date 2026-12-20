# Stream timing and aggregate usage only. No root or conversation content required.
param([string]$Serial, [switch]$Snapshot)
$ErrorActionPreference = 'Stop'
$adb = Join-Path $PSScriptRoot '.tools/platform-tools/adb.exe'
if (!(Test-Path $adb)) { $adb = (Get-Command adb -ErrorAction Stop).Source }
$adbArgs = @()
if ($Serial) { $adbArgs += @('-s', $Serial) }
$adbArgs += @('logcat', '-v', 'brief')
if ($Snapshot) { $adbArgs += '-d' }
$adbArgs += @('-s', 'BTVoiceTime:I', 'BTArkUsage:I')
$starts = @{}
& $adb @adbArgs | ForEach-Object {
    if ($_ -match 'BTArkUsage\(\s*(\d+)\).*ARK_USAGE ((?:\w+=-?\d+\s*)+)$') {
        '{0}  Ark  {1}' -f $Matches[1], $Matches[2]
    }
    if ($_ -match 'BTVoiceTime\(\s*(\d+)\).*VOICE_LATENCY id=(\d+) stage=(\w+) elapsedMs=(\d+)') {
        $turn = "$($Matches[1])/$($Matches[2])"
        $stage = $Matches[3]
        $elapsed = [long]$Matches[4]
        $detail = ''
        if ($stage -eq 'capture_done') {
            $starts[$turn] = @{}
        }
        if ($starts.ContainsKey($turn)) {
            $key = $stage -replace '_(start|done)$',''
            if ($stage.EndsWith('_start')) {
                $starts[$turn][$key] = $elapsed
            } elseif ($stage.EndsWith('_done') -and $starts[$turn].ContainsKey($key)) {
                $detail = " duration=$($elapsed - $starts[$turn][$key])ms"
            }
            if ($stage -in 'playback','media_start','system_start','system_error','asr_error','agent_error') {
                $starts.Remove($turn)
            }
            if ($starts.Count -gt 100) { $starts.Clear() }
        }
        '{0}  {1,6}ms  {2}{3}' -f $turn, $elapsed, $stage, $detail
    }
}
if ($LASTEXITCODE) { throw 'ADB logcat failed' }
