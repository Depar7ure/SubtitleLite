[CmdletBinding()]
param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$Jdk = $env:JAVA_HOME,
    [string]$DepsRoot = $env:SUBTITLELITE_DEPS_ROOT,
    [string]$Ndk = $env:ANDROID_NDK_HOME,
    [string]$RustAndroidSysroot,
    [string]$KotlinLibDir,
    [string]$SherpaRoot,
    [string]$LlamaSource,
    [string]$LlamaBuildDir,
    [string]$VersionName = '1.0.1rc1',
    [int]$VersionCode = 11,
    [string]$Rustc = 'rustc',
    [string]$ReleaseKeyStore = (Join-Path $HOME 'my-release-key.jks'),
    [string]$ReleaseKeyAlias = 'my-alias',
    [string]$ReleaseKeyStoreType = 'PKCS12',
    [string]$ReleaseKeyCredentialFile = (Join-Path $env:LOCALAPPDATA 'SubtitleLite\signing\release-keystore.credential'),
    # 调试行为（可调试标记、BuildConfig.DEBUG、原生诊断/WAV 宏）与签名密钥选择相互独立。
    [switch]$DebugBuild,
    [switch]$DebugSigning
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
if (-not $DepsRoot) {
    $workspace = Split-Path (Split-Path (Split-Path $root -Parent) -Parent) -Parent
    $candidate = Join-Path $workspace 'ToolChain\AndroidRc2'
    if (Test-Path -LiteralPath $candidate -PathType Container) { $DepsRoot = $candidate }
}
if (-not $Sdk) { $Sdk = Join-Path $env:ProgramFiles 'Android\Sdk' }
if (-not $Jdk) { $Jdk = Join-Path $env:ProgramFiles 'Java\jdk-21.0.11' }
if (-not $Ndk) { $Ndk = if ($DepsRoot) { Join-Path $DepsRoot 'android-ndk-r30' } else { Join-Path $root 'work\toolchain\android-ndk-r30' } }
if (-not $KotlinLibDir) { $KotlinLibDir = Join-Path $env:ProgramFiles 'Android\gradle\gradle-9.6.1\lib' }
if (-not $SherpaRoot) { $SherpaRoot = if ($DepsRoot) { Join-Path $DepsRoot 'sherpa' } else { Join-Path $root 'work\sherpa' } }
if (-not $LlamaSource) { $LlamaSource = if ($DepsRoot) { Join-Path $DepsRoot 'llama.cpp' } else { Join-Path $root 'work\llama.cpp' } }
if (-not $LlamaBuildDir) { $LlamaBuildDir = if ($DepsRoot) { Join-Path $DepsRoot 'mt-make' } else { Join-Path $root 'work\mt-make' } }
if (-not $RustAndroidSysroot) {
    $local = if ($DepsRoot) {
        Join-Path $DepsRoot 'rust-std-1.99.1-aarch64-linux-android\rust-std-aarch64-linux-android'
    } else {
        Join-Path $root 'work\toolchain\rust-std-1.99.1-aarch64-linux-android\rust-std-aarch64-linux-android'
    }
    if (Test-Path -LiteralPath $local -PathType Container) { $RustAndroidSysroot = $local }
}

function Run-Checked([string]$Tool, [string[]]$Arguments) {
    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Tool failed (exit $LASTEXITCODE)" }
}

function Get-ReleaseKeyPassword([string]$CredentialFile) {
    $fromEnvironment = $env:SUBTITLELITE_RELEASE_KEYSTORE_PASSWORD
    if (-not [string]::IsNullOrEmpty($fromEnvironment)) { return $fromEnvironment }

    if (-not (Test-Path -LiteralPath $CredentialFile -PathType Leaf)) {
        throw "Release signing credential not found: $CredentialFile. Run _Scripts\Set-ReleaseSigningCredential.ps1 first, or set SUBTITLELITE_RELEASE_KEYSTORE_PASSWORD."
    }
    try {
        $encrypted = (Get-Content -LiteralPath $CredentialFile -Raw).Trim()
        $secure = ConvertTo-SecureString -String $encrypted
    } catch {
        throw "Release signing credential cannot be decrypted for the current Windows user. Re-run _Scripts\Set-ReleaseSigningCredential.ps1."
    }
    $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try { return [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr) }
    finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr) }
}

