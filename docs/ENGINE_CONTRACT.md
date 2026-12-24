# ncm_engine.py — Python/Android 桥接契约

`android-app/app/src/main/python/ncm_engine.py` 是 Android(Kotlin) 与 pyncm(Python) 之间**唯一**的桥接模块。

## 硬性约定

1. 模块运行在 Chaquopy 内嵌 CPython **3.14**（Android arm64）。所有代码必须兼容 Python 3.10–3.14。
2. 所有导出函数**只接受/返回 `str`（JSON）**，绝不向 Java 抛异常：任何异常都必须被捕获并返回
   `{"ok": false, "error": "面向用户的中文错误信息", "detail": "<traceback 摘要>"}`。
3. 除 `init(home_dir, cache_dir)` 提供的两个目录外，**不得写入任何其他路径**。
   - `home_dir`：应用私有持久目录（engine 状态、日志）。
   - `cache_dir`：可清理缓存（封面缓存、临时文件）。
   - `staging_dir`：由 Kotlin 在 `start_download` 请求中传入，engine 在其下写入下载文件。
4. 线程安全：Kotlin 用一个单线程执行器调用本模块，但 `start_download` 会自己起后台线程；
   所有共享状态用 `threading.Lock` 保护。`get_state()` 必须无阻塞地返回快照。
5. 日志：`logging` + `RotatingFileHandler(join(home_dir,"logs","engine.log"), maxBytes=2*1024*1024, backupCount=2)`，
   外加内存环形缓冲（最近 2000 行，带自增 seq）。日志必须包含关键节点（登录、解析、每首歌开始/完成/失败、续传偏移、异常堆栈）。
6. 依赖：仅标准库 + `requests`（pyncm 已依赖）+ `mutagen`（可选，禁止因 mutagen 缺失导致导入失败）。
   `tqdm`/`coloredlogs` 不需要使用。
7. 使用 vendored 的 `pyncm` 包（`app/src/main/python/pyncm/`，由脚本从工作区 `pyncm/` 同步）。

## 函数一览

全部函数签名（`*args` 均为 str；`since_seq` 为 int）：

| 函数 | 返回 |
|---|---|
| `init(home_dir, cache_dir)` | `{"ok":true,"version":"1.8.1","python":"3.14.x","log_file":"..."}` |
| `configure(config_json)` | `{"ok":true}` |
| `login(cookie_header)` | Account |
| `account_status()` | Account |
| `logout()` | `{"ok":true}` |
| `resolve_link(text, full="0")` | Resolve（`full` 为真时返回完整曲目而不是 300 首预览） |
| `search_songs(keyword, limit="30", offset="0")` | Search（搜索结果） |
| `get_play_url(song_id)` | PlayUrl（单曲试听地址） |
| `start_download(request_json)` | `{"ok":true,"task_id":"...","title":"...","total":N}` |
| `resume_download()` | `{"ok":true}` |
| `pause_download()` | `{"ok":true}` |
| `cancel_download()` | `{"ok":true}` |
| `get_state()` | State |
| `get_pending_task()` | State（无持久任务时 `{"ok":true,"status":"idle","task":null,"items":[]}`） |
| `mark_copied(item_id)` | `{"ok":true}`（删除暂存的音频/`.part`/`.lrc` 等 sidecar 文件） |
| `mark_copy_failed(item_id, error)` | `{"ok":true}` |
| `get_logs(since_seq)` | `{"ok":true,"lines":[{"seq":1,"ts":"10:00:00","level":"INFO","msg":"..."}],"next":N}` |
| `clear_logs()` | `{"ok":true}` |
| `export_log_text()` | `{"ok":true,"text":"...","truncated":false}` |
| `network_test()` | `{"ok":true,"api_ms":123,"cdn_ms":45,"ip":"...","api_ok":true,"cdn_ok":true,"detail":"..."}` |
| `get_versions()` | `{"ok":true,"python":"...","pyncm":"...","requests":"..."}` |
| `probe_audio(path)` | `{"ok":true,"format":"mp3","duration_ms":N,"tags":{...},"song_id":N,"id_source":"tag","filename":"..."}`（本地音频标签探测，用于补充歌词） |
| `fetch_lyrics_by_id(song_id)` | `{"ok":true,"song_id":N,"has_lyric":true,"lyric":"[00:...]"}` |
| `match_lyrics(request_json)` | `{"ok":true,"query":{...},"match":{...,"score":0.98}|null,"has_lyric":bool,"lyric":"...","candidates":[...],"attempts":1}` |

