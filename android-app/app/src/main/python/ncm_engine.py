# -*- coding: utf-8 -*-
"""ncm_engine.py -- Android(Kotlin) 与 pyncm(Python) 之间的唯一桥接模块。

本模块把 pyncm 的网易云音乐 API / 下载能力包装成一组只收发 JSON 字符串的
函数，供 Chaquopy 中的 Kotlin 端调用。契约见 docs/ENGINE_CONTRACT.md。

设计要点：
  * 所有导出函数都返回 JSON ``str``，绝不向 Java 抛异常。
  * 文件只写入 ``init(home_dir, cache_dir)`` 提供的目录，以及 ``start_download``
    请求中传入的 ``staging_dir``。
  * ``start_download`` 立即返回，解析/下载全部在后台线程完成；
    ``get_state`` 只读内存快照，不阻塞、不联网。
  * 任务状态持久化在 ``home_dir/state.json``，进程被杀后可由
    ``get_pending_task()`` 恢复，``resume_download()`` 借助 ``.part`` 续传。
  * 依赖：标准库 + requests(pyncm 已依赖) + 可选 mutagen。
"""

import collections
import functools
import itertools
import json
import logging
import logging.handlers
import os
import platform
import re
import secrets
import socket
import threading
import time
import traceback

# ---------------------------------------------------------------------------
# pyncm 导入（vendored 副本由 scripts/sync-pyncm.sh 复制到本目录）
# ---------------------------------------------------------------------------
_PYNCM_OK = False
_PYNCM_VERSION = ""
_PYNCM_IMPORT_ERROR = ""
try:  # pragma: no cover - 环境问题分支
    import pyncm  # noqa: F401
    from pyncm import DumpSessionAsString, LoadSessionFromString, Session
    from pyncm.apis import album as api_album
    from pyncm.apis import artist as api_artist
    from pyncm.apis import cloudsearch as api_cloudsearch
    from pyncm.apis import login as api_login
    from pyncm.apis import playlist as api_playlist
    from pyncm.apis import track as api_track
    from pyncm.apis import user as api_user

    _PYNCM_OK = True
    _PYNCM_VERSION = getattr(pyncm, "__version__", "")
except Exception:  # pragma: no cover
    _PYNCM_IMPORT_ERROR = traceback.format_exc()

try:  # requests 由 pyncm 依赖，正常一定存在
    import requests
except Exception:  # pragma: no cover
    requests = None


# ---------------------------------------------------------------------------
# 常量与配置
# ---------------------------------------------------------------------------
ENGINE_VERSION = _PYNCM_VERSION or "1.8.1"

QUALITY_ORDER = ["standard", "higher", "exhigh", "lossless", "hires", "jymaster"]
KINDS = ("song", "playlist", "album", "artist", "user")
DOWNLOAD_KINDS = KINDS + ("list",)

