param(
    [Parameter(Mandatory)][string]$ServerUrl,
    [Parameter(Mandatory)][string]$TokenFile
)

$ErrorActionPreference = 'Stop'
$script = Join-Path $PSScriptRoot 'watch-newera-corrections.ps1'
$tokenPath = (Resolve-Path -LiteralPath $TokenFile).Path

foreach ($value in @($script, $ServerUrl, $tokenPath)) {
    if ($value -match '["\r\n]') { throw 'Paths and URL must not contain quotes or line breaks.' }
}

$uri = [Uri]$ServerUrl
if ($uri.Scheme -ne 'https' -or -not $uri.Host.EndsWith('.ts.net') -or
    $uri.UserInfo -or $uri.Query -or $uri.Fragment) {
    throw 'Use the private Tailscale HTTPS server URL.'
}

& $script -ServerUrl $ServerUrl -TokenFile $tokenPath -Once

$conhost = Join-Path $env:SystemRoot 'System32\conhost.exe'
$arguments = '--headless powershell.exe -NoProfile -NonInteractive -WindowStyle Hidden -File "{0}" -ServerUrl "{1}" -TokenFile "{2}"' -f `
    $script, $ServerUrl, $tokenPath
$action = New-ScheduledTaskAction -Execute $conhost -Argument $arguments
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
$settings = New-ScheduledTaskSettingsSet `
    -StartWhenAvailable `
    -AllowStartIfOnBatteries `
    -DontStopIfGoingOnBatteries `
    -MultipleInstances IgnoreNew `
    -ExecutionTimeLimit ([TimeSpan]::Zero) `
    -RestartCount 999 `
    -RestartInterval (New-TimeSpan -Minutes 1)

$taskName = 'Hex NewEra Correction Watcher'
Register-ScheduledTask -TaskName $taskName -Action $action -Trigger $trigger `
    -Settings $settings `
    -Description 'Watches post-paste edits in non-password fields on NewEra and logs corrections to Godseye for fine-tuning.' `
    -Force | Out-Null

Start-ScheduledTask -TaskName $taskName
Write-Output "Installed and started '$taskName'."
