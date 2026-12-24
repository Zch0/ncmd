# ncm_engine.py 实现说明与测试记录

本文档对应交付物 `android-app/app/src/main/python/ncm_engine.py`（唯一桥接模块）与
`scripts/test_engine.py`（自动化测试）。契约以 `docs/ENGINE_CONTRACT.md` 为准，本文件只记录
实现方式、测试结果、以及契约未明确/与 pyncm 实际行为相关的取舍。

- 运行环境：CPython 3.14.4（Linux x64），pyncm 1.8.1（editable → `pyncm/`），
  requests 2.34.2，mutagen 1.48.1。engine 只使用标准库 + requests + 可选 mutagen。
- Android/Chaquopy 侧尚未在真机/模拟器上运行（本环境无 Android 运行时），
  但代码只使用纯 Python 与上述依赖，未使用平台相关 API。
- 未修改 `pyncm/`、Kotlin、Gradle 或资源文件。`app/src/main/python/pyncm/` 由
  `scripts/sync-pyncm.sh` 生成（vendored 副本），`ncm_engine.py` 与之同级。

---

## 1. 导出函数（21 个，全部只收发 JSON `str`）

| 函数 | 说明 |
|---|---|
| `init(home_dir, cache_dir)` | 初始化目录、日志、恢复未完成任务；返回 version/python/log_file |
| `configure(config_json)` | 合并并校验配置（音质/并发/模板/歌词/标签/重试/IP/设备 ID/日志级别/超时等） |
| `login(cookie_header)` | Cookie 登录；支持 `MUSIC_U=...; __csrf=...`、单 `MUSIC_U`、裸 token；显式写入 `.music.163.com` 域并用 `GetCurrentLoginStatus` 校验 |
| `account_status()` | 返回 Account；未登录时 `logged_in=false, anonymous=true`，不触发网络 |
| `logout()` | 调用 `LoginLogout`（失败忽略）并清除本地会话 |
| `resolve_link(text, full="0")` | 分享文本/URL/纯 ID → 资源元信息 + 最多 300 首 `tracks` 预览（`full="1"` 返回完整曲目） |
| `start_download(request_json)` | 解析请求、创建任务并**立即**返回；支持 `kind="list"` 由 `tracks` 直接提供统一下载列表曲目 |
| `resume_download()` | 恢复暂停/失败/进程重启后的任务，复用 `.part` 与已完成文件 |
| `pause_download()` | 置 paused、保留 `.part`，下载线程在 chunk 边界停下 |
| `cancel_download()` | 置 cancelled、删除本任务暂存文件、清除持久状态（同步等待清理，最多 15s） |
| `get_state()` | 内存快照（加锁，不联网、不做文件 IO） |
| `get_pending_task()` | 持久化未完成任务；无任务时严格返回 `{"ok":true,"status":"idle","task":null,"items":[]}` |
| `mark_copied(item_id)` | SAF 拷贝成功：删除 staging 文件（音频/.lrc/.part）并 `copied=true` |
| `mark_copy_failed(item_id, error)` | 记录拷贝失败信息、保留文件供重试 |
| `get_logs(since_seq)` | 环形缓冲增量日志 `{seq,ts,level,msg}` + `next` |
| `clear_logs()` | 清空内存环形缓冲并截断日志文件 |
| `export_log_text()` | 导出全部内存日志文本，超过 500KB 截断并置 `truncated` |
| `network_test()` | API/CDN 连通性与延迟、本机出口 IP |
| `get_versions()` | python / pyncm / requests 版本 |
| `search_songs(keyword, limit, offset)` | 搜索单曲（cloudsearch），返回封面/歌名/歌手/专辑/时长/fee 与分页标记 |
| `get_play_url(song_id)` | 获取单曲试听地址（standard→higher→exhigh 降级，支持 freeTrialInfo） |

内部实现要点：

- **线程模型**：`start_download` 起 1 个 dispatcher 线程；dispatcher 负责懒建匿名会话、
  解析任务、起 `concurrency` 个下载 worker；暂停用 `threading.Event`，worker 在 64KB
  chunk 边界检查暂停/取消，暂停时把条目重新入队并等待 resume；取消唤醒后退出并清理。