$tools = Join-Path $Sdk 'build-tools\37.0.0'
$jar = Join-Path $Sdk 'platforms\android-37\android.jar'
$kotlinCompiler = Join-Path $KotlinLibDir 'kotlin-compiler-embeddable-2.3.21.jar'
$kotlinStdlib = Join-Path $KotlinLibDir 'kotlin-stdlib-2.3.21.jar'
$clang = Join-Path $Ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe'
$aapt = Join-Path $tools 'aapt2.exe'
$d8 = Join-Path $tools 'd8.bat'
$align = Join-Path $tools 'zipalign.exe'
$signer = Join-Path $tools 'apksigner.bat'
$java = Join-Path $Jdk 'bin\java.exe'
$javac = Join-Path $Jdk 'bin\javac.exe'
$javap = Join-Path $Jdk 'bin\javap.exe'
$keytool = Join-Path $Jdk 'bin\keytool.exe'
$sherpaHeader = Join-Path $SherpaRoot 'c-api.h'
$sherpa = Join-Path $SherpaRoot 'jniLibs\arm64-v8a\libsherpa-onnx-c-api.so'
$ort = Join-Path $SherpaRoot 'jniLibs\arm64-v8a\libonnxruntime.so'
$pinned = [ordered]@{
    $sherpaHeader = '2A1B95084BE8FD1DEB3228FCAD2FD3F7F0258B64582F7402281EC174C7B7F4CE'
    $sherpa = 'C85E2382E2CA12B0513826BE926EACCFEA896B4CBF568182E287671BA526F80D'
    $ort = '33847AD43BFFE204699FD4A27F7F3603452A8CDAF2F9A44983A0BC31FFCF2DA1'
}
foreach ($artifact in $pinned.GetEnumerator()) {
    if ((Get-FileHash -LiteralPath $artifact.Key -Algorithm SHA256).Hash -ne $artifact.Value) {
        throw "Sherpa dependency checksum mismatch: $($artifact.Key)"
    }
}
foreach ($path in @($jar, $kotlinCompiler, $kotlinStdlib, $clang, $aapt, $d8, $align, $signer, $java, $javac, $javap, $keytool)) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Required tool not found: $path" }
}

$work = Join-Path $root 'work'
$stage = Join-Path $work ('build-' + [Guid]::NewGuid().ToString('N'))
$generated = Join-Path $stage 'generated\com\harness\subtitlelite'
$classes = Join-Path $stage 'classes'
New-Item -ItemType Directory -Path $generated, $classes -Force | Out-Null
$env:JAVA_HOME = $Jdk

$core = Join-Path $stage 'subtitle_core.a'
$rustArgs = @('--edition', '2024', '--target', 'aarch64-linux-android', '-C', 'panic=abort',
    '-C', 'opt-level=s', '--crate-name', 'subtitle_core', '--crate-type', 'staticlib',
    '-o', $core, (Join-Path $root 'rust\src\lib.rs'))
if ($RustAndroidSysroot) { $rustArgs += @('--sysroot', $RustAndroidSysroot) }
Run-Checked $Rustc $rustArgs

$native = Join-Path $stage 'libsubtitle_core.so'
$cpp = Join-Path (Split-Path $clang -Parent) 'clang++.exe'
$mt = $LlamaBuildDir
$localObj = Join-Path $stage 'plamo_bridge.o'
Run-Checked $cpp @('--target=aarch64-linux-android29', '-std=c++17', '-fPIC', '-O2', '-fvisibility=hidden',
    '-Wno-deprecated-declarations', '-I', (Join-Path $LlamaSource 'include'), '-I', (Join-Path $LlamaSource 'ggml/include'),
    '-c', (Join-Path $root 'native/plamo_bridge.cpp'), '-o', $localObj)
$debugMacro = if ($DebugBuild) { '-DSUBTITLE_DEBUG=1' } else { '-DSUBTITLE_DEBUG=0' }
Run-Checked $clang @('--target=aarch64-linux-android29', $debugMacro, '-std=c11',
    '-O2', '-shared', '-fvisibility=hidden', '-Wall', '-Wextra', '-Werror',
    '-Wl,--exclude-libs,ALL', '-Wl,--no-undefined', '-Wl,--gc-sections',
    '-Wl,-z,max-page-size=16384', '-Wl,--strip-all',
    '-Wl,-soname,libsubtitle_core.so', '-o', $native, (Join-Path $root 'native\capture_jni.c'),
    '-I', $SherpaRoot, (Join-Path $root 'native\sherpa_bridge.c'), (Join-Path $root 'native\final_bridge.c'),
    $core, $localObj, $sherpa, $ort, '-Wl,--start-group', (Join-Path $mt 'src/libllama.a'),
    (Join-Path $mt 'ggml/src/libggml.a'), (Join-Path $mt 'ggml/src/libggml-base.a'),
    (Join-Path $mt 'ggml/src/libggml-cpu.a'), '-lc++_static', '-lc++abi', '-Wl,--end-group',
    '-ldl', '-llog', '-lunwind', '-lm', '-lc', '-latomic')

