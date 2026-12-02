#!/usr/bin/env bash
# 构建 debug APK。用法: scripts/build.sh [assembleDebug|assembleRelease|clean]
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$ROOT/scripts/toolchain-env.sh"

# 同步 pyncm 源码到 App 的 Python 源目录（保证 APK 内嵌的是工作区的 pyncm）
bash "$ROOT/scripts/sync-pyncm.sh"
# 清理 Python 缓存，避免打进 APK
find "$ROOT/android-app/app/src/main/python" -type d -name "__pycache__" -prune -exec rm -rf {} + 2>/dev/null || true

cd "$ROOT/android-app"
TASK="${1:-assembleDebug}"
GRADLE_BIN="$ROOT/toolchain/gradle-8.13/bin/gradle"
if [ -x "$GRADLE_BIN" ]; then
  # 仓库内便携工具链（本仓库开发/验证环境）
  exec "$GRADLE_BIN" --no-daemon "$TASK"
elif command -v gradle >/dev/null 2>&1; then
  # 系统已安装 Gradle（例如 CI 中由 gradle/actions/setup-gradle 准备）
  exec gradle --no-daemon "$TASK"
elif [ -f gradlew ]; then
  # 回退到 Gradle wrapper（需要网络下载 distribution）
  exec ./gradlew --no-daemon "$TASK"
else
  echo "未找到 Gradle，请安装 Gradle 8.13+ 或执行: gradle wrapper" >&2
  exit 1
fi