- **状态**：全部共享状态由 `threading.RLock` 保护；`get_state()` 仅遍历内存列表构建快照。
- **日志**：`RotatingFileHandler(home_dir/logs/engine.log, maxBytes=2MB, backupCount=2)` +
  自定义内存环形缓冲（2000 行、自增 seq）；关键节点（登录、解析、歌曲开始/完成/失败、
  续传偏移、暂停/取消、异常堆栈）均有记录。
- **持久化**：`home_dir/state.json`（task + items + 私有 tracks，节流 2s/强制落盘），
  `home_dir/session.txt`（正式登录会话，匿名会话不保存）。

## 2. 下载管线

1. `GetTrackAudioV1([id], level=quality)`；`url` 为空时按
   `jymaster→hires→lossless→exhigh→higher→standard` 的对应阶梯逐级降级并记录日志；
   全部为空时按 `fee` 给出中文原因（VIP / 专辑购买 / 无版权等）。
2. 扩展名取返回 `type`，缺失时取 URL 后缀，最后回退 `mp3`。
3. 文件名：模板 `{no}{title}{artists}{album}{year}{id}`；非法字符替换为全角字符，
   去控制字符、结尾点/空格，主体限长 120；`{no}` 补零到两位（与契约示例 `01. ...` 一致）。
4. 始终先写 `<final>.part`：存在 `.part` 时发 `Range: bytes=N-`；206 追加、200/416 从头重下；
   完成后校验大小并 `os.replace` 到最终文件。
5. 并发 worker + 滑动窗口（约 2s）速度、`eta_seconds`、逐字节进度。
6. `skip_existing=true` 时先按模板基名匹配已有音频（`.mp3/.flac/.m4a/ogg/wav/ape/aac`），
   命中则 `skipped`（不算失败）。
7. 歌词：`GetTrackLyrics` 原文写 `<final>.lrc`（失败只警告）。
8. 标签（mutagen 可选）：title/artist/album/albumartist/tracknumber/date/comment；
   MP3 的 comment 用 ID3 `COMM` 帧（EasyID3 不支持 comment）；`save_cover=true` 时
   把封面嵌入标签（缓存到 `cache_dir/covers/`）。任何标签异常只警告，不影响下载成功。
9. 状态机：`pending→fetching→downloading→tagging→done/failed/skipped`；
   任务级 `downloading→paused→downloading→completed/failed/cancelled`。

## 3. 测试

### 运行方式

```bash
bash scripts/sync-pyncm.sh   # 生成 vendored pyncm（首次/更新 pyncm 后）
python3 scripts/test_engine.py
# 无网络环境（只跑本地用例）：
NCMD_SKIP_NETWORK=1 python3 scripts/test_engine.py
```

测试临时目录为仓库内 `.tmp/engine_tests`，每次运行先清空。
测试脚本会自行把 `android-app/app/src/main/python` 插入 `sys.path` 首位并切换 cwd，
因此可在仓库任意目录运行，不会被仓库根的 `pyncm/` 目录遮蔽。

### 覆盖的 9 项

1. `init/configure/get_versions` 契约、日志文件生成、环形日志 seq/next、clear/export。
2. 真实网络 `resolve_link`：大歌单（1274 首、预览截断 300）、单曲（URL 与纯 ID 两种）、
   专辑、歌手、用户；校验字段集合与中文错误。
3. 无效 Cookie（`MUSIC_U=...` 与裸 token 两种）返回 `ok=false` 中文错误。
4. 匿名下载免费歌曲 `29732235`：`start_download` < 2.5s 返回、state 字段严格校验、
   音频存在、MP3 标签（TIT2/TPE1/TALB/TDRC/TRCK/COMM）、`.lrc` 存在、`mark_copied`
   删除 staging 并置 `copied=true`。
5. 断点续传：先完整下载得到参照文件；预写 `.part` 前 1,000,000 字节后再下载，
   最终大小与 sha256 与参照文件完全一致，日志包含 `续传偏移 offset=1000000 字节`。
6. 暂停/恢复：>3MB 文件下载中 pause，状态 paused、`.part` 保留且不再增长；resume 后
   完成且 sha256 一致。
7. 取消：下载中 cancel，状态 cancelled，staging 文件被清理，`get_pending_task` 回到 idle。
8. 错误路径：空/非法/未知类型链接、非法 JSON、空 staging_dir、未知 kind、非法 ID、
   不存在歌单均返回中文 `ok=false`，不抛 Java 异常，且不破坏引擎状态。
