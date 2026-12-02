#!/usr/bin/env bash
# 在已启动的 Android 模拟器/真机上做一次端到端冒烟测试（匿名下载一首免费歌曲）。
#
# 前置：设备已连接（adb devices 可见）、已安装 debug APK。
# 用法: scripts/emulator-smoke.sh
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$ROOT/scripts/toolchain-env.sh"
ADB="$ANDROID_HOME/platform-tools/adb"
APK="$ROOT/dist/NCMDownloader-1.0.0-debug.apk"
PKG="com.ncmd.downloader"
OUT="$ROOT/.tmp/emulator-smoke"
mkdir -p "$OUT"

say() { echo "[smoke] $*"; }
shot() { "$ADB" exec-out screencap -p > "$OUT/$1.png" 2>/dev/null || true; }
dump_ui() { "$ADB" shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; "$ADB" pull /sdcard/ui.xml "$OUT/ui.xml" >/dev/null 2>&1; }

# 根据文本查找控件中心点并从 UI dump 输出 "x y"；支持 resource-id 片段
find_xy() {
  python3 - "$OUT/ui.xml" "$1" "$2" <<'PY'
import re, sys, xml.etree.ElementTree as ET
path, by, needle = sys.argv[1], sys.argv[2], sys.argv[3]
try:
    root = ET.parse(path).getroot()
except Exception:
    sys.exit(1)
for node in root.iter('node'):
    if by == 'text' and node.get('text') == needle:
        pass
    elif by == 'contains' and needle in (node.get('text') or ''):
        pass
    elif by == 'id' and needle in (node.get('resource-id') or ''):
        pass
    else:
        continue
    b = node.get('bounds') or ''
    m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', b)
    if m:
        x1, y1, x2, y2 = map(int, m.groups())
        print((x1 + x2) // 2, (y1 + y2) // 2)
        sys.exit(0)
sys.exit(1)
PY
}

tap_text() {
  local x y
  x=$(find_xy text "$1" | cut -d' ' -f1)
  y=$(find_xy text "$1" | cut -d' ' -f2)
  if [ -n "${x:-}" ] && [ -n "${y:-}" ]; then
    say "tap '$1' at $x,$y"
    "$ADB" shell input tap "$x" "$y"
    sleep 1
    return 0
  fi
  say "未找到文本控件: $1"
  return 1
}

tap_id_part() {
  read -r x y < <(find_xy id "$1" || true)
  if [ -n "${x:-}" ]; then
    say "tap id~$1 at $x,$y"
    "$ADB" shell input tap "$x" "$y"
    sleep 1
    return 0
  fi
  return 1
}

say "1) 检查设备"
"$ADB" get-state || { echo "设备未连接"; exit 1; }

say "2) 安装 APK"
"$ADB" install -r "$APK" 2>&1 | tail -2

say "3) 启动 App（清空旧日志）"
"$ADB" shell am force-stop "$PKG"
"$ADB" logcat -c
"$ADB" shell am start -n "$PKG/.ui.MainActivity" >/dev/null
sleep 8
shot 01_main
dump_ui

if grep -q "未登录" "$OUT/ui.xml"; then
  say "4) 账号状态：未登录（匿名会话）——符合预期（无账号 Cookie）"
fi

say "5) 输入歌曲 ID 并开始下载"
tap_id_part "et_link" || tap_text "粘贴歌曲 / 歌单 / 专辑 / 歌手 / 用户链接" || true
"$ADB" shell input keyevent KEYCODE_MOVE_END
"$ADB" shell input text "29732235"
sleep 1
tap_id_part "btn_start" || tap_text "开始下载" || { shot 02_fail; echo "找不到开始按钮"; exit 2; }
sleep 3
shot 02_after_start
dump_ui

# 可能弹出"尚未登录"确认框：点"仍然继续"
if grep -q "尚未登录" "$OUT/ui.xml"; then
  tap_text "仍然继续" || true
  sleep 4
  dump_ui
fi

# 确认下载弹窗：点正按钮（开始下载 / button1）
if grep -q "确认下载" "$OUT/ui.xml"; then
  say "6) 确认弹窗出现，点击开始下载"
  tap_id_part "button1" || tap_text "开始下载" || true
else
  say "未检测到确认弹窗，dump 内容见 $OUT/ui.xml"
fi

say "7) 等待下载完成（最多 90s）"
for i in $(seq 1 30); do
  sleep 3
  if "$ADB" shell run-as "$PKG" ls files/engine/state.json >/dev/null 2>&1; then
    continue
  fi
  # 检查日志中是否出现完成/失败
  LOG=$("$ADB" shell run-as "$PKG" cat files/engine/logs/engine.log 2>/dev/null | tail -30)
  if echo "$LOG" | grep -q "下载任务完成"; then
    say "引擎日志显示任务完成"
    break
  fi
  if echo "$LOG" | grep -q "下载任务结束，存在失败"; then
    say "引擎日志显示存在失败条目"
    break
  fi
done
shot 03_after_download

say "8) 检查下载输出"
"$ADB" shell run-as "$PKG" ls -lR files/ 2>/dev/null | grep -E "Music|\.mp3|\.lrc" | head -20
say "9) 引擎日志（尾部）"
"$ADB" shell run-as "$PKG" cat files/engine/logs/engine.log 2>/dev/null | tail -15
say "10) App 崩溃检查"
"$ADB" logcat -d -s AndroidRuntime:E 2>/dev/null | tail -20
say "完成，截图与 UI dump 在 $OUT/"
