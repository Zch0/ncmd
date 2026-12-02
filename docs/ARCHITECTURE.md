# 架构与数据流

## 分层

```
┌──────────────────────────────────────────────────────────────────┐
│ UI 层（Kotlin / Material 3 / ViewBinding）                        │
│  MainActivity（主页） SettingsActivity（设置+搜索）                │
│  LogActivity（日志） LoginWebActivity（网页登录抓 Cookie）        │
│  HelpActivity（引导） TrackAdapter / SettingsAdapter / LogAdapter │
└───────────────▲──────────────────────────────────────────────────┘
                │ StateFlow<UiState> / SharedFlow<String>（消息）
┌───────────────┴──────────────────────────────────────────────────┐
│ 应用控制层（Kotlin）                                               │
│  DownloadController：账号、解析、任务、轮询、SAF 复制、通知、保活  │
│  SettingsStore（SharedPreferences） SafStore（SAF/DocumentFile）   │
│  AppLog（应用日志环形缓冲+文件） ImageLoader（头像/封面）          │
└───────────────▲──────────────────────────────────────────────────┘
                │ 单线程执行器 + JSON 字符串（EngineBridge）
┌───────────────┴──────────────────────────────────────────────────┐
│ 引擎桥（Python / Chaquopy 内嵌 CPython 3.14）                      │
│  ncm_engine.py：Cookie 登录 / 链接解析 / 下载队列 / 断点续传 /     │
│                 标签(mutagen) / 歌词 / 日志 / 状态机               │
│  pyncm（工作区源码，构建时同步）：Session、weapi/eapi 加密、API    │
└───────────────▲──────────────────────────────────────────────────┘
                │ HTTPS（music.163.com / *.music.126.net）
             网易云音乐服务
```

## 关键设计决策

### 1. 为什么用 Kotlin UI + Chaquopy Python？

- 需求指定以工作区 **pyncm 为核心**：pyncm 是 Python 库，直接内嵌可原样复用其加密、
  登录、解析、下载逻辑，避免在 Kotlin 里重写 weapi/eapi 加密与音频处理（易错、难维护）。
- UI 用 Kotlin 原生 + Material 3：体验、性能、可维护性都优于 Kivy/Buildozer 方案，
  且不需要在 App 内运行 Python UI。
- 桥接面收敛为 `ncm_engine.py` 一个模块 + JSON 协议（[ENGINE_CONTRACT.md](ENGINE_CONTRACT.md)），
  Kotlin 与 Python 可以各自独立测试。

### 2. 线程模型

- Chaquopy 的 Python 调用全部集中在 `EngineBridge` 的**单线程执行器**（`py-engine`）上执行，
  避免 GIL 争用与并发状态问题；`DownloadController` 在协程里调用它，不阻塞主线程。
- 下载并发由 Python 内部 `ThreadPoolExecutor` 控制（`concurrency` 设置，默认 3），
  与 Kotlin 线程池无关。
- Kotlin 侧每 700ms 轮询一次 `get_state()` 刷新 UI / 通知，并顺带完成 SAF 拷贝；
  Python 侧在锁保护下返回快照，`get_state` 不做网络与文件 IO。

### 3. 登录（只使用 Cookie）

1. `LoginWebActivity` 用桌面 UA 的 WebView 打开 `https://music.163.com/#/login`；
2. 登录成功后每 800ms 读取 `CookieManager`，检测到 `MUSIC_U` 即拼装完整 Cookie 串返回；
3. Kotlin 调 `engine.login(cookie)` → Python 把 Cookie 显式设置到 `.music.163.com` 域，
   再调 `GetCurrentLoginStatus` 校验并取昵称/UID/VIP；
4. Kotlin 把 Cookie 存入私有 `SharedPreferences`，下次启动自动登录；退出登录时同时清理
   引擎内会话与本地 Cookie。

无账号密码/验证码登录路径（符合"只使用 Cookie"的要求）；WebView 页面支持扫码与手机号网页登录。

### 4. 下载与 SAF（下载位置）

```
解析链接 ──► 确认弹窗 ──► start_download(staging_dir, in_place, subfolder)
                              │
                ┌─────────────┴──────────────┐
       in_place=true（应用私有目录）      in_place=false（用户选择的 SAF 目录）
                │                            │
     Python 直接写 Music/[子目录]/文件      Python 写 files/staging/task_*/子目录/文件
                │                            │
        完成即 copied=true            Kotlin 轮询发现 done 且 !copied
                                             │
                              ContentResolver 复制到 SAF 目录（DocumentFile）
                                             │
                                  engine.mark_copied(item_id) 删除暂存
```