9. 进程级恢复：子进程下载到 200KB+ 后 `os._exit(0)` 强杀；父进程 `importlib.reload`
   得到新引擎实例，`get_pending_task()` 返回 paused 任务，`resume_download()` 续传完成，
   sha256 与参照文件一致。

### 测试结果（多次完整运行均全通过；下例为其中一次的记录）

最近几次完整运行：`27.5s`、`28.2s`、`29.9s`、`37.3s`（本机网络/CDN 波动），均 `PASS=9 FAIL=0 SKIP=0`、退出码 0。
下例为 29.9s 那次的分项耗时：

```
结果汇总：PASS=9  FAIL=0  SKIP=0  总耗时=29.9s
  PASS  01 init/configure/get_versions/日志（0.04s）
  PASS  02 resolve_link（歌单/单曲/专辑/歌手/用户）（5.48s）
  PASS  03 Cookie 校验失败（0.43s）
  PASS  04 匿名下载免费歌曲（标签+歌词+SAF）（4.66s）
  PASS  05 断点续传（sha256 一致性）（7.53s）
  PASS  06 暂停/恢复（.part 保留）（4.37s）
  PASS  07 取消（staging 清理）（0.26s）
  PASS  08 错误路径（中文错误）（0.10s）
  PASS  09 进程级恢复（子进程强杀）（7.07s）
```

退出码 0。网络/本机负载不同，多轮运行耗时在 27–62s 之间波动，9 项均稳定通过。

`NCMD_SKIP_NETWORK=1` 时结果：`PASS=2 FAIL=0 SKIP=7`（跳过全部网络用例），退出码 0。

### 关键证据（最终一次运行）

- 参照免费歌曲原始文件：`staging_raw/测试歌单/01. Supernova - Laszlo.mp3`
  - size = 5,230,385
  - sha256 = `15f3a1d8387892b388fc5f58ce5a87bb23c56a87177e3ab0316f42d921e7d819`
- 打标签后文件 `ref_tagged.mp3`：size = 5,236,736，
  sha256 = `9bebd65c25d4d8db7f0876bc509594f9d10782927dd0bef4e9de1d7b2c67348f`
- 显式续传用例（预写 1,000,000 字节 .part）最终文件大小/sha256 与原始文件一致；
  日志记录 `续传偏移 offset=1000000 字节`。
- 暂停/恢复、进程强杀恢复两例同样得到大小与 sha256 一致的文件；其续传偏移随
  暂停/强杀时机而变（观察到的值例如 `offset=458752`（暂停）、`offset=262144`（进程恢复）），
  每次运行日志中都能看到对应的 `续传偏移 offset=... 字节` 记录。
- 任务完成后 `home/state.json` 被删除；`get_pending_task()` 返回 idle。

---

## 3.1 歌词 sidecar（修复 SAF 模式歌词丢失）

- 歌词 `.lrc` 写在暂存目录中，`rel_path` 只描述音频。新增 `sidecars` 字段暴露需要一并复制的附属文件
  （相对 `staging_dir`）；`get_state`、`get_pending_task`、`state.json` 持久化均携带。
- `mark_copied` 删除音频、`.part` 与全部 sidecar；Kotlin 必须在 sidecar 全部复制成功后才调用。
- 回归测试：`test_engine.py` 用例 04 断言 `sidecars == ["<音频相对路径>.lrc"]`，且 `mark_copied` 后 staging 为空。
- `_write_lyrics` 现在返回歌词相对路径；已存在文件被 `skip_existing` 跳过时，通过 `_existing_sidecars`
  记录旁边的旧 `.lrc`，以便补复制。

## 4. 契约未明确点的实现取舍 / 与 pyncm 行为相关的说明

1. **`start_download` 立即返回与 `total`**：契约要求不得在调用线程做网络请求，因此
   `total`/`title` 优先取最近一次 `resolve_link` 的内存缓存；无缓存时使用请求里的
   `title`/`total`（可能为 0），后台解析后通过 `get_state()` 更新为真实值。