> 补充歌词接口的详细契约见 [BACKFILL_CONTRACT.md](BACKFILL_CONTRACT.md)。

## 数据结构

### Account
```json
{"ok":true,"logged_in":true,"anonymous":false,"uid":123456,"nickname":"昵称",
 "avatar_url":"https://...","vip_type":11,"vip_label":"黑胶VIP","level":8,"last_ip":"1.2.3.4"}
```
- 未登录时 engine 维护**匿名会话**：`{"ok":true,"logged_in":false,"anonymous":true,...}`。
  匿名会话允许解析链接、下载免费歌曲；登录（仅 Cookie）后升级会话。
- `vip_label` 映射：`0`→`"无VIP"`，`11`→`"黑胶VIP"`，`10`→`"音乐包"`，其它非 0 → `"VIP(type=N)"`。
- `login(cookie_header)` 接受：
  - `"MUSIC_U=xxxx"`、`"MUSIC_U=xxxx; __csrf=yyyy"`、甚至只传 `xxxx`（裸 token）。
  - 必须把 cookie 显式设置到域名 `.music.163.com`（`session.cookies.set(name, value, domain=".music.163.com", path="/")`），
    再 `GetCurrentLoginStatus` 校验；失败返回 `{"ok":false,"error":"Cookie 无效或已过期，请重新登录"}`。

### Resolve
```json
{"ok":true,"kind":"playlist|song|album|artist|user","id":"24381616",
 "title":"歌单名称","subtitle":"by 创建者名","cover":"https://...",
 "track_count":1274,
 "tracks":[{"id":123,"no":1,"title":"歌名","artists":"A / B","album":"专辑","duration_ms":180000,"cover":"https://..."}],
 "preview_truncated":false}
```
- `text` 可以是分享文本（内含 URL）、URL、纯 ID；解析规则复用 `pyncm.__main__.parse_sharelink` 的思路
  （注意 `pyncm.__main__` 会解析 argparse，**不要 import 它**，在本文件内实现 URL 抽取）。
- 默认 `tracks` 最多返回 300 条（`preview_truncated=true`）；`full="1"` 时返回完整曲目
  （`preview_truncated=false`），供 Kotlin 将整个歌单/专辑等加入统一下载列表。
- 网络失败给中文错误，例如 `{"ok":false,"error":"网络请求失败，请检查网络连接"}`。

### Search（`search_songs(keyword, limit, offset)`）
```json
{"ok":true,"keyword":"起风了","limit":30,"offset":0,"total":300,"has_more":true,
 "tracks":[{"id":1330348068,"title":"起风了","artists":"冯沁苑(买辣椒也用券)","album":"起风了",
            "duration_ms":325000,"cover":"https://...","fee":8}]}
```
- 使用 `pyncm.apis.cloudsearch.GetSearchResult`（`stype=SONG`）；`limit` 限制在 1–50，`offset >= 0`。
- `fee` 用于 UI 展示 VIP/付费专辑标记；空关键词返回中文错误。

