[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$ServerUrl,
    [Parameter(Mandatory)][string]$TokenFile,
    [int]$PollSeconds = 10,
    [int]$FailThreshold = 2,
    [int]$HealthTimeoutSec = 4,
    [string]$HexPath,
    [string]$StatusFile,
    [string]$PauseFile,
    [switch]$Once
)

$ErrorActionPreference = 'Stop'
if ($PollSeconds -lt 2) { $PollSeconds = 2 }
if ($FailThreshold -lt 1) { $FailThreshold = 1 }
if ($HealthTimeoutSec -lt 1) { $HealthTimeoutSec = 1 }
if (-not $StatusFile) { $StatusFile = Join-Path $PSScriptRoot 'newera-failover-status.json' }
if (-not $PauseFile) { $PauseFile = Join-Path $PSScriptRoot 'godseye-failover.paused' }

$uri = [Uri]$ServerUrl
if ($uri.Scheme -ne 'https' -or -not $uri.Host.EndsWith('.ts.net') -or
    $uri.UserInfo -or $uri.Query -or $uri.Fragment) {
    throw 'Use the private Tailscale HTTPS server URL (https://<host>.<tailnet>.ts.net:<port>).'
}
$healthUri = $ServerUrl.TrimEnd('/') + '/health'

function Resolve-HexBinary {
    param([string]$ExplicitPath)
    if ($ExplicitPath -and (Test-Path -LiteralPath $ExplicitPath)) {
        return $ExplicitPath
    }
    $cmd = Get-Command hex -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $candidates = @(
        (Join-Path $env:APPDATA 'hex\bin\hex.com'),
        (Join-Path $env:APPDATA 'hex\bin\hex.exe'),
        (Join-Path $env:LOCALAPPDATA 'Programs\Hex\hex.exe'),
        (Join-Path $env:USERPROFILE '.local\bin\hex.exe')
    )
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath $candidate) { return $candidate }
    }
    return $null
}

function Write-Status {
    param(
        [string]$Mode,
        [bool]$ServerHealthy,
        [int]$ConsecutiveFailures,
        [string]$Note = ''
    )
    $payload = @{
        mode = $Mode
        serverHealthy = $ServerHealthy
        consecutiveFailures = $ConsecutiveFailures
        checkedAt = [DateTimeOffset]::UtcNow.ToString('o')
        note = $Note
    }
    try {
        $payload | ConvertTo-Json | Set-Content -LiteralPath $StatusFile -Encoding UTF8
    } catch {
        # Best-effort status file; never crash the watcher over a transient lock.
    }
}

function Test-GodseyeHealth {
    param([string]$Token)
    try {
        $resp = Invoke-RestMethod -Method Get -Uri $healthUri `
            -Headers @{ Authorization = "Bearer $Token" } `
            -TimeoutSec $HealthTimeoutSec -UseBasicParsing
        return ($null -ne $resp)
    } catch {
        return $false
    }
}

function Get-HexRemoteSetting {
    param([string]$HexBin)
    try {
        $out = & $HexBin settings get remote_transcription.use_for.dictation 2>&1
        if ($LASTEXITCODE -ne 0) {
            return 'unsupported'
        }
        $text = ($out -join "`n").Trim().ToLowerInvariant()
        if ($text -match '\btrue\b|\bon\b') { return 'remote' }
        if ($text -match '\bfalse\b|\boff\b') { return 'local' }
        return 'unknown'
    } catch {
        return 'error'
    }
}

function Set-HexRemoteMode {
    param(
        [string]$HexBin,
        [bool]$EnableRemote
    )
    $val = if ($EnableRemote) { 'on' } else { 'off' }
    $null = & $HexBin settings set remote_transcription.use_for.dictation $val 2>&1
    return ($LASTEXITCODE -eq 0)
}

$mutex = $null
$createdNew = $false
if (-not $Once) {
    $mutex = New-Object System.Threading.Mutex($true, 'Local\HexGodseyeFailoverWatcher', [ref]$createdNew)
    if (-not $createdNew) {
        Write-Verbose 'Hex Godseye failover watcher is already running.'
        exit 0
    }
}

$consecutiveFailures = 0

try {
    while ($true) {
        if (Test-Path -LiteralPath $PauseFile) {
            Write-Status -Mode 'paused' -ServerHealthy $false -ConsecutiveFailures $consecutiveFailures -Note 'Paused by sentinel file.'
            if ($Once) { break }
            Start-Sleep -Seconds $PollSeconds
            continue
        }

        $hexBin = Resolve-HexBinary -ExplicitPath $HexPath
        if (-not $hexBin) {
            Write-Status -Mode 'unavailable' -ServerHealthy $false -ConsecutiveFailures $consecutiveFailures -Note 'hex CLI not found.'
            if ($Once) { break }
            Start-Sleep -Seconds $PollSeconds
            continue
        }

        $token = ''
        try {
            $token = (Get-Content -LiteralPath $TokenFile -Raw -Encoding UTF8).Trim()
        } catch {
            $token = ''
        }

        $healthy = if ($token) { Test-GodseyeHealth -Token $token } else { $false }
        if ($healthy) {
            $consecutiveFailures = 0
        } else {
            $consecutiveFailures++
        }

        $current = Get-HexRemoteSetting -HexBin $hexBin
        if ($current -eq 'unsupported') {
            Write-Status -Mode 'unsupported' -ServerHealthy $healthy -ConsecutiveFailures $consecutiveFailures `
                -Note 'Installed Hex build does not expose remote_transcription.use_for.dictation yet. Update Hex to the latest dev build.'
        } elseif ($healthy) {
            if ($current -ne 'remote') {
                $ok = Set-HexRemoteMode -HexBin $hexBin -EnableRemote $true
                $note = if ($ok) { 'Switched to Godseye remote dictation.' } else { 'Failed to enable remote dictation.' }
                Write-Status -Mode (if ($ok) { 'remote' } else { $current }) -ServerHealthy $true -ConsecutiveFailures 0 -Note $note
            } else {
                Write-Status -Mode 'remote' -ServerHealthy $true -ConsecutiveFailures 0
            }
        } elseif ($consecutiveFailures -ge $FailThreshold) {
            if ($current -ne 'local') {
                $ok = Set-HexRemoteMode -HexBin $hexBin -EnableRemote $false
                $note = if ($ok) { 'Godseye unreachable; fell back to local Hex dictation.' } else { 'Failed to fall back to local dictation.' }
                Write-Status -Mode (if ($ok) { 'local' } else { $current }) -ServerHealthy $false -ConsecutiveFailures $consecutiveFailures -Note $note
            } else {
                Write-Status -Mode 'local' -ServerHealthy $false -ConsecutiveFailures $consecutiveFailures -Note 'Waiting for Godseye to return.'
            }
        } else {
            Write-Status -Mode $current -ServerHealthy $false -ConsecutiveFailures $consecutiveFailures -Note 'Transient health miss; waiting for threshold.'
        }

        if ($Once) { break }
        Start-Sleep -Seconds $PollSeconds
    }
} finally {
    if ($mutex -and $createdNew) {
        try { $mutex.ReleaseMutex() } catch {}
        $mutex.Dispose()
    }
}
