[CmdletBinding()]
param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$Jdk = $env:JAVA_HOME,
    [string]$KotlinLibDir,
    [string]$Rustc,
    [string]$RustTestTarget = 'x86_64-pc-windows-gnu',
    [string]$RustLinker,
    [switch]$SkipAppCompile
)

# 只运行本机已有的编译器和测试工具；不下载依赖、不安装、不访问网络、不操作设备。
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
if (-not $Sdk) { $Sdk = Join-Path $env:ProgramFiles 'Android\Sdk' }
if (-not $Jdk) { $Jdk = Join-Path $env:ProgramFiles 'Java\jdk-21.0.11' }
if (-not $KotlinLibDir) { $KotlinLibDir = Join-Path $env:ProgramFiles 'Android\gradle\gradle-9.6.1\lib' }
if (-not $Rustc) { $Rustc = (Get-Command rustc -ErrorAction Stop).Source }
if (-not $RustLinker) {
    $candidate = 'C:\mingw64\bin\gcc.exe'
    $RustLinker = if (Test-Path -LiteralPath $candidate -PathType Leaf) { $candidate } else { (Get-Command gcc -ErrorAction Stop).Source }
}

$java = Join-Path $Jdk 'bin\java.exe'
$javac = Join-Path $Jdk 'bin\javac.exe'
$androidJar = Join-Path $Sdk 'platforms\android-37\android.jar'
$stdlib = Join-Path $KotlinLibDir 'kotlin-stdlib-2.3.21.jar'
$run = Join-Path $root ('work\offline-test\' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
New-Item -ItemType Directory -Path $run -Force | Out-Null
$transcript = [System.Collections.Generic.List[string]]::new()

function Invoke-Process {
    param([string]$Label, [string]$Exe, [string[]]$Arguments, [string]$LogName)
    # 直接调用本机编译器/测试程序；不经过 shell、下载器或网络。
    # 输出保留在终端；Kotlin 测试另由测试进程写入 report 文件（见 TestSupport.kt）。
    & $Exe @Arguments
    $code = $LASTEXITCODE
    $transcript.Add("$Label exit=$code")
    if ($code -ne 0) { throw "$Label failed (exit $code)" }
}

foreach ($path in @($java, $javac, $androidJar, $stdlib)) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Required local tool or file not found: $path" }
}

$stubRoot = Join-Path $run 'stubs\com\harness\subtitlelite'
New-Item -ItemType Directory -Path $stubRoot -Force | Out-Null
$buildConfigStub = @'
package com.harness.subtitlelite;
public final class BuildConfig {
    public static final boolean DEBUG = false;
    public static final String VERSION_NAME = "1.0.0";
}
'@
$rStub = @'
package com.harness.subtitlelite;
public final class R { public static final class drawable { public static final int ic_capture = 1; } }
'@
$utf8NoBom = [System.Text.UTF8Encoding]::new($false)
[System.IO.File]::WriteAllText((Join-Path $stubRoot 'BuildConfig.java'), $buildConfigStub + "`n", $utf8NoBom)
[System.IO.File]::WriteAllText((Join-Path $stubRoot 'R.java'), $rStub + "`n", $utf8NoBom)

$appOut = Join-Path $run 'app-classes'
New-Item -ItemType Directory -Path $appOut -Force | Out-Null
Invoke-Process 'javac-stubs' $javac @('-d', $appOut, (Join-Path $stubRoot 'BuildConfig.java'), (Join-Path $stubRoot 'R.java')) 'javac-stubs'
if (-not $SkipAppCompile) {
    $appFiles = @(Get-ChildItem -LiteralPath (Join-Path $root 'app\src\main\kotlin\com\harness\subtitlelite') -Filter '*.kt' -File | ForEach-Object FullName)
    $compileArgs = @('-Djava.awt.headless=true', '-cp', "$KotlinLibDir\*",
        'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler', '-no-stdlib', '-no-reflect',
        '-jvm-target', '1.8', '-Xjdk-release=8', '-classpath', "$androidJar;$stdlib;$appOut", '-d', $appOut) + $appFiles
    Invoke-Process 'kotlin-app-compile' $java $compileArgs 'kotlin-app-compile'
}

