# 下载离线识别模型（zip 约 122MB，解压后约 160MB）到 app/src/main/assets/
# 用法（工程根目录）:
#   powershell -ExecutionPolicy Bypass -File tools\fetch-model.ps1
param([string]$Tag = "v1.6.0")

$ErrorActionPreference = "Stop"
$Name   = "sherpa-onnx-streaming-zipformer-zh-int8-2025-06-30"
$Sha256 = "A06D88F9574CA36169245C741CD1F3EE2D16819BBA87EB9198936D165D1C84F8"
$Root   = Split-Path -Parent $PSScriptRoot
$Assets = Join-Path $Root "app\src\main\assets"
$Dest   = Join-Path $Assets $Name

if (Test-Path (Join-Path $Dest "encoder.int8.onnx")) {
    Write-Host "模型已存在：$Dest"
    exit 0
}

$Url = "https://github.com/9mzcdtpv2s-code/MeetingNotesAndroid/releases/download/$Tag/$Name.zip"
$Tmp = Join-Path ([IO.Path]::GetTempPath()) "$Name.zip"

$ProgressPreference = "SilentlyContinue"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
Write-Host "下载 $Url ..."
Invoke-WebRequest -Uri $Url -OutFile $Tmp -UseBasicParsing

$hash = (Get-FileHash -LiteralPath $Tmp -Algorithm SHA256).Hash
if ($hash -ne $Sha256) {
    Remove-Item -LiteralPath $Tmp -Force
    throw "SHA-256 不匹配：期望 $Sha256，实际 $hash（文件可能下载不完整）"
}

New-Item -ItemType Directory -Force -Path $Assets | Out-Null
Expand-Archive -LiteralPath $Tmp -DestinationPath $Assets -Force
Remove-Item -LiteralPath $Tmp -Force

foreach ($f in "encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt") {
    if (-not (Test-Path (Join-Path $Dest $f))) { throw "解压后缺少 $f，请检查 zip 结构" }
}
Write-Host "模型就绪：$Dest"
