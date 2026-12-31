[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$ServerUrl,
    [Parameter(Mandatory)][string]$TokenFile,
    [string]$LiveLogPath,
    [string]$HistoryPath,
    [string]$SpoolPath,
    [string]$StatusFile,
    [int]$WatchSeconds = 15,
    [switch]$Once
)

$ErrorActionPreference = 'Stop'
if (-not $LiveLogPath) { $LiveLogPath = Join-Path $env:LOCALAPPDATA 'hex\logs\live.ndjson' }
if (-not $HistoryPath) { $HistoryPath = Join-Path $env:APPDATA 'hex\history.json' }
if (-not $SpoolPath) { $SpoolPath = Join-Path $PSScriptRoot 'newera-corrections-spool.jsonl' }
if (-not $StatusFile) { $StatusFile = Join-Path $PSScriptRoot 'newera-corrections-status.json' }

$uri = [Uri]$ServerUrl
if ($uri.Scheme -ne 'https' -or -not $uri.Host.EndsWith('.ts.net') -or
    $uri.UserInfo -or $uri.Query -or $uri.Fragment) {
    throw 'Use the private Tailscale HTTPS server URL.'
}
$logsUri = $ServerUrl.TrimEnd('/') + '/logs/events'

Add-Type -AssemblyName System.Net.Http
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes

$mutex = $null
$createdNew = $false
if (-not $Once) {
    $mutex = New-Object System.Threading.Mutex($true, 'Local\HexNewEraCorrectionWatcher', [ref]$createdNew)
    if (-not $createdNew) { exit 0 }
}

$httpHandler = New-Object System.Net.Http.HttpClientHandler
$httpClient = New-Object System.Net.Http.HttpClient($httpHandler)
$httpClient.Timeout = [TimeSpan]::FromSeconds(10)

function Get-AuthToken {
    try { return (Get-Content -LiteralPath $TokenFile -Raw -Encoding UTF8).Trim() } catch { return '' }
}

function Write-WatcherStatus {
    param([string]$State, [string]$Note = '')
    try {
        @{
            state = $State
            updatedAt = [DateTimeOffset]::UtcNow.ToString('o')
            note = $Note
        } | ConvertTo-Json | Set-Content -LiteralPath $StatusFile -Encoding UTF8
    } catch {}
}

function Get-ElementTextSafe {
    param([System.Windows.Automation.AutomationElement]$El)
    if ($null -eq $El) { return $null }
    try {
        if ($El.Current.IsPassword) { return $null }
        $vp = $null
        if ($El.TryGetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern, [ref]$vp)) {
            $val = $vp.Current.Value
            if ($null -ne $val) { return [string]$val }
        }
        $tp = $null
        if ($El.TryGetCurrentPattern([System.Windows.Automation.TextPattern]::Pattern, [ref]$tp)) {
            $val = $tp.DocumentRange.GetText(16384)
            if ($null -ne $val) { return [string]$val }
        }
    } catch {}
    return $null
}

function Get-Similarity {
    param([string]$A, [string]$B)
    $na = $A.ToLowerInvariant().Trim()
    $nb = $B.ToLowerInvariant().Trim()
    if ($na -eq $nb) { return 1.0 }
    if ($na.Length -lt 2 -or $nb.Length -lt 2) { return 0.0 }
    $ba = New-Object 'System.Collections.Generic.HashSet[string]'
    for ($i = 0; $i -lt $na.Length - 1; $i++) { [void]$ba.Add($na.Substring($i, 2)) }
    $bb = New-Object 'System.Collections.Generic.HashSet[string]'
    for ($i = 0; $i -lt $nb.Length - 1; $i++) { [void]$bb.Add($nb.Substring($i, 2)) }
    $inter = 0
    foreach ($g in $ba) { if ($bb.Contains($g)) { $inter++ } }
    return (2.0 * $inter) / ($ba.Count + $bb.Count)
}

function Send-OrSpoolEvent {
    param([hashtable]$EventObj)
    $json = ($EventObj | ConvertTo-Json -Depth 8 -Compress)
    $token = Get-AuthToken
    if ($token) {
        try {
            $req = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post, $logsUri)
            $req.Headers.Authorization = New-Object System.Net.Http.Headers.AuthenticationHeaderValue('Bearer', $token)
            $bodyJson = '{"events":[' + $json + ']}'
            $req.Content = New-Object System.Net.Http.StringContent($bodyJson, [Text.Encoding]::UTF8, 'application/json')
            $resp = $httpClient.SendAsync($req).GetAwaiter().GetResult()
            $ok = $resp.IsSuccessStatusCode
            $resp.Dispose()
            $req.Dispose()
            if ($ok) { return }
        } catch {}
    }
    try {
        Add-Content -LiteralPath $SpoolPath -Value $json -Encoding UTF8
    } catch {}
}

