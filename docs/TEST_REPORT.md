# 测试与验证报告

## v1.1.1 验证记录（2026-12-24）

- **改动**：日志页仅在处于底部时自动滚动，向上翻阅不再被每 1.5 秒的刷新拉回底部；
  新增右下角向下箭头按钮（未处于底部时显示），点击滚到最新日志行；日志内容未变化时不重复刷新列表。
- **验证**：`bash scripts/build.sh assembleRelease` 构建成功；`bash scripts/verify.sh <release-apk>` 全部通过
  （版本 v1.1.1 / versionCode 3）；日志页交互按约定由真机自测确认。

## v1.1.0 验证记录（2026-12-24）

环境：Linux x64 容器（无真实 Android 设备/模拟器，按任务要求不做 Emulator 实机测试），
JDK 17 / Android SDK 35 / Gradle 8.13 / Python 3.14.4（桌面测试使用 `venv/bin/python`）。

- **Python 引擎**：`venv/bin/python scripts/test_engine.py` → **PASS=11 FAIL=0 SKIP=0**（总计约 21s）。
  - 新增 `10 搜索 + 单曲试听地址`：搜索关键词分页/字段校验、空关键词与无效 ID 错误、真实试听 URL；
  - 新增 `11 统一下载列表任务（kind=list）`：空列表错误、真实下载与完成状态/文件校验；
  - 原有用例 02（歌手专辑接口返回 -460 时兜底 `GetArtistTracks`）与测试歌曲（原 Supernova
    匿名不可用，更新为可匿名试听/下载且有歌词的免费曲目 `478507889`）已适配上游变化；
  - 暂停/取消用例因 CDN 速度变快，将轮询间隔缩短到 5ms 以稳定命中下载中段。
- **补充歌词接口**：`venv/bin/python scripts/test_backfill.py` → **PASS=6 FAIL=0 SKIP=0**。
- **Release 构建**：`bash scripts/build.sh assembleRelease` → **BUILD SUCCESSFUL**（含 Lint Vital）。
- **APK 验证**：`bash scripts/verify.sh <release-apk>` → **全部验证通过**：
  包名/版本 v1.1.0（versionCode 2）/minSdk 26/targetSdk 35/签名/内嵌 Python 资产；
  并从 APK 提取 Chaquopy `.pyc` 冒烟通过真实解析、搜索、下载、SAF 歌词复制与补充歌词流程。
- **交付 APK**：`~/share/APKS/NCMD/NCMDownloader-1.1.0-release.apk`
  （44 MB，sha256 `0f45afc1d2a31bfde302357573784edd160f8ba96a2e85c9d2998baadd0e4633`）。
- **待真机确认**：搜索页试听/拖动进度条/勾选交互、下载列表拖动排序与自动移出、
  菜单三入口切换、SAF/通知权限等（按用户要求由用户自测，见下方测试方案）。

> 版本说明：本文档记录开发过程中的内部迭代记录；对外发布版本统一为 **v1.0.0（versionCode 1）**，
> 文中出现的早期版本号为开发期内部构建，相关修复均已包含在发布版中。

> 环境：Linux x64 容器（无 root，2 核 / 2GB RAM + 4GB swap，无 KVM，无真实 Android 设备）。
> 构建工具链：OpenJDK 17.0.21、Android SDK Platform 35 / Build-Tools 35.0.0、Gradle 8.13、
> Python 3.14.4（构建机）。

## 1. Python 引擎测试（真实网络，CPython 3.14.4）

命令：

```bash
python3 scripts/test_engine.py
```

结果：**PASS=9 FAIL=0 SKIP=0**，退出码 0（多次重复运行均通过，总耗时 27–37s）：

```
PASS  01 init/configure/get_versions/日志
PASS  02 resolve_link（歌单/单曲/专辑/歌手/用户）
PASS  03 Cookie 校验失败
PASS  04 匿名下载免费歌曲（标签+歌词）
PASS  05 断点续传（sha256 一致性）
PASS  06 暂停/恢复（.part 保留）
PASS  07 取消（staging 清理）
PASS  08 错误路径（中文错误）
PASS  09 进程级恢复（子进程强杀）
```