$app = Join-Path $root 'app\src\main'
$resources = Join-Path $stage 'resources.zip'
$rawApk = Join-Path $stage 'unsigned-unaligned.apk'
$alignedApk = Join-Path $stage 'unsigned-aligned.apk'
$apk = Join-Path $stage "SubtitleLite-$VersionName.apk"
$assets = Join-Path $stage 'assets'
$notices = Join-Path $assets 'licenses'
New-Item -ItemType Directory -Path $notices | Out-Null
Copy-Item -LiteralPath (Join-Path $root 'LICENSE') -Destination (Join-Path $notices 'SubtitleLite-LICENSE.txt')
Copy-Item -LiteralPath (Join-Path $LlamaSource 'LICENSE') -Destination (Join-Path $notices 'llama.cpp-LICENSE.txt')
Set-Content -LiteralPath (Join-Path $notices 'Kotlin-NOTICE.txt') -Encoding ascii -Value @(
    'Kotlin Standard Library 2.3.21',
    'Copyright JetBrains s.r.o. and Kotlin Programming Language contributors.',
    'Licensed under the Apache License, Version 2.0.',
    'https://github.com/JetBrains/kotlin/tree/v2.3.21/license'
)
$rustDocs = if ($RustAndroidSysroot) { Split-Path $RustAndroidSysroot -Parent } else {
    Join-Path ((& $Rustc --print sysroot) | Select-Object -First 1) 'share\doc\rust'
}
$gradleRoot = Split-Path $KotlinLibDir -Parent
$apache = @((Join-Path $rustDocs 'LICENSE-APACHE'), (Join-Path $gradleRoot 'LICENSE')) |
    Where-Object { Test-Path -LiteralPath $_ -PathType Leaf } | Select-Object -First 1
if (-not $apache) { throw 'No packaged Apache 2.0 license text found in the local Rust or Gradle distribution' }
Copy-Item -LiteralPath $apache -Destination (Join-Path $notices 'Apache-2.0.txt')
foreach ($name in @('COPYRIGHT', 'COPYRIGHT-library.html', 'LICENSE-MIT')) {
    $source = Join-Path $rustDocs $name
    if (Test-Path -LiteralPath $source -PathType Leaf) {
        Copy-Item -LiteralPath $source -Destination (Join-Path $notices ('Rust-' + $name))
    }
}
$ndkNotice = Join-Path $Ndk 'NOTICE.toolchain'
if (Test-Path -LiteralPath $ndkNotice -PathType Leaf) {
    Copy-Item -LiteralPath $ndkNotice -Destination (Join-Path $notices 'NDK-NOTICE.toolchain.txt')
}
foreach ($name in @('Sherpa-ONNX-LICENSE.txt', 'ONNX-Runtime-1.28.2-LICENSE.txt', 'ONNX-Runtime-1.28.2-ThirdPartyNotices.txt')) {
    Copy-Item -LiteralPath (Join-Path $SherpaRoot "notices\$name") -Destination $notices
}
Run-Checked $aapt @('compile', '--dir', (Join-Path $app 'res'), '-o', $resources)
$linkArgs = @('link', '-I', $jar, '--manifest', (Join-Path $app 'AndroidManifest.xml'),
    '--min-sdk-version', '29', '--target-sdk-version', '37', '--version-code', "$VersionCode",
    '--version-name', $VersionName, '--java', (Join-Path $stage 'generated'), '-o', $rawApk)
