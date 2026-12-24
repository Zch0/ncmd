#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""ncm_engine 自动化测试脚本。

覆盖 docs/ENGINE_CONTRACT.md 中“测试要求”的 9 项：
  1. init/configure/get_versions 基本契约、日志文件生成
  2. resolve_link：真实网络（歌单/单曲/专辑/歌手），分享文本与纯 ID
  3. Cookie 校验失败路径
  4. 匿名会话下载免费歌曲 + 标签 + 歌词 + state 字段一致性 + SAF 标记
  5. 断点续传（预写 .part 前 N 字节，最终 sha256 与完整文件一致）
  6. 暂停/恢复（>3MB 文件，暂停时 .part 保留）
  7. 取消（状态 cancelled，staging 被清理）
  8. 错误路径（非法链接、未知类型、空 staging_dir 等返回中文错误）
  9. 进程级恢复（子进程被强杀后，新引擎实例 get_pending_task 恢复并续传）

运行方式（可在任意目录执行；脚本会把 vendored 源目录放到 sys.path 首位并切换 cwd）::

    cd /path/to/ncmd
    python3 scripts/test_engine.py

环境变量：
  * NCMD_SKIP_NETWORK=1  跳过所有需要访问网易云网络的用例。
"""

import hashlib
import importlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
import traceback

# 把 vendored 的 python 源目录（含 pyncm 与 ncm_engine）放到 import 路径最前面
_HERE = os.path.dirname(os.path.abspath(__file__))
PY_DIR = os.path.abspath(os.path.join(_HERE, "..", "android-app", "app", "src", "main", "python"))
if PY_DIR not in sys.path:
    sys.path.insert(0, PY_DIR)
# 切到 vendored 源目录，避免调用方 cwd 中的同名包遮蔽（例如仓库根的 pyncm/）
os.chdir(PY_DIR)

import ncm_engine as eng  # noqa: E402

# ---------------------------------------------------------------------------
# 常量
# ---------------------------------------------------------------------------
ROOT = os.path.join(os.path.dirname(_HERE), ".tmp", "engine_tests")
HOME = os.path.join(ROOT, "home")
CACHE = os.path.join(ROOT, "cache")

SONG_ID = 478507889         # 卡农（经典钢琴版）- dylanf（免费歌曲，标准音质可匿名下载）
PLAYLIST_ID = 24381616      # 1274 首的大歌单（用于预览截断）
ALBUM_ID = 32311            # 神的游戏 - 张悬（9 首）
ARTIST_ID = 10557           # 张悬（专辑数、歌曲数较少，解析快）
USER_ID = 315542615         # mos9527

SKIP_NETWORK = os.environ.get("NCMD_SKIP_NETWORK", "").strip() == "1"

SUBFOLDER = "测试歌单"

BASE_CONFIG = {
    "quality": "standard",
    "concurrency": 2,
    "template": "{no}. {title} - {artists}",
    "lyrics": True,
    "tag": True,
    "save_cover": False,
    "retries": 2,
    "force_http": False,
    "real_ip": "",
    "device_id": "",
    "log_level": "INFO",
    "auto_resume": True,
    "skip_existing": True,
    "timeout": 30,
}

STATE_KEYS = {"ok", "status", "task", "counts", "bytes", "items"}
TASK_KEYS = {
    "task_id",
    "title",
    "kind",
    "id",
    "quality",
    "total",
    "staging_dir",
    "in_place",
    "subfolder",
}
COUNT_KEYS = {"total", "done", "failed", "skipped", "downloading", "pending"}
BYTES_KEYS = {"done", "total", "speed", "eta_seconds"}
ITEM_KEYS = {
    "id",
    "no",
    "title",
    "artists",
    "state",
    "progress",
    "bytes_done",
    "bytes_total",
    "speed",
    "rel_path",
    "error",
    "copied",
    "size",
    "sidecars",
}
ACCOUNT_KEYS = {
    "ok",
    "logged_in",
    "anonymous",
    "uid",
    "nickname",
    "avatar_url",
    "vip_type",
    "vip_label",
    "level",
    "last_ip",
}
RESOLVE_KEYS = {
    "ok",
    "kind",
    "id",
    "title",
    "subtitle",
    "cover",
    "track_count",
    "tracks",
    "preview_truncated",
}
RESOLVE_TRACK_KEYS = {"id", "no", "title", "artists", "album", "duration_ms", "cover"}
START_KEYS = {"ok", "task_id", "title", "total"}
LOG_LINE_KEYS = {"seq", "ts", "level", "msg"}

ITEM_STATES = {
    "pending",
    "fetching",
    "downloading",
    "tagging",
    "done",
    "failed",
    "skipped",
}
TASK_STATUSES = {"idle", "downloading", "paused", "completed", "failed", "cancelled"}

ARTIFACTS = {}


# ---------------------------------------------------------------------------
# 断言 / 工具
# ---------------------------------------------------------------------------
def _json(resp, label="响应"):
    assert isinstance(resp, str), "%s 必须返回 str，实际 %r" % (label, type(resp))
    try:
        data = json.loads(resp)
    except Exception:
        raise AssertionError("%s 不是合法 JSON：%r" % (label, resp[:500]))
    assert isinstance(data, dict), "%s 应为 JSON object：%r" % (label, data)
    return data


def assert_ok(data, label="操作"):
    assert data.get("ok") is True, "%s 失败：%s" % (label, data)


def assert_fail(data, label="操作"):
    assert data.get("ok") is False, "%s 应失败但返回：%s" % (label, data)
    error = data.get("error")
    assert isinstance(error, str) and error.strip(), "%s 缺少中文 error：%s" % (label, data)
    assert isinstance(data.get("detail", ""), str), "%s detail 应为 str：%s" % (label, data)
    assert re.search(r"[\u4e00-\u9fff]", error), "%s 的 error 应为中文：%r" % (label, error)


def check_have(keys, actual, label):
    missing = set(keys) - set(actual)
    extra = set(actual) - set(keys)
    assert not missing, "%s 缺少字段 %s" % (label, sorted(missing))
    assert not extra, "%s 存在多余字段 %s" % (label, sorted(extra))


def validate_account(data):
    check_have(ACCOUNT_KEYS, data.keys(), "Account")
    assert isinstance(data["logged_in"], bool)
    assert isinstance(data["anonymous"], bool)
    assert isinstance(data["uid"], int)
    assert isinstance(data["vip_type"], int)
    assert isinstance(data["level"], int)
    for key in ("nickname", "avatar_url", "vip_label", "last_ip"):
        assert isinstance(data[key], str), "Account.%s 应为 str" % key


def validate_state(data, require_task=True):
    check_have(STATE_KEYS, data.keys(), "State")
    assert data["status"] in TASK_STATUSES, "非法状态 %r" % data["status"]
    check_have(COUNT_KEYS, data["counts"].keys(), "State.counts")
    check_have(BYTES_KEYS, data["bytes"].keys(), "State.bytes")
    items = data["items"]
    assert isinstance(items, list)
    counts = data["counts"]
    assert counts["total"] == len(items), "counts.total 与 items 数量不一致"
    counted = sum(counts[key] for key in ("done", "failed", "skipped", "downloading", "pending"))
    assert counted == counts["total"], "counts 各状态之和 != total：%s" % counts
    for item in items:
        check_have(ITEM_KEYS, item.keys(), "State.items[]")
        assert item["state"] in ITEM_STATES, "非法 item 状态：%r" % item["state"]
        assert isinstance(item["id"], int)
        assert isinstance(item["no"], int)
        assert isinstance(item["title"], str)
        assert isinstance(item["artists"], str)
        assert isinstance(item["progress"], int) and -1 <= item["progress"] <= 100
        assert isinstance(item["bytes_done"], int) and item["bytes_done"] >= 0
        assert isinstance(item["bytes_total"], int) and item["bytes_total"] >= 0
        assert isinstance(item["speed"], int) and item["speed"] >= 0
        assert isinstance(item["rel_path"], str)
        assert isinstance(item["error"], str)
        assert isinstance(item["copied"], bool)
        assert isinstance(item["size"], int) and item["size"] >= 0
        assert isinstance(item.get("sidecars"), list), "sidecars 应为列表"
        assert all(isinstance(name, str) and name for name in item["sidecars"])
    bytes_info = data["bytes"]
    for key in ("done", "total", "speed", "eta_seconds"):
        assert isinstance(bytes_info[key], int), "bytes.%s 应为 int" % key
    assert bytes_info["done"] >= 0
    assert bytes_info["total"] >= 0
    assert bytes_info["speed"] >= 0
    assert bytes_info["eta_seconds"] >= -1
    if require_task:
        assert isinstance(data["task"], dict), "有任务时 task 不应为 null"
        check_have(TASK_KEYS, data["task"].keys(), "State.task")
        assert isinstance(data["task"]["task_id"], str) and data["task"]["task_id"]
        assert isinstance(data["task"]["title"], str)
        assert isinstance(data["task"]["kind"], str)
        assert isinstance(data["task"]["id"], str)
        assert isinstance(data["task"]["quality"], str)
        assert isinstance(data["task"]["total"], int)
        assert isinstance(data["task"]["staging_dir"], str)
        assert isinstance(data["task"]["in_place"], bool)
        assert isinstance(data["task"]["subfolder"], str)


def poll(predicate, timeout=30.0, interval=0.05, message="等待超时"):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = predicate()
        if last:
            return last
        time.sleep(interval)
    raise AssertionError("%s（最后结果：%r）" % (message, last))


def wait_terminal(timeout=180.0):
    """轮询 get_state 直到进入终态，返回最后一次 State。"""

    def _check():
        state = _json(eng.get_state(), "get_state")
        assert_ok(state, "get_state")
        return state if state["status"] in ("completed", "failed", "cancelled") else None

    return poll(_check, timeout=timeout, interval=0.05, message="等待任务结束超时")


def configure(**overrides):
    config = dict(BASE_CONFIG)
    config.update(overrides)
    data = _json(eng.configure(json.dumps(config)), "configure")
    assert_ok(data, "configure")
    return data


def set_config_for_download(**overrides):
    base = dict(BASE_CONFIG)
    base.update(
        {
            "quality": "standard",
            "concurrency": 2,
            "lyrics": False,
            "tag": False,
            "skip_existing": True,
            "retries": 2,
            "timeout": 30,
        }
    )
    base.update(overrides)
    data = _json(eng.configure(json.dumps(base)), "configure")
    assert_ok(data, "configure")


def start_song(staging_dir, in_place=True, subfolder=SUBFOLDER):
    response = _json(
        eng.start_download(
            json.dumps(
                {
                    "kind": "song",
                    "id": str(SONG_ID),
                    "title": ARTIFACTS.get("song_title", "卡农（经典钢琴版）"),
                    "staging_dir": staging_dir,
                    "in_place": in_place,
                    "subfolder": subfolder,
                }
            )
        ),
        "start_download",
    )
    assert_ok(response, "start_download")
    return response


def walk_files(directory):
    found = []
    if not os.path.isdir(directory):
        return found
    for dirpath, _dirnames, filenames in os.walk(directory):
        for filename in filenames:
            found.append(os.path.join(dirpath, filename))
    return found


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def fresh_dir(name):
    path = os.path.join(ROOT, name)
    shutil.rmtree(path, ignore_errors=True)
    os.makedirs(path, exist_ok=True)
    return path


def require_artifacts(*keys):
    missing = [key for key in keys if key not in ARTIFACTS]
    assert not missing, "缺少前置用例产物 %s（前置用例可能失败）" % missing


# ---------------------------------------------------------------------------
# 用例 1：init / configure / get_versions / 日志
# ---------------------------------------------------------------------------
def test_01_init_and_logs():
    shutil.rmtree(ROOT, ignore_errors=True)
    os.makedirs(ROOT, exist_ok=True)

    response = _json(eng.init(HOME, CACHE), "init")
    assert_ok(response, "init")
    check_have({"ok", "version", "python", "log_file"}, response.keys(), "init")
    assert re.fullmatch(r"\d+\.\d+\.\d+", response["version"]), "version 格式异常"
    assert response["python"].startswith("3."), "python 版本异常：%r" % response["python"]
    log_file = response["log_file"]
    assert isinstance(log_file, str) and os.path.isfile(log_file), "日志文件未生成：%r" % log_file
    assert os.path.abspath(log_file).startswith(os.path.abspath(HOME)), "日志文件不在 home_dir 下"

    configured = _json(eng.configure(json.dumps(BASE_CONFIG)), "configure")
    assert_ok(configured, "configure")
    check_have({"ok"}, configured.keys(), "configure")

    versions = _json(eng.get_versions(), "get_versions")
    assert_ok(versions, "get_versions")
    check_have({"ok", "python", "pyncm", "requests"}, versions.keys(), "get_versions")
    assert versions["pyncm"] == "1.8.1", "pyncm 版本异常：%r" % versions["pyncm"]
    assert versions["python"] == response["python"]
    assert versions["requests"], "requests 版本为空"

    account = _json(eng.account_status(), "account_status")
    assert_ok(account, "account_status")
    validate_account(account)
    assert account["logged_in"] is False
    assert account["anonymous"] is True
    assert account["vip_label"] == "无VIP"

    bad_config = _json(eng.configure("this-is-not-json"), "configure-bad")
    assert_fail(bad_config, "configure(bad)")
    # 恢复有效配置
    configure()

    logs = _json(eng.get_logs(0), "get_logs")
    assert_ok(logs, "get_logs")
    check_have({"ok", "lines", "next"}, logs.keys(), "get_logs")
    assert isinstance(logs["lines"], list) and logs["lines"], "日志行不应为空"
    seqs = []
    for line in logs["lines"]:
        check_have(LOG_LINE_KEYS, line.keys(), "get_logs.lines[]")
        assert isinstance(line["seq"], int) and line["seq"] > 0
        assert isinstance(line["ts"], str) and line["ts"]
        assert line["level"] in ("DEBUG", "INFO", "WARNING", "ERROR", "CRITICAL")
        assert isinstance(line["msg"], str)
        seqs.append(line["seq"])
    assert seqs == sorted(seqs), "get_logs 的 seq 应递增"
    assert logs["next"] == seqs[-1], "next 应等于最后一条 seq"

    export = _json(eng.export_log_text(), "export_log_text")
    assert_ok(export, "export_log_text")
    check_have({"ok", "text", "truncated"}, export.keys(), "export_log_text")
    assert isinstance(export["text"], str) and export["text"].strip()
    assert isinstance(export["truncated"], bool)

    before = logs["next"]
    cleared = _json(eng.clear_logs(), "clear_logs")
    assert_ok(cleared, "clear_logs")
    check_have({"ok"}, cleared.keys(), "clear_logs")
    after = _json(eng.get_logs(0), "get_logs-after-clear")
    assert_ok(after, "get_logs")
    assert isinstance(after["next"], int)
    assert after["next"] <= before, "clear_logs 后 seq 不应回退增加"
    configure()  # 重新产生一条日志，验证日志系统仍可用
    again = _json(eng.get_logs(0), "get_logs-again")
    assert_ok(again, "get_logs")


# ---------------------------------------------------------------------------
# 用例 2：resolve_link 真实网络
# ---------------------------------------------------------------------------
def _validate_resolve(data, expected_kind, expected_id):
    assert_ok(data, "resolve_link(%s)" % expected_kind)
    check_have(RESOLVE_KEYS, data.keys(), "Resolve")
    assert data["kind"] == expected_kind, "kind 应为 %r，实际 %r" % (expected_kind, data["kind"])
    assert data["id"] == str(expected_id), "id 应为 %r，实际 %r" % (expected_id, data["id"])
    assert isinstance(data["title"], str) and data["title"].strip(), "title 不应为空"
    assert isinstance(data["subtitle"], str)
    assert isinstance(data["cover"], str)
    assert isinstance(data["track_count"], int) and data["track_count"] >= 0
    assert isinstance(data["preview_truncated"], bool)
    tracks = data["tracks"]
    assert isinstance(tracks, list) and tracks, "tracks 不应为空"
    assert len(tracks) <= 300, "预览不应超过 300 首"
    for track in tracks:
        check_have(RESOLVE_TRACK_KEYS, track.keys(), "Resolve.tracks[]")
        assert isinstance(track["id"], int) and track["id"] > 0
        assert isinstance(track["no"], int) and track["no"] >= 0
        assert isinstance(track["title"], str) and track["title"].strip()
        assert isinstance(track["artists"], str) and track["artists"].strip()
        assert isinstance(track["album"], str)
        assert isinstance(track["duration_ms"], int) and track["duration_ms"] >= 0
        assert isinstance(track["cover"], str)
    return data


def test_02_resolve_link():
    configure(quality="standard", timeout=30)

    share = (
        "分享binaryify创建的歌单「binaryify喜欢的音乐」: "
        "http://music.163.com/playlist?id=%d (来自@网易云音乐)" % PLAYLIST_ID
    )
    playlist = _validate_resolve(_json(eng.resolve_link(share), "resolve-playlist"), "playlist", PLAYLIST_ID)
    assert playlist["track_count"] >= 1000, "大歌单 track_count 异常：%d" % playlist["track_count"]
    assert playlist["preview_truncated"] is True, "大歌单应标记 preview_truncated"
    assert 0 < len(playlist["tracks"]) <= 300, "大歌单预览数量异常：%d" % len(playlist["tracks"])

    song_by_url = _validate_resolve(
        _json(eng.resolve_link("https://music.163.com/song?id=%d" % SONG_ID), "resolve-song-url"),
        "song",
        SONG_ID,
    )
    assert song_by_url["track_count"] == 1
    assert song_by_url["preview_truncated"] is False
    ARTIFACTS["song_title"] = song_by_url["title"]

    song_by_id = _validate_resolve(_json(eng.resolve_link(str(SONG_ID)), "resolve-song-id"), "song", SONG_ID)
    assert song_by_id["id"] == str(SONG_ID)

    album = _validate_resolve(
        _json(eng.resolve_link("https://music.163.com/album?id=%d" % ALBUM_ID), "resolve-album"),
        "album",
        ALBUM_ID,
    )
    assert album["track_count"] == len(album["tracks"]), "专辑预览应完整"
    assert album["preview_truncated"] is False

    artist = _validate_resolve(
        _json(eng.resolve_link("https://music.163.com/artist?id=%d" % ARTIST_ID), "resolve-artist"),
        "artist",
        ARTIST_ID,
    )
    assert artist["track_count"] == len(artist["tracks"]), "小歌手应能完整解析"
    assert artist["preview_truncated"] is False

    user = _validate_resolve(
        _json(eng.resolve_link("https://music.163.com/#/user/home?id=%d" % USER_ID), "resolve-user"),
        "user",
        USER_ID,
    )
    assert user["track_count"] >= len(user["tracks"])


# ---------------------------------------------------------------------------
# 用例 3：Cookie 校验失败
# ---------------------------------------------------------------------------
def test_03_login_invalid_cookie():
    configure(timeout=20)
    first = _json(eng.login("MUSIC_U=invalid_token_for_test"), "login-invalid")
    assert_fail(first, "login(无效 MUSIC_U)")
    assert "Cookie" in first["error"] or "无效" in first["error"], first["error"]

    second = _json(eng.login("definitely-not-a-cookie-token"), "login-bare-token")
    assert_fail(second, "login(裸 token)")

    account = _json(eng.account_status(), "account_status")
    assert_ok(account, "account_status")
    validate_account(account)
    assert account["logged_in"] is False, "无效 Cookie 后不应处于登录状态"


# ---------------------------------------------------------------------------
# 用例 4：完整下载免费歌曲（标签 + 歌词 + SAF 标记）
# ---------------------------------------------------------------------------
def test_04_download_song():
    configure(
        quality="standard",
        concurrency=2,
        lyrics=True,
        tag=True,
        save_cover=False,
        skip_existing=True,
        timeout=30,
    )
    resolved = _json(eng.resolve_link(str(SONG_ID)), "resolve-song")
    assert_ok(resolved, "resolve_link")
    ARTIFACTS["song_title"] = resolved["title"]

    staging = fresh_dir("staging_download")
    started = time.time()
    response = _json(
        eng.start_download(
            json.dumps(
                {
                    "kind": "song",
                    "id": str(SONG_ID),
                    "title": resolved["title"],
                    "staging_dir": staging,
                    "in_place": False,
                    "subfolder": SUBFOLDER,
                }
            )
        ),
        "start_download",
    )
    elapsed = time.time() - started
    assert_ok(response, "start_download")
    check_have(START_KEYS, response.keys(), "StartDownload")
    assert response["task_id"]
    assert response["title"]
    assert response["total"] == 1
    assert elapsed < 2.5, "start_download 必须立即返回（实际 %.2fs）" % elapsed

    state = wait_terminal(180)
    validate_state(state)
    assert state["status"] == "completed", "下载未完成：%s" % state["status"]
    assert state["counts"] == {
        "total": 1,
        "done": 1,
        "failed": 0,
        "skipped": 0,
        "downloading": 0,
        "pending": 0,
    }
    assert state["bytes"]["done"] > 100000
    assert state["bytes"]["done"] == state["bytes"]["total"]
    assert state["bytes"]["eta_seconds"] == -1

    item = state["items"][0]
    assert item["id"] == SONG_ID
    assert item["state"] == "done"
    assert item["progress"] == 100
    assert item["size"] > 100000 and item["bytes_done"] == item["size"]
    assert item["copied"] is False, "in_place=false 时不应自动标记 copied"
    assert item["rel_path"].startswith(SUBFOLDER + "/"), item["rel_path"]
    assert item["rel_path"].endswith(".mp3"), item["rel_path"]
    assert "卡农（经典钢琴版）" in item["rel_path"]

    audio_path = os.path.join(staging, item["rel_path"])
    assert os.path.isfile(audio_path), "音频文件不存在：%s" % audio_path
    assert os.path.getsize(audio_path) == item["size"]
    lrc_path = os.path.splitext(audio_path)[0] + ".lrc"
    assert os.path.isfile(lrc_path), "歌词文件不存在：%s" % lrc_path
    with open(lrc_path, "r", encoding="utf-8") as handle:
        lyric_text = handle.read()
    assert len(lyric_text) > 10 and "[00:" in lyric_text, "歌词内容异常"

    # 歌词必须作为 sidecar 暴露给 Kotlin，否则 SAF 模式下不会被复制（回归测试）
    rel_lrc = os.path.splitext(item["rel_path"])[0] + ".lrc"
    assert item.get("sidecars") == [rel_lrc], "sidecars 应包含歌词相对路径：%r" % item.get("sidecars")
    assert os.path.join(staging, rel_lrc) == lrc_path

    from mutagen.id3 import COMM  # noqa: F401
    from mutagen.mp3 import MP3

    audio = MP3(audio_path)
    assert audio.tags is not None, "未写入 ID3 标签"
    assert "卡农（经典钢琴版）" in "".join(audio.tags.getall("TIT2")[0].text)
    assert "dylanf" in "".join(audio.tags.getall("TPE1")[0].text)
    assert "卡农Canon in D" in "".join(audio.tags.getall("TALB")[0].text)
    assert str(audio.tags.getall("TDRC")[0].text[0]) == "2017"
    assert str(audio.tags.getall("TRCK")[0].text[0]) == "1"
    comments = [str(frame) for frame in audio.tags.getall("COMM")]
    assert any("music.163.com" in comment for comment in comments), "缺少 comment 标签"

    ARTIFACTS["sha_tagged"] = sha256_of(audio_path)
    ARTIFACTS["tagged_size"] = os.path.getsize(audio_path)
    reference = os.path.join(ROOT, "ref_tagged.mp3")
    shutil.copyfile(audio_path, reference)
    ARTIFACTS["tagged_path"] = reference

    marked = _json(eng.mark_copied(SONG_ID), "mark_copied")
    assert_ok(marked, "mark_copied")
    after = _json(eng.get_state(), "get_state")
    validate_state(after)
    assert after["items"][0]["copied"] is True
    assert walk_files(staging) == [], "mark_copied 后 staging 应为空"

    pending = _json(eng.get_pending_task(), "get_pending_task")
    assert pending["ok"] is True and pending["status"] == "idle" and pending["task"] is None


# ---------------------------------------------------------------------------
# 用例 5：断点续传
# ---------------------------------------------------------------------------
def test_05_resume_from_part():
    set_config_for_download()

    # 5.1 先完整下载一次，得到参照文件
    staging_raw = fresh_dir("staging_raw")
    start_song(staging_raw, in_place=True)
    raw_state = wait_terminal(180)
    validate_state(raw_state)
    assert raw_state["status"] == "completed", raw_state
    raw_item = raw_state["items"][0]
    assert raw_item["copied"] is True, "in_place=true 时 done 项应 copied=true"
    raw_path = os.path.join(staging_raw, raw_item["rel_path"])
    assert os.path.isfile(raw_path)
    raw_size = os.path.getsize(raw_path)
    raw_sha = sha256_of(raw_path)
    ARTIFACTS.update(
        {
            "raw_path": raw_path,
            "raw_sha": raw_sha,
            "raw_size": raw_size,
            "raw_basename": os.path.basename(raw_path),
            "raw_staging": staging_raw,
        }
    )
    assert raw_sha != ARTIFACTS.get("sha_tagged"), "未打标签的原始文件不应与带标签文件相同"

    # 5.2 预写 .part 前 N 字节，验证 Range 续传
    prefix_size = 1_000_000
    assert raw_size > prefix_size * 2, "参照文件太小，无法构造可靠续传场景"
    staging_resume = fresh_dir("staging_resume")
    part_dir = os.path.join(staging_resume, SUBFOLDER)
    os.makedirs(part_dir, exist_ok=True)
    part_path = os.path.join(part_dir, ARTIFACTS["raw_basename"] + ".part")
    with open(raw_path, "rb") as source, open(part_path, "wb") as target:
        target.write(source.read(prefix_size))
    assert os.path.getsize(part_path) == prefix_size

    start_song(staging_resume, in_place=True)
    resumed_state = wait_terminal(180)
    validate_state(resumed_state)
    assert resumed_state["status"] == "completed", resumed_state
    resumed_item = resumed_state["items"][0]
    resumed_path = os.path.join(staging_resume, resumed_item["rel_path"])
    assert os.path.isfile(resumed_path)
    assert os.path.getsize(resumed_path) == raw_size, "续传后文件大小不一致"
    assert sha256_of(resumed_path) == raw_sha, "续传后 sha256 与完整文件不一致"

    log_text = _json(eng.export_log_text(), "export_log_text")["text"]
    assert "续传" in log_text, "日志中缺少续传记录"
    assert str(prefix_size) in log_text, "日志中缺少续传偏移值 %d" % prefix_size

    # 5.3 skip_existing：对已完成的同一目标再次下载应跳过
    start_song(staging_raw, in_place=True)
    skipped_state = wait_terminal(120)
    validate_state(skipped_state)
    assert skipped_state["status"] == "completed"
    assert skipped_state["counts"]["skipped"] == 1
    assert skipped_state["counts"]["done"] == 0
    assert skipped_state["items"][0]["state"] == "skipped"
    assert os.path.getsize(raw_path) == raw_size, "skip_existing 不应改动已有文件"


# ---------------------------------------------------------------------------
# 用例 6：暂停 / 恢复
# ---------------------------------------------------------------------------
def test_06_pause_resume():
    require_artifacts("raw_sha", "raw_size", "raw_basename")
    set_config_for_download()

    staging = fresh_dir("staging_pause")
    start_song(staging, in_place=True)

    def downloading_enough():
        state = _json(eng.get_state(), "get_state")
        if state["status"] == "downloading" and state["bytes"]["done"] >= 64_000:
            return state
        return None

    before_pause = poll(
        downloading_enough, timeout=90, interval=0.005, message="等待下载进入中段超时"
    )
    assert before_pause["bytes"]["total"] > 3_000_000, "暂停用例需要 >3MB 的文件"

    paused = _json(eng.pause_download(), "pause_download")
    assert_ok(paused, "pause_download")
    check_have({"ok"}, paused.keys(), "pause_download")

    def paused_state():
        state = _json(eng.get_state(), "get_state")
        return state if state["status"] == "paused" else None

    state = poll(paused_state, timeout=10, message="等待状态变为 paused 超时")
    validate_state(state)
    assert state["counts"]["downloading"] == 0
    assert state["items"][0]["state"] in ("pending", "done")

    part_files = [path for path in walk_files(staging) if path.endswith(".part")]
    assert part_files, "暂停后应保留 .part 文件"
    part_path = part_files[0]
    first_size = os.path.getsize(part_path)
    assert first_size > 0, ".part 文件不应为空"
    time.sleep(0.6)
    second_size = os.path.getsize(part_path)
    assert second_size == first_size, "暂停后 .part 不应继续增长（%d -> %d）" % (first_size, second_size)

    resumed = _json(eng.resume_download(), "resume_download")
    assert_ok(resumed, "resume_download")
    check_have({"ok"}, resumed.keys(), "resume_download")

    final_state = wait_terminal(180)
    validate_state(final_state)
    assert final_state["status"] == "completed", final_state
    item = final_state["items"][0]
    final_path = os.path.join(staging, item["rel_path"])
    assert os.path.isfile(final_path)
    assert os.path.getsize(final_path) == ARTIFACTS["raw_size"]
    assert sha256_of(final_path) == ARTIFACTS["raw_sha"], "暂停恢复后文件内容不一致"


# ---------------------------------------------------------------------------
# 用例 7：取消
# ---------------------------------------------------------------------------
def test_07_cancel():
    set_config_for_download()
    staging = fresh_dir("staging_cancel")
    start_song(staging, in_place=True)

    def downloading_started():
        state = _json(eng.get_state(), "get_state")
        if state["status"] == "downloading" and state["bytes"]["done"] >= 64_000:
            return state
        return None

    poll(downloading_started, timeout=90, interval=0.005, message="等待下载开始超时")
    cancelled = _json(eng.cancel_download(), "cancel_download")
    assert_ok(cancelled, "cancel_download")
    check_have({"ok"}, cancelled.keys(), "cancel_download")

    def cancelled_state():
        state = _json(eng.get_state(), "get_state")
        return state if state["status"] == "cancelled" else None

    state = poll(cancelled_state, timeout=15, message="等待状态变为 cancelled 超时")
    validate_state(state)

    def cleaned():
        return walk_files(staging) == []

    poll(cleaned, timeout=15, message="取消后 staging 未被清理")
    pending = _json(eng.get_pending_task(), "get_pending_task")
    assert pending == {"ok": True, "status": "idle", "task": None, "items": []}, pending


# ---------------------------------------------------------------------------
# 用例 8：错误路径
# ---------------------------------------------------------------------------
def test_08_error_paths():
    configure()
    for bad_link in ("", "这不是链接", "https://example.com/foo", "https://music.163.com/video?id=123"):
        response = _json(eng.resolve_link(bad_link), "resolve-invalid")
        assert_fail(response, "resolve_link(%r)" % bad_link)
        assert "error" in response

    bad_requests = [
        "not-a-json",
        json.dumps({"kind": "song", "id": str(SONG_ID), "staging_dir": ""}),
        json.dumps({"kind": "mv", "id": "123", "staging_dir": os.path.join(ROOT, "unused")}),
        json.dumps({"kind": "song", "id": "abc", "staging_dir": os.path.join(ROOT, "unused")}),
    ]
    for bad in bad_requests:
        response = _json(eng.start_download(bad), "start_download-invalid")
        assert_fail(response, "start_download(%r)" % bad[:60])

    if not SKIP_NETWORK:
        response = _json(
            eng.resolve_link("https://music.163.com/playlist?id=999999999999"), "resolve-missing"
        )
        assert_fail(response, "resolve_link(不存在的歌单)")

    # 这些错误路径不应破坏引擎
    state = _json(eng.get_state(), "get_state")
    validate_state(state, require_task=(state["task"] is not None))
    assert state["status"] in TASK_STATUSES


# ---------------------------------------------------------------------------
# 用例 9：进程级恢复
# ---------------------------------------------------------------------------
def test_09_process_recovery():
    global eng
    require_artifacts("raw_sha", "raw_size")
    set_config_for_download()

    staging = fresh_dir("staging_recovery")
    child_code = """