关键证据：

- 免费歌曲 `29732235` 下载 5,230,385 B，mutagen 打标签后 5,236,736 B，ID3 含
  TIT2/TPE1/TALB/TPE2/TDRC/TRCK/COMM，`.lrc` 已生成。
- 断点续传：预写 `.part` 1,000,000 B 后继续，最终 sha256 与原始文件一致；
  日志记录 `续传偏移 offset=1000000 字节`。
- 暂停/恢复、进程强杀恢复两种场景最终文件 sha256 均与参照一致。
- 取消后 staging 无残留、状态 `cancelled`、`get_pending_task()` 回到 `idle`。
- 无网络模式（`NCMD_SKIP_NETWORK=1`）：PASS=2、SKIP=7，退出码 0。

详细实现与取舍见 [ENGINE_NOTES.md](ENGINE_NOTES.md)；接口契约见 [ENGINE_CONTRACT.md](ENGINE_CONTRACT.md)。

## 2. 构建验证

```bash
bash scripts/build.sh assembleDebug
bash scripts/build.sh assembleRelease
```

- 结果：**BUILD SUCCESSFUL**（首次全量构建较慢；增量构建约 3–5 分钟；release 变体首次构建约 15 分钟）。
- 产物（v1.0.0，2026-12-02 构建；两个变体使用同一测试签名，可互相覆盖安装）：
  - debug：`android-app/app/build/outputs/apk/debug/app-debug.apk`（46,568,068 B，
    sha256 `2f9d3e1703c01ca782da54b0217200e16541c35fd8a7d89d36919e2e7e67155b`，可调试）。
  - release：`android-app/app/build/outputs/apk/release/app-release.apk`（45,395,297 B，
    sha256 `2931f9666866b649af6139b1c02242000348de20eafbf94f8911941f92948b79`，非 debuggable）。
- 发布副本：`dist/NCMDownloader-1.0.0-{debug,release}.apk`（同一文件；versionCode 1）。
- GitHub Release 中的两个 APK 由 `.github/workflows/release.yml` 在 GitHub Actions 上自动构建
  （同一测试签名），与本机构建产物字节可能略有差异；其 sha256 以 Release 页面的 `.sha256` 附件为准。
- 构建过程实际执行了 Chaquopy：下载 Python 3.14 arm64/x86_64 运行时、pip 安装
  `requests/mutagen/tqdm/coloredlogs`、编译 `ncm_engine.py` + vendored `pyncm` 为 `.pyc`、
  打包 `assets/chaquopy/*`、D8 打包并签名。

## 3. APK 验证

命令：`bash scripts/verify.sh`（自动执行下列检查，最终输出“全部验证通过”）

| 检查项 | 结果 |
|---|---|
| 包名 / 版本 | `com.ncmd.downloader` 1.0.0（versionCode 1，含补充缺失歌词功能） |
| minSdk / targetSdk | 26 / 35（compileSdk 35） |
| 启动 Activity | `com.ncmd.downloader.ui.MainActivity` |
| ABI | `arm64-v8a` + `x86_64`（含 libpython3.14.so） |
| 签名 | APK Signature Scheme v2 校验通过（仓库内测试签名 `ncmd-test.jks`，debug/release 一致） |
| 权限 | INTERNET / ACCESS_NETWORK_STATE / WAKE_LOCK / FOREGROUND_SERVICE /
  FOREGROUND_SERVICE_DATA_SYNC / POST_NOTIFICATIONS / REQUEST_IGNORE_BATTERY_OPTIMIZATIONS |
| Manifest 组件 | MainActivity、SettingsActivity、LogActivity、LoginWebActivity、HelpActivity、
  DownloadService（foregroundServiceType=dataSync）、NotificationActionReceiver、FileProvider |
