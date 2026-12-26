[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$ServerUrl,
    [Parameter(Mandatory)][string]$TokenFile,
    [int]$PollSeconds = 60,
    [int]$OfflinePollSeconds = 15,
    [int]$FailThreshold = 2,
    [int]$HealthTimeoutSec = 4,
    [string]$HexPath,
    [string]$StatusFile,
    [string]$PauseFile,
    [switch]$Once
)

$ErrorActionPreference = 'Stop'
if ($PollSeconds -lt 10) { $PollSeconds = 10 }
if ($OfflinePollSeconds -lt 5) { $OfflinePollSeconds = 5 }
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

$script:lastStatusKey = $null
function Write-StatusIfChanged {
    param(
        [string]$Mode,
        [bool]$ServerHealthy,
        [int]$ConsecutiveFailures,
        [string]$Note = ''
    )
    $key = "$Mode|$ServerHealthy|$ConsecutiveFailures|$Note"
    if ($key -eq $script:lastStatusKey) { return }
    $script:lastStatusKey = $key
    $payload = @{
        mode = $Mode
        serverHealthy = $ServerHealthy
        consecutiveFailures = $ConsecutiveFailures
        changedAt = [DateTimeOffset]::UtcNow.ToString('o')
        note = $Note
    }
    try {
        $payload | ConvertTo-Json | Set-Content -LiteralPath $StatusFile -Encoding UTF8
    } catch {
        # Best-effort status file; never crash the watcher over a transient lock.
    }
}