2. **`resolve_link` 预览 300 首**：歌单/歌手/用户超过 300 首时只拉取预览所需的详情，
   `track_count` 对歌单取 `trackIds` 长度、对歌手/用户取各专辑/歌单曲目数之和（估算）。
   `start_download` 会在后台重新解析完整列表，并把 `task.total` 更新为实际条目数。
   歌手跨专辑的重复曲目按歌曲 ID 去重；若专辑全部拉取成功，`track_count` 为去重后的准确值。
3. **`{no}` 补零两位**：契约示例 `"01. 歌名 - A／B.mp3"` 暗示两位编号，故 `{no}` 输出
   `01`、`02`…；标签里的 `tracknumber` 仍写原始编号。
4. **`date` 标签**取歌曲 `publishTime` 的年份（不再为每首歌额外请求专辑信息；
   pyncm CLI 也注明曲目发布时间“不太可靠”）。
5. **`comment` 标签**：MP3 用 ID3 `COMM` 帧；FLAC/Ogg 用 `comment`；M4A 用 EasyMP4 的 comment；
   写入失败只警告。
6. **`save_cover`**：仅在写标签时把封面嵌入音频（不额外保存 `.jpg` sidecar，
   契约 item/rel_path 结构中没有封面文件条目）。
7. **`auto_resume`**：进程重启后 `init` 只把未完成任务恢复为 `paused`（不联网、不阻塞启动），
   由 Kotlin 调用 `resume_download()` 触发续传。契约未定义 auto_resume 的具体时机，
   这样处理可避免初始化线程做网络请求。
8. **取消时保留“跳过”的已有文件**：`cancel_download` 只删除本任务产生的音频/`.part`/`.lrc`；
   因 `skip_existing=true` 而被标记 `skipped` 的文件属于用户已有文件，不被删除（其余条目照常清理）。
9. **`get_pending_task()` idle 形状**严格按契约示例只返回
   `{"ok":true,"status":"idle","task":null,"items":[]}`（不含 counts/bytes）；
   `get_state()` 在 idle 时仍返回完整 State（含 counts/bytes）。
10. **会话持久化（契约外增强）**：Cookie 登录成功会写 `home_dir/session.txt`，`init` 时离线恢复；
    不在启动时校验 Cookie，若已过期，首次 API 请求会返回中文错误，Kotlin 应引导重新登录。
11. **VIP/匿名限制**：匿名会话下 `GetTrackAudioV1` 对部分 VIP 歌曲可能返回试听 URL（非空），
    engine 按契约“url 非空即使用”下载该 URL；未额外检查 `freeTrialInfo`，
    因此匿名下载 VIP 歌曲可能得到试听片段。正式登录（MUSIC_U）后不受此限。
12. **`bytes`/`size` 统计**：下载完成后条目 `size`/`bytes_total` 取最终文件大小（含标签字节），
    因此比 CDN 原始大小略大；进度仍按下载字节计算。
13. **有效 Cookie 登录路径未做集成测试**：环境没有可用的网易云账号 Cookie；
    无效 Cookie（`GetCurrentLoginStatus` 返回 `code:200` 但 `account/profile` 为 null 或
    `anonimousUser=true`）已被识别并测试。正式账号的昵称/VIP/等级解析逻辑按 pyncm 的
    `profile` 字段实现，字段缺失时安全降级。
14. **未在 Android/Chaquopy 真机验证**：桌面 CPython 3.14.4 下全部通过；engine 未使用
    `os.environ["HOME"]`，所有路径来自 `init` 传入参数，符合 Chaquopy 私有目录模型。
15. **网络测试依赖真实网易云服务**：若 API/CDN 不可达，相关用例会给出明确失败信息；
    可用 `NCMD_SKIP_NETWORK=1` 只跑本地测试。
16. **`pause` 时若任务仍在解析阶段**：会先置 paused，解析继续（无法中断正在进行的 HTTP 请求），
    解析完的 worker 会停在暂停等待处；`cancel` 在解析阶段最多等待 15s 后返回（状态立即 cancelled，
    清理可能随后完成）。
17. **`GetTrackDownloadURL` v0 已弃用**：按要求只用 `GetTrackAudioV1`；未使用下载额度 API。
18. **未 import `pyncm.__main__`**：链接解析、模板、命名清洗、下载/标签/歌词逻辑均在本文件内
    重新实现，只复用 `pyncm` 的 `Session` 与 `apis` 函数（以及 `Dump/LoadSessionAsString`）。

