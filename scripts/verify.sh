#!/usr/bin/env bash
# 验证脚本：
#   1) 校验已构建 APK 的元信息 / 签名 / 内嵌 Python 资产
#   2) 从 APK 中提取 Chaquopy 打包的 .pyc，用桌面 CPython 3.14 做一次真实下载冒烟测试
# 用法: scripts/verify.sh [apk路径]
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$ROOT/scripts/toolchain-env.sh"

APK="${1:-$ROOT/android-app/app/build/outputs/apk/debug/app-debug.apk}"
case "$APK" in
  /*) ;;
  *) APK="$PWD/$APK" ;;
esac
BUILD_TOOLS="$ANDROID_HOME/build-tools/35.0.0"
AAPT="$BUILD_TOOLS/aapt"
APKSIGNER="$BUILD_TOOLS/apksigner"
PY="$ROOT/venv/bin/python"
WORK="$ROOT/.tmp/verify"
rm -rf "$WORK"
mkdir -p "$WORK"

fail() { echo "[FAIL] $*" >&2; exit 1; }
ok() { echo "[ OK ] $*"; }

[ -f "$APK" ] || fail "找不到 APK: $APK"
ok "APK: $APK ($(du -h "$APK" | cut -f1))"

echo "--- 1. APK 元信息 ---"
BADGING="$("$AAPT" dump badging "$APK" 2>/dev/null)"
echo "$BADGING" | grep -q "package: name='com.ncmd.downloader'" || fail "包名不符"
echo "$BADGING" | grep -q "sdkVersion:'26'" || fail "minSdk 不是 26"
echo "$BADGING" | grep -q "targetSdkVersion:'35'" || fail "targetSdk 不是 35"
echo "$BADGING" | grep -q "launchable-activity: name='com.ncmd.downloader.ui.MainActivity'" || fail "启动 Activity 不符"
echo "$BADGING" | grep -q "native-code: 'arm64-v8a' 'x86_64'" || fail "缺少 arm64-v8a/x86_64 原生库"
ok "包名/版本/minSdk/targetSdk/启动 Activity/arm64 ABI"

echo "--- 2. 签名 ---"
"$APKSIGNER" verify "$APK" >/dev/null 2>&1 || fail "APK 签名校验失败"
ok "APK 签名有效（仓库内测试签名）"

echo "--- 3. 安全/保活权限 ---"
"$AAPT" dump permissions "$APK" 2>/dev/null | grep -q "FOREGROUND_SERVICE_DATA_SYNC" || fail "缺少前台服务权限"
"$AAPT" dump permissions "$APK" 2>/dev/null | grep -q "POST_NOTIFICATIONS" || fail "缺少通知权限"
"$AAPT" dump permissions "$APK" 2>/dev/null | grep -q "WAKE_LOCK" || fail "缺少 WakeLock 权限"
ok "前台服务 / 通知 / WakeLock 权限"

echo "--- 4. 内嵌 Python 资产 ---"
# 先导出文件清单再 grep，避免 pipefail 下 grep -q 提前退出导致 unzip 收到 SIGPIPE 误报
unzip -Z1 "$APK" > "$WORK/apk-list.txt"
grep -q "assets/chaquopy/app.imy" "$WORK/apk-list.txt" || fail "缺少 app.imy（Python 源码包）"
grep -q "assets/chaquopy/stdlib-arm64-v8a.imy" "$WORK/apk-list.txt" || fail "缺少 Python 标准库"
grep -q "lib/arm64-v8a/libpython3.14.so" "$WORK/apk-list.txt" || fail "缺少 Python 3.14 运行时"
cd "$WORK"
unzip -q "$APK" "assets/chaquopy/app.imy" "assets/chaquopy/requirements-common.imy"
PYLIST="$("$PY" - <<'EOF'
import zipfile
app = zipfile.ZipFile("assets/chaquopy/app.imy").namelist()
req = zipfile.ZipFile("assets/chaquopy/requirements-common.imy").namelist()
need_app = ["ncm_engine.pyc", "pyncm/__init__.pyc", "pyncm/apis/track.pyc", "pyncm/utils/crypto.pyc"]
need_req = ["requests/__init__.pyc", "mutagen/__init__.pyc"]
missing = [n for n in need_app if n not in app] + [n for n in need_req if n not in req]
print("\n".join(missing) if missing else "OK")
EOF
)"
[ "$PYLIST" = "OK" ] || fail "Python 资产缺少: $PYLIST"
ok "app.imy 包含 ncm_engine + pyncm，依赖包含 requests/mutagen"

echo "--- 5. 打包字节码真实下载冒烟测试 ---"
"$PY" - <<EOF || fail "打包字节码冒烟测试失败"
import json, os, sys, time, zipfile
work = "$WORK"
for f in ["assets/chaquopy/app.imy", "assets/chaquopy/requirements-common.imy"]:
    zipfile.ZipFile(os.path.join(work, f)).extractall(os.path.join(work, "site"))
site = os.path.join(work, "site")
sys.path.insert(0, site)
import ncm_engine
home = os.path.join(work, "home"); cache = os.path.join(work, "cache")
os.makedirs(home); os.makedirs(cache)
assert json.loads(ncm_engine.init(home, cache))["ok"]
cfg = {"quality":"standard","concurrency":1,"template":"{no}. {title} - {artists}",
       "lyrics":True,"tag":True,"retries":1,"force_http":False,"real_ip":"",
       "log_level":"INFO","auto_resume":True,"skip_existing":True,"timeout":30}
assert json.loads(ncm_engine.configure(json.dumps(cfg)))["ok"]
r = json.loads(ncm_engine.resolve_link("https://music.163.com/song?id=478507889"))
assert r["ok"] and r["track_count"] == 1, r
sr = json.loads(ncm_engine.search_songs("起风了", "3", "0"))
assert sr["ok"] and sr["tracks"] and len(sr["tracks"]) <= 3, sr
print("search ok:", sr["tracks"][0]["title"], "-", sr["tracks"][0]["artists"])
bad_play = json.loads(ncm_engine.get_play_url("0"))
assert bad_play.get("ok") is False and bad_play.get("error"), bad_play
st = json.loads(ncm_engine.start_download(json.dumps({
    "kind":"song","id":"478507889","title":r["title"],
    "staging_dir":os.path.join(work,"staging"),"in_place":False,"subfolder":"verify"})))
assert st["ok"], st
final = None
for _ in range(120):
    final = json.loads(ncm_engine.get_state())
    if final["status"] in ("completed","failed","cancelled"):
        break
    time.sleep(0.5)
assert final and final["status"] == "completed", final
item = final["items"][0]
assert item["state"] == "done" and item["size"] > 100000, item
assert item["copied"] is False
assert item["sidecars"], "歌词 sidecar 未暴露：%r" % item
print("downloaded:", item["rel_path"], item["size"], "bytes")
print("sidecars  :", item["sidecars"])

# 模拟 Kotlin 的 SAF 复制逻辑：音频 + sidecars 全部复制成功后才 mark_copied
task = final["task"]
saf = os.path.join(work, "saf_target")
os.makedirs(saf, exist_ok=True)
for rel in [item["rel_path"]] + item["sidecars"]:
    src = os.path.join(task["staging_dir"], rel)
    assert os.path.isfile(src), "暂存文件不存在：%s" % src
    dst = os.path.join(saf, rel)
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    open(dst, "wb").write(open(src, "rb").read())
assert any(name.endswith(".lrc") for name in os.listdir(os.path.dirname(dst))), "SAF 目标目录缺少歌词"
marked = json.loads(ncm_engine.mark_copied(str(item["id"])))
assert marked.get("ok"), marked
after = json.loads(ncm_engine.get_state())
assert after["items"][0]["copied"] is True
lrc_in_saf = [os.path.join(dp, f) for dp, _, fs in os.walk(saf) for f in fs if f.endswith(".lrc")]
assert lrc_in_saf, "SAF 目标目录中未找到 .lrc"
print("SAF copy ok:", len(lrc_in_saf), "lrc files")

# 6) 补充歌词接口（probe_audio / fetch_lyrics_by_id / match_lyrics）冒烟
#    模拟旧版本用户现场：目录里只有带标签的音频、没有 .lrc
bf_dir = os.path.join(work, "backfill")
os.makedirs(bf_dir, exist_ok=True)
tagged_audio = None
for dp, _, fs in os.walk(saf):
    for f in fs:
        if f.endswith(".mp3"):
            tagged_audio = os.path.join(dp, f)
assert tagged_audio, "找不到冒烟下载的音频"
bf_file = os.path.join(bf_dir, "01. 卡农（经典钢琴版） - dylanf.mp3")
open(bf_file, "wb").write(open(tagged_audio, "rb").read())
probe = json.loads(ncm_engine.probe_audio(bf_file))
assert probe["ok"] and probe["song_id"] == 478507889, probe
assert probe["tags"]["title"] == "卡农（经典钢琴版）" and "dylanf" in probe["tags"]["artists"], probe
lyric1 = json.loads(ncm_engine.fetch_lyrics_by_id(478507889))
assert lyric1["ok"] and lyric1["has_lyric"] and "[00:" in lyric1["lyric"], lyric1
open(os.path.join(bf_dir, "01. 卡农（经典钢琴版） - dylanf.lrc"), "w", encoding="utf-8").write(lyric1["lyric"])
print("backfill probe: song_id=%s id_source=%s duration=%s" % (
    probe["song_id"], probe["id_source"], probe["duration_ms"]))

# 去掉 comment/COMM 标签后走搜索匹配路径
from mutagen.id3 import ID3
id3 = ID3(bf_file)
id3.delall("COMM")
id3.save(v2_version=3)
probe2 = json.loads(ncm_engine.probe_audio(bf_file))
assert probe2["ok"] and probe2["song_id"] == 0, probe2
lookup = json.loads(ncm_engine.match_lyrics(json.dumps({
    "title": probe2["tags"].get("title", ""),
    "artists": probe2["tags"].get("artists", ""),
    "album": probe2["tags"].get("album", ""),
    "duration_ms": probe2["duration_ms"],
    "file_name": "01. 卡农（经典钢琴版） - dylanf.mp3",
    "min_score": 0.8,
})))
assert lookup["ok"] and lookup["match"] and lookup["match"]["song_id"] == 478507889, lookup
assert lookup["has_lyric"] and "[00:" in lookup["lyric"], lookup
print("backfill search match: id=%s score=%s lyric_len=%s" % (
    lookup["match"]["song_id"], lookup["match"]["score"], len(lookup["lyric"])))
# 模拟 Kotlin 写回 .lrc（同名文件已存在则跳过）
if not os.path.isfile(os.path.join(bf_dir, "01. 卡农（经典钢琴版） - dylanf.lrc")):
    raise AssertionError("模拟写回 lrc 失败")
print("backfill simulation ok:", len(os.listdir(bf_dir)), "files in dir")
EOF
ok "APK 内打包的 Python 字节码可完成真实解析+下载（state/completed）"

echo
echo "全部验证通过。"
