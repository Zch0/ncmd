# 二级页面 UI 实现说明（设置 / 日志 / 网页登录 / 帮助）

本文档记录 Kotlin(Android) UI 层 4 个二级页面的实现方式，供主开发者联调与后续维护参考。

## 1. 文件清单

### Kotlin（`app/src/main/java/com/ncmd/downloader/ui/`）

| 文件 | 说明 |
|---|---|
| `SettingsActivity.kt` | 设置页：分类卡片 + 实时搜索 + 全部设置项（账号 / 下载 / 保活 / 日志与调试 / 关于与帮助）。`EXTRA_FOCUS_KEEPALIVE` 定位并高亮“保活”分类。 |
| `SettingsAdapter.kt` | 设置行模型（`SettingsRow`: Info/Switch/Choice/Action/TextInput）、`SettingsGroup`、分组卡片适配器（卡片内动态 inflate 设置行）。 |
| `LogActivity.kt` | 日志页：引擎 + 应用日志合并展示、1.5s 自动刷新、分享 / 导出 / 清空。`EXTRA_AUTO_SHARE` 供设置页“导出日志”使用。 |
| `LogAdapter.kt` | 日志行 `LogEntry` 与等级着色适配器。 |
| `LoginWebActivity.kt` | WebView 网页登录 + Cookie 自动抓取 + 手动 Cookie 输入。`EXTRA_COOKIE = "cookie"`（MainActivity 已在用）。 |
| `HelpActivity.kt` | 帮助/引导长文页，含“打开设置”“查看日志”快捷入口。 |

### 布局（`app/src/main/res/layout/`）

- Activity：`activity_settings.xml`、`activity_log.xml`、`activity_login_web.xml`、`activity_help.xml`
- 设置行：`item_settings_group.xml`（分类卡片 + 行容器）、`item_settings_switch.xml`、`item_settings_value.xml`（Choice/Action/Info 共用）、`item_settings_text.xml`（内联输入 & Cookie/模板对话框复用）、`item_settings_divider.xml`
- 日志行：`item_log_line.xml`（`HorizontalScrollView` + 等宽 TextView）

### 其他

- `res/values/strings_ui.xml`：全部 UI 文案，统一 `ui_` 前缀（未修改 `strings.xml`）。
- `res/drawable/ic_ui_back.xml`、`ic_ui_search.xml`、`ic_ui_chevron_right.xml`、`ic_ui_save.xml`：新增图标；其余复用已有 `ic_*`。
- 本文件 `docs/UI_NOTES.md`。

## 2. 设置页

### 2.1 结构

- `MaterialToolbar`（红色 AppBar、白色标题、返回箭头）+ 圆角搜索框 + `RecyclerView`。
- `RecyclerView` 每个 item 是一张 `MaterialCardView`（复用 `Widget.NcmDownloader.Card`，16dp 圆角），卡片内是分类标题 + 若干设置行；行间 1dp 主题 `colorOutline` 分隔线（深色模式自适应）。
- 行类型与交互：
  - `Switch`：整行点击切换，右侧 `MaterialSwitch`；
  - `Choice`：点击弹出单选对话框，右侧显示当前值，带 chevron；
  - `Action`：点击立即执行/跳转，`accent=true` 时标题用 `@color/error`（退出登录、清空日志、重置设置）；
  - `TextInput`：内联 `TextInputLayout`（X-Real-IP）；
  - `Info`：纯信息展示（登录状态、引擎版本、应用版本），不可点击、无 ripple。
- 设置项写入 `SettingsStore` 后由 `SettingsStore.addListener → DownloadController.applyEngineConfig()` 自动下发 Python 引擎；SAF/账号类动作额外刷新 `targetLabel`/账号状态。
- 账号状态、引擎版本、下载位置通过 `DownloadController.ui` 收集；用 `uid|loggedIn|nickname|vipLabel|loginExpired|targetLabel|versions|initialized` 组成 key 去重，避免下载进度每 700ms 变化导致整页重绑。

