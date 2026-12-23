[CmdletBinding()]
param([string]$Jdk = $env:JAVA_HOME, [string]$KotlinLibDir)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
if (-not $Jdk) { $Jdk = Join-Path $env:ProgramFiles 'Java\jdk-21.0.11' }
if (-not $KotlinLibDir) { $KotlinLibDir = Join-Path $env:ProgramFiles 'Android\gradle\gradle-9.6.1\lib' }
$java = Join-Path $Jdk 'bin\java.exe'
$stdlib = Join-Path $KotlinLibDir 'kotlin-stdlib-2.3.21.jar'
$stage = Join-Path $root ('work\logtest-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $stage -Force | Out-Null
$config = Join-Path $stage 'BuildConfig.kt'
Set-Content -LiteralPath $config -Encoding ascii -Value 'package com.harness.subtitlelite; object BuildConfig { const val DEBUG = true }'
$jar = Join-Path $stage 'test.jar'
& $java -cp "$KotlinLibDir\*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect `
    -jvm-target 1.8 -classpath $stdlib -d $jar $config `
    (Join-Path $root 'app\src\main\kotlin\com\harness\subtitlelite\DebugJournal.kt') `
    (Join-Path $root 'tests\DebugJournalTest.kt')
if ($LASTEXITCODE -ne 0) { throw 'Kotlin log tests compilation failed' }
& $java '-Dfile.encoding=UTF-8' -cp "$jar;$stdlib" com.harness.subtitlelite.DebugJournalTestKt
if ($LASTEXITCODE -ne 0) { throw 'Kotlin log tests failed' }