### PlayUrl（`get_play_url(song_id)`）
```json
{"ok":true,"song_id":1330348068,"url":"https://...","level":"standard","type":"mp3",
 "size":5230385,"br":128000,"trial":false,"trial_start_ms":0,"trial_end_ms":0}
```
- 供 App 内试听（Android MediaPlayer）；按 `standard → higher → exhigh` 逐级尝试，返回实际可用音质。
- 若接口返回 `freeTrialInfo`，`trial=true` 并给出起止毫秒；失败返回中文错误
  （VIP 权限、版权不可用等），不抛异常。

### StartDownload 的列表模式（`kind="list"`）
```json
{"kind":"list","id":"1712345000","title":"下载列表",
 "staging_dir":"/data/user/0/.../files/downloads/1712345",
 "in_place":false,"subfolder":"",
 "tracks":[{"id":123,"no":1,"title":"歌名","artists":"A / B","album":"专辑",
            "duration_ms":180000,"cover":"https://...","fee":0}]}
```
- Kotlin 的统一下载列表（搜索勾选 + URL 解析加入）通过此模式创建任务；`tracks` 中有效条目按顺序去重，
  `no` 缺省时按顺序补 1..N。任务持久化/续传/取消等行为与其它 kind 相同。
- `tracks` 为空或没有有效歌曲 ID 时返回中文错误；其余 `start_download` 校验与普通模式一致。

### StartDownload 请求
```json
{"kind":"playlist","id":"24381616","title":"歌单名称",
 "staging_dir":"/data/user/0/.../files/downloads/1712345",
 "in_place":false,"subfolder":"歌单名称"}
```
- `in_place=true`：文件直接落在最终目录（应用私有目录模式），engine 完成后把 item 标记
  `copied=true`，Kotlin 不做 SAF 拷贝。
- `in_place=false`：engine 写入 staging_dir，item 完成后 `copied=false`，Kotlin 通过 SAF 拷贝，
  再调用 `mark_copied(item_id)`，engine 删除已拷贝的暂存文件。
- `subfolder`：相对子目录（可为空字符串）。
- `kind` 额外支持 `"list"`（见上文“列表模式”），由 `tracks` 直接提供曲目，无需重新解析链接。
- 同一时间只允许一个任务；已有任务的 `start_download` 返回
  `{"ok":false,"error":"已有下载任务在进行中，请先取消或等待完成"}`。
- 持久化任务到 `home_dir/state.json`；进程被杀后 `get_pending_task()` 可恢复；`resume_download()`
  用已存在的 `.part`/已完成文件继续，不重复下载。

### State
```json
{"ok":true,"status":"idle|downloading|paused|completed|failed|cancelled",
 "task":{"task_id":"...","title":"歌单名称","kind":"playlist","id":"...",
         "quality":"exhigh","total":10,"staging_dir":"...","in_place":false,"subfolder":"歌单名称"},
 "counts":{"total":10,"done":3,"failed":1,"skipped":0,"downloading":1,"pending":5},
 "bytes":{"done":12345678,"total":45678901,"speed":524288,"eta_seconds":63},
 "items":[{"id":1,"no":1,"title":"歌名","artists":"A / B","state":"pending|fetching|downloading|tagging|done|failed|skipped",
           "progress":42,"bytes_done":1000,"bytes_total":5000,"speed":0,
           "rel_path":"歌单名称/01. 歌名 - A／B.mp3","error":"","copied":false,"size":5000,
           "sidecars":["歌单名称/01. 歌名 - A／B.lrc"]}]}
```
- `progress`：-1 表示未知，否则 0–100（按字节）。
- `sidecars`：需要与音频一起复制到 SAF 目标目录的附属文件相对路径（相对 `staging_dir`），
  当前为下载的 `.lrc` 歌词；`in_place=true` 时附属文件已直接写入最终目录，Kotlin 无需复制。
  Kotlin 必须在**全部** sidecar 复制成功后才调用 `mark_copied(item_id)`，否则引擎删除暂存文件会导致歌词丢失。
