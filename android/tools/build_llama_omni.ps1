# Build OpenBMB's llama.cpp-omni (LES / MiniCPM-V 4.7 35B-A3B) for Android
# arm64-v8a and package llama-mtmd-cli as jniLibs/arm64-v8a/libllamomni.so.
#
# Verified 2026-12-09 with NDK 27.3.13750724 and SDK CMake 3.22.1:
#   static, stripped binary 7.01 MB, NEEDED libm/libdl/libc only.
#
# Two source changes from tools/patches:
# - llama-omni-android-fnocache: a portability guard for F_NOCACHE (macOS-only);
#   without it the Android build fails in llama-moe-slot.cpp.
# - llama-omni-arm-bf16: NEON code for BF16 weights. Upstream multiplies them one
#   number at a time on ARM, so Qwen3-ASR BF16 looked frozen.
#
# Usage (from android/):
#   powershell -ExecutionPolicy Bypass -File tools/build_llama_omni.ps1
param(
    [string]$RepoUrl = "https://github.com/OpenBMB/llama.cpp-omni.git",
    [string]$Commit = "a64932ec615e1463158129feaf2f0752d0c07a2e",
    [string]$WorkDir = "$env:TEMP\lenswright-llama-omni",
    [string]$OutDir = "app/src/main/jniLibs/arm64-v8a"
)

$ErrorActionPreference = "Stop"
$sdk = "$env:LOCALAPPDATA\Android\Sdk"
$cmakeBin = Get-ChildItem "$sdk\cmake" -Directory | Sort-Object Name -Descending |
    Select-Object -First 1 | ForEach-Object { Join-Path $_.FullName "bin" }
$ndk = Get-ChildItem "$sdk\ndk" -Directory | Sort-Object Name -Descending |
    Select-Object -First 1 | ForEach-Object { $_.FullName }
if (-not $cmakeBin -or -not $ndk) { throw "Android SDK CMake or NDK not found" }

if (-not (Test-Path (Join-Path $WorkDir ".git"))) {
    New-Item -ItemType Directory -Force $WorkDir | Out-Null
    git clone --filter=blob:none --no-checkout $RepoUrl $WorkDir
}
git -C $WorkDir fetch --depth 1 origin $Commit
git -C $WorkDir checkout --force $Commit
if ($LASTEXITCODE -ne 0) { throw "llama.cpp-omni $Commit could not be checked out" }
foreach ($name in "llama-omni-android-fnocache.patch", "llama-omni-arm-bf16.patch") {
    $patch = Join-Path $PSScriptRoot "patches\$name"
    git -C $WorkDir apply $patch
    if ($LASTEXITCODE -ne 0) { throw "$name does not apply" }
}

$strip = Join-Path $ndk "toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe"
New-Item -ItemType Directory -Force $OutDir | Out-Null

# Without this the program contains the full path of $WorkDir (with the user name)
# and its SHA-256 is different on every computer.
$source = (Get-Item $WorkDir).FullName.Replace("\", "/")
$flags = "-ffile-prefix-map=$source=."

# ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES aligns the file for phones with 16 kB memory pages.
# The plain build runs on every arm64 phone. The second one uses the dot product
# and FP16 instructions; MiniCpmEngine picks it when /proc/cpuinfo lists them.
foreach ($variant in @{ Name = "libllamomni.so"; Arch = "" }, @{ Name = "libllamomni_v82.so"; Arch = "armv8.2-a+dotprod+fp16" }) {
$build = Join-Path $WorkDir "build-$($variant.Name)"
& "$cmakeBin\cmake.exe" -S $WorkDir -B $build -G Ninja `
    -DCMAKE_MAKE_PROGRAM="$cmakeBin\ninja.exe" `
    -DCMAKE_TOOLCHAIN_FILE="$ndk\build\cmake\android.toolchain.cmake" `
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 `
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON `
    "-DCMAKE_C_FLAGS=$flags" "-DCMAKE_CXX_FLAGS=$flags" `
    -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF `
    -DLLAMA_CURL=OFF -DLLAMA_OPENSSL=OFF -DGGML_OPENMP=OFF `
    -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_SERVER=OFF `
    -DCMAKE_HAVE_LIBC_PTHREAD=1 "-DGGML_CPU_ARM_ARCH=$($variant.Arch)"
& "$cmakeBin\ninja.exe" -C $build llama-mtmd-cli
if ($LASTEXITCODE -ne 0) { throw "building $($variant.Name) failed" }

$target = Join-Path $OutDir $variant.Name
Copy-Item (Join-Path $build "bin\llama-mtmd-cli") $target -Force
& $strip --strip-unneeded $target
Write-Host "wrote $target ($([math]::Round((Get-Item $target).Length / 1MB, 2)) MB)"
}
