param(
    [ValidateSet("qwen3-1.7b-v2", "gemma4-e2b-v2", "gemma3-1b")]
    [string]$Model = "qwen3-1.7b-v2",
    [string]$Tag = "cleanup-model-v2",
    [string]$Repo = "nosabecom/hexmobileapp"
)

$ErrorActionPreference = "Stop"

$DestDir = Join-Path $PSScriptRoot "..\server\models\cleanup\$Model"
New-Item -ItemType Directory -Force -Path $DestDir | Out-Null

switch ($Model) {
    "qwen3-1.7b-v2" {
        $OllamaName = "hex-cleanup-qwen"
        $Patterns = @("Qwen3-1.7B.Q4_K_M.gguf", "Modelfile.qwen3-1.7b-v2")
        $ModelfileAsset = "Modelfile.qwen3-1.7b-v2"
    }
    "gemma3-1b" {
        $OllamaName = "hex-cleanup-gemma3"
        $Patterns = @("gemma-3-1b-it.Q8_0.gguf", "Modelfile.gemma3-1b")
        $ModelfileAsset = "Modelfile.gemma3-1b"
    }
    "gemma4-e2b-v2" {
        $OllamaName = "hex-cleanup-gemma4"
        $Patterns = @("gemma-4-E2B-it.Q4_K_M.gguf.part00", "gemma-4-E2B-it.Q4_K_M.gguf.part01", "Modelfile.gemma4-e2b-v2")
        $ModelfileAsset = "Modelfile.gemma4-e2b-v2"
    }
}

Write-Host "Downloading $Model from GitHub release $Repo@$Tag -> $DestDir ..."
foreach ($p in $Patterns) {
    gh release download $Tag --repo $Repo --pattern $p --dir $DestDir --clobber
}

if ($Model -eq "gemma4-e2b-v2") {
    $part0 = Join-Path $DestDir "gemma-4-E2B-it.Q4_K_M.gguf.part00"
    $part1 = Join-Path $DestDir "gemma-4-E2B-it.Q4_K_M.gguf.part01"
    $joined = Join-Path $DestDir "gemma-4-E2B-it.Q4_K_M.gguf"
    Write-Host "Reassembling Gemma 4 E2B GGUF parts..."
    $out = [System.IO.File]::Create($joined)
    try {
        foreach ($src in @($part0, $part1)) {
            $in = [System.IO.File]::OpenRead($src)
            try { $in.CopyTo($out) } finally { $in.Dispose() }
        }
    } finally {
        $out.Dispose()
    }
    Remove-Item -LiteralPath $part0, $part1 -Force
}

Copy-Item -LiteralPath (Join-Path $DestDir $ModelfileAsset) -Destination (Join-Path $DestDir "Modelfile") -Force

Write-Host "Creating Ollama model '$OllamaName'..."
Push-Location $DestDir
try {
    ollama create $OllamaName -f Modelfile
} finally {
    Pop-Location
}

Write-Host ""
Write-Host "Done! '$OllamaName' is ready in Ollama."
Write-Host "Open Hex Mobile -> Transcript cleanup -> pick 'Hex Cleanup ($OllamaName:latest)'."
