# 补充缺失歌词 — Python 引擎接口契约（v1.0.0）

背景：早期构建在 SAF 目录下会把歌词 `.lrc` 在复制前删除；音频文件本身已带标签（默认 `tag=True`），
MP3 的 comment/COMM 中写有 `https://music.163.com/song?id=<id>`。本功能遍历已下载目录，
用"标签里的歌曲 ID"或"标签/文件名 + 搜索"反推歌词并写回音频同目录的 `<同名>.lrc`。

所有函数只用 pyncm 现有 API + mutagen，**不写文件**（写文件由 Kotlin 完成），返回 JSON str，绝不抛异常。

## 1. `probe_audio(path)`

入参：Kotlin 从 SAF/目录复制到应用 cache 的**本地音频文件路径**。

返回：

```json
{"ok": true,
 "format": "mp3",
 "duration_ms": 287946,
 "tags": {"title": "寂寞星球的玫瑰", "artists": "G.E.M.邓紫棋", "album": "My Secret",
          "tracknumber": "5", "date": "2010", "comment": "https://music.163.com/song?id=26117674"},
 "song_id": 26117674,
 "id_source": "tag",
 "filename": "寂寞星球的玫瑰 - G.E.M.邓紫棋.mp3"}
```

- 用 mutagen 读 easy 标签；artists 为 list 时用 `" / "` 连接。
- `song_id`：从 **全部标签值**（尤其 comment / MP3 `COMM` 帧）中用正则
  `music\.163\.com/(?:song|track)\?id=(\d+)` 恢复；找不到为 `0`，`id_source=""`。
- `duration_ms` 读不到给 `0`。
- 失败：`{"ok": false, "error": "无法读取音频标签：…"}`。

## 2. `fetch_lyrics_by_id(song_id)`

```json
{"ok": true, "song_id": 26117674, "has_lyric": true, "lyric": "[00:00.00]…"}
```

- `track.GetTrackLyrics(int(song_id), session=_ensure_session())`，取 `lrc.lyric`；
  空歌词返回 `has_lyric:false, lyric:""`；接口失败返回 `{"ok":false,"error":"获取歌词失败：…"}`。
- 不写文件、不改任务状态。

## 3. `match_lyrics(request_json)`

入参：

```json
{"title": "寂寞星球的玫瑰", "artists": "G.E.M.邓紫棋", "album": "My Secret",
 "duration_ms": 287946, "file_name": "寂寞星球的玫瑰 - G.E.M.邓紫棋.mp3", "min_score": 0.8}
```

行为：

1. 若 title/artists 为空，则从 `file_name` 解析（去掉扩展名、`01. ` 这类编号前缀，按 `" - "` 拆分
   title / artists；默认模板 `{title} - {artists}` 与 `{no}. {title} - {artists}` 要能解析）。
2. `cloudsearch.GetSearchResult(query, stype=SONG, limit=10, session=_ensure_session())`，
   query = `"<title> <artists>"`。
3. 对候选打分（0–1），规则：
   - 标题规范化（小写、去空格/标点、去全角差异）后全等 +0.55；包含 +0.35；否则本项 0；
   - 歌手：任一候选歌手与入参任一歌手规范化后相等 +0.25；包含 +0.15；
   - 时长：|差|≤1500ms +0.15；≤3000ms +0.08；≤8000ms +0.03；
   - 专辑：规范化后相等 +0.05；同为空不加分。
   - 最终 `score = min(1.0, 各项和)`（分数只用于排序/门槛，不需要严格加总到 1）。
4. 最佳候选 `score >= min_score` 且歌词可用 → 返回 `match + lyric`；否则 `match:null`，
   返回 top5 candidates 供 UI 展示"未匹配"。

返回：

```json
{"ok": true,
 "query": {"title": "寂寞星球的玫瑰", "artists": "G.E.M.邓紫棋"},
 "match": {"song_id": 26117674, "title": "寂寞星球的玫瑰", "artists": "G.E.M.邓紫棋",
           "album": "My Secret", "duration_ms": 287946, "score": 0.98},
 "has_lyric": true, "lyric": "[00:…]",
 "candidates": [{"song_id": 26117674, "title": "…", "artists": "…", "album": "…",
                 "duration_ms": 287946, "score": 0.98}],
 "attempts": 1}
```

- 无搜索结果：`{"ok": true, "match": null, "has_lyric": false, "lyric": "", "candidates": [], …}`。
- 网络/接口错误：`{"ok": false, "error": "搜索失败：…"}`。
- 日志记录：解析出的 query、候选数、best id/score、是否取到歌词。

## 4. 测试（新增 `scripts/test_backfill.py`，用 venv python 运行）

- 用真实网络 + 现有引擎下载一首免费歌（29732235）得到带标签的 mp3（可删掉生成的 .lrc 模拟用户现场）；
- `probe_audio` 恢复 `song_id == 29732235`、title/artists/duration 正确；
- `fetch_lyrics_by_id` 返回非空歌词；
- 去除 comment/COMM 标签（只留 title/artist/album）→ `match_lyrics` 仍能命中同一 id 且 score ≥ min_score；
- 仅文件名（title/artists 为空）→ 从 `"01. Supernova - Laszlo.mp3"` 解析并命中；
- 乱造 title/artist → `match:null` + candidates，不抛异常；
- 不存在的音频路径 / 非法 JSON / 不存在的歌 ID → 中文 `ok=false`；
- 打印 PASS/FAIL 汇总，`NCMD_SKIP_NETWORK=1` 时跳过网络用例；
- 临时目录 `.tmp/backfill_tests`。