| 内嵌 Python | `assets/chaquopy/app.imy` 内含 `ncm_engine.pyc` + pyncm 全部模块；
  `requirements-common.imy` 含 requests 2.34.2 / mutagen 1.48.1 / tqdm / coloredlogs / urllib3 等 |
| Python 运行时 | `lib/arm64-v8a/libpython3.14.so`、`lib/x86_64/libpython3.14.so`、标准库资产 |

### 打包字节码真实下载冒烟测试

`scripts/verify.sh` 把 APK 中的 `app.imy` / `requirements-common.imy` 解出到临时目录，
用构建机 CPython 3.14.4 **直接导入 APK 内打包的 `.pyc`** 并跑真实网络下载：

```
ncm_engine imported from: .../apkpy/site/ncm_engine.pyc
init: {"ok": true, "version": "1.8.1", "python": "3.14.4", ...}
resolve song: ok Supernova 1 song
start: {'ok': True, "title": "Supernova", "total": 1}
final status: completed  counts: {'total': 1, 'done': 1, 'failed': 0, ...}
downloaded: verify/01. Supernova - Laszlo.mp3 5230385 bytes
```

说明：Android 端的 Python 运行时与大版本相同（3.14），但 `.pyc` 由构建机 Python 3.14.4 编译，
因此可在这种方式下验证**APK 内实际打包的 Python 代码**可导入、可解析、可真实下载音频。
Chaquopy JNI 桥接、Android UI、WebView/SAF/前台服务等仍需真机运行验证。

## 4. 真机 / 模拟器验证尝试

环境无 `/dev/kvm`，无法硬件加速。为尽可能做端到端验证，实际执行了以下尝试：

1. 通过 sdkmanager 安装 `emulator` 与 `system-images;android-30;default;x86_64`，
   `avdmanager` 创建 AVD（x86_64、1080x1920）。
2. 模拟器默认拒绝无加速启动，设置 `ANDROID_I_WANT_MY_TCG=yes` 后以软件模拟（TCG）启动，
   `-accel off -gpu off -memory 1024 -cores 2 -no-window`；并设置可写的 `XDG_RUNTIME_DIR`
   解决 `/run/user/1000` 只读导致的启动失败。
3. 模拟器进程可以启动、adb 可见 `emulator-5554`，但 TCG 下 Android 11 启动极慢：
   约 35 分钟后仍停留在启动阶段（`sys.boot_completed` 未置位，`adb shell` 频繁阻塞），
   宿主仅 2GB 内存且大量使用 swap，继续等待 15+ 分钟仍未完成启动，最终放弃。
4. 已准备 `scripts/emulator-smoke.sh`（安装 APK → 启动 → 输入歌曲 ID → 确认 → 匿名下载 →
   `run-as` 检查引擎日志与下载文件 → 截图/UI dump），可在有 KVM 的机器或真机上直接执行。

真机验证项（未在本环境完成）：

1. 启动 App、Python 引擎初始化、主页账号卡片（匿名会话）显示。
2. WebView 登录页加载网易云网页 → 登录 → 自动抓取 Cookie → 账号昵称/VIP 显示。
3. 粘贴分享链接 → 解析 → 确认弹窗 → 下载 → 进度展开 → 完成文件写入 SAF 目录（含 SD 卡）。
4. 前台服务常驻通知、暂停/继续/取消、电池优化白名单跳转。
5. 关闭 App/杀进程后重新打开 → 自动续传（断点续传）。
6. 日志页查看/分享/保存导出。

## 5. 回归修复（发布前）：SAF 模式下歌词 .lrc 未被复制

**现象**（用户真机反馈 + 日志 `ncmd-log-20261202-075416.txt`）：

- 设置中已开启"下载歌词"，引擎日志显示 `歌词已保存：...lrc`，但用户选择的 SAF 下载目录中只有 `.mp3`，没有 `.lrc`。
- 日志顺序：`歌词已保存` → `完成下载` → `已标记拷贝完成 id=...，删除暂存文件 2 个`；应用日志只有
  `SafStore: 已保存：...mp3`。