### 2.2 设置项与搜索关键词

搜索匹配「行标题 + 行描述 + keywords 别名 + 分类标题」，全部实时生效；分类标题保留，空结果时显示空态文案。分类标题命中时展示该分类全部行（如输入“保活”）。

| 分类 | 设置项 | 行类型 | 搜索关键词（节选） |
|---|---|---|---|
| 账号 | 当前登录状态（昵称/UID/VIP/等级） | Info | 账号 登录 状态 cookie uid vip account status |
| 账号 | 网页登录 / 重新登录（`LoginWebActivity` for result → `loginWithCookie`） | Action | 登录 扫码 手机号 cookie 账号 login 重新登录 |
| 账号 | 手动输入 Cookie（Dialog） | Action | cookie 手动 粘贴 music_u token |
| 账号 | 退出登录（`DownloadController.logout()`，二次确认） | Action | 退出 注销 登出 logout |
| 账号 | 刷新账号信息（`refreshAccount()`） | Action | 刷新 账号 信息 refresh account |
| 下载 | 保存位置（`OpenDocumentTree` → `SafStore.persistTree`；显示当前目录/路径） | Action | 保存 位置 目录 文件夹 路径 存储 sd 卡 saf folder path |
| 下载 | 恢复默认（应用私有目录，`SafStore.useAppDir()`，仅在 SAF 模式下可点） | Action | 恢复 默认 应用 私有 目录 重置 save reset |
| 下载 | 音质（6 档单选） | Choice | 音质 音效 码率 无损 hires 母带 quality 320 flac |
| 下载 | 同时下载数（1-8 单选） | Choice | 同时 并发 线程 数量 concurrency thread |
| 下载 | 文件命名模板（5 个预设 + 自定义输入） | Choice | 命名 模板 文件名 格式 template name |
| 下载 | 下载歌词 / 写入音频标签 / 保存封面 / 每个歌单建子文件夹 | Switch | 歌词 lrc；标签 id3 tag mutagen；封面 cover；子文件夹 歌单 归档 |
| 下载 | 失败重试次数（0-5 单选） | Choice | 重试 次数 retry |
| 下载 | 跳过已存在文件 / 自动续传未完成任务 / 仅 WiFi 下载 | Switch | 跳过 skip；续传 自动 resume；wifi 无线 网络 流量 |
| 保活 | 电池优化白名单（`PowerManager.isIgnoringBatteryOptimizations` 状态 + `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 申请） | Action | 电池 优化 白名单 保活 后台 doze battery 省电 |
| 保活 | 通知权限状态（`NotificationManagerCompat.areNotificationsEnabled`；Android 13+ 先申请权限，否则跳系统通知设置） | Action | 通知 权限 状态栏 notification 前台服务 |
| 保活 | 下载时保持屏幕常亮 | Switch | 常亮 屏幕 亮屏 screen keep awake |
| 日志与调试 | 日志级别（DEBUG/INFO/WARNING/ERROR 单选） | Choice | 日志 级别 等级 level debug info warning error |
| 日志与调试 | 查看日志 / 导出日志（带 `EXTRA_AUTO_SHARE` 跳日志页）/ 清空日志（二次确认 → `EngineBridge.clearLogs()` + `AppLog.clear()`） | Action | 日志 查看/导出/分享/清空 log |
| 日志与调试 | 强制使用 HTTP | Switch | http 强制 force 网络 兼容 |
| 日志与调试 | X-Real-IP（内联文本输入，海外 460 修复） | TextInput | ip 海外 460 real 网络 修复 |
| 日志与调试 | 网络诊断（协程 `DownloadController.networkTest()`，Dialog 显示 API/CDN 延迟、出口 IP、详情） | Action | 网络 诊断 测试 延迟 ping network test |
| 日志与调试 | 引擎版本（`ui.value.versions`：python/pyncm/requests） | Info | 版本 python pyncm requests engine version |
| 日志与调试 | 重置所有设置（`resetAll(keepLogin = true)` + `applyEngineConfig()`，二次确认） | Action | 重置 恢复 默认 reset restore |
| 关于与帮助 | 使用说明（跳 `HelpActivity`） | Action | 帮助 说明 使用 教程 help guide faq |
| 关于与帮助 | 版本号（`BuildConfig.VERSION_NAME`） | Info | 版本 号 version build |
| 关于与帮助 | 开源与致谢 / 隐私说明（Dialog 长文） | Action | 开源 致谢 许可 license；隐私 cookie 本机 上传 privacy |

### 2.3 保活分类定位

`EXTRA_FOCUS_KEEPALIVE = "focus_keepalive"`（Boolean）。打开时：
1. 找到 `keepalive` 分组，`LinearLayoutManager.scrollToPositionWithOffset` 滚动到该卡片；
2. 卡片描边变品牌红（2dp），2.6 秒后自动取消；
3. Snackbar 提示“已定位到保活分类”。

## 3. 网页登录（唯一登录方式：Cookie）

- 布局：红色 Toolbar + 说明文字 + 进度条（`LinearProgressIndicator`）+ `WebView` + 底部“手动输入 Cookie”（TonalButton）与“刷新页面”（TextButton）。
- WebView 配置：`javaScriptEnabled`、`domStorageEnabled`、`databaseEnabled`、`CookieManager.setAcceptCookie(true)`、`setAcceptThirdPartyCookies(webView, true)`、`webViewClient`/`webChromeClient`、桌面 UA：
  `Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36`
  加载 `https://music.163.com/#/login`。
