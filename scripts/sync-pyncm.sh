#!/usr/bin/env bash
# 将工作区 pyncm 源码同步到 Android 工程的 python 源目录（供 Chaquopy 打包）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SRC="$ROOT/pyncm/pyncm"
DST="$ROOT/android-app/app/src/main/python/pyncm"

if [ ! -d "$SRC" ]; then
  echo "找不到 pyncm 源码目录: $SRC" >&2
  exit 1
fi

rm -rf "$DST"
mkdir -p "$DST"
cp -a "$SRC"/. "$DST"/
# 删除构建产物与缓存，避免进入 APK
find "$DST" -type d -name "__pycache__" -prune -exec rm -rf {} +
find "$DST" -type f -name "*.pyc" -delete
cp "$ROOT/pyncm/LICENSE" "$DST/LICENSE" 2>/dev/null || true
echo "已同步 pyncm -> $DST ($(find "$DST" -type f | wc -l) 个文件)"