## 5. 已知风险

- 网易云 API 可能限流/风控（尤其匿名会话随机 deviceId）；engine 对接口失败有重试与中文错误，
  但持续限流时下载会逐条失败（保留 `.part`，可 resume 重试）。
- URL 有有效期（`expi` 约 20 分钟）；大任务暂停很久后 resume 会重新取 URL，不受影响。
- 进程在“标签写完、状态尚未落盘”的窗口被强杀，恢复时可能重新下载该条目（`.part` 已 replace，
  会按 `skip_existing` 跳过或覆盖重下），不会产生损坏文件。
- 速度/ETA 为滑动窗口近似值，仅用于 UI。

## 6. 补充歌词接口

背景：早期构建在 SAF 目录下会删掉下载时生成的 `.lrc`；音频文件本身带标签（`tag=True` 时
MP3 的 comment/COMM 帧写有 `https://music.163.com/song?id=<id>`）。Kotlin 遍历已下载目录后，
用本组接口恢复歌曲 ID 或搜索反推歌曲，再写回 `<同名>.lrc`。契约见 `docs/BACKFILL_CONTRACT.md`。

### 6.1 新增导出函数（`ncm_engine.py` 末尾，3 个，只读文件/只查网络、不写文件）

| 函数 | 说明 |
|---|---|
| `probe_audio(path)` | `mutagen.File(path, easy=True)` 读 title/artists/album/tracknumber/date；原始标签补 MP3 `COMM`、FLAC/Ogg `comment`、M4A `©cmt`；`duration_ms` 取 `info.length`；用 `music\.163\.com/(?:song|track)\?id=(\d+)` 扫描**全部**标签文本恢复 `song_id`（找到时 `id_source="tag"`）。不写任何文件。 |
| `fetch_lyrics_by_id(song_id)` | `GetTrackLyrics(int(song_id), session=_ensure_session())`，取 `lrc.lyric`；空歌词/占位文本返回 `has_lyric:false`；网络/接口错误与不存在的歌 ID 返回中文 `ok=false`。 |
| `match_lyrics(request_json)` | title/artists 为空时从 `file_name` 解析（去扩展名、去 `01.`/`01、` 编号前缀、按最后一个 `“ - ”` 拆分，覆盖 `{title} - {artists}` 与 `{no}. {title} - {artists}` 模板）；`cloudsearch.GetSearchResult("<title> <artists>", stype=SONG, limit=10)` 搜索并打分，只有 best 分数达标才取歌词；返回 top5 candidates（按 score 降序，始终返回供 UI 展示）。 |

内部辅助函数统一 `_backfill_` 前缀（`_backfill_normalize/_backfill_score/_backfill_parse_file_name/
_backfill_comment/_backfill_tag_values/_backfill_lyric_via_api` 等），只新增代码，未改动任何既有函数。

### 6.2 评分规则实现（与契约 §3 逐条对应）

- 规范化：`unicodedata.normalize("NFKC")` 去全角差异 → `casefold()` → 只保留 Unicode
  字母/数字（去空格、标点、符号）。
- 标题：规范化后全等 `+0.55`，双向包含 `+0.35`；歌手：任一入参歌手与任一候选歌手全等
  `+0.25`、双向包含 `+0.15`（歌手按 `/／、,，;；&` 拆分）；时长：`|差|≤1500ms +0.15`、
  `≤3000ms +0.08`、`≤8000ms +0.03`；专辑：规范化后相等 `+0.05`，双方为空不加分。
- `score = round(min(1.0, 各项和), 4)`；`min_score` 缺省 0.8 并裁剪到 `[0,1]`；
  `score >= min_score` 才请求 best 的歌词（避免无谓请求），歌词为空/占位/未收录则 `match:null`。
- `attempts` 为搜索请求次数（当前固定 1）；日志记录解析后的 query、候选数、best id/score、
  是否取到歌词及长度。

### 6.3 测试（`scripts/test_backfill.py`，6 组）

```bash
python3 scripts/test_backfill.py
NCMD_SKIP_NETWORK=1 python3 scripts/test_backfill.py
```

临时目录 `.tmp/backfill_tests`；真实网络 + 引擎下载 `29732235`（`tag/lyrics=True`）
后删掉 `.lrc` 模拟用户现场；用 mutagen 复制并删除 `COMM` 帧构造“去 comment”文件。6 组用例：

