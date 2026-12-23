[CmdletBinding()]
param([string]$Ndk = $env:ANDROID_NDK_HOME,
    [string]$Source,
    [string]$Out,
    [int]$Parallel = 8)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
if (-not $Ndk) { $Ndk = Join-Path $root 'work\toolchain\android-ndk-r30' }
if (-not $Source) { $Source = Join-Path $root 'work\llama.cpp' }
$out = if ($Out) { $Out } else { Join-Path $root 'work\mt-make' }
$tc = (Join-Path $Ndk 'build\cmake\android.toolchain.cmake').Replace('\','/')
if (-not (Test-Path -LiteralPath (Join-Path $Source 'src/models/plamo3.cpp'))) { throw 'Missing pinned llama.cpp source' }
& cmake -S $Source -B $out -G 'MinGW Makefiles' "-DCMAKE_TOOLCHAIN_FILE=$tc" `
    '-DANDROID_ABI=arm64-v8a' '-DANDROID_PLATFORM=android-29' '-DANDROID_STL=c++_static' `
    '-DCMAKE_BUILD_TYPE=Release' '-DCMAKE_POSITION_INDEPENDENT_CODE=ON' '-DBUILD_SHARED_LIBS=OFF' `
    '-DLLAMA_BUILD_COMMON=OFF' '-DLLAMA_BUILD_TESTS=OFF' '-DLLAMA_BUILD_EXAMPLES=OFF' `
    '-DLLAMA_BUILD_SERVER=OFF' '-DLLAMA_BUILD_APP=OFF' '-DLLAMA_BUILD_TOOLS=OFF' `
    '-DLLAMA_OPENSSL=OFF' '-DGGML_NATIVE=OFF' '-DGGML_OPENMP=OFF' '-DGGML_LLAMAFILE=OFF' `
    '-DGGML_CPU_ALL_VARIANTS=OFF' '-DGGML_CPU_ARM_ARCH=armv8-a' '-DGGML_CPU_REPACK=ON' `
    '-DGGML_BACKEND_DL=OFF' '-DGGML_CPU_KLEIDIAI=OFF' '-DGGML_CCACHE=OFF' '-DLLAMA_ALL_WARNINGS=OFF'
if ($LASTEXITCODE -ne 0) { throw 'CMake configuration failed' }
& cmake --build $out --target llama --parallel $Parallel
if ($LASTEXITCODE -ne 0) { throw 'llama.cpp build failed' }
