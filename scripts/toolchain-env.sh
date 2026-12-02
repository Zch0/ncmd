#!/usr/bin/env bash
# 构建环境变量脚本。
# 用法: source scripts/toolchain-env.sh
#
# - 若仓库内存在本地便携工具链 `toolchain/`（本仓库开发/验证环境使用，未入库），
#   则优先使用它，并把 HOME / GRADLE_USER_HOME / ANDROID_USER_HOME 指向仓库内可写目录，
#   避免在沙箱或受限环境中因 `~/.gradle` 不可写而失败；
# - 否则保留系统已安装的 JDK / Android SDK，见 docs/BUILD.md“手动安装工具链”。
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export NCMD_ROOT="$ROOT"

if [ -d "$ROOT/toolchain/jdk17" ] && [ -d "$ROOT/toolchain/android-sdk" ]; then
  export JAVA_HOME="$ROOT/toolchain/jdk17/usr/lib/jvm/java-17-openjdk-amd64"
  export ANDROID_HOME="$ROOT/toolchain/android-sdk"
  export ANDROID_SDK_ROOT="$ANDROID_HOME"
  export GRADLE_USER_HOME="$ROOT/toolchain/gradle-home"
  export ANDROID_USER_HOME="$ROOT/toolchain/android-home"
  export HOME="$ROOT/toolchain/home"
  mkdir -p "$GRADLE_USER_HOME" "$ANDROID_USER_HOME" "$HOME"
  export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
  # 沙箱/受限环境中 ~ 不可写：所有 JVM（Gradle、Kotlin daemon、Chaquopy）的 user.home
  # 指向仓库内可写目录，避免 pip 缓存等写入失败。
  export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:+$JAVA_TOOL_OPTIONS }-Duser.home=$HOME"
fi

export GRADLE_OPTS="-Dorg.gradle.jvmargs=-Xmx768m -Dfile.encoding=UTF-8"
