[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$ServerUrl,
    [Parameter(Mandatory)][string]$TokenFile,
    [string]$SettingsPath,
    [string]$ConfigPath,
    [string]$StatusFile,
    [switch]$SyncHistory
)

$ErrorActionPreference = 'Stop'
if (-not $StatusFile) { $StatusFile = Join-Path $PSScriptRoot 'newera-sync-status.json' }
try {
    $uri = [Uri]$ServerUrl
    if ($uri.Scheme -ne 'https' -or -not $uri.Host.EndsWith('.ts.net') -or
        $uri.UserInfo -or $uri.Query -or $uri.Fragment) {
        throw 'Use the private Tailscale HTTPS server URL.'
    }
    if (-not $SettingsPath) {
        $candidates = @(
            (Join-Path $env:APPDATA 'hex\settings.json'),
            (Join-Path $env:LOCALAPPDATA 'hex\settings.json'),
            (Join-Path $env:USERPROFILE '.config\hex\settings.json')
        )
        $existing = @($candidates | Where-Object { Test-Path -LiteralPath $_ })
        if ($existing.Count -ne 1) { throw 'Specify -SettingsPath for the Hex settings.json used on NewEra.' }
        $SettingsPath = $existing[0]
    }
    if ((Get-Item -LiteralPath $SettingsPath).Length -gt 4MB) { throw 'Desktop settings file is too large.' }
    Write-Verbose 'Reading desktop text settings'
    $settings = Get-Content -LiteralPath $SettingsPath -Raw -Encoding UTF8 | ConvertFrom-Json
    if (-not $settings.dictation_processing -and -not $settings.text_replacements) {
        throw 'This file does not contain Hex dictation customizations.'
    }
    # Export text settings and the user's transformation bundle, excluding provider settings and prompts.
    $processing = $settings.dictation_processing
    $allModes = @($processing.default_mode) + @($processing.modes)
    $safeModes = @()
    foreach ($mode in $allModes) {
        if ($null -eq $mode) { continue }
        $safeRules = @()
        foreach ($rule in $mode.replacements) {
            $safeRules += @{ matched_phrase = [string]$rule.matched_phrase; output = [string]$rule.output }
        }
        $safeModes += @{
            name = [string]$mode.name
            replacements = @($safeRules)
            transformations = @($mode.transformations | Where-Object { $null -ne $_ })
            post_processing = @{ enabled = [bool]$mode.post_processing.enabled }
        }
    }
    $legacy = @()
    foreach ($rule in $settings.text_replacements) {
        $legacy += @{ matched_phrase = [string]$rule.matched_phrase; output = [string]$rule.output }
    }
    $payload = @{ text_replacements = @($legacy) }
    # Shared vocabulary is separate from mode corrections in current desktop Hex.
    # Export only its text fields; the server supplies aliases to older mobile builds.
    $payload.vocabulary = @($settings.vocabulary | Where-Object { $null -ne $_ } | ForEach-Object {
        if ($_ -is [string]) { $_ }
        else { @{ term = $_.term; sounds_like = @($_.sounds_like | Where-Object { $null -ne $_ }) } }
    })
    if (-not $ConfigPath) {
        $configRoot = Join-Path $env:USERPROFILE '.config\hex'
        $configs = @(@('hex.config.ts', 'hex.config.js') | ForEach-Object { Join-Path $configRoot $_ } | Where-Object { Test-Path -LiteralPath $_ })
        if ($configs.Count -gt 1) { throw 'Keep only one Hex config file.' }
        if ($configs.Count -eq 1) { $ConfigPath = $configs[0] }
    }
    if ($ConfigPath) {
        Write-Verbose 'Bundling desktop transformations'
        $bundleTool = Join-Path (Split-Path $PSScriptRoot) 'sync\bundle.mjs'
        $bundleFile = Join-Path $PSScriptRoot 'newera-transformations.js'
        & node $bundleTool $ConfigPath $bundleFile 2>$null
        if ($LASTEXITCODE -ne 0) { throw 'Could not compile Hex transformations.' }
        # Get-Content adds filesystem metadata to strings in Windows PowerShell 5.1;
        # serializing that metadata can traverse an enormous provider object graph.
        $payload.script = [IO.File]::ReadAllText($bundleFile, [Text.Encoding]::UTF8)
        # Read Hex's own catalog. Compiling does not execute custom code on NewEra.
        $catalogPath = Join-Path (Split-Path $SettingsPath) 'personal-commands.json'
        $catalog = Get-Content -LiteralPath $catalogPath -Raw -Encoding UTF8 | ConvertFrom-Json
        if ($catalog.lastReloadError) { throw 'Fix the desktop config reload error before syncing.' }
        $payload.script_ids = @($catalog.transformations | ForEach-Object { [string]$_.id })
    }
    if ($safeModes.Count -gt 0) {
        $otherModes = @()
        if ($safeModes.Count -gt 1) { $otherModes = @($safeModes[1..($safeModes.Count - 1)]) }
        $payload.dictation_processing = @{ default_mode = $safeModes[0]; modes = @($otherModes) }
    }
    $token = (Get-Content -LiteralPath $TokenFile -Raw).Trim()
    $body = [Text.Encoding]::UTF8.GetBytes(($payload | ConvertTo-Json -Depth 30 -Compress))
    Write-Verbose 'Publishing snapshot to private server'
    $response = Invoke-RestMethod -Method Put -Uri ($ServerUrl.TrimEnd('/') + '/customizations') `
        -Headers @{ Authorization = "Bearer $token" } -ContentType 'application/json' -Body $body -TimeoutSec 20 -UseBasicParsing
    @{ ok = $true; checkedAt = [DateTimeOffset]::UtcNow.ToString('o'); revision = $response.revision } |
        ConvertTo-Json | Set-Content -LiteralPath $StatusFile -Encoding UTF8
    Write-Verbose 'Snapshot published'

    # Optional incremental history + spooled correction upload for fine-tuning corpus (opt-in via -SyncHistory).
    # Runs in an isolated try/catch so it never disrupts customization sync.
    if ($SyncHistory) {
    try {
        $logsUri = $ServerUrl.TrimEnd('/') + '/logs/events'
        $historyPath = Join-Path (Split-Path $SettingsPath) 'history.json'
        $cursorPath = Join-Path $PSScriptRoot 'newera-history-cursor.json'
        $lastSyncedId = 0L
        if (Test-Path -LiteralPath $cursorPath) {
            try {
                $cur = Get-Content -LiteralPath $cursorPath -Raw -Encoding UTF8 | ConvertFrom-Json
                if ($null -ne $cur.last_id) { $lastSyncedId = [long]$cur.last_id }
            } catch {}
        }

        if (Test-Path -LiteralPath $historyPath) {
            $hist = Get-Content -LiteralPath $historyPath -Raw -Encoding UTF8 | ConvertFrom-Json
            $entries = @($hist.entries | Where-Object { $null -ne $_ -and [long]$_.id -gt $lastSyncedId } | Sort-Object { [long]$_.id })
            if ($entries.Count -gt 0) {
                $events = New-Object System.Collections.Generic.List[object]
                $prev = $null
                foreach ($e in $entries) {
                    $eid = [long]$e.id
                    $tsMs = if ($null -ne $e.timestamp_ms) { [long]$e.timestamp_ms } else { [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() }
                    $tsIso = [DateTimeOffset]::FromUnixTimeMilliseconds($tsMs).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ss.fffZ')
                    $rawText = [string]$e.raw_text
                    $finalText = if ($null -ne $e.final_text) { [string]$e.final_text } else { $rawText }
                    $appName = if ($null -ne $e.application) { [string]$e.application } else { '' }
                    $modelName = if ($null -ne $e.model) { [string]$e.model } else { '' }
                    $profile = if ($null -ne $e.processing -and $null -ne $e.processing.profile) { [string]$e.processing.profile } else { '' }
                    if (-not [string]::IsNullOrWhiteSpace($rawText) -or -not [string]::IsNullOrWhiteSpace($finalText)) {
                        $events.Add(@{
                            event_type = 'client_transcription'
                            client_event_id = "newera:history:$eid"
                            ts = $tsIso
                            recorded_at_ms = $tsMs
                            machine = 'newera'
                            client = 'hex-desktop'
                            history_id = $eid
                            kind = if ($null -ne $e.kind) { [string]$e.kind } else { 'dictation' }
                            app = $appName
                            asr_model = $modelName
                            mode = $profile
                            raw_text = $rawText
                            final_text = $finalText
                            audio_ms = if ($null -ne $e.audio_ms) { [int]$e.audio_ms } else { 0 }
                            inference_ms = if ($null -ne $e.inference_ms) { [int]$e.inference_ms } else { 0 }
                            total_ms = if ($null -ne $e.total_ms) { [int]$e.total_ms } else { 0 }
                        })

                        # Detect quick back-to-back re-dictation corrections in the same app.
                        if ($null -ne $prev -and $appName -eq $prev.app -and ($tsMs - $prev.tsMs) -gt 0 -and ($tsMs - $prev.tsMs) -le 12000) {
                            $a = $prev.final.Trim()
                            $b = $finalText.Trim()
                            if ($a.Length -ge 6 -and $b.Length -ge 6 -and $a -ne $b) {
                                $wa = @([regex]::Matches($a.ToLowerInvariant(), "[a-z0-9']+") | ForEach-Object { $_.Value })
                                $wb = @([regex]::Matches($b.ToLowerInvariant(), "[a-z0-9']+") | ForEach-Object { $_.Value })
                                if ($wa.Count -ge 2 -and $wb.Count -ge 2) {
                                    $sa = New-Object 'System.Collections.Generic.HashSet[string]'
                                    foreach ($w in $wa) { [void]$sa.Add($w) }
                                    $sb = New-Object 'System.Collections.Generic.HashSet[string]'
                                    foreach ($w in $wb) { [void]$sb.Add($w) }
                                    $inter = 0
                                    foreach ($w in $sa) { if ($sb.Contains($w)) { $inter++ } }
                                    $dice = (2.0 * $inter) / ($sa.Count + $sb.Count)
                                    if ($dice -ge 0.45 -and $dice -lt 0.999) {
                                        $events.Add(@{
                                            event_type = 'client_correction'
                                            client_event_id = "newera:redict:$($prev.id):$eid"
                                            ts = $tsIso
                                            machine = 'newera'
                                            client = 'hex-desktop'
                                            history_id = $eid
                                            app = $appName
                                            trigger = 'redictation'
                                            raw_text = $prev.raw
                                            inserted_text = $a
                                            corrected_text = $b
                                            edit_delay_ms = ($tsMs - $prev.tsMs)
                                            similarity = [math]::Round($dice, 3)
                                        })
                                    }
                                }
                            }
                        }
                        $prev = @{ id = $eid; tsMs = $tsMs; app = $appName; raw = $rawText; final = $finalText }
                    }
                }

                # Upload in batches of 200 and advance cursor only after server accepts.
                $batchSize = 200
                $allOk = $true
                for ($i = 0; $i -lt $events.Count; $i += $batchSize) {
                    $endIdx = [math]::Min($events.Count - 1, $i + $batchSize - 1)
                    $slice = @($events[$i..$endIdx])
                    $evBody = [Text.Encoding]::UTF8.GetBytes((@{ events = $slice } | ConvertTo-Json -Depth 10 -Compress))
                    $null = Invoke-RestMethod -Method Post -Uri $logsUri `
                        -Headers @{ Authorization = "Bearer $token" } -ContentType 'application/json' -Body $evBody -TimeoutSec 20 -UseBasicParsing
                }
                if ($allOk) {
                    $maxId = [long]$entries[-1].id
                    @{ last_id = $maxId; updatedAt = [DateTimeOffset]::UtcNow.ToString('o') } |
                        ConvertTo-Json | Set-Content -LiteralPath $cursorPath -Encoding UTF8
                }
            }
        }

        # Flush any spooled UIA correction events written while Godseye was offline.
        $spoolPath = Join-Path $PSScriptRoot 'newera-corrections-spool.jsonl'
        if (Test-Path -LiteralPath $spoolPath) {
            $lines = @(Get-Content -LiteralPath $spoolPath -Encoding UTF8 | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
            if ($lines.Count -gt 0) {
                $parsed = New-Object System.Collections.Generic.List[object]
                foreach ($line in $lines) {
                    try { $parsed.Add(($line | ConvertFrom-Json)) } catch {}
                }
                if ($parsed.Count -gt 0) {
                    $spBody = [Text.Encoding]::UTF8.GetBytes((@{ events = @($parsed) } | ConvertTo-Json -Depth 10 -Compress))
                    $null = Invoke-RestMethod -Method Post -Uri $logsUri `
                        -Headers @{ Authorization = "Bearer $token" } -ContentType 'application/json' -Body $spBody -TimeoutSec 20 -UseBasicParsing
                }
                Remove-Item -LiteralPath $spoolPath -Force -ErrorAction SilentlyContinue
            }
        }
    } catch {
        # Best-effort telemetry; never fail customization sync.
        Write-Verbose 'History/correction upload deferred until next sync.'
    }
    }
} catch {
    # Do not log exception objects: an HTTP failure may contain request credentials or body text.
    @{ ok = $false; checkedAt = [DateTimeOffset]::UtcNow.ToString('o');
        error = 'Sync failed. Check the settings path, token file, server version and Tailscale connection.' } |
        ConvertTo-Json | Set-Content -LiteralPath $StatusFile -Encoding UTF8
    Write-Error 'NewEra customization sync failed. The last successful snapshot is preserved.'
    exit 1
}
