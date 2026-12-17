<#
.SYNOPSIS
  One-command unified Hex Mobile server setup (Cohere Transcribe + bundled hex-cleanup-qwen, NO Ollama required).

.DESCRIPTION
  1. Syncs the Python server environment (transcribe.cpp Vulkan wheel).
  2. Downloads prebuilt CUDA (NVIDIA) or Vulkan llama-server from official ggml-org/llama.cpp releases into server/native/llama-server/.
  3. Verifies or downloads Cohere Transcribe 2.0 (or Nano) and hex-cleanup-qwen GGUF.
  4. Configures server/.postprocess.json to provider="bundled", model="hex-cleanup-qwen".
#>
param(
    [ValidateSet("cohere_transcribe_2", "cohere_transcribe_2_nano", "parakeet_unified_en")]
    [string]$AsrModel = "cohere_transcribe_2",
    [ValidateSet("hex-cleanup-qwen", "hex-cleanup-gemma4", "hex-cleanup-gemma3")]
    [string]$CleanupModel = "hex-cleanup-qwen",
    [ValidateSet("auto", "cuda", "vulkan")]
    [string]$LlamaBackend = "auto",
    [switch]$ForceReinstallLlama,
    [switch]$SkipAsrDownload
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
$ServerDir = Join-Path $RepoRoot "server"
$NativeDir = Join-Path $ServerDir "native\llama-server"

function Test-NvidiaGpu {
    $nvidiaSmi = Get-Command "nvidia-smi" -ErrorAction SilentlyContinue
    if ($nvidiaSmi) {
        try {
            $out = & $nvidiaSmi.Source -L 2>$null
            if ($LASTEXITCODE -eq 0 -and ($out -join "`n").Trim().Length -gt 0) {
                return $true
            }
        } catch {
            # Fall through to WMI/CIM check
        }
    }
    try {
        $gpus = Get-CimInstance -ClassName Win32_VideoController -ErrorAction SilentlyContinue
        foreach ($gpu in $gpus) {
            if ($gpu.Name -match "NVIDIA" -or $gpu.AdapterCompatibility -match "NVIDIA") {
                return $true
            }
        }
    } catch {
        # Ignore CIM query errors on hosts without Win32_VideoController
    }
    return $false
}

Write-Host "=== 1. Syncing Python server dependencies (transcribe.cpp) ==="
Push-Location $ServerDir
try {
    & uv sync --python 3.12 --frozen
    if ($LASTEXITCODE -ne 0) { throw "uv sync failed" }
} finally {
    Pop-Location
}

Write-Host "=== 2. Ensuring bundled llama-server binary (backend: $LlamaBackend) ==="
$effectiveBackend = $LlamaBackend
if ($effectiveBackend -eq "auto") {
    if (Test-NvidiaGpu) {
        $effectiveBackend = "cuda"
        Write-Host "NVIDIA GPU detected -> selecting CUDA llama-server build."
    } else {
        $effectiveBackend = "vulkan"
        Write-Host "No NVIDIA GPU detected -> selecting Vulkan llama-server build."
    }
} else {
    Write-Host "Using requested llama-server backend: $effectiveBackend"
}

$LlamaExe = Join-Path $NativeDir "llama-server.exe"
$CudaDll = Join-Path $NativeDir "ggml-cuda.dll"
$hasLlamaExe = Test-Path -LiteralPath $LlamaExe
$hasCudaDll = Test-Path -LiteralPath $CudaDll
$hasCudartDll = $false
if (Test-Path -LiteralPath $NativeDir) {
    $hasCudartDll = @(Get-ChildItem -Path $NativeDir -Filter "cudart64_*.dll" -File -ErrorAction SilentlyContinue).Count -gt 0
}

$needsInstall = $ForceReinstallLlama -or (-not $hasLlamaExe)
if (-not $needsInstall) {
    if ($effectiveBackend -eq "cuda" -and (-not $hasCudaDll -or -not $hasCudartDll)) {
        Write-Host "Existing llama-server install is missing CUDA DLLs (e.g. older Vulkan build); replacing with CUDA build..."
        $needsInstall = $true
    } elseif ($effectiveBackend -eq "vulkan" -and $hasCudaDll) {
        Write-Host "Existing llama-server install is a CUDA build; replacing with Vulkan build..."
        $needsInstall = $true
    }
}

if ($needsInstall) {
    $releases = Invoke-RestMethod -Uri "https://api.github.com/repos/ggml-org/llama.cpp/releases?per_page=10" -Headers @{ "User-Agent" = "hex-mobile-setup" }
    $assetsToDownload = @()

    if ($effectiveBackend -eq "cuda") {
        $llamaAsset = $null
        $cudartAsset = $null
        # Prefer CUDA 12.4 x64 build + matching cudart runtime from the same release
        foreach ($rel in $releases) {
            $lm = $rel.assets | Where-Object { $_.name -match "^llama-.*-bin-win-cuda-12\.4-x64\.zip$" } | Select-Object -First 1
            $cm = $rel.assets | Where-Object { $_.name -eq "cudart-llama-bin-win-cuda-12.4-x64.zip" } | Select-Object -First 1
            if ($lm -and $cm) {
                $llamaAsset = $lm
                $cudartAsset = $cm
                break
            }
        }
        # Fallback: match any win-cuda-<ver>-x64 build with matching cudart in the same release
        if (-not $llamaAsset) {
            foreach ($rel in $releases) {
                foreach ($cand in $rel.assets) {
                    if ($cand.name -match "^llama-.*-bin-win-cuda-([0-9]+\.[0-9]+)-x64\.zip$") {
                        $cudaVer = $Matches[1]
                        $cm = $rel.assets | Where-Object { $_.name -eq "cudart-llama-bin-win-cuda-$cudaVer-x64.zip" } | Select-Object -First 1
                        if ($cm) {
                            $llamaAsset = $cand
                            $cudartAsset = $cm
                            break
                        }
                    }
                }
                if ($llamaAsset) { break }
            }
        }

        if ($llamaAsset -and $cudartAsset) {
            $assetsToDownload = @($llamaAsset, $cudartAsset)
        } elseif ($LlamaBackend -eq "auto") {
            Write-Warning "Could not find matching win-cuda-x64 + cudart assets in recent ggml-org/llama.cpp releases; falling back to Vulkan."
            $effectiveBackend = "vulkan"
        } else {
            throw "Could not find matching win-cuda-x64 and cudart release assets in ggml-org/llama.cpp"
        }
    }

    if ($effectiveBackend -eq "vulkan") {
        $vulkanAsset = $null
        foreach ($rel in $releases) {
            $match = $rel.assets | Where-Object { $_.name -match "bin-win-vulkan-x64\.zip$" } | Select-Object -First 1
            if ($match) { $vulkanAsset = $match; break }
        }
        if (-not $vulkanAsset) { throw "Could not find win-vulkan-x64 release asset in ggml-org/llama.cpp" }
        $assetsToDownload = @($vulkanAsset)
    }

    $stageDir = Join-Path ([System.IO.Path]::GetTempPath()) ("hex-llama-setup-" + [guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Force -Path $stageDir | Out-Null
    try {
        $downloadedZips = @()
        foreach ($asset in $assetsToDownload) {
            $zipPath = Join-Path $stageDir $asset.name
            Write-Host "Downloading $($asset.name) ($([math]::Round($asset.size / 1MB, 1)) MB)..."
            & curl.exe -fSL -o $zipPath $asset.browser_download_url
            if ($LASTEXITCODE -ne 0) { throw "Failed to download $($asset.name)" }
            $downloadedZips += $zipPath
        }

        if (Test-Path -LiteralPath $NativeDir) {
            Remove-Item -LiteralPath $NativeDir -Recurse -Force
        }
        New-Item -ItemType Directory -Force -Path $NativeDir | Out-Null

        foreach ($zipPath in $downloadedZips) {
            Expand-Archive -LiteralPath $zipPath -DestinationPath $NativeDir -Force
        }

        # Flatten nested folder if an archive unpacked into a subdirectory
        if (-not (Test-Path -LiteralPath $LlamaExe)) {
            $found = Get-ChildItem -Path $NativeDir -Filter "llama-server.exe" -Recurse | Select-Object -First 1
            if (-not $found) { throw "llama-server.exe not found inside unpacked archive" }
            Get-ChildItem -Path $found.DirectoryName | Move-Item -Destination $NativeDir -Force
        }
        if ($effectiveBackend -eq "cuda") {
            if (-not (Test-Path -LiteralPath $CudaDll)) {
                $foundCuda = Get-ChildItem -Path $NativeDir -Filter "ggml-cuda.dll" -Recurse | Select-Object -First 1
                if ($foundCuda -and $foundCuda.DirectoryName -ne $NativeDir) {
                    Get-ChildItem -Path $foundCuda.DirectoryName | Move-Item -Destination $NativeDir -Force
                }
            }
            $cudartCheck = @(Get-ChildItem -Path $NativeDir -Filter "cudart64_*.dll" -File -ErrorAction SilentlyContinue)
            if ($cudartCheck.Count -eq 0) {
                $foundCudart = Get-ChildItem -Path $NativeDir -Filter "cudart64_*.dll" -Recurse -File -ErrorAction SilentlyContinue | Select-Object -First 1
                if ($foundCudart -and $foundCudart.DirectoryName -ne $NativeDir) {
                    Get-ChildItem -Path $foundCudart.DirectoryName | Move-Item -Destination $NativeDir -Force
                }
            }
            if (-not (Test-Path -LiteralPath $CudaDll)) {
                throw "ggml-cuda.dll not found inside unpacked CUDA archive"
            }
        }
        Write-Host "Installed bundled $effectiveBackend llama-server -> $LlamaExe"
    } finally {
        if (Test-Path -LiteralPath $stageDir) {
            Remove-Item -LiteralPath $stageDir -Recurse -Force -ErrorAction SilentlyContinue
        }
    }
} else {
    Write-Host "Bundled $effectiveBackend llama-server already installed at $LlamaExe"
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
