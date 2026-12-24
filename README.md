# NCM 下载器（pyncm Android）

[![Build & Release APK](https://github.com/Zch0/ncmd/actions/workflows/release.yml/badge.svg)](https://github.com/Zch0/ncmd/actions/workflows/release.yml)

> 仓库：<https://github.com/Zch0/ncmd>

## VIBE CODING WARNING!!!

一个以 [pyncm](https://github.com/mos9527/pyncm)（本仓库内置 `pyncm/` 源码）为核心的 Android 网易云音乐下载器：
**Kotlin 原生 Material 3 界面 + Chaquopy 内嵌 Python，直接调用 pyncm 完成登录、解析与下载**。

> 仅供个人学习研究与备份自己的音乐库使用，请支持正版音乐。下载内容版权归原权利人所有。

## 下载安装

- 直接下载：到 [Releases](https://github.com/Zch0/ncmd/releases) 下载最新版本
  （Android 8.0+，arm64-v8a / x86_64）：
  - `NCMDownloader-<版本>-release.apk`：release 构建（非 debuggable），**推荐日常使用**；
  - Release 同时附带 `.sha256` 校验文件。CI 仅自动构建 release 变体（debug 可按需本地构建）。
- 或从源码自行构建（见下文「构建」）。

> Release 中的 APK 由 GitHub Actions 在推送 `v*` 标签时自动构建并发布（默认使用仓库内测试签名，
> 仅供测试与个人使用；详见「自动构建与发布」）。

## 功能

- **Cookie 登录（傻瓜式）**：App 内打开网易云网页，登录成功后自动抓取 `MUSIC_U` Cookie；也支持手动粘贴 Cookie。
- **主页（链接下载）**
  - 账号状态：昵称、UID、VIP 状态（黑胶VIP/音乐包/非VIP）、头像。
  - 链接输入框：支持网易云 App 分享文本、网页链接、纯 ID；歌曲 / 歌单 / 专辑 / 歌手 / 用户。
  - 解析后弹窗确认资源信息，并将完整曲目加入“下载列表”（与搜索歌曲统一）。
  - 下载进度：总进度、成功/失败/跳过统计、实时速度与剩余时间；**可展开查看逐曲进度**。
  - 下载位置：应用私有目录（默认，无需授权）或系统文件选择器选择的任意文件夹（含 SD 卡）。
  - 新手指引与首次使用引导。
- **应用内搜索与试听**
  - 顶部菜单分为「链接下载」「搜索歌曲」「下载列表」三项入口。
  - 搜索歌曲/歌手/专辑，结果展示封面、歌名、歌手、专辑、时长与 VIP 标记；支持上滑分页加载。
  - 封面上的播放按钮可在线试听（MediaPlayer），底部提供可拖动进度条与播放/暂停/关闭。
  - 每首歌后的复选框可加入/移出统一下载列表。
- **统一下载列表**
  - 搜索勾选的单曲与 URL 解析的歌单/专辑/单曲等共用同一列表，持久化保存（重启/更新不丢失）。
  - 可查看、移出、清空、拖动排序；点击「开始下载」后创建统一下载任务。
  - 列表条目在下载完成（或部分成功）后自动移出已成功歌曲，失败/取消的条目保留便于重试。
- **补充缺失歌词**：设置 → 下载 → “补充缺失歌词”。遍历已下载目录，通过音频标签中
  的网易云歌曲 ID（默认写入 comment）精确恢复歌词；无 ID 时用标题/歌手/专辑/时长搜索匹配
  （高置信度才写入）；并可把旧版遗留的 `xxx.lrc.txt` 转换为 `xxx.lrc`。
- **设置**（分类 + 搜索）
  - 账号：登录/重新登录/手动 Cookie/退出登录/刷新状态。
  - 下载：保存位置、6 档音质、并发数、命名模板、歌词、音频标签、封面、歌单子目录、重试次数、跳过已存在、自动续传、仅 WiFi。
  - 保活：电池优化白名单、通知权限、下载时屏幕常亮。
  - 日志与调试：日志级别、查看/导出/清空日志、`force_http`、`X-Real-IP`、网络诊断、引擎版本、重置设置。
  - 关于与帮助。
- **日志**：合并 Python 引擎与应用日志，分级着色，自动刷新，支持分享与保存导出。
- **保活与续传**
  - 前台服务（`dataSync`）+ `WakeLock` + 常驻通知（含暂停/继续/取消按钮）。
  - 电池优化白名单一键申请入口。
  - 下载写 `.part` 临时文件 + HTTP Range 续传；进程被杀后重新打开 App 可继续未完成任务。
- **音频处理**：基于 pyncm 自动打标签（mutagen，MP3/FLAC/M4A/OGG）、下载 `.lrc` 歌词
  （SAF 模式下歌词与音频一起复制到目标目录）。

## 技术栈

| 层 | 技术 |
|---|---|
| UI | Kotlin 2.0 + AndroidX + Material 3（XML/ViewBinding，minSdk 26 / targetSdk 35） |
| 下载核心 | Python 3.14（Chaquopy 17.2 内嵌） + pyncm 1.8.1（工作区源码，构建时同步） |
| 桥接 | `ncm_engine.py`（唯一桥接模块，JSON 协议，见 [docs/ENGINE_CONTRACT.md](docs/ENGINE_CONTRACT.md)） |
| 后台 | 前台服务 + WakeLock + 通知（暂停/继续/取消） |
| 存储 | 应用私有目录 / SAF（`DocumentFile`，支持 SD 卡） |
| 构建 | Gradle 8.13 + AGP 8.7.3 + Chaquopy 17.2.0 |

## 目录结构

```
pyncm/                      # 核心：pyncm 源码（工作区已有，未修改）
android-app/                # Android 工程
  app/src/main/
    java/com/ncmd/downloader/
      core/                 # EngineBridge / DownloadController / SettingsStore / SafStore / AppLog ...
      model/                # 引擎 JSON 对应的数据模型
      service/              # 前台下载服务、通知
      ui/                   # 主页、设置、日志、网页登录、帮助
    python/
      ncm_engine.py         # Kotlin <-> pyncm 桥接（契约见 docs/ENGINE_CONTRACT.md）
      pyncm/                # 构建时由 scripts/sync-pyncm.sh 从 pyncm/ 同步
    res/                    # 布局/主题/图标
  gradle/, gradlew          # Gradle wrapper
scripts/
  build.sh                  # 一键构建 debug APK
  sync-pyncm.sh             # 同步 pyncm 源码到 Android 工程
  test_engine.py            # Python 引擎自动化测试（真实网络）
  toolchain-env.sh          # 本机便携 JDK/SDK/Gradle 环境变量
docs/
  ENGINE_CONTRACT.md        # Kotlin <-> Python JSON 契约
  ENGINE_NOTES.md           # 引擎实现说明与测试记录
  ARCHITECTURE.md           # 架构与数据流
  BUILD.md                  # 构建环境说明
toolchain/                  # 便携 JDK 17 / Android SDK / Gradle（不入版本库）
```

## 构建

### 方式一：命令行构建

需要 JDK 17、Android SDK（Platform 35 / Build-Tools 35.0.0）、Gradle 8.13；
构建机 Python 需与 Chaquopy 版本一致（本工程为 3.14）。详见 [docs/BUILD.md](docs/BUILD.md)。

```bash
git clone https://github.com/Zch0/ncmd.git && cd ncmd
bash scripts/build.sh assembleDebug
# 产物：android-app/app/build/outputs/apk/debug/app-debug.apk
```

> 本仓库开发/验证环境使用 `toolchain/` 下的便携工具链（体积大，未入库）；`scripts/build.sh`
> 会优先使用它，否则回退到系统 `gradle` 或 `android-app/gradlew`。

### 方式二：Android Studio

用 Android Studio 打开 `android-app/` 目录，等待 Gradle 同步后直接运行/构建。
需要：JDK 17、Android SDK Platform 35、Build-Tools 35.0.0。首次构建会自动通过 pip 安装
`requests / mutagen / tqdm / coloredlogs` 并打包 Python 运行时（需要网络）。

### 安装

```bash
adb install -r android-app/app/build/outputs/apk/debug/app-debug.apk
```

- 支持 **arm64-v8a**（真机）与 **x86_64**（模拟器）；Python 3.12+ 仅提供 64 位运行时。
- Android 8.0（API 26）及以上。

## 自动构建与发布（GitHub Actions）

- 工作流：[`.github/workflows/release.yml`](.github/workflows/release.yml)
- 触发方式：
  - 推送版本标签（如 `v1.1.0`）→ 自动构建并发布 Release；
  - Actions 页面手动 `Run workflow`（可选是否发布 Release，关闭时只上传 artifact）。
- 流程：JDK 17 + Python 3.14 + Android SDK 35 → `assembleRelease`（仅 Release 自动构建）→
  校验（包名 / 版本 / minSdk / 内嵌 Python 资产 / 签名 / 非 debuggable）→
  上传 artifact → 创建 Release（附 release APK 与 `.sha256`）。
- 发布新版本：修改 `android-app/app/build.gradle.kts` 中的 `versionCode`/`versionName` 并提交，
  再打与 `versionName` 一致的标签：

  ```bash
  git tag -a v1.0.1 -m "v1.0.1"
  git push origin v1.0.1
  ```

  标签与 `versionName` 不一致时工作流会直接失败（避免发布错版本）。
- 签名：默认使用仓库内测试签名 `android-app/app/signing/ncmd-test.jks`（保证各版本签名一致、
  可覆盖安装，仅用于测试/个人使用）。如需正式签名，在仓库 Secrets 配置
  `NCMD_KEYSTORE_BASE64`、`NCMD_KEYSTORE_PASSWORD`、`NCMD_KEY_ALIAS`、`NCMD_KEY_PASSWORD`，
  工作流会自动解码并传给 Gradle（本机也可用同名环境变量覆盖）。

## 首次使用

1. 打开 App → 点击「登录网易云账号」→ 在网页中登录（推荐扫码）→ 自动抓取 Cookie 返回。
2. 在设置中确认「保存位置」（可点「更改」用系统选择器选 SD 卡目录）与音质。
3. 打开「设置 → 保活」，把 App 加入电池优化白名单，避免后台下载被系统杀掉。
4. 从网易云音乐 App 复制歌曲/歌单分享链接 → 粘贴到主页输入框 → 「开始下载」→ 确认名称后开始。
5. 下载中可展开进度卡片查看逐曲进度；通知栏可暂停/继续/取消。

## 交付物

- 可安装 APK：从 [Releases](https://github.com/Zch0/ncmd/releases) 下载（CI 自动构建 release 变体）；
  本地构建产物在 `android-app/app/build/outputs/apk/{debug,release}/`
  （按 `.gitignore` 不入库）
- 源码：`android-app/`（Kotlin UI + Python 引擎）、`pyncm/`（内置 pyncm 源码）、
  `scripts/`、`docs/`
- 验证脚本：`scripts/verify.sh`（APK 元信息/签名/内嵌 Python 资产/真实下载冒烟测试）
- 测试报告：[docs/TEST_REPORT.md](docs/TEST_REPORT.md)

## 测试与验证

测试脚本需在 Python 3.10+ 桌面环境运行，先安装依赖：
`pip install -r scripts/requirements-dev.txt`。脚本会自动切换到 vendored 源目录，
可在仓库任意目录执行。

- **Python 引擎（真实网络）**：

```bash
python3 scripts/test_engine.py
```

  覆盖：初始化/配置、链接解析（歌单/单曲/专辑/歌手/用户）、无效 Cookie、匿名下载免费歌曲
  （标签+歌词+SAF 暂存）、断点续传（sha256 一致性）、暂停/恢复、取消清理、错误路径、进程级恢复、
  搜索与单曲试听地址、统一下载列表任务（kind=list）。
  当前结果：**11/11 通过**（含新增搜索/试听与统一下载列表用例，详见 [docs/ENGINE_NOTES.md](docs/ENGINE_NOTES.md)）。

- **补充歌词接口测试**：

```bash
python3 scripts/test_backfill.py
```

  覆盖：用户现场文件标签恢复歌曲 ID、按 ID 取歌词、去 comment 后搜索匹配、仅文件名解析匹配、
  低置信度/无匹配、错误路径。当前结果：**6/6 通过**。

- **构建与 APK 验证**：`bash scripts/build.sh assembleDebug` 生成 APK；
  `bash scripts/verify.sh` 自动校验包名/版本/minSdk/targetSdk/启动 Activity/ABI/签名/权限，
  检查 APK 内 `assets/chaquopy/` 的 Python 运行时与依赖，并**从 APK 中提取打包后的 `.pyc`**
  用桌面 CPython 3.14 做一次真实解析+下载冒烟测试。

- **真机验证**：需要实际 Android 设备安装后验证 WebView 登录抓 Cookie、SAF 选目录、前台服务保活
  与断点续传。构建环境无 Android 运行时，未做真机运行验证（如实说明）。

## 更新记录

- **v1.1.1**（2026-12-24）：修复日志页自动回弹到底部的问题（versionCode 3）。
  - 仅在日志列表位于底部时自动滚动；向上翻阅后保持阅读位置。
  - 新增右下角向下箭头按钮，仅在未处于底部时显示，点击滚动到最新日志行。

- **v1.1.0**（2026-12-24）：应用内搜索、试听与统一下载列表（versionCode 2）。
  - 新增搜索页：Cloudsearch 搜索歌曲，展示封面/歌名/歌手/专辑/时长/VIP；封面播放按钮在线试听，
    底部可拖动试听进度条；每曲复选框加入统一下载列表。
  - 新增统一下载列表页：搜索歌曲与 URL 解析的歌单/专辑/单曲统一加入，持久化保存，
    支持移出/清空/拖动排序，开始下载完成后自动移出成功条目。
  - 主页菜单拆分「链接下载」「搜索歌曲」「下载列表」；URL 解析改为将完整曲目加入下载列表。
  - 引擎新增 `search_songs` / `get_play_url` / `start_download(kind=list)`，`resolve_link` 支持完整曲目。
  - CI/CD 改为仅自动构建并发布 release APK。

- **v1.0.0**（2026-12-02）：首次公开发布（versionCode 1）。
  - 核心链路：Chaquopy 内嵌 Python + pyncm 完成登录、解析、下载、打标签、歌词；Kotlin
    Material 3 界面。
  - 功能：Cookie 登录（网页登录自动抓取）、主页链接解析（歌曲/歌单/专辑/歌手/用户）、
    下载前名称确认、逐曲进度、SAF 目录（含 SD 卡）选择、分类可搜索设置、日志查看/导出、
    前台服务保活与断点续传、补充缺失歌词工具。
  - 发布前修复：SAF 模式下 `.lrc` 未随音频复制（新增 `sidecars` 机制）；SAF 创建歌词文件
    被系统追加 `.txt`（`.lrc` 改用 `application/octet-stream`）；自动续传重复触发。
  - 发布：Release 页面同时提供 debug 与 release 两个 APK（同一测试签名，可覆盖安装）。

## 已知限制

- 音质受账号权限限制：无损/Hi-Res/母带需要对应 VIP；匿名会话对 VIP 歌曲可能只得到试听片段。
- 网易云 API 可能风控/限流（尤其匿名会话）；下载失败条目保留 `.part`，可继续任务重试。
- Android 15+ 对 `dataSync` 类型前台服务有每日时长限制；超长任务建议分批下载。
- 下载位置为 SAF 目录时采用「先写应用暂存目录，再复制到目标目录」的方式：需要目标目录写权限，
  复制阶段会短暂占用应用存储；断点续传依赖暂存目录中的 `.part` 文件。
- 仅提供 WebView Cookie 登录方式（按需求），不实现账号密码/手机验证码登录。
- 本仓库的构建/验证环境无 Android 设备、无 KVM（详见 [docs/TEST_REPORT.md](docs/TEST_REPORT.md)）：
  APK 与 APK 内打包的 Python 核心已通过自动验证，但 WebView 登录、SAF/SD 卡、前台服务保活等
  **UI 交互仍需在真机上最终确认**；可运行 `scripts/emulator-smoke.sh` 做端到端冒烟。

## 许可

- 本项目自身代码用于学习交流。
- `pyncm/` 遵循其原仓库许可证（见 [pyncm/LICENSE](pyncm/LICENSE)）。
- 网易云音乐相关商标、音频内容版权归网易云音乐及权利人所有。
