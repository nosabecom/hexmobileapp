param(
    [Parameter(Mandatory)][string]$ServerUrl,
    [Parameter(Mandatory)][string]$TokenFile,
    [string]$ModelId = 'default',
    [int]$PollSeconds = 60,
    [int]$OfflinePollSeconds = 15,
    [int]$FailThreshold = 2,
    [int]$UnloadIdleMinutes = 5,
    [switch]$SkipHexConfig
)

$ErrorActionPreference = 'Stop'
$script = Join-Path $PSScriptRoot 'watch-godseye-hex.ps1'
$tokenPath = (Resolve-Path -LiteralPath $TokenFile).Path

foreach ($value in @($script, $ServerUrl, $tokenPath, $ModelId)) {
    if ($value -match '["\r\n]') { throw 'Paths, URL, and ModelId must not contain quotes or line breaks.' }
}

$uri = [Uri]$ServerUrl
if ($uri.Scheme -ne 'https' -or -not $uri.Host.EndsWith('.ts.net') -or
    $uri.UserInfo -or $uri.Query -or $uri.Fragment) {
    throw 'Use the private Tailscale HTTPS server URL.'
}

if (-not $SkipHexConfig) {
    $hexCmd = Get-Command hex -ErrorAction SilentlyContinue
    if ($hexCmd) {
        $hexBin = $hexCmd.Source
        # Always configure idle RAM unloading so local fallback frees RAM once back on Godseye.
        $null = & $hexBin settings set labs.unload_idle on 2>&1
        $null = & $hexBin settings set labs.unload_idle_minutes $UnloadIdleMinutes 2>&1

        $null = & $hexBin settings get remote_transcription.use_for.dictation 2>&1
        if ($LASTEXITCODE -eq 0) {
            $baseUrl = $ServerUrl.TrimEnd('/') + '/v1'
            $null = & $hexBin settings set labs.remote_dictation on 2>&1
            $null = & $hexBin settings set remote_transcription.backend custom 2>&1
            $null = & $hexBin settings set remote_transcription.custom.protocol openai-transcriptions 2>&1
            $null = & $hexBin settings set remote_transcription.custom.base_url $baseUrl 2>&1
            $null = & $hexBin settings set remote_transcription.custom.model_id $ModelId 2>&1
            Write-Output "Configured Hex Custom API -> $baseUrl (model: $ModelId) and idle local RAM unload (${UnloadIdleMinutes}m)."
            Write-Output 'Note: Enter your Godseye server token once in Hex -> Remote dictation -> Custom API -> API key.'
        } else {
            Write-Warning 'Installed Hex build does not have Remote Dictation yet. Update Hex to the latest dev build, then re-run this installer (or configure Remote dictation in the UI).'
        }
    } else {
        Write-Warning 'hex CLI was not found in PATH; skipping automatic Hex configuration.'
    }
}

# Verify one probe cycle before registering the persistent logon watcher.
& $script -ServerUrl $ServerUrl -TokenFile $tokenPath -PollSeconds $PollSeconds -OfflinePollSeconds $OfflinePollSeconds -FailThreshold $FailThreshold -Once

$arguments = '-NoProfile -NonInteractive -WindowStyle Hidden -File "{0}" -ServerUrl "{1}" -TokenFile "{2}" -PollSeconds {3} -OfflinePollSeconds {4} -FailThreshold {5}' -f `
    $script, $ServerUrl, $tokenPath, $PollSeconds, $OfflinePollSeconds, $FailThreshold
$action = New-ScheduledTaskAction -Execute 'powershell.exe' -Argument $arguments
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
$settings = New-ScheduledTaskSettingsSet `
    -StartWhenAvailable `
    -AllowStartIfOnBatteries `
    -DontStopIfGoingOnBatteries `
    -MultipleInstances IgnoreNew `
    -ExecutionTimeLimit ([TimeSpan]::Zero) `
    -RestartCount 999 `
    -RestartInterval (New-TimeSpan -Minutes 1)

$taskName = 'Hex Godseye Auto Failover'
Register-ScheduledTask -TaskName $taskName -Action $action -Trigger $trigger `
    -Settings $settings `
    -Description 'Automatically routes Hex Desktop dictation to Godseye over Tailscale and falls back to local Hex when offline.' `
    -Force | Out-Null

Start-ScheduledTask -TaskName $taskName
Write-Output "Installed and started '$taskName'."