function Watch-AfterPaste {
    Start-Sleep -Milliseconds 300
    if (-not (Test-Path -LiteralPath $HistoryPath)) { return }
    try {
        $hist = Get-Content -LiteralPath $HistoryPath -Raw -Encoding UTF8 | ConvertFrom-Json
        if (-not $hist.entries -or $hist.entries.Count -eq 0) { return }
        $latest = $hist.entries[-1]
        $inserted = ([string]$latest.final_text).Trim()
        if ([string]::IsNullOrWhiteSpace($inserted)) { return }
        $rawText = ([string]$latest.raw_text).Trim()
        $appName = ([string]$latest.application)
        $histId = [long]$latest.id
    } catch { return }

    $focused = $null
    try { $focused = [System.Windows.Automation.AutomationElement]::FocusedElement } catch { return }
    $initialField = Get-ElementTextSafe -El $focused
    if ($null -eq $initialField) { return }

    $idx = $initialField.LastIndexOf($inserted)
    if ($idx -lt 0) { return }
    $prefix = $initialField.Substring(0, $idx)
    $suffix = $initialField.Substring($idx + $inserted.Length)

    $started = [DateTimeOffset]::UtcNow
    $lastCandidate = $null
    $lastSim = 0.0
    $lastEditMs = 0L

    foreach ($delayMs in @(1500, 2500, 3500, 4000, 3500)) {
        Start-Sleep -Milliseconds $delayMs
        $nowField = Get-ElementTextSafe -El $focused
        if ($null -eq $nowField) { break }
        if ([string]::IsNullOrWhiteSpace($nowField)) { break }
        if ($nowField -eq $initialField) { continue }

        $startPos = 0
        if ($prefix.Length -gt 0) {
            if ($nowField.StartsWith($prefix)) { $startPos = $prefix.Length }
            else { continue }
        }
        $endPos = $nowField.Length
        if ($suffix.Length -gt 0) {
            if (($nowField.Length - $startPos) -ge $suffix.Length -and $nowField.EndsWith($suffix)) {
                $endPos = $nowField.Length - $suffix.Length
            } else { continue }
        }
        if ($endPos -le $startPos) { continue }
        $cand = $nowField.Substring($startPos, $endPos - $startPos).Trim()
        if ([string]::IsNullOrWhiteSpace($cand) -or $cand -eq $inserted) { continue }

        # Ignore pure continuation typing after the dictated text.
        if ($cand.Length -gt $inserted.Length -and $cand.StartsWith($inserted)) {
            $nxt = $cand[$inserted.Length]
            if ([char]::IsWhiteSpace($nxt)) { continue }
        }

        $sim = Get-Similarity -A $inserted -B $cand
        if ($sim -ge 0.25 -and $sim -lt 0.9999 -and $cand.Length -le 2000) {
            $lastCandidate = $cand
            $lastSim = $sim
            $lastEditMs = [long]([DateTimeOffset]::UtcNow - $started).TotalMilliseconds
        }
    }

    if ($null -ne $lastCandidate -and $lastCandidate -ne $inserted) {
        $ev = @{
            event_type = 'client_correction'
            client_event_id = "newera:uia:$histId"
            ts = [DateTimeOffset]::UtcNow.ToString('yyyy-MM-ddTHH:mm:ss.fffZ')
            machine = 'newera'
            client = 'hex-desktop'
            history_id = $histId
            app = $appName
            trigger = 'uia_edit'
            raw_text = $rawText
            inserted_text = $inserted
            corrected_text = $lastCandidate
            before = if ($prefix.Length -gt 160) { $prefix.Substring($prefix.Length - 160) } else { $prefix }
            after = if ($suffix.Length -gt 160) { $suffix.Substring(0, 160) } else { $suffix }
            edit_delay_ms = $lastEditMs
            similarity = [math]::Round($lastSim, 3)
        }
        Send-OrSpoolEvent -EventObj $ev
        Write-WatcherStatus -State 'running' -Note "Logged UIA correction for history #$histId"
    }
}

try {
    if ($Once) {
        Write-WatcherStatus -State 'verified' -Note 'Single probe OK.'
        exit 0
    }

    $logDir = Split-Path -Parent $LiveLogPath
    $logFile = Split-Path -Leaf $LiveLogPath
    if (-not (Test-Path -LiteralPath $logDir)) {
        New-Item -ItemType Directory -Path $logDir -Force | Out-Null
    }
    $offset = if (Test-Path -LiteralPath $LiveLogPath) { (Get-Item -LiteralPath $LiveLogPath).Length } else { 0L }

    $signal = New-Object System.Threading.AutoResetEvent($false)
    $fsw = New-Object System.IO.FileSystemWatcher($logDir, $logFile)
    $fsw.NotifyFilter = [System.IO.NotifyFilters]::LastWrite -bor [System.IO.NotifyFilters]::Size
    $handler = [System.IO.FileSystemEventHandler]{ param($s, $e) try { [void]$signal.Set() } catch {} }
    $fsw.add_Changed($handler)
    $fsw.EnableRaisingEvents = $true

    Write-WatcherStatus -State 'running' -Note "Watching $LiveLogPath (0% idle CPU)"

    while ($true) {
        [void]$signal.WaitOne(30000)
        if (-not (Test-Path -LiteralPath $LiveLogPath)) { $offset = 0L; continue }
        $len = (Get-Item -LiteralPath $LiveLogPath).Length
        if ($len -lt $offset) { $offset = 0L }
        if ($len -eq $offset) { continue }

        $sawPaste = $false
        try {
            $fs = [System.IO.File]::Open($LiveLogPath, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
            try {
                [void]$fs.Seek($offset, [System.IO.SeekOrigin]::Begin)
                $sr = New-Object System.IO.StreamReader($fs, [Text.Encoding]::UTF8)
                while (-not $sr.EndOfStream) {
                    $line = $sr.ReadLine()
                    if ($line -and $line.Contains('"phase":"pasted"')) {
                        $sawPaste = $true
                    }
                }
                $offset = $fs.Position
            } finally {
                $fs.Dispose()
            }
        } catch {}

        if ($sawPaste) {
            Watch-AfterPaste
        }
    }
} finally {
    if ($fsw) { $fsw.Dispose() }
    if ($signal) { $signal.Dispose() }
    $httpClient.Dispose()
    $httpHandler.Dispose()
    if ($mutex -and $createdNew) {
        try { $mutex.ReleaseMutex() } catch {}
        $mutex.Dispose()
    }
}
