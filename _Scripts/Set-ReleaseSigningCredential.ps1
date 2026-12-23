[CmdletBinding()]
param(
    [string]$CredentialFile = (Join-Path $env:LOCALAPPDATA 'SubtitleLite\signing\release-keystore.credential')
)

$ErrorActionPreference = 'Stop'
$secure = Read-Host -Prompt '输入发布密钥库口令（输入不会显示）' -AsSecureString
if ($secure.Length -eq 0) { throw '口令不能为空' }

New-Item -ItemType Directory -Path (Split-Path $CredentialFile -Parent) -Force | Out-Null
$encrypted = ConvertFrom-SecureString -SecureString $secure
Set-Content -LiteralPath $CredentialFile -Value $encrypted -Encoding ascii -NoNewline
Write-Output "已保存 DPAPI 加密凭据：$CredentialFile（仅当前 Windows 用户可解密）"