function Get-HexRemoteSetting {
    param([string]$HexBin)
    try {
        $out = & $HexBin settings get remote_transcription.use_for.dictation 2>&1
        if ($LASTEXITCODE -ne 0) { return 'unsupported' }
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

Add-Type -AssemblyName System.Net.Http
Add-Type -TypeDefinition @"
using System;
using System.Net.NetworkInformation;
using System.Threading;

public sealed class HexNetWakeWatcher : IDisposable {
    public readonly AutoResetEvent Signal = new AutoResetEvent(false);
    private readonly NetworkAvailabilityChangedEventHandler _avail;
    private readonly NetworkAddressChangedEventHandler _addr;
    private bool _disposed;

    public HexNetWakeWatcher() {
        _avail = (s, e) => { try { Signal.Set(); } catch {} };
        _addr = (s, e) => { try { Signal.Set(); } catch {} };
        NetworkChange.NetworkAvailabilityChanged += _avail;
        NetworkChange.NetworkAddressChanged += _addr;
    }

    public void Dispose() {
        if (_disposed) return;
        _disposed = true;
        NetworkChange.NetworkAvailabilityChanged -= _avail;
        NetworkChange.NetworkAddressChanged -= _addr;
        Signal.Dispose();
    }
}
"@

$mutex = $null
$createdNew = $false
if (-not $Once) {
    $mutex = New-Object System.Threading.Mutex($true, 'Local\HexGodseyeFailoverWatcher', [ref]$createdNew)
    if (-not $createdNew) {
        Write-Verbose 'Hex Godseye failover watcher is already running.'
        exit 0
    }
}

# Reusable keep-alive HttpClient avoids repeated TLS handshakes on steady-state checks.
$httpHandler = New-Object System.Net.Http.HttpClientHandler
$httpClient = New-Object System.Net.Http.HttpClient($httpHandler)
$httpClient.Timeout = [TimeSpan]::FromSeconds($HealthTimeoutSec)

# Native .NET event-driven wakeup on Wi-Fi / Tailscale interface changes (0% CPU while sleeping).
$netWatcher = if (-not $Once) { New-Object HexNetWakeWatcher } else { $null }
$wakeEvent = if ($netWatcher) { $netWatcher.Signal } else { $null }

$cachedHexBin = $null
$cachedToken = ''
$cachedTokenMtime = [DateTime]::MinValue
$cachedMode = $null
$consecutiveFailures = 0

function Get-CachedToken {
    try {
        $info = Get-Item -LiteralPath $TokenFile -ErrorAction Stop
        if ($info.LastWriteTimeUtc -ne $script:cachedTokenMtime -or -not $script:cachedToken) {
            $script:cachedToken = (Get-Content -LiteralPath $TokenFile -Raw -Encoding UTF8).Trim()
            $script:cachedTokenMtime = $info.LastWriteTimeUtc
            $httpClient.DefaultRequestHeaders.Remove('Authorization') | Out-Null
            if ($script:cachedToken) {
                $httpClient.DefaultRequestHeaders.Authorization =
                    New-Object System.Net.Http.Headers.AuthenticationHeaderValue('Bearer', $script:cachedToken)
            }
        }
        return $script:cachedToken
    } catch {
        return ''
    }
}

function Test-GodseyeHealth {
    if (-not (Get-CachedToken)) { return $false }
    try {
        $resp = $httpClient.GetAsync($healthUri).GetAwaiter().GetResult()
        try {
            return $resp.IsSuccessStatusCode
        } finally {
            $resp.Dispose()
        }
    } catch {
        return $false
    }
}

try {
    while ($true) {
        if (Test-Path -LiteralPath $PauseFile) {
            Write-StatusIfChanged -Mode 'paused' -ServerHealthy $false -ConsecutiveFailures $consecutiveFailures -Note 'Paused by sentinel file.'
            if ($Once) { break }
            [void]$wakeEvent.WaitOne($PollSeconds * 1000)
            continue
        }

        if (-not $cachedHexBin -or -not (Test-Path -LiteralPath $cachedHexBin)) {
            $cachedHexBin = Resolve-HexBinary -ExplicitPath $HexPath
            $cachedMode = $null
        }
        if (-not $cachedHexBin) {
            Write-StatusIfChanged -Mode 'unavailable' -ServerHealthy $false -ConsecutiveFailures $consecutiveFailures -Note 'hex CLI not found.'
            if ($Once) { break }
            [void]$wakeEvent.WaitOne($PollSeconds * 1000)
            continue
        }

        # Only probe the CLI for current mode on startup (or after an unsupported/error state).
        if ($null -eq $cachedMode -or $cachedMode -in @('unsupported', 'unknown', 'error')) {
            $cachedMode = Get-HexRemoteSetting -HexBin $cachedHexBin
        }

        $healthy = Test-GodseyeHealth
        if ($healthy) {
            $consecutiveFailures = 0
        } else {
            $consecutiveFailures++
        }

        if ($cachedMode -eq 'unsupported') {
            Write-StatusIfChanged -Mode 'unsupported' -ServerHealthy $healthy -ConsecutiveFailures $consecutiveFailures `
                -Note 'Installed Hex build does not expose remote_transcription.use_for.dictation yet. Update Hex to the latest dev build.'
        } elseif ($healthy) {
            if ($cachedMode -ne 'remote') {
                $ok = Set-HexRemoteMode -HexBin $cachedHexBin -EnableRemote $true
                if ($ok) { $cachedMode = 'remote' }
                $note = if ($ok) { 'Switched to Godseye remote dictation.' } else { 'Failed to enable remote dictation.' }
                Write-StatusIfChanged -Mode $cachedMode -ServerHealthy $true -ConsecutiveFailures 0 -Note $note
            } else {
                Write-StatusIfChanged -Mode 'remote' -ServerHealthy $true -ConsecutiveFailures 0
            }
        } elseif ($consecutiveFailures -ge $FailThreshold) {
            if ($cachedMode -ne 'local') {
                $ok = Set-HexRemoteMode -HexBin $cachedHexBin -EnableRemote $false
                if ($ok) { $cachedMode = 'local' }
                $note = if ($ok) { 'Godseye unreachable; fell back to local Hex dictation.' } else { 'Failed to fall back to local dictation.' }
                Write-StatusIfChanged -Mode $cachedMode -ServerHealthy $false -ConsecutiveFailures $consecutiveFailures -Note $note
            } else {
                Write-StatusIfChanged -Mode 'local' -ServerHealthy $false -ConsecutiveFailures $consecutiveFailures -Note 'Waiting for Godseye to return.'
            }
        } else {
            Write-StatusIfChanged -Mode $cachedMode -ServerHealthy $false -ConsecutiveFailures $consecutiveFailures -Note 'Transient health miss; waiting for threshold.'
        }

        if ($Once) { break }
        $waitSec = if ($healthy) { $PollSeconds } else { $OfflinePollSeconds }
        $wokenByNet = $wakeEvent.WaitOne($waitSec * 1000)
        if ($wokenByNet) {
            # Brief settle delay when Wi-Fi / Tailscale interfaces change.
            Start-Sleep -Milliseconds 1500
        }
    }
} finally {
    if ($netWatcher) { $netWatcher.Dispose() }
    $httpClient.Dispose()
    $httpHandler.Dispose()
    if ($mutex -and $createdNew) {
        try { $mutex.ReleaseMutex() } catch {}
        $mutex.Dispose()
    }
}