$testsOut = Join-Path $run 'pure-test-classes'
New-Item -ItemType Directory -Path $testsOut -Force | Out-Null
$sourceDir = Join-Path $root 'app\src\main\kotlin\com\harness\subtitlelite'
$pure = @('CaptionFormatter.kt', 'CaptionEvents.kt', 'CaptionHistory.kt', 'CaptionPresentation.kt',
    'OverlayReader.kt', 'OverlayGeometry.kt', 'OverlayGestures.kt', 'CompactViewport.kt',
    'AdaptiveOverlayPolicy.kt', 'CaptionLineBreaker.kt', 'LanguageCapabilities.kt', 'OverlayStylePolicy.kt',
    'RunLogStore.kt', 'TranscriptStore.kt', 'RecordContentPolicy.kt',
    'ModelDownloadPolicy.kt') | ForEach-Object { Join-Path $sourceDir $_ }
$testFiles = @(Get-ChildItem -LiteralPath (Join-Path $root 'tests\kotlin') -Filter '*.kt' -File | ForEach-Object FullName)
$testCompileArgs = @('-Djava.awt.headless=true', '-cp', "$KotlinLibDir\*",
    'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler', '-no-stdlib', '-no-reflect', '-jvm-target', '1.8',
    '-classpath', $stdlib, '-d', $testsOut) + $pure + $testFiles
Invoke-Process 'kotlin-tests-compile' $java $testCompileArgs 'kotlin-tests-compile'
$repoProperty = '-Dsubtitlelite.repo=' + $root
$testClasspath = "$testsOut;$stdlib"
$captionReport = '-Dsubtitlelite.report=' + (Join-Path $run 'caption-logic-tests.txt')
$overlayReport = '-Dsubtitlelite.report=' + (Join-Path $run 'overlay-logic-tests.txt')
$compatReport = '-Dsubtitlelite.report=' + (Join-Path $run 'compatibility-probe.txt')
$alpha2Report = '-Dsubtitlelite.report=' + (Join-Path $run 'alpha2-logic-tests.txt')
$modelReport = '-Dsubtitlelite.report=' + (Join-Path $run 'model-download-tests.txt')
Invoke-Process 'caption-logic-tests' $java @($repoProperty, $captionReport, '-cp', $testClasspath, 'com.harness.subtitlelite.CaptionLogicTestsKt') 'caption-logic-tests.txt'
Invoke-Process 'compatibility-probe' $java @($repoProperty, $compatReport, '-cp', $testClasspath, 'com.harness.subtitlelite.CompatibilityProbeKt') 'compatibility-probe.txt'
Invoke-Process 'overlay-logic-tests' $java @($repoProperty, $overlayReport, '-cp', $testClasspath, 'com.harness.subtitlelite.OverlayLogicTestsKt') 'overlay-logic-tests.txt'
Invoke-Process 'alpha2-logic-tests' $java @($repoProperty, $alpha2Report, '-cp', $testClasspath, 'com.harness.subtitlelite.Alpha2LogicTestsKt') 'alpha2-logic-tests.txt'
Invoke-Process 'model-download-tests' $java @($repoProperty, $modelReport, '-cp', $testClasspath, 'com.harness.subtitlelite.ModelDownloadTestsKt') 'model-download-tests.txt'

$rustExe = Join-Path $run 'rust-host-tests.exe'
Invoke-Process 'rust-host-compile' $Rustc @('--edition', '2024', '--test', '--target', $RustTestTarget,
    '-C', "linker=$RustLinker", (Join-Path $root 'rust\src\lib.rs'), '-o', $rustExe) 'rust-host-compile'
Invoke-Process 'rust-host-tests' $rustExe @() 'rust-host-tests'

$transcript.Add("PASS offline checks; run directory: $run")
Set-Content -LiteralPath (Join-Path $run 'summary.txt') -Value $transcript -Encoding utf8
Write-Host "Offline checks passed. Logs: $run"