- 自动抓 Cookie：
  - `repeatOnLifecycle(RESUMED)` 内每 **800ms** 调 `CookieManager.getInstance().getCookie("https://music.163.com")`；
  - 把返回串按 `;` 拆成 `name=value` 列表，校验 `MUSIC_U` 存在且值非空；
  - 命中后把完整 Cookie（含 `MUSIC_U`、`__csrf`、`MUSIC_A` 等全部域内 Cookie）以 `name=value; name=value` 形式拼接；
  - `setResult(RESULT_OK, Intent().putExtra(EXTRA_COOKIE, cookie))` → Toast“已获取登录信息” → `finish()`；
  - 轮询随 `onPause` 自动停止，`onResume` 重新开始；`onDestroy` 中 `stopLoading` → 从父容器移除 → `destroy()`。
- 8 秒仍无 Cookie 时底部状态文案变为“还没有检测到登录状态…”提示；用户直接返回（Toolbar 返回 / 系统返回）时 Toast“未获取到登录 Cookie”。
- 手动输入：Dialog 内 `TextInputLayout`，允许 `MUSIC_U=xxx`、完整 Cookie 串或裸 token；确定后与自动获取走同一个 `deliverCookie()`（空输入提示后留在原页）。
- 常量：`EXTRA_COOKIE = "cookie"`，`MainActivity` 与 `SettingsActivity` 都按此 key 读取后调用 `DownloadController.loginWithCookie(cookie)`。

## 4. 日志页

