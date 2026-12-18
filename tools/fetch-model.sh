#!/usr/bin/env bash
# 下载离线识别模型（zip 约 122MB，解压后约 160MB）到 app/src/main/assets/
# 用法（工程根目录）:
#   bash tools/fetch-model.sh [tag]
set -euo pipefail

TAG="${1:-v1.6.0}"
NAME="sherpa-onnx-streaming-zipformer-zh-int8-2025-06-30"
SHA256="A06D88F9574CA36169245C741CD1F3EE2D16819BBA87EB9198936D165D1C84F8"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ASSETS="$ROOT/app/src/main/assets"
DEST="$ASSETS/$NAME"

if [ -f "$DEST/encoder.int8.onnx" ]; then
  echo "模型已存在：$DEST"
  exit 0
fi

URL="https://github.com/9mzcdtpv2s-code/MeetingNotesAndroid/releases/download/$TAG/$NAME.zip"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo "下载 $URL ..."
curl -fL --retry 3 --retry-delay 2 -o "$TMP/model.zip" "$URL"

if command -v sha256sum >/dev/null 2>&1; then
  ACTUAL="$(sha256sum "$TMP/model.zip" | awk '{print $1}')"
else
  ACTUAL="$(shasum -a 256 "$TMP/model.zip" | awk '{print $1}')"
fi
ACTUAL="$(printf '%s' "$ACTUAL" | tr 'a-f' 'A-F')"
if [ "$ACTUAL" != "$SHA256" ]; then
  echo "SHA-256 不匹配：期望 $SHA256，实际 $ACTUAL（文件可能下载不完整）" >&2
  exit 1
fi

mkdir -p "$ASSETS"
if command -v unzip >/dev/null 2>&1; then
  unzip -q -o "$TMP/model.zip" -d "$ASSETS"
else
  python3 -m zipfile -e "$TMP/model.zip" "$ASSETS"
fi

for f in encoder.int8.onnx decoder.onnx joiner.int8.onnx tokens.txt; do
  [ -f "$DEST/$f" ] || { echo "解压后缺少 $f，请检查 zip 结构" >&2; exit 1; }
done
echo "模型就绪：$DEST"