if ($DebugBuild) { $linkArgs += '--debug-mode' }
$linkArgs += $resources
Run-Checked $aapt $linkArgs
$buildConfig = Join-Path $generated 'BuildConfig.java'
$debugLiteral = if ($DebugBuild) { 'true' } else { 'false' }
$versionLiteral = $VersionName.Replace('\', '\\').Replace('"', '\"')
Set-Content -LiteralPath $buildConfig -Encoding ascii -Value @(
    'package com.harness.subtitlelite;',
    ('public final class BuildConfig { public static final boolean DEBUG = ' + $debugLiteral +
        '; public static final String VERSION_NAME = "' + $versionLiteral + '"; }')
)
$javaFiles = @(Get-ChildItem -LiteralPath $generated -Filter '*.java' -Recurse -File |
    ForEach-Object FullName)
Run-Checked $javac (@('-encoding', 'UTF-8', '--release', '8', '-Xlint:-options', '-d', $classes) + $javaFiles)
$kotlinFiles = @(Get-ChildItem -LiteralPath (Join-Path $app 'kotlin') -Filter '*.kt' -Recurse -File |
    ForEach-Object FullName)
if (-not $kotlinFiles.Count) { throw 'No Kotlin app sources found' }
Run-Checked $java (@('-Djava.awt.headless=true', '-cp', "$KotlinLibDir\*",
    'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler', '-no-stdlib', '-no-reflect',
    '-jvm-target', '1.8', '-Xjdk-release=8', '-classpath', "$jar;$kotlinStdlib;$classes", '-d', $classes) + $kotlinFiles)
Run-Checked $javap @('-classpath', $classes, '-s', 'com.harness.subtitlelite.NativeCapture')
$inputClasses = Join-Path $stage 'input.jar'
[IO.Compression.ZipFile]::CreateFromDirectory($classes, $inputClasses)
Run-Checked $d8 @('--min-api', '29', '--lib', $jar, '--output', $stage, $inputClasses, $kotlinStdlib)

$zip = [IO.Compression.ZipFile]::Open($rawApk, [IO.Compression.ZipArchiveMode]::Update)
try {
    $dexFiles = @(Get-ChildItem -LiteralPath $stage -Filter 'classes*.dex' -File)
    if ('classes.dex' -notin $dexFiles.Name) { throw 'D8 did not produce a primary classes.dex' }
    foreach ($dex in $dexFiles) {
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $dex.FullName,
            $dex.Name, [IO.Compression.CompressionLevel]::Optimal) | Out-Null
    }
    foreach ($notice in (Get-ChildItem -LiteralPath $notices -File)) {
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $notice.FullName,
            "assets/licenses/$($notice.Name)", [IO.Compression.CompressionLevel]::Optimal) | Out-Null
    }
    foreach ($lib in @($native, $sherpa, $ort)) {
        $leaf = Split-Path $lib -Leaf
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $lib,
            "lib/arm64-v8a/$leaf", [IO.Compression.CompressionLevel]::NoCompression) | Out-Null
    }
} finally {
    $zip.Dispose()
}
Run-Checked $align @('-P', '16', '-v', '4', $rawApk, $alignedApk)

if ($DebugSigning) {
    # 仅生成侧载调试密钥；此密钥不打包进交付，不能用于发布。
    $key = Join-Path $work 'm1-debug.p12'
    if (-not (Test-Path -LiteralPath $key -PathType Leaf)) {
        Run-Checked $keytool @('-genkeypair', '-keystore', $key, '-storetype', 'PKCS12',
            '-storepass', 'android', '-keypass', 'android', '-alias', 'androiddebugkey',
            '-dname', 'CN=Android Debug,O=SubtitleLite,C=US', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000')
    }
    Run-Checked $signer @('sign', '--ks', $key, '--ks-pass', 'pass:android',
        '--ks-key-alias', 'androiddebugkey', '--v4-signing-enabled', 'false', '--out', $apk, $alignedApk)
} else {
    # 默认使用发布密钥。口令来自环境变量或当前 Windows 用户的 DPAPI 凭据文件，不写入命令行参数、脚本或仓库。
    if (-not (Test-Path -LiteralPath $ReleaseKeyStore -PathType Leaf)) { throw "Release keystore not found: $ReleaseKeyStore" }
    $signingPassword = Get-ReleaseKeyPassword -CredentialFile $ReleaseKeyCredentialFile
    $passwordEnv = 'SUBTITLELITE_APK_SIGNING_PASSWORD'
    $previousPassword = [Environment]::GetEnvironmentVariable($passwordEnv, 'Process')
    [Environment]::SetEnvironmentVariable($passwordEnv, $signingPassword, 'Process')
    try {
        Run-Checked $signer @('sign', '--ks', $ReleaseKeyStore, '--ks-type', $ReleaseKeyStoreType,
            '--ks-key-alias', $ReleaseKeyAlias, '--ks-pass', "env:$passwordEnv", '--key-pass', "env:$passwordEnv",
            '--v4-signing-enabled', 'false', '--out', $apk, $alignedApk)
    } finally {
        [Environment]::SetEnvironmentVariable($passwordEnv, $previousPassword, 'Process')
        $signingPassword = $null
    }
}
Run-Checked $signer @('verify', '--verbose', $apk)
Run-Checked $align @('-c', '-P', '16', '4', $apk)
Get-Item -LiteralPath $apk | Select-Object FullName, Length | Format-List
Get-FileHash -LiteralPath $apk -Algorithm SHA256 | Format-List