1. 下载构造用户现场 + `probe_audio`：恢复 `song_id=29732235`、`id_source="tag"`、
   title/artists/album/tracknumber/date 正确、duration 与接口 `dt` 及其自身 mutagen 值一致，
   并断言探测前后目录内容/文件 mtime 不变（不写文件）。
2. `fetch_lyrics_by_id`：`has_lyric=true`、歌词为 LRC（非空、含 `[00:`），字符串 ID 亦可。
3. 去 comment/COMM 后：`probe_audio` 的 `song_id=0`、`id_source=""`；
   `match_lyrics` 仍命中 `29732235`、`score=1.0 ≥ 0.8`、返回歌词。
4. 仅文件名：`"01. Supernova - Laszlo.mp3"` 与默认模板 `"Supernova - Laszlo.mp3"` 解析为
   `query={title:"Supernova", artists:"Laszlo"}` 并命中（`score=0.8`），歌词非空。
5. 乱造 title/artist → `match:null`、`has_lyric=false`、candidates 仍返回且按 score 降序；
   `min_score=1.0` 时 `score=0.8` 的候选不命中（阈值生效），均不抛异常。
6. 错误路径：不存在/非音频/空路径的音频、非法 JSON、非 object 请求、无法确定关键词、
   非法歌 ID（`abc/0/-5/None`）均中文 `ok=false`；网络可用时再验证不存在的歌 ID
   （`999999999999`）返回中文 `ok=false`（`NCMD_SKIP_NETWORK=1` 时跳过该子项）。

实测结果（本机，CPython 3.14.4 / pyncm 1.8.1 / mutagen 1.48.1）：

```
结果汇总：PASS=6  FAIL=0  SKIP=0  总耗时=5.6s
  PASS  01 用户现场下载 + probe_audio（标签恢复 ID/时长）（3.82s）
  PASS  02 fetch_lyrics_by_id（非空歌词）（0.14s）
  PASS  03 去 comment/COMM 后搜索匹配（0.38s）
  PASS  04 仅文件名解析并匹配（0.61s）
  PASS  05 乱造关键词/未达阈值（match:null + candidates）（0.60s）
  PASS  06 错误路径（中文 ok=false）（0.07s）
```

`NCMD_SKIP_NETWORK=1`：`PASS=1 FAIL=0 SKIP=5`、退出码 0。回归：`scripts/test_engine.py`
仍 `PASS=9 FAIL=0`、退出码 0。

### 6.4 已知限制 / 取舍

1. **不存在的歌 ID 判定**：网易云对不存在/未收录歌曲返回 `code:200` + `uncollected:true` +
   `lrc.lyric="[00:00.00]暂无歌词"`。为满足测试要求，`uncollected=true` 时
   `fetch_lyrics_by_id` 返回中文 `ok=false`；`match_lyrics` 遇到 `uncollected`/占位歌词时
   视为“歌词不可用”（`match:null`，不报错）。真实存在但无歌词的歌曲返回的
   `"[00:00.00]纯音乐，请欣赏"` 等非空文本按“有歌词”处理（契约只要求空歌词为 false）。
2. **评分是启发式**：同名/同歌手的翻唱、精选集也会得到较高分（实测另一条 `Supernova` 同歌手
   同长精选集候选 0.95，低于原曲 1.0）；总分封顶 1.0，不保证概率语义，仅用于排序与门槛。
   仅文件名时缺时长/专辑，最高只能到 0.80，正好为默认阈值，故候选顺序（搜索排序）会影响
   `match.song_id`；建议 Kotlin 优先传入标签/时长。
3. **文件名解析**：编号前缀仅识别 `数字 + . ． 、 ) ）`；按最后一个 `" - "` 拆分为 title/artists
   （保留标题中的连字符）；全角 `／` 会还原为 `/` 再参与歌手拆分。
4. **ID 只从标签恢复**（契约未要求从文件名解析 ID）；FLAC/M4A 等格式的 comment 键各平台不一，
   已覆盖常见键，未覆盖时仍会扫描全部标签文本找 ID。
5. **仅桌面 CPython 验证**：未在 Android/Chaquopy 真机运行；实现只用标准库 + pyncm + mutagen。