**根因**：下载引擎把 `.lrc` 写在暂存目录（`staging_dir`）中，状态里的 `rel_path` 只描述音频文件；
Kotlin 的 SAF 复制逻辑只复制了音频，随后调用 `mark_copied` 让引擎删除暂存文件（音频 + `.lrc` 共 2 个），
于是歌词在复制前被删除。应用私有目录模式（`in_place=true`）直接把歌词写进最终目录，因此不受影响。

**修复**：

1. 引擎：条目新增 `sidecars` 字段（需要随音频一起复制的相对路径，当前为 `.lrc`），
   在 `get_state` / 持久化恢复中携带；`mark_copied` 会删除音频与全部 sidecar 暂存文件。
   契约已更新（[ENGINE_CONTRACT.md](ENGINE_CONTRACT.md)）。
2. Kotlin：`DownloadController.copyFinishedItems` 先复制音频与全部 sidecars，**全部成功/跳过后**
   才调用 `mark_copied`；任一副属文件复制失败则调用 `mark_copy_failed`，保留暂存文件供重试。
   兼容旧引擎状态（无 `sidecars` 时按 `<音频同名>.lrc` 推断并复制）。
3. 顺带修复日志中暴露的另一个问题：刚点"开始下载"时前台 `autoResumeIfPending()` 误触发
   `resume()`（日志出现 "前台自动续传 … (downloading)" 与重复 "继续下载"），现在轮询进行中不会再触发自动续传。

**验证**（无需真机即可验证核心链路）：

- 引擎测试套件（真实网络）更新并重跑：**PASS=9 FAIL=0**，新增断言：完成条目 `sidecars` 必须包含
  `.lrc` 相对路径、`mark_copied` 后暂存目录为空。
- `scripts/verify.sh` 冒烟测试：开启歌词下载 → 校验 APK 内打包的引擎返回 `sidecars` 含 `.lrc` →
  **模拟 Kotlin SAF 复制流程**（复制音频 + sidecars 到目标目录）→ `mark_copied` → 断言目标目录中存在 `.lrc`。

**APK 构建与验证**：`bash scripts/build.sh assembleDebug` → BUILD SUCCESSFUL；
`bash scripts/verify.sh` 全部通过，冒烟测试实际输出：

```
downloaded: verify/01. Supernova - Laszlo.mp3 5230385 bytes
sidecars  : ['verify/01. Supernova - Laszlo.lrc']
SAF copy ok: 1 lrc files
```

另外，用**用户日志中的同一首歌**（id=26117674《寂寞星球的玫瑰》- G.E.M.邓紫棋，模板
`{title} - {artists}`，SAF 暂存模式 + 歌词开启）复现并验证修复：

```
item: done | rel: 寂寞星球的玫瑰/寂寞星球的玫瑰 - G.E.M.邓紫棋.mp3
          | sidecars: ['寂寞星球的玫瑰/寂寞星球的玫瑰 - G.E.M.邓紫棋.lrc']
mark_copied: {"ok": true}
SAF 目录内容: ['...mp3', '...lrc']
```

真机需复核：重新下载同一歌曲后，SAF 目录应同时出现 `.mp3` 与 `.lrc`；若音频已存在（跳过已存在开启），
仍会补复制缺失的歌词。注意：早期构建已删除的旧歌词无法恢复，需要重新下载对应歌曲。

## 5.1 回归修复（发布前）：SAF 目录中歌词变成 `.lrc.txt`

**现象**（用户真机反馈）：早期构建安装后歌词确实被复制到目标目录了，但文件名是 `xxx.lrc.txt`。

**根因**：不是下载逻辑问题，而是 Android Storage Access Framework 的文件命名规则。
`SafStore.copyToTree` 用 `DocumentFile.createFile(mimeType, "xxx.lrc")` 创建文件；早期构建给 `.lrc`
传的 MIME 是 `text/plain`。AOSP `FileUtils.splitFileName()` 的规则是：
"If the display name doesn't have an extension that matches the requested MIME type, the extension
is regarded as a part of filename and default extension for that MIME type is appended."