- 默认下载位置是应用私有外部目录（`Android/data/<pkg>/files/Music`），无需任何权限；
- 用户可在设置/主页选择系统文件选择器中的任意目录（含外接 SD 卡），通过
  `ACTION_OPEN_DOCUMENT_TREE` + 持久化 URI 权限实现；
- 之所以"先暂存再复制"：SAF 的 `DocumentFile` 无法作为普通文件路径交给 Python 流式写入，
  暂存方案可靠且天然保留 `.part` 用于断点续传；代价是 SAF 模式需要额外复制一遍文件（已写入文档）。

### 5. 断点续传

- Python 下载始终写 `<最终文件>.part`；重启/继续时读取已有大小并发 `Range: bytes=N-`，
  服务器返回 206 则追加，返回 200/416 则从头重下；完成后 `os.replace` 为最终文件。
- 任务清单、每首进度、已完成条目、`staging_dir` 等持久化在 `files/engine/state.json`；
  进程被杀后 `init` 恢复为 `paused`，`resume_download()` 复用 `.part` 与已完成文件继续。
- 自动续传默认开启：App 回到前台时（`MainActivity.onResume` / 状态初始化完成后）自动继续
  未完成任务；关掉该设置则显示"继续下载"按钮由用户手动恢复。

### 6. 保活

- 下载开始时启动 **前台服务**（`dataSync` 类型），常驻通知显示进度并提供暂停/继续/取消；
- 持有 `PARTIAL_WAKE_LOCK`（最长 6 小时），暂停/完成/取消时释放；
- 设置页提供"电池优化白名单"入口（`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`）与状态检查；
- 可选"下载时保持屏幕常亮"（Activity `FLAG_KEEP_SCREEN_ON`）。
- 注意 Android 15+ 对 `dataSync` 前台服务有每日时长限制（已在 README 已知限制中说明）。

### 7. 日志

- Python：`RotatingFileHandler`（2MB×2）+ 内存环形缓冲（2000 行，自增 seq），
  记录登录、解析、每首开始/完成/失败、续传偏移、异常堆栈；`get_logs(since)` 增量拉取。
- Kotlin：`AppLog` 环形缓冲 + `files/logs/app.log`，记录控制器动作、SAF 复制、异常。
- 日志页合并两者展示，支持分享（FileProvider）与保存（`ACTION_CREATE_DOCUMENT`），
  并可按级别着色；调试设置可调日志级别。

### 8. 错误处理

- Python 所有导出函数不抛异常，统一返回 `{"ok": false, "error": "中文提示", "detail": "traceback 摘要"}`；
- `EngineBridge` 把 `ok=false` 转成 `EngineException`，UI 用 Snackbar/Dialog 展示中文提示；
- 下载失败条目保留 `.part` 与错误信息，任务结束状态为 `failed`，可继续任务重试；
- 网络诊断工具（设置→日志与调试）可测 API/CDN 连通性、延迟与出口 IP，便于用户反馈问题。

## 状态机（任务级）

```
start_download ──► downloading ──► completed
                       │  ▲
                  pause│  │resume
                       ▼  │
                     paused
                       │
                  cancel ▼
                    cancelled        （取消会清理本次任务暂存文件）
```

单条目：`pending → fetching → downloading → tagging → done | failed | skipped`

## 扩展点

- 新增 API 能力：在 `pyncm/apis` 中加函数，在 `ncm_engine.py` 导出 JSON 函数，Kotlin
  `EngineBridge` 增加包装方法；
- 新增设置项：`SettingsStore` 加字段 → `SettingsActivity` 的 `SettingsRegistry` 加一行
  （含搜索关键词），若影响引擎则加入 `engineConfigJson()`；
- 新增下载源/搜索页：复用 `DownloadController.resolve/start` 流程即可。

## 安全与隐私

- Cookie 仅保存在应用私有 `SharedPreferences`，不写入日志、不上传；日志导出前可自行检查。
- 登录网页加载网易云官方页面，使用系统 WebView；不拦截或篡改用户凭据。
- 下载采用暂存目录 + 用户显式选择的 SAF 目录，不申请 `MANAGE_EXTERNAL_STORAGE` 等宽泛权限。
