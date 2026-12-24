#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""ncm_engine 补充歌词接口测试脚本（v1.0.0）。

覆盖 docs/BACKFILL_CONTRACT.md 第 4 节的 6 组用例：
  1. 真实网络下载免费歌曲 478507889（tag=True, lyrics=True），删掉 .lrc 模拟用户现场；
     probe_audio 恢复 song_id / title / artists / album / duration，且不写任何文件。
  2. fetch_lyrics_by_id 返回非空歌词。
  3. 复制音频并删除 comment/COMM 帧（只留 title/artist/album）后，
     match_lyrics 仍能命中同一 id 且 score >= min_score。
  4. 仅文件名（title/artists 为空）从 "01. 卡农（经典钢琴版） - dylanf.mp3" 解析并命中；
     默认模板 "卡农（经典钢琴版） - dylanf.mp3" 也能解析。
  5. 乱造 title/artist → match:null + candidates；未达阈值 → match:null，均不抛异常。
  6. 错误路径：不存在的音频路径 / 非音频文件 / 非法 JSON / 空请求 / 非法歌 ID 返回中文
     ok=false；网络可用时再测“不存在的歌 ID”（NCMD_SKIP_NETWORK=1 时跳过该子项）。

运行方式（可在任意目录执行；脚本会把 vendored 源目录放到 sys.path 首位并切换 cwd）::

    cd /path/to/ncmd
    python3 scripts/test_backfill.py

环境变量：
  * NCMD_SKIP_NETWORK=1  跳过所有需要访问网易云网络的用例（1–5 记 SKIP，6 的联网子项跳过）。

