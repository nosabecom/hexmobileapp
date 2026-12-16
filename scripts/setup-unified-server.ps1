<#
.SYNOPSIS
  One-command unified Hex Mobile server setup (Cohere Transcribe + bundled hex-cleanup-qwen, NO Ollama required).

.DESCRIPTION
  1. Syncs the Python server environment (transcribe.cpp Vulkan wheel).
  2. Downloads prebuilt Vulkan llama-server from official ggml-org/llama.cpp releases into server/native/llama-server/.
  3. Verifies or downloads Cohere Transcribe 2.0 (or Nano) and hex-cleanup-qwen GGUF.
  4. Configures server/.postprocess.json to provider="bundled", model="hex-cleanup-qwen".
#>
param(
    [ValidateSet("cohere_transcribe_2", "cohere_transcribe_2_nano", "parakeet_unified_en")]
    [string]$AsrModel = "cohere_transcribe_2",
    [ValidateSet("hex-cleanup-qwen", "hex-cleanup-gemma4", "hex-cleanup-gemma3")]
    [string]$CleanupModel = "hex-cleanup-qwen",
    [switch]$SkipAsrDownload
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
$ServerDir = Join-Path $RepoRoot "server"
$NativeDir = Join-Path $ServerDir "native\llama-server"

Write-Host "=== 1. Syncing Python server dependencies (transcribe.cpp) ==="
Push-Location $ServerDir
try {
    & uv sync --python 3.12 --frozen
    if ($LASTEXITCODE -ne 0) { throw "uv sync failed" }
} finally {
    Pop-Location
}

Write-Host "=== 2. Ensuring bundled Vulkan llama-server binary ==="
$LlamaExe = Join-Path $NativeDir "llama-server.exe"
if (-not (Test-Path -LiteralPath $LlamaExe)) {
    New-Item -ItemType Directory -Force -Path $NativeDir | Out-Null
    $releases = Invoke-RestMethod -Uri "https://api.github.com/repos/ggml-org/llama.cpp/releases?per_page=15" -Headers @{ "User-Agent" = "hex-mobile-setup" }
    $asset = $null
    foreach ($rel in $releases) {
        $match = $rel.assets | Where-Object { $_.name -match "bin-win-vulkan-x64\.zip$" } | Select-Object -First 1
        if ($match) { $asset = $match; break }
    }
    if (-not $asset) { throw "Could not find win-vulkan-x64 release asset in ggml-org/llama.cpp" }
    $zipPath = Join-Path $NativeDir $asset.name
    Write-Host "Downloading $($asset.name) ($([math]::Round($asset.size / 1MB, 1)) MB)..."
    & curl.exe -fSL -o $zipPath $asset.browser_download_url
    if ($LASTEXITCODE -ne 0) { throw "Failed to download llama.cpp Vulkan zip" }
    Expand-Archive -Path $zipPath -DestinationPath $NativeDir -Force
    Remove-Item -LiteralPath $zipPath -Force
    # Flatten nested folder if the archive unpacked into a subdirectory
    if (-not (Test-Path -LiteralPath $LlamaExe)) {
        $found = Get-ChildItem -Path $NativeDir -Filter "llama-server.exe" -Recurse | Select-Object -First 1
        if (-not $found) { throw "llama-server.exe not found inside unpacked archive" }
        Get-ChildItem -Path $found.DirectoryName | Move-Item -Destination $NativeDir -Force
    }
    Write-Host "Installed bundled llama-server -> $LlamaExe"
} else {
    Write-Host "Bundled llama-server already installed at $LlamaExe"
}

Write-Host "=== 3. Checking ASR model ($AsrModel) & bundled cleanup GGUF ($CleanupModel) ==="
$Py = Join-Path $ServerDir ".venv\Scripts\python.exe"
if (-not $SkipAsrDownload) {
    & $Py -c "import sys; sys.path.insert(0, r'$ServerDir'); from model_store import ModelStore; s = ModelStore(r'$ServerDir\models', 'vulkan'); m = s.definition('$AsrModel'); print('ASR installed:', s.installed(m)); (None if s.installed(m) else s.download('$AsrModel'))"
}

& $Py -c @"
import sys
sys.path.insert(0, r'$ServerDir')
from cleanup_runtime import BundledCleanupRuntime
rt = BundledCleanupRuntime(models_dir=r'$ServerDir\models', backend='vulkan', server_root=r'$ServerDir')
entry = rt.definition('$CleanupModel')
if rt.is_installed('$CleanupModel'):
    print('Bundled cleanup GGUF already verified:', rt.model_path(entry))
else:
    print('Downloading', entry['id'], 'from Hugging Face (set HF_TOKEN if repo is private)...')
    rt.download_model('$CleanupModel')
    import time
    while True:
        st = rt._download_progress.get(entry['id'])
        if st is None and rt.is_installed('$CleanupModel'):
            print('Downloaded & verified:', rt.model_path(entry))
            break
        if st and 'failed' in st.lower():
            raise SystemExit(st)
        time.sleep(1)
"@

Write-Host "=== 4. Activating unified bundled provider in server/.postprocess.json ==="
& $Py -c @"
import sys
sys.path.insert(0, r'$ServerDir')
from postprocess import PostProcessor
pp = PostProcessor(r'$ServerDir\.postprocess.json', models_dir=r'$ServerDir\models', backend='vulkan')
cfg = pp.update({'provider': 'bundled', 'model': '$CleanupModel', 'system_prompt': ''})
print('Active postprocess config:', cfg['provider'], cfg['model'], 'ready=', cfg['ai_configured'])
"@

Write-Host ""
Write-Host "Unified Hex Mobile server is ready! Start it with:"
Write-Host "  .\scripts\start-server.ps1"