DEFAULT_CONFIG = {
    "quality": "exhigh",
    "concurrency": 3,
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

_LOG_LEVELS = {"DEBUG", "INFO", "WARNING", "ERROR", "CRITICAL", "NOTSET"}

# 文件名中需要替换为全角字符的非法字符（与 pyncm CLi 的 SubstituteWithFullwidth 一致）
_ILLEGAL_FILENAME_CHARS = set('\x00\\/:<>|?*"')

_AUDIO_EXTS = ("mp3", "flac", "m4a", "ogg", "wav", "ape", "aac")

_CDN_TEST_URL = (
    "https://p1.music.126.net/UeTuwE7pvjBpypWLudqukA==/3132508627578625.jpg"
)


class EngineError(Exception):
    """面向用户的引擎错误（message 为中文，detail 为技术细节）。"""

    def __init__(self, message, detail=""):
        super().__init__(message)
        self.message = message
        self.detail = detail


class _Cancelled(Exception):
    """内部：任务被取消。"""


class _PauseRequested(Exception):
    """内部：任务被暂停。"""


# ---------------------------------------------------------------------------
# 全局状态
# ---------------------------------------------------------------------------
_LOCK = threading.RLock()          # 保护任务 / 下载状态
_SESSION_LOCK = threading.Lock()   # 保护 session 的懒创建
_LOGGER = logging.getLogger("ncm_engine")
_LOGGER.propagate = False

_HOME_DIR = None
_CACHE_DIR = None
_STATE_PATH = None
_SESSION_PATH = None
_LOG_PATH = None
_INITED = False

_CFG = dict(DEFAULT_CONFIG)

_SESSION = None
_SESSION_HOME = None

# 内存环形日志缓冲
_RING_LINES = collections.deque(maxlen=2000)
_RING_LOCK = threading.Lock()
_RING_EVICTED = 0
_SEQ_COUNTER = itertools.count(1)

# 下载任务状态
_TASK = None            # 任务元信息 dict
_ITEMS = []             # 列表项（仅含契约字段）
_TRACKS = []            # 与 _ITEMS 一一对应的完整歌曲信息（私有）
_BASES = []             # 与 _ITEMS 一一对应的文件名主体（私有）
_PRIV = []              # 与 _ITEMS 一一对应的下载私有数据（速度等）
_STATUS = "idle"
_DISPATCHER_ALIVE = False
_DISPATCHER = None
_QUEUE = collections.deque()
_QUEUED = set()
_PAUSE_EVENT = threading.Event()
_CANCEL_EVENT = threading.Event()
_SPEED_SAMPLES = collections.deque()   # (时间戳, 字节数)
_LAST_PERSIST = 0.0

# resolve_link -> start_download 之间的小缓存
_RESOLVE_CACHE = {}
_RESOLVE_CACHE_TTL = 1800.0


# ---------------------------------------------------------------------------
# 基础工具
# ---------------------------------------------------------------------------
def _as_int(value, default=0):
    try:
        return int(value)
    except (TypeError, ValueError):
        try:
            return int(float(value))
        except (TypeError, ValueError):
            return default


def _as_bool(value):
    if isinstance(value, bool):
        return value
    if isinstance(value, str):
        return value.strip().lower() in ("1", "true", "yes", "on", "y")
    try:
        return bool(value)
    except Exception:
        return False


def _json_out(obj):
    return json.dumps(obj, ensure_ascii=False)


def _loads_maybe(value, what="请求"):
    if isinstance(value, dict):
        return value
    if value is None:
        raise EngineError("%s格式错误" % what)
    if isinstance(value, bytes):
        try:
            value = value.decode("utf-8")
        except Exception:
            raise EngineError("%s格式错误" % what)
    if not isinstance(value, str):
        raise EngineError("%s格式错误" % what)
    text = value.strip()
    if not text:
        raise EngineError("%s格式错误" % what)
    try:
        data = json.loads(text)
    except Exception:
        raise EngineError("%s格式错误" % what)
    return data


def _short_error(exc, limit=300):
    try:
        text = str(exc)
    except Exception:
        text = repr(exc)
    text = text.replace("\n", " ").strip()
    return text[:limit]


def _require_inited():
    if not _INITED or not _HOME_DIR:
        raise EngineError("引擎尚未初始化，请先调用 init")


def _require_pyncm():
    if not _PYNCM_OK:
        raise EngineError("pyncm 未正确加载", _PYNCM_IMPORT_ERROR[-1500:])


def _now():
    return time.time()


def _progress(done, total):
    if total and total > 0:
        return max(0, min(100, int(done * 100 // total)))
    return -1


def _log_traceback(message, exc=None):
    tb = traceback.format_exc()
    if exc is None:
        _LOGGER.error("%s\n%s", message, tb)
    else:
        _LOGGER.error("%s: %s\n%s", message, _short_error(exc), tb)


# ---------------------------------------------------------------------------
# 日志（文件 + 内存环形缓冲）
# ---------------------------------------------------------------------------
class _RingBufferHandler(logging.Handler):
    """把日志写入内存环形缓冲，并提供自增 seq。"""

    def __init__(self):
        super().__init__()
        self.setFormatter(logging.Formatter("%(message)s"))

    def emit(self, record):
        global _RING_EVICTED
        try:
            msg = record.getMessage()
            if record.exc_info:
                msg = msg + "\n" + logging.Formatter().formatException(record.exc_info)
            entry = {
                "seq": next(_SEQ_COUNTER),
                "ts": time.strftime("%H:%M:%S"),
                "level": record.levelname,
                "msg": msg,
            }
            with _RING_LOCK:
                if len(_RING_LINES) >= _RING_LINES.maxlen:
                    _RING_EVICTED += 1
                _RING_LINES.append(entry)
        except Exception:
            # 日志系统永远不能影响主流程
            pass


_RING_HANDLER = _RingBufferHandler()


def _setup_logging():
    """(重新)配置 engine logger：文件 handler + 内存 handler。"""
    global _LOG_PATH
    _require_inited()
    log_dir = os.path.join(_HOME_DIR, "logs")
    os.makedirs(log_dir, exist_ok=True)
    _LOG_PATH = os.path.join(log_dir, "engine.log")

    for handler in list(_LOGGER.handlers):
        try:
            _LOGGER.removeHandler(handler)
            handler.close()
        except Exception:
            pass

    level = str(_CFG.get("log_level", "INFO")).upper()
    if level not in _LOG_LEVELS:
        level = "INFO"
    _LOGGER.setLevel(getattr(logging, level, logging.INFO))
    _LOGGER.propagate = False

    file_handler = logging.handlers.RotatingFileHandler(
        _LOG_PATH, maxBytes=2 * 1024 * 1024, backupCount=2, encoding="utf-8"
    )
    file_handler.setFormatter(
        logging.Formatter("%(asctime)s [%(levelname).1s] %(message)s", "%Y-%m-%d %H:%M:%S")
    )
    _LOGGER.addHandler(file_handler)
    _LOGGER.addHandler(_RING_HANDLER)
    return _LOG_PATH


def _truncate_log_file():
    for handler in list(_LOGGER.handlers):
        if isinstance(handler, logging.FileHandler):
            try:
                handler.acquire()
                try:
                    if handler.stream:
                        handler.stream.seek(0)
                        handler.stream.truncate()
                        handler.stream.flush()
                finally:
                    handler.release()
            except Exception:
                pass


# ---------------------------------------------------------------------------
# Session / 登录
# ---------------------------------------------------------------------------
def _make_session():
    """按当前配置创建一个新的 pyncm Session（含默认超时包装）。"""
    _require_pyncm()
    session = Session()
    try:
        session.force_http = bool(_CFG.get("force_http"))
    except Exception:
        pass
    real_ip = str(_CFG.get("real_ip") or "").strip()
    if real_ip:
        session.headers["X-Real-IP"] = real_ip
    device_id = str(_CFG.get("device_id") or "").strip()
    if device_id:
        session.deviceId = device_id
    else:
        try:
            from pyncm.utils.constant import known_good_deviceIds
            import random

            session.deviceId = random.choice(list(known_good_deviceIds))
        except Exception:
            pass

    # 给所有请求加上默认超时，避免 Chaquopy 线程被网络卡死
    original_request = session.request

    def _request_with_timeout(method, url, **kwargs):
        if kwargs.get("timeout") is None:
            kwargs["timeout"] = _as_int(_CFG.get("timeout"), 30)
        return original_request(method, url, **kwargs)

    session.request = _request_with_timeout
    return session


def _load_persisted_session():
    global _SESSION
    if not _SESSION_PATH or not os.path.isfile(_SESSION_PATH):
        return
    try:
        with open(_SESSION_PATH, "r", encoding="utf-8") as handle:
            dump = handle.read().strip()
        if not dump:
            return
        _SESSION = LoadSessionFromString(dump)
        if not _SESSION.logged_in:
            _SESSION = None
            return
        _LOGGER.info("已从本地恢复登录会话")
    except Exception:
        _SESSION = None
        _LOGGER.warning("恢复本地登录会话失败：%s", _short_error(traceback.format_exc()))


def _save_session(session):
    if not _SESSION_PATH:
        return
    try:
        if session is None or not session.logged_in or session.is_anonymous:
            return
        dump = DumpSessionAsString(session)
        tmp = _SESSION_PATH + ".tmp"
        with open(tmp, "w", encoding="utf-8") as handle:
            handle.write(dump)
        os.replace(tmp, _SESSION_PATH)
    except Exception:
        _LOGGER.warning("保存登录会话失败：%s", _short_error(traceback.format_exc()))


def _drop_session_file():
    if not _SESSION_PATH:
        return
    try:
        if os.path.isfile(_SESSION_PATH):
            os.remove(_SESSION_PATH)
    except Exception:
        pass


def _session_state_safe(session):
    """安全读取 pyncm Session 的登录态（pyncm 的 property 在异常数据下会抛异常）。"""
    state = {
        "logged_in": False,
        "anonymous": False,
        "uid": 0,
        "nickname": "",
        "avatar_url": "",
        "vip_type": 0,
        "level": 0,
        "last_ip": "",
    }
    if session is None:
        return state
    try:
        if not session.logged_in:
            return state
    except Exception:
        return state
    try:
        state["anonymous"] = bool(session.is_anonymous)
    except Exception:
        state["anonymous"] = True
    if state["anonymous"]:
        return state
    try:
        info = session.login_info.get("content") or {}
        profile = info.get("profile") or {}
        account = info.get("account") or {}
        state["logged_in"] = True
        state["uid"] = _as_int(profile.get("userId") or account.get("id"))
        state["nickname"] = str(profile.get("nickname") or "")
        avatar = str(profile.get("avatarUrl") or "")
        if avatar.startswith("http://"):
            avatar = "https://" + avatar[len("http://"):]
        state["avatar_url"] = avatar
        state["vip_type"] = _as_int(profile.get("vipType") or account.get("vipType"))
        state["level"] = _as_int(profile.get("level"))
        state["last_ip"] = str(profile.get("lastLoginIP") or "")
    except Exception:
        pass
    return state


def _vip_label(vip_type):
    """网易云 profile.vipType → 展示文案（兼容不同账号返回的位组合）。"""
    if vip_type == 0:
        return "无VIP"
    if vip_type == 10:
        return "音乐包"
    # 11 为黑胶VIP；部分账号/接口返回 100/110/111 等组合值，均视为黑胶VIP
    if vip_type == 11 or vip_type in (100, 101, 110, 111):
        return "黑胶VIP"
    return "VIP（type=%d）" % vip_type


def _account_payload(session):
    state = _session_state_safe(session)
    return {
        "ok": True,
        "logged_in": bool(state["logged_in"]),
        "anonymous": bool(state["anonymous"]) if state["logged_in"] else True,
        "uid": int(state["uid"]),
        "nickname": state["nickname"],
        "avatar_url": state["avatar_url"],
        "vip_type": int(state["vip_type"]),
        "vip_label": _vip_label(int(state["vip_type"])),
        "level": int(state["level"]),
        "last_ip": state["last_ip"],
    }


def _ensure_session():
    """返回一个已登录（正式或匿名）的 Session；必要时建立匿名会话。"""
    global _SESSION
    _require_pyncm()
    with _SESSION_LOCK:
        session = _SESSION
        if session is not None:
            try:
                if session.logged_in:
                    return session
            except Exception:
                session = None
        if session is None:
            session = _make_session()
            _SESSION = session
        last_error = None
        for attempt in range(3):
            try:
                api_login.LoginViaAnonymousAccount(session=session)
            except Exception as exc:
                last_error = exc
                _LOGGER.warning("匿名登录失败（第 %d 次）：%s", attempt + 1, _short_error(exc))
                if attempt < 2:
                    try:
                        session = _make_session()
                        _SESSION = session
                    except Exception:
                        pass
                    time.sleep(0.4 * (attempt + 1))
                continue
            if session.logged_in:
                _LOGGER.info(
                    "已建立匿名会话 uid=%s deviceId=%s",
                    getattr(session, "uid", 0),
                    getattr(session, "deviceId", ""),
                )
                return session
        raise EngineError(
            "匿名登录失败，请检查网络连接",
            _short_error(last_error) if last_error else "",
        )


def _apply_config_to_session(session):
    if session is None:
        return
    try:
        session.force_http = bool(_CFG.get("force_http"))
    except Exception:
        pass
    real_ip = str(_CFG.get("real_ip") or "").strip()
    try:
        if real_ip:
            session.headers["X-Real-IP"] = real_ip
        elif "X-Real-IP" in session.headers:
            del session.headers["X-Real-IP"]
    except Exception:
        pass
    device_id = str(_CFG.get("device_id") or "").strip()
    if device_id:
        try:
            session.deviceId = device_id
        except Exception:
            pass


# ---------------------------------------------------------------------------
# API 调用包装（重试 + 中文错误）
# ---------------------------------------------------------------------------
def _call_api(func, *args, session, what="接口", retries=None, **kwargs):
    if requests is None:  # pragma: no cover
        raise EngineError("requests 未安装，无法访问网络")
    attempts = _as_int(retries if retries is not None else _CFG.get("retries"), 2)
    attempts = max(0, min(attempts, 5))
    last_exc = None
    for attempt in range(attempts + 1):
        try:
            return func(*args, session=session, **kwargs)
        except Exception as exc:  # noqa: BLE001 - 统一转中文错误
            last_exc = exc
            if attempt < attempts:
                _LOGGER.warning(
                    "%s请求失败（%d/%d）：%s", what, attempt + 1, attempts + 1, _short_error(exc)
                )
                time.sleep(0.4 * (attempt + 1))
    detail = _short_error(last_exc)
    if requests is not None and isinstance(last_exc, requests.exceptions.RequestException):
        raise EngineError("网络请求失败，请检查网络连接", detail)
    raise EngineError("%s失败：%s" % (what, detail), detail)


def _ensure_dict(data, what, code_key="code"):
    if not isinstance(data, dict):
        raise EngineError("%s失败：返回数据格式异常" % what)
    return data


def _check_abort():
    if _CANCEL_EVENT.is_set():
        raise _Cancelled()
    if _PAUSE_EVENT.is_set():
        raise _PauseRequested()


# ---------------------------------------------------------------------------
# 链接解析
# ---------------------------------------------------------------------------
_URL_RE = re.compile(r"(?:https?://|music\.163\.com)[^\s\"'<>()（）\[\]，。；;]+", re.I)
_PLAYLIST_RE = re.compile(r"playlist(?:[^0-9]{0,12})(\d{1,20})", re.I)
_ALBUM_RE = re.compile(r"album(?:[^0-9]{0,12})(\d{1,20})", re.I)
_ARTIST_RE = re.compile(r"artist(?:[^0-9]{0,12})(\d{1,20})", re.I)
_SONG_RE = re.compile(r"(?:trackId|song)(?:[^0-9]{0,12})(\d{1,20})", re.I)
_USER_RE = re.compile(r"user(?:/home)?(?:[^0-9]{0,12})(\d{1,20})", re.I)
_UNSUPPORTED_RE = re.compile(r"(?:/|#/)(video|mv|dj|radio|program)(?:/|\?|=|$)", re.I)


def _parse_link(text):
    """从分享文本/URL/纯 ID 中解析出 (kind, id)。"""
    if text is None:
        raise EngineError("请输入网易云音乐链接或 ID")
    raw = str(text).strip()
    if not raw:
        raise EngineError("请输入网易云音乐链接或 ID")

    # 纯数字 ID：默认按单曲处理
    if re.fullmatch(r"\d{1,20}", raw):
        return "song", raw

    match = _URL_RE.search(raw)
    url = match.group(0) if match else raw
    if match:
        url = url.rstrip(".,;:!?)]）】'\"")

    unsupported = _UNSUPPORTED_RE.search(url)
    if unsupported:
        label = {
            "video": "MV",
            "mv": "MV",
            "dj": "电台节目",
            "radio": "电台",
            "program": "电台节目",
        }.get(unsupported.group(1).lower(), unsupported.group(1))
        raise EngineError("暂不支持该资源类型：%s" % label)

    kind = None
    pattern = None
    lowered = url.lower()
    candidates = [
        ("playlist", _PLAYLIST_RE, ["playlist"]),
        ("album", _ALBUM_RE, ["album"]),
        ("artist", _ARTIST_RE, ["artist"]),
        ("user", _USER_RE, ["user"]),
        ("song", _SONG_RE, ["trackid", "song"]),
    ]
    best_index = len(lowered)
    for candidate_kind, candidate_re, keywords in candidates:
        for keyword in keywords:
            index = lowered.find(keyword)
            if index != -1 and index < best_index:
                best_index = index
                kind = candidate_kind
                pattern = candidate_re
    if kind is None or pattern is None:
        if "music.163.com" in lowered:
            raise EngineError("无法识别的网易云音乐链接，请检查链接是否正确")
        raise EngineError("无法识别的链接，请粘贴网易云音乐分享链接或 ID")

    match = pattern.search(url)
    if match:
        return kind, match.group(1)
    nums = re.findall(r"\d{1,20}", url)
    if nums:
        return kind, nums[0]
    raise EngineError("未在链接中找到音乐 ID")


# ---------------------------------------------------------------------------
# 解析（resolve）
# ---------------------------------------------------------------------------
def _https(url):
    if not url:
        return ""
    url = str(url).strip()
    if url.startswith("http://"):
        return "https://" + url[len("http://"):]
    return url


def _track_from_detail(song):
    album = song.get("al") or song.get("album") or {}
    artists = song.get("ar") or song.get("artists") or []
    names = [str(item.get("name")) for item in artists if isinstance(item, dict) and item.get("name")]
    return {
        "id": _as_int(song.get("id")),
        "no": _as_int(song.get("no")),
        "title": str(song.get("name") or "未知歌曲"),
        "artists": " / ".join(names) if names else "未知艺术家",
        "album": str(album.get("name") or ""),
        "duration_ms": _as_int(song.get("dt") if song.get("dt") is not None else song.get("duration")),
        "cover": _https(album.get("picUrl") or song.get("picUrl") or ""),
        "publish_time": _as_int(song.get("publishTime")),
    }


def _get_track_details(ids, session):
    """分批(<=1000)获取歌曲详情，保持输入顺序，过滤不可用歌曲。"""
    ordered = []
    seen = set()
    for value in ids:
        song_id = _as_int(value)
        if song_id <= 0 or song_id in seen:
            continue
        seen.add(song_id)
        ordered.append(song_id)
    if not ordered:
        return []
    by_id = {}
    for start in range(0, len(ordered), 1000):
        batch = ordered[start:start + 1000]
        data = _call_api(api_track.GetTrackDetail, batch, session=session, what="获取歌曲详情")
        data = _ensure_dict(data, "获取歌曲详情")
        for song in data.get("songs") or []:
            if not isinstance(song, dict):
                continue
            track = _track_from_detail(song)
            if track["id"] > 0:
                by_id[track["id"]] = track
    result = [by_id[song_id] for song_id in ordered if song_id in by_id]
    if len(result) < len(ordered):
        _LOGGER.warning(
            "有 %d 首歌曲不可用（已删除/无版权），已跳过", len(ordered) - len(result)
        )
    return result


def _get_playlist_basic(playlist_id, session):
    data = _call_api(api_playlist.GetPlaylistInfo, playlist_id, session=session, what="获取歌单信息")
    data = _ensure_dict(data, "获取歌单信息")
    playlist = data.get("playlist")
    if not isinstance(playlist, dict) or not playlist:
        raise EngineError("歌单不存在或无法访问")
    track_ids = []
    for entry in playlist.get("trackIds") or []:
        if isinstance(entry, dict):
            song_id = _as_int(entry.get("id"))
        else:
            song_id = _as_int(entry)
        if song_id > 0:
            track_ids.append(song_id)
    creator = playlist.get("creator") or {}
    return {
        "title": str(playlist.get("name") or "歌单"),
        "creator": str(creator.get("nickname") or ""),
        "cover": _https(playlist.get("coverImgUrl") or ""),
        "track_ids": track_ids,
        "track_count": max(len(track_ids), _as_int(playlist.get("trackCount"))),
    }


def _resolve_playlist(playlist_id, session, limit):
    basic = _get_playlist_basic(playlist_id, session)
    track_ids = basic["track_ids"]
    take = track_ids if limit is None else track_ids[:limit]
    tracks = _get_track_details(take, session)
    total = len(track_ids) if limit is not None else len(tracks)
    if limit is not None:
        total = max(total, len(tracks))
    return {
        "title": basic["title"],
        "subtitle": ("by " + basic["creator"]).strip(),
        "cover": basic["cover"],
        "track_count": total,
        "tracks": tracks,
    }


def _resolve_album(album_id, session, limit):
    data = _call_api(api_album.GetAlbumInfo, album_id, session=session, what="获取专辑信息")
    data = _ensure_dict(data, "获取专辑信息")
    album = data.get("album")
    if not isinstance(album, dict) or not album:
        raise EngineError("专辑不存在或无法访问")
    songs = data.get("songs") or []
    tracks = [_track_from_detail(song) for song in songs if isinstance(song, dict)]
    tracks = [track for track in tracks if track["id"] > 0]
    names = [
        str(item.get("name"))
        for item in album.get("artists") or []
        if isinstance(item, dict) and item.get("name")
    ]
    return {
        "title": str(album.get("name") or "专辑"),
        "subtitle": ("by " + " / ".join(names)).strip(),
        "cover": _https(album.get("picUrl") or ""),
        "track_count": len(tracks),
        "tracks": tracks if limit is None else tracks[:limit],
    }


def _resolve_artist(artist_id, session, limit):
    details = _call_api(api_artist.GetArtistDetails, artist_id, session=session, what="获取歌手信息")
    details = _ensure_dict(details, "获取歌手信息")
    artist = (details.get("data") or {}).get("artist") or {}
    albums_data = _call_api(api_artist.GetArtistAlbums, artist_id, session=session, what="获取歌手专辑")
    albums_data = _ensure_dict(albums_data, "获取歌手专辑")
    albums = [item for item in albums_data.get("hotAlbums") or [] if isinstance(item, dict)]
    if not albums and not artist:
        raise EngineError("歌手不存在或无法访问")
    estimated_total = sum(_as_int(item.get("size")) for item in albums)
    tracks = []
    seen = set()
    all_fetched = True
    for album in albums:
        if limit is not None and len(tracks) >= limit:
            all_fetched = False
            break
        album_id = _as_int(album.get("id"))
        if album_id <= 0:
            continue
        try:
            album_data = _call_api(
                api_album.GetAlbumInfo, album_id, session=session, what="获取专辑信息"
            )
            album_data = _ensure_dict(album_data, "获取专辑信息")
        except EngineError as exc:
            _LOGGER.warning("歌手 %s 的专辑 %s 获取失败，已跳过：%s", artist_id, album_id, exc.message)
            all_fetched = False
            continue
        for song in album_data.get("songs") or []:
            if not isinstance(song, dict):
                continue
            track = _track_from_detail(song)
            if track["id"] > 0 and track["id"] not in seen:
                seen.add(track["id"])
                tracks.append(track)
    if not tracks:
        # 歌手专辑接口在部分网络/风控环境下会返回 -460；改用歌手歌曲接口兜底
        try:
            songs_data = _call_api(
                api_artist.GetArtistTracks,
                artist_id,
                limit=1000,
                session=session,
                what="获取歌手歌曲",
            )
            songs_data = _ensure_dict(songs_data, "获取歌手歌曲")
            for song in songs_data.get("songs") or []:
                if not isinstance(song, dict):
                    continue
                track = _track_from_detail(song)
                if track["id"] > 0 and track["id"] not in seen:
                    seen.add(track["id"])
                    tracks.append(track)
            if tracks:
                estimated_total = max(estimated_total, _as_int(songs_data.get("total"), 0))
                all_fetched = True
                _LOGGER.info("歌手专辑接口无结果，已通过歌手歌曲接口获取 %d 首", len(tracks))
        except EngineError as exc:
            _LOGGER.warning("歌手 %s 兜底获取歌曲失败：%s", artist_id, exc.message)
    if limit is None or all_fetched:
        total = len(tracks)
    else:
        total = max(estimated_total, len(tracks))
    return {
        "title": str(artist.get("name") or "歌手"),
        "subtitle": "歌手",
        "cover": _https(artist.get("avatar") or artist.get("cover") or ""),
        "track_count": total,
        "tracks": tracks if limit is None else tracks[:limit],
    }


def _resolve_user(user_id, session, limit):
    details = _call_api(api_user.GetUserDetail, user_id, session=session, what="获取用户信息")
    details = _ensure_dict(details, "获取用户信息")
    profile = details.get("profile") or {}
    playlists_data = _call_api(api_user.GetUserPlaylists, user_id, session=session, what="获取用户歌单")
    playlists_data = _ensure_dict(playlists_data, "获取用户歌单")
    playlists = [item for item in playlists_data.get("playlist") or [] if isinstance(item, dict)]
    estimated_total = sum(_as_int(item.get("trackCount")) for item in playlists)
    tracks = []
    seen = set()
    all_consumed = True
    for playlist in playlists:
        if limit is not None and len(tracks) >= limit:
            all_consumed = False
            break
        playlist_id = _as_int(playlist.get("id"))
        if playlist_id <= 0:
            continue
        try:
            basic = _get_playlist_basic(playlist_id, session)
        except EngineError as exc:
            _LOGGER.warning("用户歌单 %s 获取失败，已跳过：%s", playlist_id, exc.message)
            all_consumed = False
            continue
        take = basic["track_ids"]
        if limit is not None:
            take = take[: max(0, limit - len(tracks))]
        for track in _get_track_details(take, session):
            if track["id"] not in seen:
                seen.add(track["id"])
                tracks.append(track)
    if limit is None or all_consumed:
        total = len(tracks)
    else:
        total = max(estimated_total, len(tracks))
    nickname = str(profile.get("nickname") or "用户")
    return {
        "title": nickname,
        "subtitle": "用户歌单",
        "cover": _https(profile.get("avatarUrl") or ""),
        "track_count": total,
        "tracks": tracks if limit is None else tracks[:limit],
    }


def _resolve_dataset(kind, resource_id, limit, session=None):
    if kind not in KINDS:
        raise EngineError("不支持的资源类型：%s" % kind)
    if session is None:
        session = _ensure_session()
    resource_id = str(resource_id)
    if kind == "song":
        tracks = _get_track_details([resource_id], session)
        if not tracks:
            raise EngineError("歌曲不存在或无法访问")
        return {
            "kind": kind,
            "id": resource_id,
            "title": tracks[0]["title"],
            "subtitle": "单曲",
            "cover": tracks[0]["cover"],
            "track_count": len(tracks),
            "tracks": tracks if limit is None else tracks[:limit],
        }
    if kind == "playlist":
        data = _resolve_playlist(resource_id, session, limit)
    elif kind == "album":
        data = _resolve_album(resource_id, session, limit)
    elif kind == "artist":
        data = _resolve_artist(resource_id, session, limit)
    else:
        data = _resolve_user(resource_id, session, limit)
    data.update({"kind": kind, "id": resource_id})
    return data


def _cache_put(kind, resource_id, dataset, complete):
    now = _now()
    key = (kind, str(resource_id))
    with _LOCK:
        # 清理过期项，避免长期占用内存
        for old_key in list(_RESOLVE_CACHE.keys()):
            if now - _RESOLVE_CACHE[old_key].get("ts", 0) > _RESOLVE_CACHE_TTL:
                _RESOLVE_CACHE.pop(old_key, None)
        _RESOLVE_CACHE[key] = {"ts": now, "dataset": dataset, "complete": bool(complete)}


def _cache_get(kind, resource_id):
    key = (kind, str(resource_id))
    with _LOCK:
        entry = _RESOLVE_CACHE.get(key)
        if not entry:
            return None
        if _now() - entry.get("ts", 0) > _RESOLVE_CACHE_TTL:
            _RESOLVE_CACHE.pop(key, None)
            return None
        return entry


# ---------------------------------------------------------------------------
# 文件名 / 路径
# ---------------------------------------------------------------------------
def _sanitize_component(name, max_length=120):
    name = str(name)
    name = name.replace("\r", " ").replace("\n", " ").replace("\t", " ")
    name = "".join(
        char if char not in _ILLEGAL_FILENAME_CHARS else chr(ord(char) + 0xFEE0)
        for char in name
    )
    name = "".join(char for char in name if ord(char) >= 32)
    name = re.sub(r"\s+", " ", name).strip()
    name = name.rstrip(". ").strip()
    if not name:
        name = "untitled"
    if len(name) > max_length:
        name = name[:max_length].rstrip(". ").strip() or "untitled"
    return name


def _sanitize_subfolder(subfolder):
    if not subfolder:
        return ""
    parts = []
    for raw in str(subfolder).replace("\\", "/").split("/"):
        raw = raw.strip()
        if not raw or raw in (".", ".."):
            continue
        parts.append(_sanitize_component(raw, 80))
    return "/".join(parts)


def _publish_year(track):
    publish_time = _as_int(track.get("publish_time"))
    if publish_time <= 0:
        return ""
    try:
        import datetime

        return str(datetime.datetime.fromtimestamp(publish_time / 1000.0, datetime.timezone.utc).year)
    except Exception:
        return ""


def _template_values(track):
    no = _as_int(track.get("no"))
    return {
        "id": str(track.get("id", "")),
        "no": ("%02d" % no) if no > 0 else "00",
        "title": str(track.get("title") or "未知歌曲"),
        "artists": str(track.get("artists") or "未知艺术家"),
        "album": str(track.get("album") or ""),
        "year": _publish_year(track),
    }


def _render_base_name(track):
    template = str(_CFG.get("template") or DEFAULT_CONFIG["template"])
    values = _template_values(track)
    try:
        base = template.format(**values)
    except Exception:
        _LOGGER.warning("文件名模板 %r 无效，使用默认模板", template)
        base = DEFAULT_CONFIG["template"].format(**values)
    return _sanitize_component(base, 120)


def _rel_path_for(subfolder, base_name, extension):
    folder = _sanitize_subfolder(subfolder)
    filename = "%s.%s" % (base_name, extension)
    return (folder + "/" + filename) if folder else filename


def _abs_path(staging_dir, rel_path):
    parts = [part for part in str(rel_path).replace("\\", "/").split("/") if part]
    return os.path.join(staging_dir, *parts)


def _find_existing_audio(staging_dir, subfolder, base_name):
    folder = _sanitize_subfolder(subfolder)
    directory = _abs_path(staging_dir, folder) if folder else staging_dir
    if not os.path.isdir(directory):
        return None
    for extension in _AUDIO_EXTS:
        candidate = os.path.join(directory, "%s.%s" % (base_name, extension))
        try:
            if os.path.isfile(candidate) and os.path.getsize(candidate) > 0:
                rel = ("%s/%s.%s" % (folder, base_name, extension)) if folder else "%s.%s" % (base_name, extension)
                return rel, candidate
        except OSError:
            continue
    return None


# ---------------------------------------------------------------------------
# 任务 / 状态内部结构
# ---------------------------------------------------------------------------
def _new_item(track):
    return {
        "id": int(track.get("id", 0)),
        "no": int(track.get("no", 0)),
        "title": str(track.get("title") or "未知歌曲"),
        "artists": str(track.get("artists") or ""),
        "state": "pending",
        "progress": -1,
        "bytes_done": 0,
        "bytes_total": 0,
        "speed": 0,
        "rel_path": "",
        "error": "",
        "copied": False,
        "size": 0,
        "sidecars": [],
    }


def _apply_dataset_locked(task, dataset):
    """把解析结果转换为任务条目（调用方需持有 _LOCK）。"""
    global _TRACKS, _ITEMS, _BASES, _PRIV
    tracks = [dict(track) for track in dataset.get("tracks") or []]
    _TRACKS = tracks
    _ITEMS = [_new_item(track) for track in tracks]
    _BASES = [_render_base_name(track) for track in tracks]
    _PRIV = [{"speed": 0.0, "t": 0.0, "bytes": 0} for _ in tracks]
    title = dataset.get("title") or ""
    if title:
        task["title"] = str(title)
    task["total"] = len(tracks)
    _SPEED_SAMPLES.clear()


def _reset_download_state_locked():
    global _TASK, _ITEMS, _TRACKS, _BASES, _PRIV, _STATUS
    global _DISPATCHER_ALIVE, _DISPATCHER, _LAST_PERSIST
    _TASK = None
    _ITEMS = []
    _TRACKS = []
    _BASES = []
    _PRIV = []
    _STATUS = "idle"
    _DISPATCHER_ALIVE = False
    _DISPATCHER = None
    _LAST_PERSIST = 0.0
    _QUEUE.clear()
    _QUEUED.clear()
    _SPEED_SAMPLES.clear()
    _PAUSE_EVENT.clear()
    _CANCEL_EVENT.clear()


def _set_item(index, **kwargs):
    with _LOCK:
        if 0 <= index < len(_ITEMS):
            _ITEMS[index].update(kwargs)


def _speed_value_locked():
    now = _now()
    while len(_SPEED_SAMPLES) > 2 and now - _SPEED_SAMPLES[0][0] > 2.0:
        _SPEED_SAMPLES.popleft()
    if not _SPEED_SAMPLES:
        return 0
    span = max(now - _SPEED_SAMPLES[0][0], 0.05)
    total = sum(sample[1] for sample in _SPEED_SAMPLES)
    return int(total / span)


def _snapshot():
    with _LOCK:
        status = _STATUS
        task = dict(_TASK) if _TASK is not None else None
        items = []
        counts = {
            "total": len(_ITEMS),
            "done": 0,
            "failed": 0,
            "skipped": 0,
            "downloading": 0,
            "pending": 0,
        }
        bytes_done = 0
        bytes_total = 0
        for item in _ITEMS:
            state = item.get("state", "pending")
            if state == "done":
                counts["done"] += 1
            elif state == "failed":
                counts["failed"] += 1
            elif state == "skipped":
                counts["skipped"] += 1
            elif state in ("fetching", "downloading", "tagging"):
                counts["downloading"] += 1
            else:
                counts["pending"] += 1
            done = max(_as_int(item.get("bytes_done")), _as_int(item.get("size")) if state in ("done", "skipped") else 0)
            total = max(_as_int(item.get("bytes_total")), _as_int(item.get("size")) if state in ("done", "skipped") else 0)
            bytes_done += done
            bytes_total += total
            items.append(
                {
                    "id": int(item.get("id", 0)),
                    "no": int(item.get("no", 0)),
                    "title": item.get("title", ""),
                    "artists": item.get("artists", ""),
                    "state": state,
                    "progress": _as_int(item.get("progress"), -1),
                    "bytes_done": int(done),
                    "bytes_total": int(total),
                    "speed": int(item.get("speed", 0)),
                    "rel_path": item.get("rel_path", ""),
                    "error": item.get("error", ""),
                    "copied": bool(item.get("copied")),
                    "size": int(item.get("size", 0)),
                    "sidecars": [
                        str(name)
                        for name in (item.get("sidecars") or [])
                        if isinstance(name, str) and name
                    ],
                }
            )
        speed = _speed_value_locked()
        if speed > 0 and bytes_total > bytes_done:
            eta = int((bytes_total - bytes_done) / speed)
        else:
            eta = -1
        return {
            "ok": True,
            "status": status,
            "task": task,
            "counts": counts,
            "bytes": {
                "done": int(bytes_done),
                "total": int(bytes_total),
                "speed": int(speed),
                "eta_seconds": int(eta),
            },
            "items": items,
        }


def _idle_snapshot():
    return {
        "ok": True,
        "status": "idle",
        "task": None,
        "counts": {
            "total": 0,
            "done": 0,
            "failed": 0,
            "skipped": 0,
            "downloading": 0,
            "pending": 0,
        },
        "bytes": {"done": 0, "total": 0, "speed": 0, "eta_seconds": -1},
        "items": [],
    }


def _idle_pending_snapshot():
    """get_pending_task 在无持久任务时的形状（契约示例）。"""
    return {"ok": True, "status": "idle", "task": None, "items": []}


# ---------------------------------------------------------------------------
# 持久化
# ---------------------------------------------------------------------------
def _persist_task(force=False):
    global _LAST_PERSIST
    with _LOCK:
        if not _INITED or not _STATE_PATH or _TASK is None:
            return
        now = _now()
        if not force and (now - _LAST_PERSIST) < 2.0:
            return
        _LAST_PERSIST = now
        payload = {
            "version": 1,
            "saved_at": now,
            "status": _STATUS,
            "task": _TASK,
            "tracks": _TRACKS,
            "items": _ITEMS,
        }
        try:
            text = json.dumps(payload, ensure_ascii=False)
        except Exception:
            _LOGGER.warning("序列化下载状态失败：%s", _short_error(traceback.format_exc()))
            return
        try:
            tmp = _STATE_PATH + ".tmp"
            with open(tmp, "w", encoding="utf-8") as handle:
                handle.write(text)
            os.replace(tmp, _STATE_PATH)
        except Exception:
            _LOGGER.warning("保存下载状态失败：%s", _short_error(traceback.format_exc()))


def _remove_state_file():
    if not _STATE_PATH:
        return
    try:
        if os.path.isfile(_STATE_PATH):
            os.remove(_STATE_PATH)
    except Exception:
        _LOGGER.warning("删除状态文件失败：%s", _short_error(traceback.format_exc()))


def _load_pending_state():
    global _TASK, _ITEMS, _TRACKS, _BASES, _PRIV, _STATUS, _DISPATCHER_ALIVE
    with _LOCK:
        if _DISPATCHER_ALIVE:
            return False
    if not _STATE_PATH or not os.path.isfile(_STATE_PATH):
        return False
    try:
        with open(_STATE_PATH, "r", encoding="utf-8") as handle:
            payload = json.load(handle)
    except Exception:
        _LOGGER.warning("读取未完成任务失败：%s", _short_error(traceback.format_exc()))
        return False
    task = payload.get("task")
    items = payload.get("items") or []
    tracks = payload.get("tracks") or []
    if not isinstance(task, dict) or not isinstance(items, list) or not items:
        return False
    task = dict(task)
    task.setdefault("staging_dir", "")
    task.setdefault("in_place", False)
    task.setdefault("subfolder", "")
    task.setdefault("quality", _CFG.get("quality", "exhigh"))
    task["total"] = len(items)
    if len(tracks) != len(items):
        tracks = [
            {
                "id": _as_int(item.get("id")),
                "no": _as_int(item.get("no")),
                "title": str(item.get("title") or ""),
                "artists": str(item.get("artists") or ""),
                "album": "",
                "duration_ms": 0,
                "cover": "",
                "publish_time": 0,
            }
            for item in items
        ]
    staging_dir = str(task.get("staging_dir") or "")
    normalized_items = []
    for raw_item in items:
        item = {
            "id": _as_int(raw_item.get("id")),
            "no": _as_int(raw_item.get("no")),
            "title": str(raw_item.get("title") or ""),
            "artists": str(raw_item.get("artists") or ""),
            "state": str(raw_item.get("state") or "pending"),
            "progress": _as_int(raw_item.get("progress"), -1),
            "bytes_done": _as_int(raw_item.get("bytes_done")),
            "bytes_total": _as_int(raw_item.get("bytes_total")),
            "speed": 0,
            "rel_path": str(raw_item.get("rel_path") or ""),
            "error": str(raw_item.get("error") or ""),
            "copied": bool(raw_item.get("copied")),
            "size": _as_int(raw_item.get("size")),
            "sidecars": [
                str(name)
                for name in (raw_item.get("sidecars") or [])
                if isinstance(name, str) and name
            ],
        }
        if item["state"] not in ("done", "skipped"):
            item["state"] = "pending"
            item["speed"] = 0
            rel_path = item["rel_path"]
            if rel_path and staging_dir:
                part_path = _abs_path(staging_dir, rel_path) + ".part"
                try:
                    if os.path.isfile(part_path):
                        item["bytes_done"] = os.path.getsize(part_path)
                except OSError:
                    pass
            item["progress"] = _progress(item["bytes_done"], item["bytes_total"])
        normalized_items.append(item)
    with _LOCK:
        _TASK = task
        _ITEMS = normalized_items
        _TRACKS = [dict(track) for track in tracks]
        _BASES = [_render_base_name(track) for track in _TRACKS]
        _PRIV = [{"speed": 0.0, "t": 0.0, "bytes": 0} for _ in _ITEMS]
        _STATUS = "paused"
        _DISPATCHER_ALIVE = False
        _DISPATCHER = None
        _QUEUE.clear()
        _QUEUED.clear()
        _SPEED_SAMPLES.clear()
        _PAUSE_EVENT.set()
        _CANCEL_EVENT.clear()
    _LOGGER.info(
        "发现未完成下载任务：%s（%d 项），可调用 resume_download 恢复",
        task.get("title"),
        len(_ITEMS),
    )
    return True


# ---------------------------------------------------------------------------
# 下载内部实现
# ---------------------------------------------------------------------------
def _quality_ladder():
    quality = str(_CFG.get("quality") or "exhigh").lower()
    if quality not in QUALITY_ORDER:
        quality = "exhigh"
    index = QUALITY_ORDER.index(quality)
    return list(reversed(QUALITY_ORDER[: index + 1]))


def _fetch_audio_info(track, session):
    """返回 (data, actual_level)；按契约逐级降质。"""
    song_id = _as_int(track.get("id"))
    ladder = _quality_ladder()
    requested = str(_CFG.get("quality") or "exhigh")
    last_data = None
    last_error = None
    for level in ladder:
        try:
            response = _call_api(
                api_track.GetTrackAudioV1,
                [song_id],
                level=level,
                session=session,
                what="获取音频地址",
            )
            response = _ensure_dict(response, "获取音频地址")
        except EngineError as exc:
            last_error = exc
            _LOGGER.warning("获取音频地址失败（%s）：%s", level, exc.message)
            continue
        data = response.get("data")
        if not isinstance(data, list) or not data:
            last_error = EngineError("获取音频地址失败（code=%s）" % response.get("code"))
            _LOGGER.warning("获取音频地址失败（%s）：code=%s", level, response.get("code"))
            continue
        audio = data[0] if isinstance(data[0], dict) else {}
        if audio.get("url"):
            if level != requested:
                _LOGGER.info(
                    "音质降级：请求 %s，实际使用 %s（%s）",
                    requested,
                    level,
                    audio.get("type") or "",
                )
            return audio, level
        last_data = audio
        _LOGGER.info(
            "音质 %s 无可用地址（fee=%s, code=%s）",
            level,
            audio.get("fee"),
            response.get("code"),
        )
    fee = _as_int((last_data or {}).get("fee"), -1)
    if fee == 1:
        message = "该歌曲为 VIP 歌曲，当前账号无权下载"
    elif fee == 4:
        message = "该歌曲所在专辑需购买后才能下载"
    elif fee == 8:
        message = "该歌曲可能需要购买或使用更低音质下载"
    elif fee == 0:
        message = "该歌曲可能无版权或暂不可下载"
    elif last_error is not None:
        message = last_error.message
    else:
        message = "无法获取歌曲音频地址（fee=%s）" % fee
    raise EngineError(message)


def _audio_extension(audio, url):
    extension = str(audio.get("type") or "").strip().lower()
    extension = re.sub(r"[^a-z0-9]", "", extension)
    if extension in _AUDIO_EXTS:
        return extension
    path = str(url).split("?", 1)[0].rsplit("/", 1)[-1]
    if "." in path:
        suffix = path.rsplit(".", 1)[-1].lower()
        if suffix in _AUDIO_EXTS:
            return suffix
    return "mp3"


def _on_progress(index, chunk_size, current_offset, total):
    now = _now()
    with _LOCK:
        if index >= len(_ITEMS):
            return
        item = _ITEMS[index]
        item["bytes_done"] = int(current_offset)
        if total and total > 0:
            item["bytes_total"] = int(total)
            item["progress"] = _progress(current_offset, total)
        elif item["bytes_total"] > 0:
            item["progress"] = _progress(current_offset, item["bytes_total"])
        private = _PRIV[index] if index < len(_PRIV) else None
        if private is not None:
            last_time = private.get("t", 0.0)
            if last_time <= 0:
                private["t"] = now
                private["bytes"] = current_offset
            elif now - last_time >= 0.2:
                delta_bytes = current_offset - private.get("bytes", 0)
                delta_time = max(now - last_time, 0.001)
                instant = delta_bytes / delta_time
                previous = private.get("speed", 0.0)
                private["speed"] = instant if previous <= 0 else (0.6 * previous + 0.4 * instant)
                private["t"] = now
                private["bytes"] = current_offset
                item["speed"] = int(private.get("speed", 0))
        _SPEED_SAMPLES.append((now, int(chunk_size)))


def _download_stream(index, url, final_path, part_path, expected_size, session):
    """流式下载到 .part，支持 Range 续传；完成后 replace 到 final。"""
    timeout = _as_int(_CFG.get("timeout"), 30)
    existing = 0
    try:
        if os.path.isfile(part_path):
            existing = os.path.getsize(part_path)
    except OSError:
        existing = 0
    if expected_size and expected_size > 0 and existing >= expected_size:
        _LOGGER.info("临时文件已完整（%d 字节），直接收尾", existing)
        os.replace(part_path, final_path)
        return os.path.getsize(final_path)

    offset = existing
    mode = "ab" if offset > 0 else "wb"
    if offset > 0:
        _LOGGER.info("续传偏移 offset=%d 字节", offset)
    headers = {"Range": "bytes=%d-" % offset} if offset > 0 else {}
    response = session.get(url, headers=headers, stream=True, timeout=timeout)
    try:
        status_code = response.status_code
        if status_code == 416:
            _LOGGER.warning("服务器返回 416，删除 .part 后从零重下")
            response.close()
            try:
                os.remove(part_path)
            except OSError:
                pass
            return _download_stream(index, url, final_path, part_path, expected_size, session)
        if status_code == 206 and offset > 0:
            mode = "ab"
            content_length = _as_int(response.headers.get("content-length"), 0)
            total = expected_size if expected_size and expected_size > 0 else (offset + content_length)
        elif status_code == 200:
            mode = "wb"
            offset = 0
            content_length = _as_int(response.headers.get("content-length"), 0)
            total = expected_size if expected_size and expected_size > 0 else content_length
        else:
            raise EngineError("音频下载失败（HTTP %d）" % status_code)
        directory = os.path.dirname(part_path)
        if directory:
            os.makedirs(directory, exist_ok=True)
        current = offset
        _set_item(index, state="downloading", bytes_total=int(total or 0), rel_path=_rel_from_paths(final_path))
        with open(part_path, mode) as handle:
            try:
                for chunk in response.iter_content(64 * 1024):
                    _check_abort()
                    if not chunk:
                        continue
                    handle.write(chunk)
                    handle.flush()
                    current += len(chunk)
                    _on_progress(index, len(chunk), current, total)
            finally:
                try:
                    response.close()
                except Exception:
                    pass
    finally:
        try:
            response.close()
        except Exception:
            pass

    try:
        final_size = os.path.getsize(part_path)
    except OSError as exc:
        raise EngineError("下载文件写入失败：%s" % _short_error(exc))
    expected = expected_size if expected_size and expected_size > 0 else total
    if expected and expected > 0 and final_size != expected:
        raise EngineError("下载不完整：已下载 %d / %d 字节" % (final_size, expected))
    os.replace(part_path, final_path)
    return final_size


def _rel_from_paths(final_path):
    """根据最终绝对路径反推相对于任务 staging_dir 的 rel_path。"""
    staging_dir = ""
    with _LOCK:
        if _TASK is not None:
            staging_dir = str(_TASK.get("staging_dir") or "")
    if staging_dir:
        try:
            relative = os.path.relpath(final_path, staging_dir)
            return relative.replace(os.sep, "/")
        except Exception:
            pass
    return os.path.basename(final_path)


def _existing_sidecars(rel_path, full_path):
    """已存在音频时，返回其旁边已存在的附属文件相对路径（如旧任务残留的 .lrc）。"""
    try:
        if not rel_path:
            return []
        lrc_full = os.path.splitext(full_path)[0] + ".lrc"
        if os.path.isfile(lrc_full) and os.path.getsize(lrc_full) > 0:
            return [os.path.splitext(rel_path)[0] + ".lrc"]
    except OSError:
        pass
    return []


def _write_lyrics(final_path, track, session):
    try:
        response = _call_api(
            api_track.GetTrackLyrics,
            _as_int(track.get("id")),
            session=session,
            what="获取歌词",
        )
        response = _ensure_dict(response, "获取歌词")
        lyric = ((response.get("lrc") or {}).get("lyric") or "").strip()
        if not lyric:
            _LOGGER.info("歌词为空，跳过：%s", track.get("title"))
            return None
        path = os.path.splitext(final_path)[0] + ".lrc"
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(lyric)
        rel = _rel_from_paths(path)
        _LOGGER.info("歌词已保存：%s", os.path.basename(path))
        return rel
    except Exception:
        _LOGGER.warning("歌词下载失败（不影响音频）：%s", _short_error(traceback.format_exc()))
        return None


def _fetch_cover_bytes(url, session):
    if not url:
        return None
    try:
        import hashlib

        cache_dir = os.path.join(_CACHE_DIR or "", "covers")
        os.makedirs(cache_dir, exist_ok=True)
        digest = hashlib.sha1(str(url).encode("utf-8")).hexdigest()
        path = os.path.join(cache_dir, digest + ".jpg")
        if os.path.isfile(path) and os.path.getsize(path) > 0:
            with open(path, "rb") as handle:
                return handle.read()
        response = session.get(url, timeout=_as_int(_CFG.get("timeout"), 30))
        if response.status_code >= 400:
            return None
        data = response.content or b""
        if data:
            with open(path, "wb") as handle:
                handle.write(data)
        return data
    except Exception:
        _LOGGER.warning("封面下载失败：%s", _short_error(traceback.format_exc()))
        return None


def _tag_audio(path, track):
    """写标签；任何异常都只记录警告。"""
    try:
        import mutagen
    except Exception:
        _LOGGER.warning("mutagen 不可用，跳过写标签")
        return
    extension = path.rsplit(".", 1)[-1].lower() if "." in path else ""
    try:
        audio = mutagen.File(path, easy=True)
        if audio is None:
            audio = mutagen.File(path)
        if audio is None:
            _LOGGER.warning("无法识别音频格式，跳过写标签：%s", os.path.basename(path))
            return
        year = _publish_year(track)
        comment = "https://music.163.com/song?id=%s" % track.get("id")
        values = {
            "title": str(track.get("title") or ""),
            "artist": str(track.get("artists") or ""),
            "album": str(track.get("album") or ""),
            "albumartist": str(track.get("artists") or ""),
            "tracknumber": str(_as_int(track.get("no"))),
            "date": year,
            "comment": comment,
        }
        for key, value in values.items():
            if not value:
                continue
            try:
                audio[key] = [value]
            except Exception:
                try:
                    audio[key] = value
                except Exception:
                    pass
        try:
            audio.save()
        except Exception:
            _LOGGER.warning("保存标签失败：%s", _short_error(traceback.format_exc()))

        if extension == "mp3":
            try:
                from mutagen.id3 import COMM, ID3

                id3 = ID3(path)
                id3.delall("COMM")
                id3.add(COMM(encoding=3, lang="eng", desc="", text=[comment]))
                id3.save(v2_version=3)
            except Exception:
                _LOGGER.warning("写入 MP3 comment 标签失败：%s", _short_error(traceback.format_exc()))

        if _as_bool(_CFG.get("save_cover")) and track.get("cover"):
            session = _SESSION
            cover = _fetch_cover_bytes(track.get("cover"), session) if session is not None else None
            if cover:
                _embed_cover(path, extension, cover)
        _LOGGER.info("标签写入完成：%s", os.path.basename(path))
    except Exception:
        _LOGGER.warning("写标签失败（不影响下载）：%s", _short_error(traceback.format_exc()))


def _embed_cover(path, extension, cover_bytes):
    try:
        if extension in ("mp3",):
            from mutagen.id3 import APIC, ID3

            id3 = ID3(path)
            id3.add(APIC(encoding=3, mime="image/jpeg", type=3, desc="", data=cover_bytes))
            id3.save(v2_version=3)
        elif extension == "flac":
            from mutagen.flac import FLAC, Picture

            audio = FLAC(path)
            picture = Picture()
            picture.data = cover_bytes
            picture.mime = "image/jpeg"
            audio.add_picture(picture)
            audio.save()
        elif extension in ("m4a", "mp4"):
            from mutagen.mp4 import MP4, MP4Cover

            audio = MP4(path)
            audio["covr"] = [MP4Cover(cover_bytes, imageformat=MP4Cover.FORMAT_JPEG)]
            audio.save()
        elif extension == "ogg":
            import base64

            from mutagen.flac import Picture
            from mutagen.oggvorbis import OggVorbis

            audio = OggVorbis(path)
            picture = Picture()
            picture.data = cover_bytes
            picture.mime = "image/jpeg"
            audio["metadata_block_picture"] = [base64.b64encode(picture.write()).decode("ascii")]
            audio.save()
    except Exception:
        _LOGGER.warning("嵌入封面失败：%s", _short_error(traceback.format_exc()))


def _download_item(task, index, session):
    track = _TRACKS[index]
    base_name = _BASES[index]
    subfolder = task.get("subfolder") or ""
    staging_dir = task.get("staging_dir") or ""

    _set_item(index, state="fetching", error="")
    _check_abort()

    # 已存在同名音频则跳过（skip_existing）
    if _as_bool(_CFG.get("skip_existing")):
        existing = _find_existing_audio(staging_dir, subfolder, base_name)
        if existing is not None:
            rel_path, full_path = existing
            try:
                size = os.path.getsize(full_path)
            except OSError:
                size = 0
            _set_item(
                index,
                state="skipped",
                rel_path=rel_path,
                size=size,
                bytes_done=size,
                bytes_total=size,
                progress=100 if size > 0 else -1,
                copied=bool(task.get("in_place")),
                sidecars=_existing_sidecars(rel_path, full_path),
            )
            _LOGGER.info("文件已存在，跳过：%s", rel_path)
            return

    audio, actual_level = _fetch_audio_info(track, session)
    _check_abort()
    url = str(audio.get("url"))
    extension = _audio_extension(audio, url)
    rel_path = _rel_path_for(subfolder, base_name, extension)
    final_path = _abs_path(staging_dir, rel_path)
    part_path = final_path + ".part"
    expected_size = _as_int(audio.get("size"), 0)

    directory = os.path.dirname(final_path)
    if directory:
        try:
            os.makedirs(directory, exist_ok=True)
        except OSError as exc:
            raise EngineError("无法创建下载目录：%s" % _short_error(exc))

    # 目标文件已存在且大小 >0：按 skip_existing 处理（此处主要覆盖扩展名未知的场景）
    if _as_bool(_CFG.get("skip_existing")) and os.path.isfile(final_path) and os.path.getsize(final_path) > 0:
        size = os.path.getsize(final_path)
        _set_item(
            index,
            state="skipped",
            rel_path=rel_path,
            size=size,
            bytes_done=size,
            bytes_total=size,
            progress=100,
            copied=bool(task.get("in_place")),
            sidecars=_existing_sidecars(rel_path, final_path),
        )
        _LOGGER.info("目标文件已存在，跳过：%s", rel_path)
        return

    if not _as_bool(_CFG.get("skip_existing")) and os.path.isfile(final_path):
        try:
            os.remove(final_path)
        except OSError:
            pass

    _set_item(
        index,
        state="downloading",
        rel_path=rel_path,
        bytes_total=int(expected_size if expected_size > 0 else 0),
    )
    _LOGGER.info(
        "开始下载 #%d 音质=%s 类型=%s 大小=%s：%s",
        index + 1,
        actual_level,
        extension,
        expected_size or "未知",
        track.get("title"),
    )
    size = _download_stream(index, url, final_path, part_path, expected_size, session)

    _set_item(
        index,
        state="tagging",
        rel_path=rel_path,
        size=size,
        bytes_done=size,
        bytes_total=size,
        progress=100,
    )
    lyric_rel = None
    if _as_bool(_CFG.get("lyrics")):
        lyric_rel = _write_lyrics(final_path, track, session)
    if _as_bool(_CFG.get("tag")):
        _tag_audio(final_path, track)
    try:
        final_size = os.path.getsize(final_path)
    except OSError:
        final_size = int(size)
    if final_size <= 0:
        final_size = int(size)

    with _LOCK:
        # 若期间被暂停/取消，暂停语义下仍视为完成
        item = _ITEMS[index]
        item["state"] = "done"
        item["size"] = int(final_size)
        item["bytes_done"] = int(final_size)
        item["bytes_total"] = int(final_size)
        item["progress"] = 100
        item["speed"] = 0
        item["copied"] = bool(task.get("in_place"))
        item["error"] = ""
        # 记录需要由 Kotlin 一并复制到 SAF 的附属文件（当前为 .lrc 歌词）
        item["sidecars"] = [lyric_rel] if lyric_rel else []
    _LOGGER.info("完成下载 #%d：%s", index + 1, track.get("title"))
    _persist_task(force=False)


def _fail_item(index, error):
    message = error.message if isinstance(error, EngineError) else _short_error(error)
    title = ""
    with _LOCK:
        if 0 <= index < len(_ITEMS):
            item = _ITEMS[index]
            item["state"] = "failed"
            item["error"] = str(message)
            item["speed"] = 0
            title = item.get("title", "")
    _LOGGER.warning("下载失败 #%d %s：%s", index + 1, title, message)
    if not isinstance(error, EngineError):
        _LOGGER.error("下载异常堆栈：\n%s", traceback.format_exc())
    _persist_task(force=True)


def _pop_next_index():
    with _LOCK:
        while _QUEUE:
            index = _QUEUE.popleft()
            _QUEUED.discard(index)
            if 0 <= index < len(_ITEMS) and _ITEMS[index]["state"] == "pending":
                return index
        return None


def _requeue_pending(index):
    with _LOCK:
        if index < 0 or index >= len(_ITEMS):
            return
        item = _ITEMS[index]
        if item["state"] in ("done", "skipped", "failed"):
            return
        item["state"] = "pending"
        item["speed"] = 0
        if index not in _QUEUED:
            _QUEUE.appendleft(index)
            _QUEUED.add(index)


def _has_pending_items():
    with _LOCK:
        return any(item["state"] == "pending" for item in _ITEMS)


def _worker_loop(task, session):
    while True:
        if _CANCEL_EVENT.is_set():
            return
        while _PAUSE_EVENT.is_set():
            if _CANCEL_EVENT.is_set():
                return
            if not _has_pending_items():
                break
            _PAUSE_EVENT.wait(0.05)
        if _CANCEL_EVENT.is_set():
            return
        index = _pop_next_index()
        if index is None:
            return
        try:
            _download_item(task, index, session)
        except _Cancelled:
            return
        except _PauseRequested:
            _requeue_pending(index)
        except EngineError as exc:
            _fail_item(index, exc)
        except Exception as exc:  # noqa: BLE001
            _LOGGER.error("下载条目异常：\n%s", traceback.format_exc())
            _fail_item(index, exc)


def _cleanup_task_files(task, items):
    staging_dir = str(task.get("staging_dir") or "")
    if not staging_dir:
        return
    for item in items:
        if item.get("state") == "skipped":
            # 跳过项是用户已存在的文件，取消任务时不应删除
            continue
        rel_path = str(item.get("rel_path") or "")
        if not rel_path:
            continue
        final_path = _abs_path(staging_dir, rel_path)
        for path in (final_path, final_path + ".part", os.path.splitext(final_path)[0] + ".lrc"):
            try:
                if os.path.isfile(path):
                    os.remove(path)
            except OSError:
                _LOGGER.warning("删除暂存文件失败：%s", path)
    # 清理因此变空的子目录（保留 staging_dir 根目录）
    try:
        for root, dirs, files in os.walk(staging_dir, topdown=False):
            if os.path.abspath(root) == os.path.abspath(staging_dir):
                continue
            try:
                if not os.listdir(root):
                    os.rmdir(root)
            except OSError:
                pass
    except OSError:
        pass


def _finalize_task(task):
    global _STATUS
    with _LOCK:
        cancelled = _CANCEL_EVENT.is_set()
        items = list(_ITEMS)
    if cancelled:
        _cleanup_task_files(task, items)
        _remove_state_file()
        with _LOCK:
            for item in _ITEMS:
                if item["state"] in ("fetching", "downloading", "tagging"):
                    item["state"] = "pending"
                    item["speed"] = 0
            _STATUS = "cancelled"
            _SPEED_SAMPLES.clear()
        _LOGGER.info("下载任务已取消，暂存内容已清理：%s", task.get("title"))
    else:
        with _LOCK:
            states = [item["state"] for item in _ITEMS]
            has_failed = any(state == "failed" for state in states)
            finished = all(state in ("done", "skipped", "failed") for state in states)
            if has_failed:
                _STATUS = "failed"
            elif finished:
                _STATUS = "completed"
            elif _PAUSE_EVENT.is_set():
                _STATUS = "paused"
            else:
                _STATUS = "failed"
            status = _STATUS
        if status == "failed":
            _persist_task(force=True)
            _LOGGER.warning("下载任务结束，存在失败条目：%s", task.get("title"))
        elif status == "completed":
            _remove_state_file()
            _LOGGER.info("下载任务完成：%s", task.get("title"))
    with _LOCK:
        _QUEUE.clear()
        _QUEUED.clear()
        _SPEED_SAMPLES.clear()
        _PAUSE_EVENT.clear()


def _task_entry(task):
    global _DISPATCHER_ALIVE, _STATUS
    session = None
    try:
        session = _ensure_session()
        if _CANCEL_EVENT.is_set():
            _finalize_task(task)
            return
        needs_resolve = False
        with _LOCK:
            needs_resolve = len(_ITEMS) == 0 or len(_TRACKS) != len(_ITEMS)
        if needs_resolve:
            _LOGGER.info("开始解析下载源：%s(%s) %s", task.get("kind"), task.get("id"), task.get("title"))
            dataset = _resolve_dataset(task.get("kind"), task.get("id"), None, session=session)
            if _CANCEL_EVENT.is_set():
                _finalize_task(task)
                return
            with _LOCK:
                _apply_dataset_locked(task, dataset)
                _LOGGER.info("解析完成，共 %d 首歌曲", len(_ITEMS))
            _persist_task(force=True)
        pending = []
        with _LOCK:
            pending = [i for i, item in enumerate(_ITEMS) if item["state"] == "pending"]
            _QUEUE.clear()
            _QUEUED.clear()
            for index in pending:
                _QUEUE.append(index)
                _QUEUED.add(index)
        if pending:
            concurrency = max(1, min(_as_int(_CFG.get("concurrency"), 3), 8))
            workers = [
                threading.Thread(target=_worker_loop, args=(task, session), daemon=True)
                for _ in range(min(concurrency, max(1, len(pending))))
            ]
            for worker in workers:
                worker.start()
            for worker in workers:
                worker.join()
        _finalize_task(task)
    except EngineError as exc:
        _LOGGER.error("下载任务失败：%s | %s", exc.message, exc.detail)
        with _LOCK:
            _STATUS = "failed"
        _persist_task(force=True)
    except Exception:
        _LOGGER.error("下载任务异常：\n%s", traceback.format_exc())
        with _LOCK:
            _STATUS = "failed"
        _persist_task(force=True)
    finally:
        with _LOCK:
            _DISPATCHER_ALIVE = False
            _DISPATCHER = None


# ---------------------------------------------------------------------------
# 导出函数实现（由 _export 统一包裹为 JSON str）
# ---------------------------------------------------------------------------
def _export(func):
    @functools.wraps(func)
    def wrapper(*args, **kwargs):
        try:
            result = func(*args, **kwargs)
            if isinstance(result, str):
                return result
            return _json_out(result)
        except EngineError as exc:
            try:
                detail = str(exc.detail or "").strip()
                if detail:
                    _LOGGER.warning("引擎错误：%s | %s", exc.message, detail)
                else:
                    _LOGGER.warning("引擎错误：%s", exc.message)
            except Exception:
                pass
            return _json_out({"ok": False, "error": exc.message, "detail": exc.detail or ""})
        except Exception as exc:  # noqa: BLE001 - 绝不向 Java 抛异常
            detail = traceback.format_exc()
            try:
                _LOGGER.error("未捕获异常：%s\n%s", _short_error(exc), detail)
            except Exception:
                pass
            return _json_out(
                {
                    "ok": False,
                    "error": "发生未知错误，请查看日志",
                    "detail": detail[-2000:],
                }
            )

    return wrapper


@_export
def init(home_dir, cache_dir):
    """初始化引擎。home_dir 持久目录，cache_dir 可清理缓存目录。"""
    global _HOME_DIR, _CACHE_DIR, _STATE_PATH, _SESSION_PATH, _INITED
    global _SESSION, _SESSION_HOME, _LOG_PATH
    home = str(home_dir or "").strip()
    cache = str(cache_dir or "").strip()
    if not home:
        raise EngineError("home_dir 不能为空")
    if not cache:
        cache = home
    home = os.path.abspath(home)
    cache = os.path.abspath(cache)
    try:
        os.makedirs(home, exist_ok=True)
        os.makedirs(cache, exist_ok=True)
        os.makedirs(os.path.join(home, "logs"), exist_ok=True)
    except OSError as exc:
        raise EngineError("无法创建引擎目录：%s" % _short_error(exc))

    old_home = _HOME_DIR
    if old_home is not None and os.path.abspath(old_home) != home:
        _SESSION = None
    _HOME_DIR = home
    _CACHE_DIR = cache
    _STATE_PATH = os.path.join(home, "state.json")
    _SESSION_PATH = os.path.join(home, "session.txt")
    _INITED = True

    with _LOCK:
        if _DISPATCHER_ALIVE:
            _LOGGER.warning("重新初始化时仍有下载任务在运行，保留当前任务状态")
        else:
            _reset_download_state_locked()

    log_path = _setup_logging()
    _LOG_PATH = log_path

    if old_home is None or os.path.abspath(old_home) != home:
        _load_persisted_session()
    _SESSION_HOME = home

    _load_pending_state()
    _LOGGER.info(
        "engine 初始化完成：version=%s python=%s home=%s cache=%s",
        ENGINE_VERSION,
        platform.python_version(),
        home,
        cache,
    )
    return {
        "ok": True,
        "version": ENGINE_VERSION,
        "python": platform.python_version(),
        "log_file": log_path,
    }


@_export
def configure(config_json):
    """更新引擎配置（Kotlin 每次启动/改动设置都会下发完整配置）。"""
    data = _loads_maybe(config_json, "配置")
    if not isinstance(data, dict):
        raise EngineError("配置格式错误")
    new_config = dict(_CFG)
    if "quality" in data:
        quality = str(data.get("quality") or "").lower()
        if quality in QUALITY_ORDER:
            new_config["quality"] = quality
        else:
            _LOGGER.warning("忽略无效音质配置：%r", data.get("quality"))
    if "concurrency" in data:
        new_config["concurrency"] = max(1, min(_as_int(data.get("concurrency"), 3), 8))
    if "template" in data:
        template = str(data.get("template") or "").strip()
        if template:
            new_config["template"] = template
    for key in ("lyrics", "tag", "save_cover", "force_http", "auto_resume", "skip_existing"):
        if key in data:
            new_config[key] = _as_bool(data.get(key))
    if "retries" in data:
        new_config["retries"] = max(0, min(_as_int(data.get("retries"), 2), 5))
    if "real_ip" in data:
        new_config["real_ip"] = str(data.get("real_ip") or "").strip()[:64]
    if "device_id" in data:
        new_config["device_id"] = str(data.get("device_id") or "").strip()[:128]
    if "log_level" in data:
        level = str(data.get("log_level") or "INFO").upper()
        new_config["log_level"] = level if level in _LOG_LEVELS else "INFO"
    if "timeout" in data:
        new_config["timeout"] = max(3, min(_as_int(data.get("timeout"), 30), 120))

    with _LOCK:
        _CFG.clear()
        _CFG.update(new_config)
    level = str(_CFG.get("log_level", "INFO")).upper()
    _LOGGER.setLevel(getattr(logging, level, logging.INFO))
    _apply_config_to_session(_SESSION)
    _LOGGER.info(
        "配置已更新：quality=%s concurrency=%s template=%r tag=%s lyrics=%s",
        _CFG.get("quality"),
        _CFG.get("concurrency"),
        _CFG.get("template"),
        _CFG.get("tag"),
        _CFG.get("lyrics"),
    )
    return {"ok": True}


@_export
def login(cookie_header):
    """使用 Cookie 登录；成功后升级为正式会话。"""
    global _SESSION
    _require_inited()
    _require_pyncm()
    raw = str(cookie_header or "").strip()
    if not raw:
        raise EngineError("请输入网易云音乐 Cookie")
    cookies = {}
    if "=" in raw:
        for part in raw.replace("\n", ";").split(";"):
            part = part.strip()
            if not part or "=" not in part:
                continue
            name, value = part.split("=", 1)
            name = name.strip()
            value = value.strip().strip('"')
            if name and name.lower() in ("music_u", "__csrf"):
                cookies["MUSIC_U" if name.lower() == "music_u" else "__csrf"] = value
    if "MUSIC_U" not in cookies:
        cookies["MUSIC_U"] = raw.strip('"').strip()
    if not cookies["MUSIC_U"]:
        raise EngineError("Cookie 无效或已过期，请重新登录")

    session = _make_session()
    for name, value in cookies.items():
        try:
            session.cookies.set(name, value, domain=".music.163.com", path="/")
        except Exception:
            pass
    try:
        status = api_login.GetCurrentLoginStatus(session=session)
    except Exception as exc:
        raise EngineError("Cookie 无效或已过期，请重新登录", _short_error(exc))
    if not isinstance(status, dict):
        raise EngineError("Cookie 无效或已过期，请重新登录")
    account = status.get("account") or {}
    profile = status.get("profile") or {}
    if _as_int(status.get("code"), 0) != 200 or not profile or not account:
        raise EngineError("Cookie 无效或已过期，请重新登录")
    if account.get("anonimousUser"):
        raise EngineError("Cookie 无效或已过期，请重新登录")
    if not profile.get("nickname"):
        raise EngineError("Cookie 无效或已过期，请重新登录")
    try:
        pyncm.WriteLoginInfo(status, session)
    except Exception:
        # 手工填充登录态（不依赖 WriteLoginInfo 的具体版本行为）
        session.login_info = {"tick": time.time(), "content": status, "success": True}
        try:
            csrf = session.cookies.get("__csrf")
            session.csrf_token = csrf if csrf else ""
        except Exception:
            session.csrf_token = ""
    try:
        if session.csrf_token is None:
            session.csrf_token = ""
    except Exception:
        pass
    _apply_config_to_session(session)
    _SESSION = session
    _save_session(session)
    account_payload = _account_payload(session)
    _LOGGER.info(
        "Cookie 登录成功：uid=%s nickname=%s vip=%s",
        account_payload.get("uid"),
        account_payload.get("nickname"),
        account_payload.get("vip_type"),
    )
    return account_payload


@_export
def account_status():
    """返回当前账号状态；未登录时 anonymous=true（表示将使用匿名会话）。"""
    session = _SESSION
    if session is None:
        return {
            "ok": True,
            "logged_in": False,
            "anonymous": True,
            "uid": 0,
            "nickname": "",
            "avatar_url": "",
            "vip_type": 0,
            "vip_label": "无VIP",
            "level": 0,
            "last_ip": "",
        }
    return _account_payload(session)


@_export
def logout():
    """登出并清除本地登录态。"""
    global _SESSION
    session = _SESSION
    if session is not None:
        try:
            api_login.LoginLogout(session=session)
        except Exception:
            _LOGGER.warning("登出请求失败（忽略）：%s", _short_error(traceback.format_exc()))
    _SESSION = None
    _drop_session_file()
    _LOGGER.info("已退出登录")
    return {"ok": True}


@_export
def resolve_link(text, full="0"):
    """解析分享文本/链接/纯 ID，返回资源信息与歌曲列表。

    默认最多返回 300 首预览（preview_truncated 标记截断）；full 为真时返回完整曲目，
    供“加入下载列表”使用。
    """
    _require_inited()
    _require_pyncm()
    kind, resource_id = _parse_link(text)
    session = _ensure_session()
    limit = None if _as_bool(full) else 300
    dataset = _resolve_dataset(kind, resource_id, limit, session=session)
    tracks = dataset.get("tracks") or []
    total = int(dataset.get("track_count") or len(tracks))
    if kind == "song":
        total = len(tracks)
    truncated = total > len(tracks) and limit is not None
    preview_tracks = [
        {
            "id": int(track.get("id", 0)),
            "no": int(track.get("no", 0)),
            "title": track.get("title", ""),
            "artists": track.get("artists", ""),
            "album": track.get("album", ""),
            "duration_ms": int(track.get("duration_ms", 0)),
            "cover": track.get("cover", ""),
        }
        for track in (tracks if limit is None else tracks[:limit])
    ]
    _cache_put(kind, resource_id, dataset, complete=not truncated)
    _LOGGER.info(
        "解析完成：kind=%s id=%s title=%s total=%s preview=%s truncated=%s",
        kind,
        resource_id,
        dataset.get("title"),
        total,
        len(preview_tracks),
        truncated,
    )
    return {
        "ok": True,
        "kind": kind,
        "id": str(resource_id),
        "title": dataset.get("title") or "",
        "subtitle": dataset.get("subtitle") or "",
        "cover": dataset.get("cover") or "",
        "track_count": int(total),
        "tracks": preview_tracks,
        "preview_truncated": bool(truncated),
    }


def _normalize_list_tracks(raw_tracks):
    """把下载列表请求中的曲目规范化为引擎内部 track 结构。"""
    if not isinstance(raw_tracks, list):
        return []
    tracks = []
    seen = set()
    for raw in raw_tracks:
        if not isinstance(raw, dict):
            continue
        song_id = _as_int(raw.get("id"))
        if song_id <= 0 or song_id in seen:
            continue
        seen.add(song_id)
        no = _as_int(raw.get("no"))
        if no <= 0:
            no = len(tracks) + 1
        tracks.append({
            "id": song_id,
            "no": no,
            "title": str(raw.get("title") or "未知歌曲"),
            "artists": str(raw.get("artists") or "未知艺术家"),
            "album": str(raw.get("album") or ""),
            "duration_ms": _as_int(raw.get("duration_ms")),
            "cover": _https(str(raw.get("cover") or "")),
            "publish_time": _as_int(raw.get("publish_time")),
        })
    return tracks


def _new_task_from_request(request):
    return {
        "task_id": "%d-%s" % (int(time.time() * 1000), secrets.token_hex(3)),
        "title": str(request.get("title") or ""),
        "kind": str(request.get("kind")),
        "id": str(request.get("id")),
        "quality": str(_CFG.get("quality") or "exhigh"),
        "total": 0,
        "staging_dir": str(request.get("staging_dir")),
        "in_place": _as_bool(request.get("in_place")),
        "subfolder": str(request.get("subfolder") or ""),
    }


@_export
def start_download(request_json):
    """创建下载任务并立即返回；解析/下载在后台线程进行。"""
    global _TASK, _DISPATCHER, _DISPATCHER_ALIVE, _STATUS
    _require_inited()
    _require_pyncm()
    request = _loads_maybe(request_json, "下载请求")
    if not isinstance(request, dict):
        raise EngineError("下载请求格式错误")
    kind = str(request.get("kind") or "").strip()
    resource_id = str(request.get("id") or "").strip()
    staging_dir = str(request.get("staging_dir") or "").strip()
    if kind not in DOWNLOAD_KINDS:
        raise EngineError("不支持的下载类型：%s" % (kind or "空"))
    list_tracks = None
    if kind == "list":
        list_tracks = _normalize_list_tracks(request.get("tracks"))
        if not list_tracks:
            raise EngineError("下载列表为空或没有有效歌曲")
        if not re.fullmatch(r"\d{1,20}", resource_id):
            resource_id = str(int(time.time()))
        request["id"] = resource_id
        if not str(request.get("title") or "").strip():
            request["title"] = "下载列表"
    elif not re.fullmatch(r"\d{1,20}", resource_id):
        raise EngineError("无效的资源 ID")
    if not staging_dir:
        raise EngineError("暂存目录不能为空")
    staging_dir = os.path.abspath(staging_dir)
    try:
        os.makedirs(staging_dir, exist_ok=True)
    except OSError as exc:
        raise EngineError("无法创建暂存目录：%s" % _short_error(exc))

    cache = _cache_get(kind, resource_id) if kind != "list" else None
    with _LOCK:
        if _DISPATCHER_ALIVE or (_TASK is not None and _STATUS in ("downloading", "paused")):
            raise EngineError("已有下载任务在进行中，请先取消或等待完成")
        _reset_download_state_locked()
        task = _new_task_from_request(request)
        _TASK = task
        _STATUS = "downloading"
        if kind == "list":
            _apply_dataset_locked(task, {
                "title": str(request.get("title") or "下载列表"),
                "tracks": list_tracks,
            })
        elif cache and cache.get("complete"):
            _apply_dataset_locked(task, cache["dataset"])
        else:
            task["title"] = str(request.get("title") or "")
            if cache:
                task["total"] = _as_int((cache.get("dataset") or {}).get("track_count"))
            else:
                task["total"] = _as_int(request.get("total"))
        title = str(task.get("title") or "")
        total = _as_int(task.get("total"))
        _persist_task(force=True)
        _CANCEL_EVENT.clear()
        _PAUSE_EVENT.clear()
        _DISPATCHER_ALIVE = True
        _DISPATCHER = threading.Thread(target=_task_entry, args=(task,), daemon=True)
        _DISPATCHER.start()
    _LOGGER.info("创建下载任务：%s kind=%s id=%s total=%s", task["task_id"], kind, resource_id, total)
    return {"ok": True, "task_id": task["task_id"], "title": title, "total": total}


@_export
def resume_download():
    """恢复（或继续）当前/持久化的下载任务。"""
    global _DISPATCHER, _DISPATCHER_ALIVE, _STATUS
    _require_inited()
    _require_pyncm()
    if _TASK is None:
        _load_pending_state()
    with _LOCK:
        if _TASK is None:
            _LOGGER.info("没有可恢复的下载任务")
            return {"ok": True}
        if _STATUS in ("completed", "cancelled"):
            return {"ok": True}
        if _DISPATCHER_ALIVE:
            _PAUSE_EVENT.clear()
            _STATUS = "downloading"
            _persist_task(force=True)
            _LOGGER.info("继续下载任务：%s", _TASK.get("title"))
            return {"ok": True}
        for item in _ITEMS:
            if item["state"] in ("failed", "fetching", "downloading", "tagging"):
                item["state"] = "pending"
                item["error"] = ""
                item["speed"] = 0
        _CANCEL_EVENT.clear()
        _PAUSE_EVENT.clear()
        _STATUS = "downloading"
        task = _TASK
        _DISPATCHER_ALIVE = True
        _DISPATCHER = threading.Thread(target=_task_entry, args=(task,), daemon=True)
        _persist_task(force=True)
        _DISPATCHER.start()
    _LOGGER.info("恢复下载任务：%s", task.get("title"))
    return {"ok": True}


@_export
def pause_download():
    """暂停当前下载任务，保留 .part 与状态。"""
    global _STATUS
    _require_inited()
    with _LOCK:
        if _TASK is None:
            _LOGGER.info("当前没有下载任务，无需暂停")
            return {"ok": True}
        if _STATUS == "paused":
            return {"ok": True}
        if _STATUS != "downloading":
            _LOGGER.info("当前任务状态为 %s，无需暂停", _STATUS)
            return {"ok": True}
        _PAUSE_EVENT.set()
        _STATUS = "paused"
        for item in _ITEMS:
            if item["state"] in ("fetching", "downloading", "tagging"):
                item["state"] = "pending"
                item["speed"] = 0
        _SPEED_SAMPLES.clear()
        task = _TASK
        _persist_task(force=True)
    _LOGGER.info("已暂停下载任务：%s", task.get("title"))
    return {"ok": True}


@_export
def cancel_download():
    """取消当前下载任务并清理暂存内容。"""
    global _STATUS, _DISPATCHER_ALIVE
    _require_inited()
    if _TASK is None:
        _load_pending_state()
    with _LOCK:
        if _TASK is None:
            _LOGGER.info("当前没有下载任务，无需取消")
            return {"ok": True}
        if _STATUS in ("completed", "cancelled"):
            return {"ok": True}
        _CANCEL_EVENT.set()
        _PAUSE_EVENT.clear()
        _STATUS = "cancelled"
        task = _TASK
        alive = _DISPATCHER_ALIVE
    _LOGGER.info("正在取消下载任务：%s", task.get("title"))
    if alive:
        deadline = time.time() + 15.0
        while time.time() < deadline:
            with _LOCK:
                alive = _DISPATCHER_ALIVE
            if not alive:
                break
            time.sleep(0.05)
    if not alive:
        # 没有后台调度线程（例如从持久化状态恢复但尚未 resume）：直接清理
        with _LOCK:
            items = list(_ITEMS)
        _cleanup_task_files(task, items)
        _remove_state_file()
        with _LOCK:
            _STATUS = "cancelled"
            _QUEUE.clear()
            _QUEUED.clear()
            _SPEED_SAMPLES.clear()
            _PAUSE_EVENT.clear()
    return {"ok": True}


@_export
def get_state():
    """返回当前任务状态快照（不阻塞、不联网）。"""
    if not _INITED:
        return _idle_snapshot()
    return _snapshot()


@_export
def get_pending_task():
    """返回持久化的未完成任务；没有则返回 idle。"""
    if not _INITED:
        return _idle_pending_snapshot()
    with _LOCK:
        status = _STATUS
        has_task = _TASK is not None
    if has_task and status in ("downloading", "paused", "failed"):
        return _snapshot()
    if _STATE_PATH and os.path.isfile(_STATE_PATH):
        if _load_pending_state():
            return _snapshot()
    return _idle_pending_snapshot()


@_export
def mark_copied(item_id):
    """SAF 拷贝成功后调用：删除引擎暂存文件并标记 copied=true。"""
    _require_inited()
    song_id = _as_int(item_id)
    deleted = []
    error = None
    with _LOCK:
        if _TASK is None:
            _LOGGER.info("mark_copied：当前没有任务")
            return {"ok": True}
        staging_dir = str(_TASK.get("staging_dir") or "")
        in_place = bool(_TASK.get("in_place"))
        targets = []
        for item in _ITEMS:
            if _as_int(item.get("id")) != song_id:
                continue
            rel_path = str(item.get("rel_path") or "")
            if in_place or not rel_path or not staging_dir:
                item["copied"] = True
                return {"ok": True}
            final_path = _abs_path(staging_dir, rel_path)
            targets = [final_path, final_path + ".part", os.path.splitext(final_path)[0] + ".lrc"]
            for name in item.get("sidecars") or []:
                if not isinstance(name, str) or not name:
                    continue
                sidecar_path = _abs_path(staging_dir, name)
                if sidecar_path not in targets:
                    targets.append(sidecar_path)
            item["copied"] = True
            break
        else:
            _LOGGER.warning("mark_copied：未找到条目 id=%s", song_id)
            return {"ok": True}
    for path in targets:
        try:
            if os.path.isfile(path):
                os.remove(path)
                deleted.append(path)
        except OSError as exc:
            error = _short_error(exc)
    if error:
        raise EngineError("删除暂存文件失败：%s" % error)
    _LOGGER.info("已标记拷贝完成 id=%s，删除暂存文件 %d 个", song_id, len(deleted))
    return {"ok": True}


@_export
def mark_copy_failed(item_id, error):
    """SAF 拷贝失败时调用：记录错误，保留暂存文件供重试。"""
    _require_inited()
    song_id = _as_int(item_id)
    message = str(error or "拷贝失败")
    with _LOCK:
        found = False
        for item in _ITEMS:
            if _as_int(item.get("id")) == song_id:
                item["copied"] = False
                item["error"] = message
                found = True
                break
    if found:
        _LOGGER.warning("拷贝到目标目录失败 id=%s：%s", song_id, message)
    else:
        _LOGGER.warning("mark_copy_failed：未找到条目 id=%s", song_id)
    return {"ok": True}


@_export
def get_logs(since_seq):
    seq = _as_int(since_seq, 0)
    with _RING_LOCK:
        lines = [dict(line) for line in _RING_LINES if line["seq"] > seq]
        next_seq = _RING_LINES[-1]["seq"] if _RING_LINES else 0
    return {"ok": True, "lines": lines, "next": int(next_seq)}


@_export
def clear_logs():
    global _RING_EVICTED
    with _RING_LOCK:
        _RING_LINES.clear()
        _RING_EVICTED = 0
    _truncate_log_file()
    return {"ok": True}


@_export
def export_log_text():
    with _RING_LOCK:
        lines = list(_RING_LINES)
        evicted = _RING_EVICTED
    parts = []
    for line in lines:
        parts.append("%s [%s] %s" % (line.get("ts", ""), line.get("level", ""), line.get("msg", "")))
    text = "\n".join(parts)
    truncated = bool(evicted > 0)
    if len(text) > 500000:
        text = text[-500000:]
        truncated = True
    return {"ok": True, "text": text, "truncated": truncated}


@_export
def network_test():
    """网络连通性测试（API / CDN 延迟）。"""
    timeout = max(3, min(_as_int(_CFG.get("timeout"), 30), 10))
    result = {
        "ok": True,
        "api_ms": -1,
        "cdn_ms": -1,
        "ip": "",
        "api_ok": False,
        "cdn_ok": False,
        "detail": "",
    }
    details = []
    try:
        started = time.perf_counter()
        response = requests.get("https://music.163.com/", timeout=timeout)
        result["api_ms"] = int((time.perf_counter() - started) * 1000)
        result["api_ok"] = response.status_code < 500
        details.append("API HTTP %d" % response.status_code)
    except Exception as exc:  # noqa: BLE001
        details.append("API 失败：%s" % _short_error(exc))
    try:
        started = time.perf_counter()
        response = requests.get(_CDN_TEST_URL, timeout=timeout, stream=True)
        try:
            next(response.iter_content(1024), b"")
        finally:
            response.close()
        result["cdn_ms"] = int((time.perf_counter() - started) * 1000)
        result["cdn_ok"] = response.status_code < 400
        details.append("CDN HTTP %d" % response.status_code)
    except Exception as exc:  # noqa: BLE001
        details.append("CDN 失败：%s" % _short_error(exc))
    result["ip"] = _local_ip()
    result["detail"] = "；".join(details)
    return result


def _local_ip():
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.connect(("music.163.com", 443))
            return sock.getsockname()[0]
        finally:
            sock.close()
    except Exception:
        return ""


@_export
def get_versions():
    python_version = platform.python_version()
    requests_version = ""
    try:
        requests_version = requests.__version__
    except Exception:
        requests_version = ""
    return {
        "ok": True,
        "python": python_version,
        "pyncm": _PYNCM_VERSION,
        "requests": requests_version,
    }


# ---------------------------------------------------------------------------
# 搜索与试听接口（v1.1.0）：search_songs / get_play_url
# ---------------------------------------------------------------------------
@_export
def search_songs(keyword, limit="30", offset="0"):
    """搜索单曲（cloudsearch），返回封面/歌名/歌手/专辑/时长等。"""
    _require_inited()
    _require_pyncm()
    kw = str(keyword or "").strip()
    if not kw:
        raise EngineError("请输入搜索关键词")
    lim = max(1, min(_as_int(limit, 30), 50))
    off = max(0, _as_int(offset, 0))
    session = _ensure_session()
    response = _call_api(
        api_cloudsearch.GetSearchResult,
        kw,
        stype=api_cloudsearch.SONG,
        limit=lim,
        offset=off,
        session=session,
        what="搜索歌曲",
    )
    response = _ensure_dict(response, "搜索歌曲")
    code = _as_int(response.get("code"), 200)
    if code != 200:
        raise EngineError("搜索失败：接口返回 code=%s" % code)
    result = response.get("result") if isinstance(response.get("result"), dict) else {}
    raw_songs = result.get("songs")
    if not isinstance(raw_songs, list):
        raw_songs = []
    tracks = []
    for song in raw_songs:
        if not isinstance(song, dict):
            continue
        song_id = _as_int(song.get("id"))
        if song_id <= 0:
            continue
        ar = song.get("ar")
        if ar is None:
            ar = song.get("artists")
        names = []
        if isinstance(ar, list):
            for item in ar:
                if isinstance(item, dict):
                    name = str(item.get("name") or "").strip()
                else:
                    name = str(item or "").strip()
                if name:
                    names.append(name)
        al = song.get("al")
        if al is None:
            al = song.get("album")
        if isinstance(al, dict):
            album = str(al.get("name") or "").strip()
            cover = _https(str(al.get("picUrl") or ""))
        else:
            album = str(al or "").strip()
            cover = ""
        duration = song.get("dt")
        if duration is None:
            duration = song.get("duration")
        tracks.append({
            "id": song_id,
            "title": str(song.get("name") or song.get("title") or "未知歌曲").strip(),
            "artists": " / ".join(names) if names else "未知艺术家",
            "album": album,
            "duration_ms": _as_int(duration),
            "cover": cover,
            "fee": _as_int(song.get("fee"), 0),
        })
    total = _as_int(result.get("songCount"), 0)
    if total <= 0:
        total = off + len(tracks)
        has_more = len(tracks) >= lim
    else:
        has_more = (off + len(tracks)) < total
    _LOGGER.info(
        "搜索完成：keyword=%r offset=%d limit=%d total=%d returned=%d has_more=%s",
        kw,
        off,
        lim,
        total,
        len(tracks),
        has_more,
    )
    return {
        "ok": True,
        "keyword": kw,
        "limit": lim,
        "offset": off,
        "total": int(total),
        "has_more": bool(has_more),
        "tracks": tracks,
    }


def _fetch_preview_audio(song_id, session):
    """为试听获取音频地址：优先标准音质，逐级尝试 higher/exhigh。"""
    last_data = None
    last_error = None
    for level in ("standard", "higher", "exhigh"):
        try:
            response = _call_api(
                api_track.GetTrackAudioV1,
                [song_id],
                level=level,
                session=session,
                what="获取试听地址",
            )
            response = _ensure_dict(response, "获取试听地址")
        except EngineError as exc:
            last_error = exc
            continue
        data = response.get("data")
        if not isinstance(data, list) or not data:
            last_error = EngineError("获取试听地址失败（code=%s）" % response.get("code"))
            continue
        audio = data[0] if isinstance(data[0], dict) else {}
        if audio.get("url"):
            return audio, level
        last_data = audio
    fee = _as_int((last_data or {}).get("fee"), -1)
    if fee == 1:
        message = "该歌曲为 VIP 歌曲，登录 VIP 账号后可试听"
    elif fee == 4:
        message = "该歌曲所在专辑需购买后才能试听"
    elif fee == 8:
        message = "该歌曲需要购买或暂不支持试听"
    elif fee == 0:
        message = "该歌曲暂无版权，或需要登录后试听"
    elif last_error is not None:
        message = last_error.message
    else:
        message = "无法获取试听地址（fee=%s）" % fee
    raise EngineError(message)


@_export
def get_play_url(song_id):
    """获取单曲试听地址（供 App 内 MediaPlayer 播放）。"""
    _require_inited()
    _require_pyncm()
    sid = _as_int(song_id)
    if sid <= 0:
        raise EngineError("歌曲 ID 无效")
    session = _ensure_session()
    audio, level = _fetch_preview_audio(sid, session)
    url = str(audio.get("url") or "").strip()
    if not url:
        raise EngineError("未获取到可试听的音频地址")
    trial = audio.get("freeTrialInfo")
    trial_info = trial if isinstance(trial, dict) else None
    result = {
        "ok": True,
        "song_id": sid,
        "url": url,
        "level": level,
        "type": _audio_extension(audio, url),
        "size": _as_int(audio.get("size"), 0),
        "br": _as_int(audio.get("br"), 0),
        "trial": bool(trial_info),
        "trial_start_ms": _as_int(trial_info.get("start")) if trial_info else 0,
        "trial_end_ms": _as_int(trial_info.get("end")) if trial_info else 0,
    }
    _LOGGER.info(
        "试听地址：song_id=%d level=%s type=%s trial=%s",
        sid,
        level,
        result["type"],
        result["trial"],
    )
    return result


# ---------------------------------------------------------------------------
# 补充歌词接口（v1.0.0）：probe_audio / fetch_lyrics_by_id / match_lyrics
#
# 背景：早期构建在 SAF 目录复制前会删除下载生成的 .lrc；而音频文件本身带标签
# （tag=True 时 MP3 的 comment/COMM 帧写有 https://music.163.com/song?id=<id>）。
# 这组接口只读本地音频、只做网络查询，**不写任何文件**；写 <同名>.lrc 由 Kotlin 完成。
# 契约见 docs/BACKFILL_CONTRACT.md，内部辅助函数统一以 _backfill_ 前缀命名。
# ---------------------------------------------------------------------------
import unicodedata  # noqa: E402 - 仅在补充歌词接口中使用（放在本段以减少改动面）

_BACKFILL_ID_RE = re.compile(r"music\.163\.com/(?:song|track)\?id=(\d+)", re.I)
# 网易云对“无歌词/未收录”返回的占位文本，视为没有歌词
_BACKFILL_PLACEHOLDER_LYRICS = ("[00:00.00]暂无歌词",)
_BACKFILL_FORMAT_BY_EXT = {
    "mp3": "mp3",
    "flac": "flac",
    "m4a": "m4a",
    "mp4": "m4a",
    "aac": "aac",
    "ogg": "ogg",
    "oga": "ogg",
    "opus": "opus",
    "wav": "wav",
    "wave": "wav",
    "ape": "ape",
    "wv": "wv",
    "tta": "tta",
    "aiff": "aiff",
    "aif": "aiff",
}
_BACKFILL_FORMAT_BY_CLASS = {
    "MP3": "mp3",
    "FLAC": "flac",
    "MP4": "m4a",
    "OggVorbis": "ogg",
    "OggOpus": "opus",
    "WAVE": "wav",
    "AIFF": "aiff",
    "AAC": "aac",
    "MonkeysAudio": "ape",
    "WavPack": "wv",
    "TrueAudio": "tta",
}
_BACKFILL_ARTIST_SEP_RE = re.compile(r"\s*(?:/|／|、|,|，|;|；|&|＆)\s*")


def _backfill_tag_text(value):
    """把 mutagen 标签值（str / list / tuple）归一为展示字符串。"""
    if value is None:
        return ""
    if isinstance(value, (list, tuple)):
        parts = []
        for item in value:
            text = str(item).strip()
            if text:
                parts.append(text)
        return " / ".join(parts)
    return str(value).strip()


def _backfill_easy_tag(easy, key):
    tags = getattr(easy, "tags", None)
    if not tags:
        return ""
    try:
        return _backfill_tag_text(tags.get(key))
    except Exception:
        return ""


def _backfill_tag_values(audio):
    """摊平一个 mutagen 音频对象的所有原始标签文本，用于正则扫描歌曲 ID。"""
    values = []
    tags = getattr(audio, "tags", None)
    if not tags:
        return values
    try:
        items = list(tags.items())
    except Exception:
        return values
    for _key, value in items:
        text = getattr(value, "text", None)
        if text is not None:
            try:
                values.extend(str(item) for item in text)
            except Exception:
                continue
        elif isinstance(value, (list, tuple)):
            values.extend(str(item) for item in value)
        else:
            try:
                values.append(str(value))
            except Exception:
                continue
    return values


def _backfill_comment(easy, raw):
    """comment 标签：MP3 只有 ID3 COMM 帧，EasyID3 读不到，需要扫原始标签。"""
    parts = []

    def _add(text):
        text = str(text or "").strip()
        if text and text not in parts:
            parts.append(text)

    _add(_backfill_easy_tag(easy, "comment"))
    tags = getattr(raw, "tags", None)
    if tags:
        try:
            items = list(tags.items())
        except Exception:
            items = []
        for key, value in items:
            key_text = str(key)
            lower = key_text.lower()
            if not (
                key_text.upper().startswith("COMM")
                or lower in ("comment", "\xa9cmt", "----:com.apple.itunes:comment")
            ):
                continue
            text = getattr(value, "text", None)
            if text is not None:
                for item in text:
                    _add(item)
            elif isinstance(value, (list, tuple)):
                for item in value:
                    _add(item)
            else:
                _add(value)
    return " / ".join(parts)


def _backfill_audio_format(path, audio):
    extension = ""
    if "." in os.path.basename(path):
        extension = os.path.basename(path).rsplit(".", 1)[-1].lower()
    if extension in _BACKFILL_FORMAT_BY_EXT:
        return _BACKFILL_FORMAT_BY_EXT[extension]
    if audio is not None:
        by_class = _BACKFILL_FORMAT_BY_CLASS.get(type(audio).__name__)
        if by_class:
            return by_class
    return extension or "unknown"


def _backfill_duration_ms(audio):
    info = getattr(audio, "info", None)
    try:
        length = float(getattr(info, "length", 0) or 0)
    except (TypeError, ValueError):
        return 0
    if length <= 0:
        return 0
    return max(0, int(round(length * 1000)))


def _backfill_normalize(text):
    """标题/歌手/专辑规范化：NFKC 去全角差异 → casefold → 只保留字母与数字。"""
    text = unicodedata.normalize("NFKC", str(text or "")).casefold()
    return "".join(char for char in text if unicodedata.category(char)[0] in ("L", "N"))


def _backfill_artist_list(text):
    if isinstance(text, (list, tuple)):
        text = " / ".join(str(item) for item in text)
    parts = _BACKFILL_ARTIST_SEP_RE.split(str(text or ""))
    artists = []
    for part in parts:
        part = part.strip()
        if part:
            artists.append(part)
    return artists


def _backfill_min_score(value):
    try:
        score = float(value)
    except (TypeError, ValueError):
        return 0.8
    if score != score:  # NaN
        return 0.8
    return max(0.0, min(1.0, score))


def _backfill_parse_file_name(file_name):
    """从文件名解析 (title, artists)：去扩展名、去 `01. ` 编号前缀、按 “ - ” 拆分。"""
    base = os.path.basename(str(file_name or "").strip())
    if "." in base:
        base = base.rsplit(".", 1)[0]
    base = re.sub(r"^\s*\d{1,4}\s*[.．、)）]\s*", "", base).strip()
    if not base:
        return "", ""
    matches = list(re.finditer(r"\s+[-–—]\s+", base))
    if matches:
        splitter = matches[-1]
        title = base[: splitter.start()].strip()
        artists = base[splitter.end() :].strip()
    else:
        title = base.strip()
        artists = ""
    artists = artists.replace("／", "/").strip()
    return title, artists


def _backfill_candidate(song):
    """把 cloudsearch 返回的 SONG 结构转成候选 dict（不含 score）。"""
    ar = song.get("ar") if isinstance(song, dict) else None
    if ar is None and isinstance(song, dict):
        ar = song.get("artists")
    names = []
    if isinstance(ar, list):
        for item in ar:
            if isinstance(item, dict):
                name = str(item.get("name") or "").strip()
            else:
                name = str(item).strip()
            if name:
                names.append(name)
    al = song.get("al") if isinstance(song, dict) else None
    if al is None and isinstance(song, dict):
        al = song.get("album")
    if isinstance(al, dict):
        album = str(al.get("name") or "").strip()
    else:
        album = str(al or "").strip()
    title = ""
    duration = 0
    song_id = 0
    if isinstance(song, dict):
        title = str(song.get("name") or song.get("title") or "").strip()
        duration = _as_int(song.get("dt") if song.get("dt") is not None else song.get("duration"), 0)
        song_id = _as_int(song.get("id"), 0)
    return {
        "song_id": song_id,
        "title": title,
        "artists": " / ".join(names),
        "album": album,
        "duration_ms": duration,
        "score": 0.0,
    }


def _backfill_score(title, artists, album, duration_ms, candidate):
    """按契约评分：标题 0.55/0.35 + 歌手 0.25/0.15 + 时长 0.15/0.08/0.03 + 专辑 0.05。"""
    score = 0.0

    normalized_title = _backfill_normalize(title)
    normalized_candidate = _backfill_normalize(candidate.get("title"))
    if normalized_title and normalized_candidate:
        if normalized_title == normalized_candidate:
            score += 0.55
        elif normalized_title in normalized_candidate or normalized_candidate in normalized_title:
            score += 0.35

    input_artists = [_backfill_normalize(name) for name in _backfill_artist_list(artists)]
    candidate_artists = [
        _backfill_normalize(name) for name in _backfill_artist_list(candidate.get("artists"))
    ]
    artist_score = 0.0
    for input_artist in input_artists:
        if not input_artist:
            continue
        for candidate_artist in candidate_artists:
            if not candidate_artist:
                continue
            if input_artist == candidate_artist:
                artist_score = max(artist_score, 0.25)
            elif input_artist in candidate_artist or candidate_artist in input_artist:
                artist_score = max(artist_score, 0.15)
    score += artist_score

    candidate_duration = _as_int(candidate.get("duration_ms"), 0)
    if duration_ms > 0 and candidate_duration > 0:
        diff = abs(int(duration_ms) - candidate_duration)
        if diff <= 1500:
            score += 0.15
        elif diff <= 3000:
            score += 0.08
        elif diff <= 8000:
            score += 0.03

    normalized_album = _backfill_normalize(album)
    normalized_candidate_album = _backfill_normalize(candidate.get("album"))
    if normalized_album and normalized_candidate_album and normalized_album == normalized_candidate_album:
        score += 0.05

    return round(min(1.0, score), 4)


def _backfill_extract_lyric(response):
    lrc = response.get("lrc") if isinstance(response, dict) else None
    if not isinstance(lrc, dict):
        return ""
    lyric = lrc.get("lyric")
    if not isinstance(lyric, str):
        return ""
    lyric = lyric.strip()
    if lyric in _BACKFILL_PLACEHOLDER_LYRICS:
        return ""
    return lyric


def _backfill_lyric_via_api(song_id, session):
    """调用 GetTrackLyrics，返回 (lyric, not_found, error)。

    not_found：网易云明确表示歌曲不存在/歌词未收录（测试要求此时中文 ok=false）。
    error：接口 code 异常或网络错误的简短中文原因。
    """
    try:
        response = _call_api(
            api_track.GetTrackLyrics,
            int(song_id),
            session=session,
            what="获取歌词",
        )
        response = _ensure_dict(response, "获取歌词")
        code = _as_int(response.get("code"), 200)
        if code != 200:
            return "", False, "接口返回 code=%s" % code
        if _as_bool(response.get("uncollected")):
            return "", True, ""
        return _backfill_extract_lyric(response), False, ""
    except EngineError as exc:
        return "", False, exc.message
    except Exception as exc:  # noqa: BLE001 - 绝不向 Java 抛异常
        return "", False, _short_error(exc)


@_export
def probe_audio(path):
    """只读探测本地音频：标签、时长、以及从标签恢复的网易云歌曲 ID。不写任何文件。"""
    try:
        raw_path = str(path or "").strip()
        if not raw_path:
            raise EngineError("无法读取音频标签：音频路径为空")
        file_path = os.path.abspath(raw_path)
        if not os.path.isfile(file_path):
            raise EngineError("无法读取音频标签：文件不存在")
        try:
            import mutagen
        except Exception as exc:
            raise EngineError("无法读取音频标签：mutagen 未安装", _short_error(exc))

        easy = None
        raw = None
        try:
            easy = mutagen.File(file_path, easy=True)
        except Exception as exc:  # noqa: BLE001 - 继续尝试原始标签
            _LOGGER.warning("probe_audio 读 easy 标签失败：%s", _short_error(exc))
        try:
            raw = mutagen.File(file_path)
        except Exception as exc:  # noqa: BLE001 - 继续尝试 easy 标签
            _LOGGER.warning("probe_audio 读原始标签失败：%s", _short_error(exc))
        if easy is None and raw is None:
            raise EngineError("无法读取音频标签：无法识别的音频格式")

        audio = raw if raw is not None else easy
        tags = {
            "title": _backfill_easy_tag(easy, "title"),
            "artists": _backfill_easy_tag(easy, "artist"),
            "album": _backfill_easy_tag(easy, "album"),
            "tracknumber": _backfill_easy_tag(easy, "tracknumber"),
            "date": _backfill_easy_tag(easy, "date"),
            "comment": _backfill_comment(easy, raw),
        }
        duration_ms = _backfill_duration_ms(audio)
        song_id = 0
        for value in _backfill_tag_values(easy) + _backfill_tag_values(raw):
            matched = _BACKFILL_ID_RE.search(value)
            if not matched:
                continue
            song_id = _as_int(matched.group(1), 0)
            if song_id > 0:
                break
        filename = os.path.basename(file_path)
        result = {
            "ok": True,
            "format": _backfill_audio_format(file_path, audio),
            "duration_ms": duration_ms,
            "tags": tags,
            "song_id": song_id,
            "id_source": "tag" if song_id > 0 else "",
            "filename": filename,
        }
        _LOGGER.info(
            "probe_audio：file=%s format=%s duration_ms=%d song_id=%s id_source=%s title=%r artists=%r",
            filename,
            result["format"],
            duration_ms,
            song_id,
            result["id_source"],
            tags["title"],
            tags["artists"],
        )
        return result
    except EngineError:
        raise
    except Exception as exc:  # noqa: BLE001 - 统一转中文错误
        raise EngineError(
            "无法读取音频标签：%s" % _short_error(exc), traceback.format_exc()[-1500:]
        )


@_export
def fetch_lyrics_by_id(song_id):
    """按歌曲 ID 取歌词原文（LRC 文本），不写文件、不改任务状态。"""
    try:
        _require_inited()
        _require_pyncm()
        sid = _as_int(song_id, 0)
        if sid <= 0:
            raise EngineError("歌曲 ID 无效")
        session = _ensure_session()
        lyric, not_found, error = _backfill_lyric_via_api(sid, session)
        if error:
            raise EngineError("获取歌词失败：%s" % error)
        if not_found:
            raise EngineError("获取歌词失败：歌曲不存在或无歌词")
        _LOGGER.info(
            "fetch_lyrics_by_id：song_id=%d has_lyric=%s length=%d", sid, bool(lyric), len(lyric)
        )
        return {
            "ok": True,
            "song_id": sid,
            "has_lyric": bool(lyric),
            "lyric": lyric,
        }
    except EngineError:
        raise
    except Exception as exc:  # noqa: BLE001 - 统一转中文错误
        raise EngineError(
            "获取歌词失败：%s" % _short_error(exc), traceback.format_exc()[-1500:]
        )


@_export
def match_lyrics(request_json):
    """用标签/文件名反推歌曲：搜索 + 评分，命中且歌词可用时返回歌词。"""
    data = _loads_maybe(request_json, "匹配请求")
    if not isinstance(data, dict):
        raise EngineError("匹配请求格式错误")

    title = _backfill_tag_text(data.get("title"))
    artists = _backfill_tag_text(data.get("artists"))
    album = _backfill_tag_text(data.get("album"))
    duration_ms = _as_int(data.get("duration_ms"), 0)
    file_name = _backfill_tag_text(data.get("file_name"))
    min_score = _backfill_min_score(data.get("min_score"))

    if not title or not artists:
        parsed_title, parsed_artists = _backfill_parse_file_name(file_name)
        if not title:
            title = parsed_title
        if not artists:
            artists = parsed_artists
    if not title and not artists:
        raise EngineError("无法确定搜索关键词：标题和歌手均为空")

    keyword = ("%s %s" % (title, artists)).strip()
    _LOGGER.info(
        "match_lyrics：title=%r artists=%r album=%r duration_ms=%d min_score=%.2f file_name=%r",
        title,
        artists,
        album,
        duration_ms,
        min_score,
        file_name,
    )

    try:
        _require_inited()
        _require_pyncm()
        from pyncm.apis import cloudsearch as api_cloudsearch

        session = _ensure_session()
        response = _call_api(
            api_cloudsearch.GetSearchResult,
            keyword,
            stype=api_cloudsearch.SONG,
            limit=10,
            session=session,
            what="搜索",
        )
        response = _ensure_dict(response, "搜索")
        code = _as_int(response.get("code"), 200)
        if code != 200:
            raise EngineError("搜索失败：接口返回 code=%s" % code)
        result = response.get("result") if isinstance(response.get("result"), dict) else {}
        raw_songs = result.get("songs")
        if not isinstance(raw_songs, list):
            raw_songs = []

        candidates = []
        for song in raw_songs:
            if not isinstance(song, dict):
                continue
            candidate = _backfill_candidate(song)
            if candidate["song_id"] <= 0:
                continue
            candidate["score"] = _backfill_score(
                title, artists, album, duration_ms, candidate
            )
            candidates.append(candidate)
        candidates.sort(key=lambda item: item["score"], reverse=True)
        top_candidates = candidates[:5]

        best = candidates[0] if candidates else None
        match = None
        lyric = ""
        if best is None:
            _LOGGER.info("match_lyrics：无搜索结果 query=%r", keyword)
        else:
            best_id = best["song_id"]
            best_score = best["score"]
            if best_score + 1e-9 < min_score:
                _LOGGER.info(
                    "match_lyrics：最佳候选未达阈值（best_id=%s score=%.4f min_score=%.2f）",
                    best_id,
                    best_score,
                    min_score,
                )
            else:
                # 只有最佳候选过阈值才取歌词，避免无谓请求
                lyric, not_found, error = _backfill_lyric_via_api(best_id, session)
                if error:
                    _LOGGER.warning("match_lyrics：最佳候选取歌词失败：%s", error)
                    lyric = ""
                elif not_found:
                    _LOGGER.info("match_lyrics：最佳候选歌曲不存在/无歌词 best_id=%s", best_id)
                    lyric = ""
                if lyric:
                    match = {
                        "song_id": best_id,
                        "title": best["title"],
                        "artists": best["artists"],
                        "album": best["album"],
                        "duration_ms": best["duration_ms"],
                        "score": best_score,
                    }
                    _LOGGER.info(
                        "match_lyrics：命中 best_id=%s score=%.4f lyric_length=%d",
                        best_id,
                        best_score,
                        len(lyric),
                    )
                else:
                    _LOGGER.info(
                        "match_lyrics：最佳候选无可用歌词 best_id=%s score=%.4f",
                        best_id,
                        best_score,
                    )
        return {
            "ok": True,
            "query": {"title": title, "artists": artists},
            "match": match,
            "has_lyric": bool(lyric),
            "lyric": lyric,
            "candidates": top_candidates,
            "attempts": 1,
        }
    except EngineError as exc:
        raise EngineError("搜索失败：%s" % exc.message, exc.detail or "")
    except Exception as exc:  # noqa: BLE001 - 统一转中文错误
        raise EngineError(
            "搜索失败：%s" % _short_error(exc), traceback.format_exc()[-1500:]
        )
