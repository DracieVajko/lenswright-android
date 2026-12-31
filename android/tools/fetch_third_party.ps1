<# fetch_third_party.ps1 — clones the C++ sources outside git (requires the .gitignore exception).
Run once (from the repo root or android/):
  powershell -ExecutionPolicy Bypass -File android/tools/fetch_third_party.ps1
#>
$ErrorActionPreference = "Stop"
$androidRoot = Split-Path -Parent $PSScriptRoot
$cpp = Join-Path $androidRoot "app\src\main\cpp\third_party"
New-Item -ItemType Directory -Force -Path $cpp | Out-Null
function Invoke-Git {
  git -c core.longpaths=true -c advice.detachedHead=false @args
  if ($LASTEXITCODE -ne 0) { throw "git $args failed" }
}
if (!(Test-Path (Join-Path $cpp "whisper.cpp\include\whisper.h"))) {
  Invoke-Git clone --depth 1 --branch v1.9.5 `
    https://github.com/ggerganov/whisper.cpp `
    (Join-Path $cpp "whisper.cpp")
} else {
  Write-Host "whisper.cpp already present, skipping."
}
# llama.cpp + libmtmd power caption/chat (:smolvlm module).
# Pinned to the commit used by CI (fae9ac561f7c20b320d89103be67372381485653).
$llamaCommit = "fae9ac561f7c20b320d89103be67372381485653"
$llama = Join-Path (Split-Path -Parent $PSScriptRoot) "third_party\llama.cpp"
$current = if (Test-Path (Join-Path $llama ".git")) { git -C $llama rev-parse --verify --quiet HEAD }
if ($current -ne $llamaCommit -or !(Test-Path (Join-Path $llama "include\llama.h"))) {
  if (Test-Path $llama) {
    Write-Host "llama.cpp is incomplete or another version ($current), fetching it again."
    Remove-Item $llama -Recurse -Force
  }
  # Only the pinned commit: the whole history is hundreds of megabytes. Some paths
  # in it are longer than Windows allows by default, hence core.longpaths.
  Invoke-Git init --quiet $llama
  Invoke-Git -C $llama config core.longpaths true
  Invoke-Git -C $llama fetch --depth 1 https://github.com/ggml-org/llama.cpp $llamaCommit
  Invoke-Git -C $llama checkout --quiet FETCH_HEAD
} else {
  Write-Host "llama.cpp already present at pinned commit, skipping."
}
# libmp3lame (LGPL) powers the MP3 presets: Android has no MP3 encoder.
$lame = Join-Path (Split-Path -Parent $PSScriptRoot) "third_party\lame"
if (!(Test-Path (Join-Path $lame "libmp3lame\lame.c"))) {
  $tgz = Join-Path $env:TEMP "lame-3.100.tar.gz"
  New-Item -ItemType Directory -Force -Path (Split-Path -Parent $lame) | Out-Null
  curl.exe -sS -L --max-time 900 -o $tgz "https://downloads.sourceforge.net/project/lame/lame/3.100/lame-3.100.tar.gz"
  if ($LASTEXITCODE -ne 0) { throw "lame download failed" }
  $tmp = Join-Path $env:TEMP "lame-extract"
  New-Item -ItemType Directory -Force -Path $tmp | Out-Null
  tar.exe -xzf $tgz -C $tmp
  if ($LASTEXITCODE -ne 0) { throw "lame archive is damaged" }
  Move-Item (Join-Path $tmp "lame-3.100") $lame -Force
  Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue
} else {
  Write-Host "libmp3lame already present, skipping."
}