`.lrc` 不在 Android `MimeTypeMap` 中（`getMimeTypeFromExtension("lrc")` 返回 null），于是
`mimeTypeFromExt` 回退为默认 MIME `application/octet-stream`，与请求的 `text/plain` 不匹配，
扩展名被当作文件名的一部分，再追加 `text/plain` 的默认扩展名 `txt` → `xxx.lrc.txt`。

**修复**（`core/SafStore.kt`）：

- `.lrc` 改用 `application/octet-stream`（即 `ContentResolver.MIME_TYPE_DEFAULT`）：
  此时 `mimeTypeFromExt` 回退值与请求 MIME 相同，判定为"匹配"，扩展名 `.lrc` 原样保留。
  音频仍保持 `audio/mpeg`/`audio/flac` 等（这些扩展名 MimeTypeMap 认识，不受影响）。
- 兼容旧版：复制同名歌词成功后，若同目录存在早期构建遗留的 `xxx.lrc.txt`，自动删除。
- 版本号：发布版统一为 v1.0.0（versionCode 1）。

**验证**：`bash scripts/build.sh assembleDebug` → BUILD SUCCESSFUL；
`bash scripts/verify.sh` 全部通过（引擎 sidecar、SAF 复制模拟、真实下载冒烟均正常）。
说明：`.lrc` 文件名的最终形态由系统文件提供程序（ExternalStorageProvider）决定，本环境无 Android
运行时无法直接断言，但上述 MIME 规则来自 AOSP `FileUtils.splitFileName` 的公开实现与文档，
且与用户观察到的 `.lrc.txt` 现象完全吻合；请在真机复核。

## 7. 新增功能验证：补充缺失歌词

针对早期构建在 SAF 模式下丢失 `.lrc` 的用户，新增“设置 → 下载 → 补充缺失歌词”：
遍历已下载目录，先用音频标签 comment 中的网易云歌曲 ID（`music.163.com/song?id=`）精确恢复；
无 ID 时用标题/歌手/专辑/时长搜索匹配（高置信度才自动写入）；支持旧 `.lrc.txt` 转换与报告导出。

**引擎接口测试**（`scripts/test_backfill.py`，真实网络，本次实测）：

```
结果汇总：PASS=6  FAIL=0  SKIP=0  总耗时=6.3s
  PASS 01 用户现场下载 + probe_audio（标签恢复 ID/时长）
  PASS 02 fetch_lyrics_by_id（非空歌词）
  PASS 03 去 comment/COMM 后搜索匹配
  PASS 04 仅文件名解析并匹配
  PASS 05 乱造关键词/未达阈值（match:null + candidates）
  PASS 06 错误路径（中文 ok=false）
```

**APK 打包字节码冒烟**（`scripts/verify.sh` 新增第 6 步，从 APK 内解出实际打包的 `.pyc` 运行）：

```
backfill probe: song_id=29732235 id_source=tag duration=326870
backfill search match: id=29732235 score=1.0 lyric_len=63
backfill simulation ok: 2 files in dir
```

即：APK 内打包的引擎可以从“只有音频、没有 .lrc”的目录精确恢复歌曲 ID 并取到歌词；
去掉 comment 标签后仍能通过搜索匹配到同一首歌。Kotlin 侧的 SAF 扫描/写入/进度界面需真机验证。

## 8. 结论

- 源码、构建配置、可安装 APK、自动化测试与文档齐备；APK 内真实打包的 Python 核心
  （pyncm + ncm_engine）已通过真实网络下载验证。
- 受环境限制（无 KVM、无 Android 设备、内存 2GB），未完成端到端真机 UI 验证；
  相关交互代码已按 Android 官方 API 编写并编译通过，风险点见第 4 节。