- 数据：引擎侧 `EngineBridge.logs(sinceSeq)` 增量拉取（`sinceSeq` 持久在页面内，`page.next` 推进；`clearLogs` 后重置为 0），Kotlin 侧 `AppLog.snapshot()` 全量；两者合并为 `LogEntry(time, level, text)` 并按时间字符串排序。
- 刷新：`repeatOnLifecycle(RESUMED)` 内每 **1500ms** 刷新，`onPause` 停止；工具栏“刷新”可手动触发（`refreshing` 标志防重入）。仅在列表已位于底部时自动跟随最新日志；用户向上翻阅后保持当前阅读位置，右下角显示向下箭头按钮（`fab_scroll_bottom`），点击后滚到最新日志行并在到底后隐藏按钮。日志内容无变化时不触发 `notifyDataSetChanged()`。
- 展示：`item_log_line.xml` 使用 `HorizontalScrollView` + `monospace` 11sp，超长行可横向滚动；`LogAdapter` 按等级着色（`log_debug` 灰 / `log_info` 蓝 / `log_warning` 橙 / `log_error` 红）。
- 分享：`EngineBridge.exportLogText()`（完整引擎日志）+ `AppLog.text()` → 写入 `cacheDir/logs/ncmd-log-yyyyMMdd-HHmmss.txt` → `FileProvider.getUriForFile(context, "$packageName.fileprovider", file)` → `ACTION_SEND` + `text/plain` + `EXTRA_STREAM` + `FLAG_GRANT_READ_URI_PERMISSION`，`Intent.createChooser` 选择目标应用。`res/xml/file_paths.xml` 已包含 `cache-path "."`，无需改动。
- 导出：`ActivityResultContracts.CreateDocument("text/plain")`，先收集文本再 `launch("ncmd-log-<时间>.txt")`，用户选定位置后用 `contentResolver.openOutputStream(uri)` 写入（IO 线程）。
- 清空：二次确认 → `EngineBridge.clearLogs()` + `AppLog.clear()`，本地列表与 `engineSeq` 一并重置并显示空态。
- 空态：`tv_empty` 覆盖层“暂无日志 / 登录或开始下载后…”。

## 5. 帮助页

`NestedScrollView` + 多张 `MaterialCardView` 分节：
1. 快捷操作卡：打开设置 / 查看日志；
2. 新手 3 步（登录 → 复制链接 → 粘贴下载）；
3. 常见问题（登录后仍显示未登录 / 下载失败或速度慢 / 无损需要 VIP / 下载位置与 SD 卡 / 断点续传与保活 / 如何反馈问题）；
4. 免责声明（仅供个人学习，支持正版）。

## 6. 依赖与约束

- 未引入任何新依赖；仅使用现有 `core-ktx / appcompat / material / recyclerview / activity-ktx / lifecycle-runtime-ktx / coroutines-android` 与平台 API。
- ViewBinding 使用生成的 `Activity*Binding / Item*Binding`；未修改 `MainActivity`、`activity_main.xml`、`AndroidManifest.xml`、`strings.xml`、theme/colors 与 gradle 文件。
- 颜色使用主题 attr（`?attr/colorOnSurface` / `colorSurfaceVariant` / `colorOutline` 等）与已有 `brand_red`、`log_*` 色值，深色模式自适应。

## 7. 已知风险 / 需主开发者构建确认的点

1. **未在本机执行 gradle / Kotlin 编译**（按任务要求由主开发者统一构建），以下为人工核对过的风险点：
   - `MaterialSwitch`（`com.google.android.material.materialswitch.MaterialSwitch`）、`MaterialCardView.setStrokeColor/strokeWidth`、`MaterialToolbar.navigationIconTint`、`TextInputLayout` 的 `boxBackgroundColor/boxCornerRadius*/startIcon*`、`LinearProgressIndicator.trackCornerRadius/trackThickness` 均为 Material 1.12.0 已有 API（已用 1.12.0 AAR 的 R.txt/classes.jar 核对）。
   - ViewBinding 根视图一律使用 `binding.root`，不依赖根布局 id 是否生成字段。
   - `SettingsRow` 的 `data class` 内含 `() -> Unit`/`(Boolean) -> Unit` lambda，仅用于渲染，未参与 `equals`/DiffUtil。
2. **WebView 登录**：`music.163.com` 网页版可能随网易改版调整登录 DOM/扫码流程，桌面 UA 下如出现验证码/滑块需真实设备验证；Cookie 抓取规则只认非空 `MUSIC_U`。
3. **运行时行为需真机验证**：
   - 电池优化白名单跳转（不同 ROM 的 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 支持度不同，已做 `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` 兜底）；
   - Android 13+ 通知权限申请与 `ACTION_APP_NOTIFICATION_SETTINGS` 跳转；
   - SAF（`OpenDocumentTree`）选择 SD 卡目录后的持续读写权限；
   - 日志分享 `FileProvider` 在部分 ROM 上的 chooser 兼容性。