import json, os, sys, time
sys.path.insert(0, {py_dir!r})
import ncm_engine as engine

home = {home!r}
cache = {cache!r}
staging = {staging!r}
engine.init(home, cache)
engine.configure(json.dumps({{"quality": "standard", "concurrency": 2, "lyrics": False,
                             "tag": False, "skip_existing": True, "timeout": 30}}))
engine.start_download(json.dumps({{"kind": "song", "id": "{song_id}", "title": "卡农（经典钢琴版）",
                                  "staging_dir": staging, "in_place": True,
                                  "subfolder": {subfolder!r}}}))
deadline = time.time() + 60
while time.time() < deadline:
    state = json.loads(engine.get_state())
    if state["status"] == "downloading" and state.get("bytes", {{}}).get("done", 0) > 200000:
        sys.stdout.flush()
        os._exit(0)
    time.sleep(0.02)
os._exit(3)
""".format(
        py_dir=PY_DIR,
        home=HOME,
        cache=CACHE,
        staging=staging,
        song_id=SONG_ID,
        subfolder=SUBFOLDER,
    )
    completed = subprocess.run(
        [sys.executable, "-c", child_code],
        capture_output=True,
        text=True,
        timeout=120,
    )
    assert completed.returncode == 0, "子进程异常退出：%s\n%s" % (
        completed.returncode,
        completed.stderr[-2000:],
    )
    state_path = os.path.join(HOME, "state.json")
    assert os.path.isfile(state_path), "子进程未持久化任务状态"
    part_files = [path for path in walk_files(staging) if path.endswith(".part")]
    assert part_files and os.path.getsize(part_files[0]) > 0, "子进程未保留 .part"

    # 用新引擎实例（重新 import）模拟进程重启
    eng = importlib.reload(eng)
    response = _json(eng.init(HOME, CACHE), "init-recovery")
    assert_ok(response, "init-recovery")
    set_config_for_download()

    pending = _json(eng.get_pending_task(), "get_pending_task")
    assert_ok(pending, "get_pending_task")
    assert pending["status"] in ("paused", "downloading"), pending["status"]
    assert isinstance(pending["task"], dict), "应返回未完成任务"
    assert pending["task"]["id"] == str(SONG_ID)
    assert pending["counts"]["total"] == 1, pending["counts"]
    assert len(pending["items"]) == 1
    validate_state(pending)

    resumed = _json(eng.resume_download(), "resume_download")
    assert_ok(resumed, "resume_download")
    final_state = wait_terminal(180)
    validate_state(final_state)
    assert final_state["status"] == "completed", final_state
    item = final_state["items"][0]
    final_path = os.path.join(staging, item["rel_path"])
    assert os.path.isfile(final_path)
    assert os.path.getsize(final_path) == ARTIFACTS["raw_size"]
    assert sha256_of(final_path) == ARTIFACTS["raw_sha"], "进程恢复后续传内容不一致"

    after = _json(eng.get_pending_task(), "get_pending_task-after")
    assert after == {"ok": True, "status": "idle", "task": None, "items": []}, after


# ---------------------------------------------------------------------------
# 用例 10：搜索 + 试听地址
# ---------------------------------------------------------------------------
def _find_playable_track():
    """搜索候选歌曲并逐个尝试获取试听地址，返回 (track, play_url_response)。"""
    candidates = []
    for kw in ("起风了", "晴天"):
        response = _json(eng.search_songs(kw, "5", "0"), "search-preview")
        assert_ok(response, "search_songs(%s)" % kw)
        candidates.extend(response.get("tracks") or [])
    candidates.extend(
        [
            {"id": 2143071143, "title": "起风了", "artists": "小7", "album": "", "duration_ms": 0, "cover": ""},
            {"id": 3440441479, "title": "晴天", "artists": "Jay", "album": "", "duration_ms": 0, "cover": ""},
            {"id": SONG_ID, "title": "卡农（经典钢琴版）", "artists": "dylanf", "album": "", "duration_ms": 0, "cover": ""},
        ]
    )
    seen = set()
    last_errors = []
    for track in candidates:
        song_id = int(track.get("id") or 0)
        if song_id <= 0 or song_id in seen:
            continue
        seen.add(song_id)
        response = _json(eng.get_play_url(str(song_id)), "get_play_url")
        if response.get("ok"):
            return track, response
        last_errors.append("%s:%s" % (song_id, response.get("error")))
    raise AssertionError("未找到可试听歌曲（网络/版权限制）：%s" % "; ".join(last_errors[:8]))


def test_10_search_and_preview():
    configure(retries=1)
    bad = _json(eng.search_songs("   ", "5", "0"), "search-empty")
    assert_fail(bad, "search_songs(空关键词)")

    response = _json(eng.search_songs("起风了", "5", "0"), "search-songs")
    assert_ok(response, "search_songs")
    for key in ("ok", "keyword", "limit", "offset", "total", "has_more", "tracks"):
        assert key in response, "Search 缺少字段 %s" % key
    assert response["keyword"] == "起风了"
    assert response["limit"] == 5 and response["offset"] == 0
    assert isinstance(response["total"], int) and response["total"] > 0
    assert isinstance(response["has_more"], bool)
    tracks = response["tracks"]
    assert isinstance(tracks, list) and tracks, "搜索应有结果"
    assert len(tracks) <= 5
    for track in tracks:
        for key in ("id", "title", "artists", "album", "duration_ms", "cover", "fee"):
            assert key in track, "Search.track 缺少字段 %s" % key
        assert isinstance(track["id"], int) and track["id"] > 0
        assert isinstance(track["title"], str) and track["title"]
        assert isinstance(track["artists"], str) and track["artists"]
        assert isinstance(track["duration_ms"], int) and track["duration_ms"] >= 0
        assert track["cover"].startswith("http"), "封面 URL 异常：%r" % track["cover"]

    # 分页：offset=5 不应与第一页完全重复
    page2 = _json(eng.search_songs("起风了", "5", "5"), "search-page2")
    assert_ok(page2, "search_songs(page2)")
    assert page2["offset"] == 5
    if page2.get("tracks"):
        ids1 = {t["id"] for t in tracks}
        ids2 = {t["id"] for t in page2["tracks"]}
        assert ids1 != ids2, "搜索分页结果未推进"

    # 试听地址错误路径
    bad_play = _json(eng.get_play_url("0"), "get_play_url-invalid")
    assert_fail(bad_play, "get_play_url(无效 ID)")

    track, preview = _find_playable_track()
    assert_ok(preview, "get_play_url")
    for key in ("ok", "song_id", "url", "level", "type", "trial", "trial_start_ms", "trial_end_ms"):
        assert key in preview, "PlayUrl 缺少字段 %s" % key
    assert isinstance(preview["url"], str) and preview["url"].startswith("http")
    assert preview["level"] in ("standard", "higher", "exhigh")
    assert isinstance(preview["trial"], bool)
    assert isinstance(preview["trial_start_ms"], int) and isinstance(preview["trial_end_ms"], int)
    ARTIFACTS["play_track"] = track
    print(
        "preview ok: id=%s title=%r level=%s type=%s trial=%s"
        % (track.get("id"), track.get("title"), preview["level"], preview["type"], preview["trial"])
    )


# ---------------------------------------------------------------------------
# 用例 11：统一下载列表（kind=list）
# ---------------------------------------------------------------------------
def test_11_download_list_task():
    require_artifacts("play_track")
    set_config_for_download(lyrics=False, tag=False)
    bad = _json(
        eng.start_download(
            json.dumps(
                {
                    "kind": "list",
                    "id": "123",
                    "title": "下载列表",
                    "staging_dir": fresh_dir("staging_list_bad"),
                    "tracks": [],
                }
            )
        ),
        "start_download-list-empty",
    )
    assert_fail(bad, "下载列表为空应失败")

    track = ARTIFACTS["play_track"]
    staging = fresh_dir("staging_list")
    request = {
        "kind": "list",
        "id": str(int(time.time())),
        "title": "下载列表",
        "staging_dir": staging,
        "in_place": True,
        "subfolder": "列表测试",
        "tracks": [
            {
                "id": int(track["id"]),
                "no": 1,
                "title": track.get("title") or "test",
                "artists": track.get("artists") or "tester",
                "album": track.get("album") or "",
                "duration_ms": int(track.get("duration_ms") or 0),
                "cover": track.get("cover") or "",
                "fee": int(track.get("fee") or 0),
            }
        ],
    }
    response = _json(eng.start_download(json.dumps(request)), "start_download-list")
    assert_ok(response, "start_download(list)")
    assert response["title"] == "下载列表"
    assert response["total"] == 1

    state = wait_terminal(120)
    validate_state(state)
    assert state["status"] == "completed", state
    assert state["task"]["kind"] == "list", state["task"]
    item = state["items"][0]
    assert item["id"] == int(track["id"])
    assert item["state"] == "done", item
    assert item["size"] > 0 and item["copied"] is True
    final_path = os.path.join(staging, item["rel_path"])
    assert os.path.isfile(final_path) and os.path.getsize(final_path) > 0
    after = _json(eng.get_pending_task(), "get_pending_task-list")
    assert after == {"ok": True, "status": "idle", "task": None, "items": []}, after
    print("download list ok: %s (%s bytes)" % (item["rel_path"], item["size"]))


# ---------------------------------------------------------------------------
# 运行器
# ---------------------------------------------------------------------------
TESTS = [
    ("01 init/configure/get_versions/日志", test_01_init_and_logs, False),
    ("02 resolve_link（歌单/单曲/专辑/歌手/用户）", test_02_resolve_link, True),
    ("03 Cookie 校验失败", test_03_login_invalid_cookie, True),
    ("04 匿名下载免费歌曲（标签+歌词+SAF）", test_04_download_song, True),
    ("05 断点续传（sha256 一致性）", test_05_resume_from_part, True),
    ("06 暂停/恢复（.part 保留）", test_06_pause_resume, True),
    ("07 取消（staging 清理）", test_07_cancel, True),
    ("08 错误路径（中文错误）", test_08_error_paths, False),
    ("09 进程级恢复（子进程强杀）", test_09_process_recovery, True),
    ("10 搜索 + 单曲试听地址", test_10_search_and_preview, True),
    ("11 统一下载列表任务（kind=list）", test_11_download_list_task, True),
]


def main():
    os.makedirs(ROOT, exist_ok=True)
    print("=" * 78)
    print("ncm_engine 测试套件")
    print("python      :", sys.version.split()[0], "(", sys.executable, ")")
    print("engine dir  :", PY_DIR)
    print("temp root   :", ROOT)
    print("network     :", "SKIP" if SKIP_NETWORK else "ON")
    print("=" * 78)

    passed = []
    failed = []
    skipped = []
    started_all = time.time()
    for name, func, needs_network in TESTS:
        if needs_network and SKIP_NETWORK:
            skipped.append(name)
            print("[SKIP] %s（NCMD_SKIP_NETWORK=1）" % name)
            continue
        print("\n[RUN ] %s" % name)
        started = time.time()
        try:
            func()
        except Exception as exc:  # noqa: BLE001
            failed.append((name, exc))
            print("[FAIL] %s（%.2fs）" % (name, time.time() - started))
            traceback.print_exc(limit=6)
        else:
            passed.append(name)
            print("[PASS] %s（%.2fs）" % (name, time.time() - started))

    elapsed = time.time() - started_all
    print("\n" + "=" * 78)
    print("结果汇总：PASS=%d  FAIL=%d  SKIP=%d  总耗时=%.1fs" % (len(passed), len(failed), len(skipped), elapsed))
    for name in passed:
        print("  PASS  %s" % name)
    for name in skipped:
        print("  SKIP  %s" % name)
    for name, exc in failed:
        print("  FAIL  %s  ->  %s" % (name, exc))
    print("=" * 78)

    # 尽力清理后台任务（不影响结果）
    try:
        eng.cancel_download()
    except Exception:
        pass
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(main())