测试临时目录为仓库内 `.tmp/backfill_tests`。
"""

import json
import os
import re
import shutil
import sys
import time
import traceback

# 把 vendored 的 python 源目录（含 pyncm 与 ncm_engine）放到 import 路径最前面
_HERE = os.path.dirname(os.path.abspath(__file__))
PY_DIR = os.path.abspath(os.path.join(_HERE, "..", "android-app", "app", "src", "main", "python"))
if PY_DIR in sys.path:
    sys.path.remove(PY_DIR)
sys.path.insert(0, PY_DIR)
# 切到 vendored 源目录，避免调用方 cwd 中的同名包遮蔽（例如仓库根的 pyncm/）
os.chdir(PY_DIR)

import ncm_engine as eng  # noqa: E402

# ---------------------------------------------------------------------------
# 常量
# ---------------------------------------------------------------------------
ROOT = os.path.join(os.path.dirname(_HERE), ".tmp", "backfill_tests")
HOME = os.path.join(ROOT, "home")
CACHE = os.path.join(ROOT, "cache")
STAGING = os.path.join(ROOT, "staging")

SONG_ID = 478507889          # 卡农（经典钢琴版） - dylanf（免费歌曲，标准音质可匿名下载）
SONG_TITLE = "卡农（经典钢琴版）"
SONG_ARTISTS = "dylanf"
SONG_ALBUM = "卡农Canon in D"
SONG_DT_MS = 300751         # 搜索接口返回的时长，用于容差校验
DURATION_TOLERANCE_MS = 2000

FILENAME_ONLY = "01. 卡农（经典钢琴版） - dylanf.mp3"
FILENAME_DEFAULT = "卡农（经典钢琴版） - dylanf.mp3"

SKIP_NETWORK = os.environ.get("NCMD_SKIP_NETWORK", "").strip() == "1"

CANDIDATE_KEYS = {"song_id", "title", "artists", "album", "duration_ms", "score"}
MATCH_KEYS = {"song_id", "title", "artists", "album", "duration_ms", "score"}
PROBE_KEYS = {
    "ok",
    "format",
    "duration_ms",
    "tags",
    "song_id",
    "id_source",
    "filename",
}
PROBE_TAG_KEYS = {"title", "artists", "album", "tracknumber", "date", "comment"}
FETCH_KEYS = {"ok", "song_id", "has_lyric", "lyric"}
MATCH_KEYS_TOP = {"ok", "query", "match", "has_lyric", "lyric", "candidates", "attempts"}

BASE_CONFIG = {
    "quality": "standard",
    "concurrency": 1,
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

ARTIFACTS = {}
CHINESE_RE = re.compile(r"[\u4e00-\u9fff]")


class SkipTest(Exception):
    """用例跳过（例如 NCMD_SKIP_NETWORK=1 或缺少前置产物）。"""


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


def assert_fail_chinese(data, label="操作"):
    assert data.get("ok") is False, "%s 应失败但返回：%s" % (label, data)
    error = data.get("error")
    assert isinstance(error, str) and error.strip(), "%s 缺少 error：%s" % (label, data)
    assert CHINESE_RE.search(error), "%s 的 error 应为中文：%r" % (label, error)
    assert isinstance(data.get("detail", ""), str), "%s detail 应为 str：%s" % (label, data)


def check_have(keys, actual, label):
    missing = set(keys) - set(actual)
    extra = set(actual) - set(keys)
    assert not missing, "%s 缺少字段 %s" % (label, sorted(missing))
    assert not extra, "%s 存在多余字段 %s" % (label, sorted(extra))


def require_network():
    if SKIP_NETWORK:
        raise SkipTest("NCMD_SKIP_NETWORK=1")


def require_artifacts(*keys):
    missing = [key for key in keys if key not in ARTIFACTS]
    if missing:
        raise SkipTest("缺少前置用例产物 %s（前置用例未通过或网络被跳过）" % missing)


def poll(predicate, timeout=30.0, interval=0.05, message="等待超时"):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = predicate()
        if last:
            return last
        time.sleep(interval)
    raise AssertionError("%s（最后结果：%r）" % (message, last))


def walk_files(directory):
    found = []
    if not os.path.isdir(directory):
        return found
    for dirpath, _dirnames, filenames in os.walk(directory):
        for filename in filenames:
            found.append(os.path.join(dirpath, filename))
    return found


def _configure():
    data = _json(eng.configure(json.dumps(BASE_CONFIG)), "configure")
    assert_ok(data, "configure")
    return data


def _wait_terminal(timeout=180.0):
    def _check():
        state = _json(eng.get_state(), "get_state")
        assert_ok(state, "get_state")
        return state if state.get("status") in ("completed", "failed", "cancelled") else None

    return poll(_check, timeout=timeout, interval=0.1, message="等待下载结束超时")


def _download_user_scene():
    """用现有引擎下载 478507889（tag + lyrics），删掉 .lrc，返回音频路径。"""
    _configure()
    response = _json(
        eng.start_download(
            json.dumps(
                {
                    "kind": "song",
                    "id": str(SONG_ID),
                    "title": SONG_TITLE,
                    "staging_dir": STAGING,
                    "in_place": True,
                    "subfolder": "",
                }
            )
        ),
        "start_download",
    )
    assert_ok(response, "start_download")
    state = _wait_terminal(180)
    assert state["status"] == "completed", "下载未完成（%s）：%s" % (
        state["status"],
        state.get("items"),
    )
    assert state["counts"]["done"] == 1, "下载 counts 异常：%s" % state["counts"]
    audio_files = [path for path in walk_files(STAGING) if path.lower().endswith(".mp3")]
    assert audio_files, "下载目录中没有 mp3：%s" % walk_files(STAGING)
    audio_path = audio_files[0]
    assert os.path.getsize(audio_path) > 100000, "下载文件过小：%s" % audio_path

    lrc_path = os.path.splitext(audio_path)[0] + ".lrc"
    assert os.path.isfile(lrc_path), "引擎未生成 .lrc，无法模拟用户现场（缺少歌词）"
    with open(lrc_path, "r", encoding="utf-8") as handle:
        lyric_text = handle.read()
    assert lyric_text.strip(), "引擎生成的 .lrc 为空"
    os.remove(lrc_path)  # 模拟早期构建在 SAF 模式下丢失歌词的用户现场
    assert not os.path.exists(lrc_path), "删除 .lrc 失败"
    return audio_path


def _assert_probe_payload(data):
    check_have(PROBE_KEYS, data.keys(), "probe_audio")
    check_have(PROBE_TAG_KEYS, data.get("tags", {}).keys(), "probe_audio.tags")
    assert isinstance(data["format"], str) and data["format"]
    assert isinstance(data["duration_ms"], int) and data["duration_ms"] >= 0
    assert isinstance(data["song_id"], int) and data["song_id"] >= 0
    assert isinstance(data["id_source"], str)
    assert isinstance(data["filename"], str) and data["filename"]


def _assert_match_payload(data):
    check_have(MATCH_KEYS_TOP, data.keys(), "match_lyrics")
    assert isinstance(data["query"], dict)
    assert set(data["query"].keys()) == {"title", "artists"}, data["query"]
    assert isinstance(data["has_lyric"], bool)
    assert isinstance(data["lyric"], str)
    assert isinstance(data["attempts"], int) and data["attempts"] >= 1
    assert isinstance(data["candidates"], list)
    assert len(data["candidates"]) <= 5, "candidates 最多 5 条"
    last_score = None
    for candidate in data["candidates"]:
        check_have(CANDIDATE_KEYS, candidate.keys(), "match_lyrics.candidates[]")
        assert isinstance(candidate["song_id"], int) and candidate["song_id"] > 0
        assert isinstance(candidate["title"], str)
        assert isinstance(candidate["artists"], str)
        assert isinstance(candidate["album"], str)
        assert isinstance(candidate["duration_ms"], int) and candidate["duration_ms"] >= 0
        assert isinstance(candidate["score"], float) and 0.0 <= candidate["score"] <= 1.0
        if last_score is not None:
            assert candidate["score"] <= last_score + 1e-9, "candidates 未按 score 降序"
        last_score = candidate["score"]
    if data["match"] is not None:
        check_have(MATCH_KEYS, data["match"].keys(), "match_lyrics.match")
        assert data["has_lyric"] is True and data["lyric"].strip(), "有 match 时歌词不应为空"
        assert data["match"]["song_id"] > 0


# ---------------------------------------------------------------------------
# 用例 1：用户现场（下载 + 删 .lrc）与 probe_audio
# ---------------------------------------------------------------------------
def test_01_user_scene_and_probe():
    require_network()
    audio_path = _download_user_scene()
    ARTIFACTS["audio"] = audio_path
    ARTIFACTS["audio_size"] = os.path.getsize(audio_path)

    # probe_audio 不得写任何文件：记录目录内容与 mtime
    staged_before = sorted(walk_files(STAGING))
    mtime_before = os.path.getmtime(audio_path)
    probe = _json(eng.probe_audio(audio_path), "probe_audio")
    assert_ok(probe, "probe_audio")
    _assert_probe_payload(probe)
    assert sorted(walk_files(STAGING)) == staged_before, "probe_audio 不应写文件（目录变化）"
    assert os.path.getmtime(audio_path) == mtime_before, "probe_audio 不应修改音频"

    assert probe["format"] == "mp3", "format 应为 mp3，实际 %r" % probe["format"]
    assert probe["song_id"] == SONG_ID, "song_id 应为 %d，实际 %r" % (SONG_ID, probe["song_id"])
    assert probe["id_source"] == "tag", "id_source 应为 tag，实际 %r" % probe["id_source"]
    assert probe["filename"] == os.path.basename(audio_path)

    tags = probe["tags"]
    assert tags["title"] == SONG_TITLE, "title 标签异常：%r" % tags["title"]
    assert SONG_ARTISTS in tags["artists"], "artists 标签异常：%r" % tags["artists"]
    assert tags["album"] == SONG_ALBUM, "album 标签异常：%r" % tags["album"]
    assert tags["tracknumber"] == "1", "tracknumber 标签异常：%r" % tags["tracknumber"]
    assert tags["date"] == "2017", "date 标签异常：%r" % tags["date"]
    assert "music.163.com/song?id=%d" % SONG_ID in tags["comment"], (
        "comment 未从 MP3 COMM 帧恢复：%r" % tags["comment"]
    )

    # 时长：与搜索接口 dt 容差比较，并与 mutagen 独立读取值对齐
    assert abs(probe["duration_ms"] - SONG_DT_MS) <= DURATION_TOLERANCE_MS, (
        "duration_ms=%d 与接口 %d 偏差过大" % (probe["duration_ms"], SONG_DT_MS)
    )
    from mutagen.mp3 import MP3

    independent_ms = int(round(MP3(audio_path).info.length * 1000))
    assert abs(probe["duration_ms"] - independent_ms) <= 150, (
        "duration_ms=%d 与 mutagen=%d 不一致" % (probe["duration_ms"], independent_ms)
    )
    print(
        "  [证据] probe: format=%s duration_ms=%d song_id=%d id_source=%s title=%r artists=%r"
        % (
            probe["format"],
            probe["duration_ms"],
            probe["song_id"],
            probe["id_source"],
            tags["title"],
            tags["artists"],
        )
    )
    print("  [证据] 用户现场 mp3=%s size=%d（已删除同名 .lrc）" % (audio_path, ARTIFACTS["audio_size"]))


# ---------------------------------------------------------------------------
# 用例 2：fetch_lyrics_by_id
# ---------------------------------------------------------------------------
def test_02_fetch_lyrics_by_id():
    require_network()
    require_artifacts("audio")
    data = _json(eng.fetch_lyrics_by_id(SONG_ID), "fetch_lyrics_by_id")
    assert_ok(data, "fetch_lyrics_by_id")
    check_have(FETCH_KEYS, data.keys(), "fetch_lyrics_by_id")
    assert data["song_id"] == SONG_ID
    assert data["has_lyric"] is True, "应返回非空歌词：%s" % data
    lyric = data["lyric"]
    assert isinstance(lyric, str) and len(lyric) > 10, "歌词过短：%r" % lyric
    assert "[00:" in lyric, "歌词不是 LRC 格式：%r" % lyric[:200]

    # 字符串 ID 也应接受
    data_str = _json(eng.fetch_lyrics_by_id(str(SONG_ID)), "fetch_lyrics_by_id(str)")
    assert_ok(data_str, "fetch_lyrics_by_id(str)")
    assert data_str["song_id"] == SONG_ID
    assert data_str["lyric"] == lyric
    print("  [证据] fetch_lyrics_by_id: has_lyric=%s length=%d lyric=%r" % (
        data["has_lyric"], len(lyric), lyric[:60]
    ))


# ---------------------------------------------------------------------------
# 用例 3：删除 comment/COMM 后按标签搜索匹配
# ---------------------------------------------------------------------------
def test_03_match_without_comment():
    require_network()
    require_artifacts("audio")

    source = ARTIFACTS["audio"]
    stripped = os.path.join(ROOT, "no_comment.mp3")
    shutil.copyfile(source, stripped)
    from mutagen.id3 import ID3

    id3 = ID3(stripped)
    id3.delall("COMM")
    # 兜底：删除任何 desc 含 comment 的 TXXX 帧
    for key in list(id3.keys()):
        if key.startswith("TXXX") and "comment" in str(getattr(id3[key], "desc", "")).lower():
            id3.delall(key)
    id3.save(v2_version=3)
    remaining_comments = [key for key in ID3(stripped).keys() if str(key).startswith("COMM")]
    assert not remaining_comments, "COMM 帧未删除干净：%s" % remaining_comments
    ARTIFACTS["stripped"] = stripped

    probe = _json(eng.probe_audio(stripped), "probe_audio(stripped)")
    assert_ok(probe, "probe_audio(stripped)")
    _assert_probe_payload(probe)
    assert probe["song_id"] == 0, "删除 comment 后不应再从标签恢复 ID：%s" % probe
    assert probe["id_source"] == "", "id_source 应为空：%r" % probe["id_source"]
    assert probe["tags"]["comment"] == "", "comment 标签应已删除：%r" % probe["tags"]["comment"]
    # 只保留 title/artist/album 等基本信息
    assert probe["tags"]["title"] == SONG_TITLE
    assert SONG_ARTISTS in probe["tags"]["artists"]
    assert probe["tags"]["album"] == SONG_ALBUM

    request = {
        "title": probe["tags"]["title"],
        "artists": probe["tags"]["artists"],
        "album": probe["tags"]["album"],
        "duration_ms": probe["duration_ms"],
        "file_name": os.path.basename(stripped),
        "min_score": 0.8,
    }
    data = _json(eng.match_lyrics(json.dumps(request)), "match_lyrics(stripped)")
    assert_ok(data, "match_lyrics(stripped)")
    _assert_match_payload(data)
    assert data["query"] == {"title": SONG_TITLE, "artists": SONG_ARTISTS}, data["query"]
    match = data["match"]
    assert match is not None, "删除 comment 后搜索未命中：%s" % json.dumps(
        {"query": data["query"], "candidates": data["candidates"]}, ensure_ascii=False
    )
    assert match["song_id"] == SONG_ID, "命中 id 应为 %d，实际 %s（candidates=%r）" % (
        SONG_ID, match["song_id"], data["candidates"]
    )
    assert match["score"] >= 0.8, "score=%.4f 低于 min_score" % match["score"]
    assert data["has_lyric"] is True and data["lyric"].strip(), "命中后歌词不应为空"
    assert data["match"]["title"] == SONG_TITLE
    assert data["match"]["artists"] == SONG_ARTISTS
    print(
        "  [证据] 去 comment 后: probe_song_id=%d, match id=%d score=%.4f lyric_len=%d candidates=%d"
        % (
            probe["song_id"],
            match["song_id"],
            match["score"],
            len(data["lyric"]),
            len(data["candidates"]),
        )
    )


# ---------------------------------------------------------------------------
# 用例 4：仅文件名解析 + 匹配
# ---------------------------------------------------------------------------
def test_04_match_by_filename_only():
    require_network()

    for file_name in (FILENAME_ONLY, FILENAME_DEFAULT):
        request = {"title": "", "artists": "", "file_name": file_name, "min_score": 0.8}
        data = _json(eng.match_lyrics(json.dumps(request)), "match_lyrics(filename=%r)" % file_name)
        assert_ok(data, "match_lyrics(filename=%r)" % file_name)
        _assert_match_payload(data)
        assert data["query"] == {"title": SONG_TITLE, "artists": SONG_ARTISTS}, (
            "文件名 %r 解析结果异常：%s" % (file_name, data["query"])
        )
        match = data["match"]
        assert match is not None, "仅文件名 %r 未命中：%s" % (
            file_name,
            json.dumps(data["candidates"], ensure_ascii=False),
        )
        assert match["score"] >= 0.8, "score=%.4f 低于 min_score" % match["score"]
        assert data["has_lyric"] is True and data["lyric"].strip()
        assert match["title"] == SONG_TITLE
        print(
            "  [证据] 仅文件名 %r -> query=%r match_id=%s score=%.4f"
            % (file_name, data["query"], match["song_id"], match["score"])
        )


# ---------------------------------------------------------------------------
# 用例 5：未匹配（乱造关键词 / 未达阈值）
# ---------------------------------------------------------------------------
def test_05_no_match():
    require_network()

    fabricated = {
        "title": "zzzz不存在的歌曲xyz",
        "artists": "未知的歌手zzz",
        "album": "",
        "duration_ms": 123456,
        "min_score": 0.8,
    }
    data = _json(eng.match_lyrics(json.dumps(fabricated)), "match_lyrics(fabricated)")
    assert_ok(data, "match_lyrics(fabricated)")
    _assert_match_payload(data)
    assert data["match"] is None, "乱造关键词不应命中：%s" % data["match"]
    assert data["has_lyric"] is False
    assert data["lyric"] == ""
    assert isinstance(data["candidates"], list)
    assert data["attempts"] >= 1
    print(
        "  [证据] 乱造关键词：match=%r has_lyric=%s candidates=%d"
        % (data["match"], data["has_lyric"], len(data["candidates"]))
    )

    # 真实标签但 min_score 提高到 1.0：title+artist 精确只有 0.80 分 → 未达阈值
    threshold = {
        "title": SONG_TITLE,
        "artists": SONG_ARTISTS,
        "min_score": 1.0,
    }
    strict = _json(eng.match_lyrics(json.dumps(threshold)), "match_lyrics(threshold)")
    assert_ok(strict, "match_lyrics(threshold)")
    _assert_match_payload(strict)
    assert strict["match"] is None, "未达 min_score 不应命中：%s" % strict["match"]
    assert strict["has_lyric"] is False
    assert strict["candidates"], "未命中也应返回 candidates 供 UI 展示"
    assert strict["candidates"][0]["score"] < 1.0
    print(
        "  [证据] 阈值 1.0：best_score=%.4f match=%r candidates=%d"
        % (strict["candidates"][0]["score"], strict["match"], len(strict["candidates"]))
    )


# ---------------------------------------------------------------------------
# 用例 6：错误路径（中文 ok=false，不抛异常）
# ---------------------------------------------------------------------------
def test_06_error_paths():
    # 不存在的音频路径
    missing = os.path.join(ROOT, "does_not_exist.mp3")
    if os.path.exists(missing):
        os.remove(missing)
    data = _json(eng.probe_audio(missing), "probe_audio(missing)")
    assert_fail_chinese(data, "probe_audio(missing)")
    assert data["error"].startswith("无法读取音频标签"), data["error"]

    # 非音频文件
    text_path = os.path.join(ROOT, "not_audio.txt")
    with open(text_path, "w", encoding="utf-8") as handle:
        handle.write("这不是音频文件")
    data = _json(eng.probe_audio(text_path), "probe_audio(not audio)")
    assert_fail_chinese(data, "probe_audio(not audio)")
    assert data["error"].startswith("无法读取音频标签"), data["error"]

    # 空路径
    data = _json(eng.probe_audio(""), "probe_audio(empty)")
    assert_fail_chinese(data, "probe_audio(empty)")

    # 非法 JSON / 非 object / 无法确定关键词
    data = _json(eng.match_lyrics("{not-a-json"), "match_lyrics(bad json)")
    assert_fail_chinese(data, "match_lyrics(bad json)")
    data = _json(eng.match_lyrics(json.dumps(["not", "object"])), "match_lyrics(list)")
    assert_fail_chinese(data, "match_lyrics(list)")
    data = _json(eng.match_lyrics(json.dumps({"title": "", "artists": "", "file_name": ""})), "match_lyrics(empty)")
    assert_fail_chinese(data, "match_lyrics(empty)")
    assert "搜索关键词" in data["error"], data["error"]

    # 非法歌 ID（本地校验，不联网）
    for bad_id in ("abc", 0, -5, None):
        data = _json(eng.fetch_lyrics_by_id(bad_id), "fetch_lyrics_by_id(%r)" % (bad_id,))
        assert_fail_chinese(data, "fetch_lyrics_by_id(%r)" % (bad_id,))
        assert "歌曲 ID" in data["error"], data["error"]

    # 不存在的歌 ID（需要网络）
    if SKIP_NETWORK:
        print("  [跳过] NCMD_SKIP_NETWORK=1：不存在的歌 ID 网络子项")
    else:
        data = _json(eng.fetch_lyrics_by_id(999999999999), "fetch_lyrics_by_id(nonexistent)")
        assert_fail_chinese(data, "fetch_lyrics_by_id(nonexistent)")
        assert "获取歌词失败" in data["error"], data["error"]

    print("  [证据] 错误路径均返回中文 ok=false，未抛异常")


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------
TESTS = [
    ("01 用户现场下载 + probe_audio（标签恢复 ID/时长）", test_01_user_scene_and_probe),
    ("02 fetch_lyrics_by_id（非空歌词）", test_02_fetch_lyrics_by_id),
    ("03 去 comment/COMM 后搜索匹配", test_03_match_without_comment),
    ("04 仅文件名解析并匹配", test_04_match_by_filename_only),
    ("05 乱造关键词/未达阈值（match:null + candidates）", test_05_no_match),
    ("06 错误路径（中文 ok=false）", test_06_error_paths),
]


def _prepare():
    """清理测试目录并初始化引擎。"""
    os.makedirs(ROOT, exist_ok=True)
    for path in (HOME, CACHE, STAGING):
        shutil.rmtree(path, ignore_errors=True)
    os.makedirs(STAGING, exist_ok=True)
    for name in ("no_comment.mp3", "not_audio.txt"):
        try:
            os.remove(os.path.join(ROOT, name))
        except OSError:
            pass
    response = _json(eng.init(HOME, CACHE), "init")
    assert_ok(response, "init")
    assert os.path.isfile(response["log_file"]), "日志文件未生成：%r" % response.get("log_file")
    _configure()
    print("engine 初始化：version=%s python=%s" % (response["version"], response["python"]))
    print("临时目录：%s" % ROOT)
    if SKIP_NETWORK:
        print("NCMD_SKIP_NETWORK=1：跳过所有联网用例")


def main():
    started = time.time()
    results = []
    prepare_error = None
    try:
        _prepare()
    except Exception:
        prepare_error = traceback.format_exc()
        print("初始化失败：\n%s" % prepare_error)

    for name, func in TESTS:
        test_started = time.time()
        if prepare_error is not None:
            results.append(("FAIL", name, "初始化失败", 0.0))
            continue
        try:
            func()
        except SkipTest as exc:
            elapsed = time.time() - test_started
            results.append(("SKIP", name, str(exc), elapsed))
        except AssertionError as exc:
            elapsed = time.time() - test_started
            results.append(("FAIL", name, str(exc), elapsed))
        except Exception:  # noqa: BLE001 - 测试框架兜底，绝不中断
            elapsed = time.time() - test_started
            results.append(("FAIL", name, traceback.format_exc(), elapsed))
        else:
            elapsed = time.time() - test_started
            results.append(("PASS", name, "", elapsed))

    passed = sum(1 for status, _n, _m, _t in results if status == "PASS")
    failed = sum(1 for status, _n, _m, _t in results if status == "FAIL")
    skipped = sum(1 for status, _n, _m, _t in results if status == "SKIP")
    total_elapsed = time.time() - started

    print("")
    print("结果汇总：PASS=%d  FAIL=%d  SKIP=%d  总耗时=%.1fs" % (passed, failed, skipped, total_elapsed))
    for status, name, message, elapsed in results:
        line = "  %-4s  %s（%.2fs）" % (status, name, elapsed)
        if message:
            first_line = message.strip().splitlines()[0] if message.strip() else ""
            line += " — " + first_line
        print(line)
        if status == "FAIL":
            for extra in message.strip().splitlines()[1:]:
                print("        " + extra)

    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