4. **引擎未就绪时**：LogActivity 的 `EngineBridge.logs` / `exportLogText` 失败已被 `runCatching` 兜底，仍会展示应用日志；Settings 的引擎版本行显示“引擎尚未初始化”，需等 `DownloadController` 初始化完成（`ui.versions` 更新后自动刷新）。
5. **设置项语义**：截图/自动化测试未覆盖；UI 文案全部在 `strings_ui.xml`，可统一调整。

## 8. 未能在本机验证的部分

- 实际 gradle 编译（Kotlin 类型检查、ViewBinding 生成、aapt2 资源链接）——按任务约束未运行构建；仅用 Python XML 解析 + `aapt2 compile` 验证了新增 XML/资源无语法错误、资源引用全部存在。
- 真机运行：WebView 登录页交互、Cookie 实际抓取、日志分享/保存、电池优化与通知权限跳转、深色模式视觉效果。
- 与 Python 引擎的端到端联调（日志分页 `sinceSeq` 的实际推进、`network_test` 返回格式、`versions` 字段）。

## 9. 搜索 / 试听 / 统一下载列表（v1.1.0）

### 文件

- `ui/SearchActivity.kt` + `ui/SearchAdapter.kt` + `layout/activity_search.xml` + `layout/item_search_track.xml`
- `ui/DownloadListActivity.kt` + `ui/DownloadListAdapter.kt` + `layout/activity_download_list.xml` + `layout/item_download_list.xml`
- `ui/PreviewPlayer.kt`（基于 Android 平台 `MediaPlayer`，无新增第三方依赖）
- `core/DownloadListStore.kt`（持久化 `files/download_list.json`，`StateFlow<List<SongSummary>>`）
- `res/menu/menu_main.xml`：顶部菜单统一为「链接下载」「搜索歌曲」「下载列表」+ 帮助/日志/设置（溢出）。
- `res/values/strings_search.xml`：搜索与下载列表文案。

### 搜索页

- 搜索框 `imeOptions=actionSearch` 触发 `EngineBridge.searchSongs(keyword, limit=30, offset)`；RecyclerView 滚动接近底部自动加载下一页。
- 每行显示封面（`ImageLoader`）、歌名、歌手 · 专辑、时长 · VIP/付费标记；封面居中播放按钮（`bg_play_overlay`）用于试听；
  行尾 `CheckBox` 直接读写 `DownloadListStore`（勾选即加入、取消勾选即移出）。
- 试听：点击封面播放按钮 → `DownloadController.playUrl(songId)` → `PreviewPlayer.prepare(url)`；
  底部迷你播放器卡片显示歌名/歌手/试听片段提示、播放/暂停按钮、关闭按钮与可拖动 `SeekBar`（0–1000 映射到实际毫秒）。
  试听加载中封面显示小 ProgressBar；切换歌曲会释放上一个 MediaPlayer。
- `DownloadListStore.items` 变化时同步刷新复选框状态和菜单标题上的数量。

### 下载列表页

- 列表项显示封面/歌名/歌手/专辑/时长，支持单条移出、清空（二次确认）、拖动左侧手柄排序（`ItemTouchHelper`，
  松手后 `DownloadListStore.reorder` 持久化）。
- 「开始下载」复用与主页一致的检查：未登录提示（可去登录/仍继续）、仅 WiFi 提示、Android 13+ 通知权限申请；
  随后调用 `DownloadController.startFromList(entries)`（引擎 `kind="list"` 任务）并跳转主页查看进度。
- 任务结束（`completed`/`failed`）后 `DownloadController.finishTask` 自动把成功/跳过且无错误的条目移出列表；
  取消或失败条目保留，列表文件持久化、重启不丢失。