- `status`：所有 item 为 done/skipped 且无失败 → `completed`；有失败 → `failed`。
- `bytes.speed` 由 engine 用滑动窗口计算（最近 ~2 秒），单位 B/s；`eta_seconds` 未知时 -1。
- 无任务时 `{"ok":true,"status":"idle","task":null,"counts":{...0},"items":[]}`。

### 配置 config_json（Kotlin 每次启动/更改设置都会下发）
```json
{"quality":"exhigh","concurrency":3,"template":"{no}. {title} - {artists}",
 "lyrics":true,"tag":true,"save_cover":false,"retries":2,
 "force_http":false,"real_ip":"","device_id":"","log_level":"INFO",
 "auto_resume":true,"skip_existing":true,"timeout":30}
```
- `quality`：`standard|higher|exhigh|lossless|hires|jymaster`。
  取 URL 用 `track.GetTrackAudioV1(ids, level=..., session=...)`，当 `url` 为空时按
  `hires→lossless→exhigh→higher→standard`、`jymaster→hires→...` 依次降级，并记录日志。
- 文件扩展名以 API 返回的 `type` 字段（`mp3/flac/m4a`）为准，缺失时按 URL 后缀，最后回退 `mp3`。
- 命名模板占位符：`{no}` `{title}` `{artists}` `{album}` `{year}` `{id}`；非法字符替换为全角字符或空格，
  去除控制字符、结尾的点和空格，文件名主体限长 120 字符。
- 歌词：`lyrics=true` 时下载 `.lrc`（`GetTrackLyrics` 原文，若失败重试）。
- 标签：`tag=true` 且 mutagen 可用时，写 title/artist/album/albumartist/tracknumber/date/comment，
  并按 `save_cover` 决定是否嵌入封面；任何标签异常只警告，不影响下载成功。
- `skip_existing=true`：目标文件（staging 或最终位置）已存在且大小>0 → `skipped`（不算失败）。
- 断点续传：始终先写 `<final>.part`；存在 `.part` 时用 HTTP Range 从 `os.path.getsize(part)` 续传，
  服务器返回 206 则 append；返回 200/416 则从头重下。完成后 `os.replace(part, final)`。
- 取消/暂停：取消删除该任务的 staging 内容并清空状态；暂停保留 `.part` 与状态，可 `resume_download()`。

## 测试要求

`scripts/test_engine.py`（由 engine 开发者编写，用 `python3` 在仓库根目录运行）必须覆盖：

1. `init/configure/get_versions` 基本契约、日志文件生成。
2. `resolve_link`：真实网络，歌单、单曲、专辑、歌手各一个；分享文本（带中文前缀）与纯 ID 各测一次。
3. Cookie 校验失败路径：`login("MUSIC_U=invalid")` 返回 `ok=false`。
4. 匿名会话下载一首免费歌曲（如 `https://music.163.com/song?id=29732235`，标准音质可匿名取 URL）：
   - start_download → 轮询 get_state 直到 completed；
   - 校验文件存在、大小>0、`mutagen` 可读、标签写入、`.lrc` 存在；
   - 校验 state JSON 字段与 counts 一致。
5. **断点续传**：先用真实 CDN 下载完整文件，取前 N 字节写入 `<final>.part`，再 start_download，
   校验最终文件大小与完整文件一致、内容 sha256 相同，且日志出现续传偏移。
6. 暂停/恢复：大文件（>3MB）下载中 pause，检查状态 paused 且 .part 保留；resume 后完成。
7. 取消：cancel 后状态 cancelled，staging 被清理。
8. 错误路径：非法链接、未知类型、空 staging_dir 等返回中文错误而非抛异常。
9. 进程级恢复模拟：新建 Engine 实例（重新 importlib.reload 或子进程）后 `get_pending_task()` 能返回未完成任务。

测试需输出 `PASS/FAIL` 汇总并以退出码反映结果；网络用例允许 skip 环境变量 `NCMD_SKIP_NETWORK=1`。
测试临时目录用仓库内 `.tmp/engine_tests`。
