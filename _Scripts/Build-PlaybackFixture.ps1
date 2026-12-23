[CmdletBinding()]
param([string]$Sdk = "$env:ProgramFiles\Android\Sdk", [string]$Jdk = "$env:ProgramFiles\Java\jdk-21.0.11")
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$stage = Join-Path $root ('work\fixture-' + [Guid]::NewGuid().ToString('N'))
$classes = Join-Path $stage 'classes'
New-Item -ItemType Directory -Path $classes -Force | Out-Null
$tools = Join-Path $Sdk 'build-tools\37.0.0'
$jar = Join-Path $Sdk 'platforms\android-37\android.jar'
$env:JAVA_HOME = $Jdk
function Run([string]$tool, [string[]]$arguments) {
    & $tool @arguments
    if ($LASTEXITCODE -ne 0) { throw "Failed: $tool ($LASTEXITCODE)" }
}
$source = Join-Path $root 'tests\playback'
$raw = Join-Path $stage 'raw.apk'
$aligned = Join-Path $stage 'aligned.apk'
$apk = Join-Path $stage 'SubtitleLite-PlaybackFixture.apk'
$wave = Join-Path $stage 'fixture.wav'
$hostWav = Join-Path $root 'work\sherpa\host'
Run 'python' @('-X','utf8','-c', 'import sys,wave,pathlib; base=pathlib.Path(sys.argv[1]); source=[wave.open(str(base/(str(i)+".wav"))) for i in (0,1,2,3)]; exec("with wave.open(sys.argv[2],\"wb\") as out:\n out.setparams((1,2,16000,0,\"NONE\",\"\"))\n out.writeframes(bytes(32000))\n for f in source:\n  assert (f.getnchannels(),f.getsampwidth(),f.getframerate())==(1,2,16000)\n  out.writeframes(f.readframes(f.getnframes()))\n  out.writeframes(bytes(48000))\n  f.close()")', $hostWav,$wave)
Run (Join-Path $tools 'aapt2.exe') @('link','-I',$jar,'--manifest',(Join-Path $source 'AndroidManifest.xml'),'--min-sdk-version','29','--target-sdk-version','37','--debug-mode','-o',$raw)
Run (Join-Path $Jdk 'bin\javac.exe') @('--release','8','-Xlint:-options','-classpath',$jar,'-d',$classes,(Join-Path $source 'PlaybackActivity.java'))
$input = Join-Path $stage 'classes.jar'
[IO.Compression.ZipFile]::CreateFromDirectory($classes,$input)
Run (Join-Path $tools 'd8.bat') @('--lib',$jar,'--min-api','29','--output',$stage,$input)
$z = [IO.Compression.ZipFile]::Open($raw,[IO.Compression.ZipArchiveMode]::Update)
try {
    [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($z,(Join-Path $stage 'classes.dex'),'classes.dex') | Out-Null
    [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($z,$wave,'assets/fixture.wav',[IO.Compression.CompressionLevel]::NoCompression) | Out-Null
} finally { $z.Dispose() }
Run (Join-Path $tools 'zipalign.exe') @('4',$raw,$aligned)
$key = Join-Path $root 'work\m1-debug.p12'
Run (Join-Path $tools 'apksigner.bat') @('sign','--ks',$key,'--ks-pass','pass:android','--ks-key-alias','androiddebugkey','--v4-signing-enabled','false','--out',$apk,$aligned)
Run (Join-Path $tools 'apksigner.bat') @('verify',$apk)
Get-Item -LiteralPath $apk | Select-Object -ExpandProperty FullName
