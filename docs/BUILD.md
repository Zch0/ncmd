# 构建环境说明

本工程已在**无 root、2 核 / 2GB RAM 的 Linux 容器**中完整构建通过。开发/验证环境使用放在
仓库 `toolchain/` 下的便携工具链（体积约 7GB，按 `.gitignore` **不入库**）；
公开克隆后请按下文“手动安装工具链”准备 JDK/SDK/Gradle，`scripts/build.sh` 会自动回退。

## 组件清单

| 组件 | 版本 | 位置（本地便携工具链，未入库） |
|---|---|---|
| JDK | OpenJDK 17.0.21（Ubuntu 22.04/24.04 包解压） | `toolchain/jdk17/usr/lib/jvm/java-17-openjdk-amd64` |
| Android SDK command-line tools | latest (13114758) | `toolchain/android-sdk/cmdline-tools/latest` |
| Android SDK Platform | android-35 | `toolchain/android-sdk/platforms/android-35` |
| Android Build-Tools | 35.0.0（AGP 8.7.3 也可能自动安装 34.0.0） | `toolchain/android-sdk/build-tools/35.0.0` |
| Platform-Tools | 37.0.3 | `toolchain/android-sdk/platform-tools` |
| Gradle | 8.13 | `toolchain/gradle-8.13` |
| Python（构建机，用于 Chaquopy pip/字节码编译） | 3.14（与应用内 Python 大版本一致） | 系统 `python3` |

> Chaquopy 要求构建机 Python 的 **major.minor 与应用内 Python 版本一致**（本工程为 3.14）。
> 如果你的构建机没有 Python 3.14，可改 `app/build.gradle.kts` 中 `chaquopy.defaultConfig.version`
> 为构建机已有版本（3.10–3.15），或安装对应 Python。

## 快速复现（Linux）

```bash
# 1. 环境变量（存在 toolchain/ 时使用便携工具链，否则沿用系统 JDK/SDK）
source scripts/toolchain-env.sh

# 2. 构建
bash scripts/build.sh assembleDebug
# 产物：android-app/app/build/outputs/apk/debug/app-debug.apk
```

`scripts/toolchain-env.sh` 在检测到 `toolchain/` 时会把 `HOME`、`GRADLE_USER_HOME`、
`ANDROID_USER_HOME` 指向仓库内可写目录，避免在沙箱/受限环境中因 `~/.gradle` 不可写而失败；
没有 `toolchain/` 时不会覆盖系统环境变量。

## 首次构建会下载什么

1. AGP 8.7.3、Kotlin 2.0.21、Chaquopy 17.2.0、AndroidX/Material 依赖（Maven）。
2. Chaquopy 的 Python 3.14 Android 运行时（arm64-v8a）。
3. pip 包：`requests`、`mutagen`、`tqdm`、`coloredlogs`（纯 Python）。
4. 约需 1–2GB 磁盘；本机 2GB 内存 + swap 下首次构建约 20–40 分钟，增量构建 1–3 分钟。

## 手动安装工具链（不依赖本机 `toolchain/`）

1. 安装 JDK 17（`JAVA_HOME`）。
2. 安装 Android SDK，并安装：
   ```bash
   sdkmanager --install "platform-tools" "platforms;android-35" "build-tools;35.0.0"
   yes | sdkmanager --licenses
   ```
3. 安装 Gradle 8.13，或将 `android-app/gradle/wrapper/gradle-wrapper.properties` 中的
   `distributionUrl` 改为可访问的镜像（当前指向腾讯云镜像）后使用 `./gradlew`。
4. 设置 `local.properties`：
   ```
   sdk.dir=/path/to/android-sdk
   ```
5. `bash scripts/build.sh assembleDebug`。

## 常见问题

- **`~/.gradle` 或 `~/.android` 不可写**：执行 `source scripts/toolchain-env.sh`，
  或自行设置 `GRADLE_USER_HOME`、`ANDROID_USER_HOME`、`HOME`。
- **下载 Python 运行时/pip 很慢或失败**：Chaquopy 构建阶段需要访问 PyPI 与 Chaquopy 的
  Maven 仓库；可配置代理或重试（失败的下载会缓存，重跑会继续）。
- **`gradle.properties` 不做本机路径绑定**：仓库内 `gradle.properties` 只放内存/并行度参数；
  受限环境（如沙箱 HOME 不可写）所需的 `user.home` 由 `scripts/toolchain-env.sh` 在检测到
  `toolchain/` 时通过 `JAVA_TOOL_OPTIONS` 注入，普通机器/CI 不受影响。
- **AGP 自动安装 Build-Tools 34**：工程已固定 `buildToolsVersion = "35.0.0"`；
  若仍触发自动安装，说明 Gradle 使用了缓存的旧配置，清理 `android-app/.gradle` 后重试。
- **内存不足（OOM / 极慢）**：`gradle.properties` 已针对 2GB 机器调低堆内存
  （Gradle 768m / Kotlin 512m）。内存更大的机器可调高 `org.gradle.jvmargs`。

## 自动构建与发布（GitHub Actions）

仓库自带工作流 [`.github/workflows/release.yml`](../.github/workflows/release.yml)：

- 推送 `v*` 标签（标签必须与 `versionName` 一致）→ 自动构建 **debug + release** 两个 APK，
  并创建/更新 GitHub Release；
- Actions 页面手动 `Run workflow` → 构建并上传 artifact（可关闭 Release，只验证构建）。

工作流环境：`ubuntu-latest` + JDK 17（temurin）+ Python 3.14（`setup-python`，Chaquopy 要求构建机
Python 与内置版本 major.minor 一致）+ Android SDK 35（`platforms;android-35`、`build-tools;35.0.0`）
+ Gradle 8.13（`gradle/actions/setup-gradle`，带缓存）。构建前写入 `android-app/local.properties`
的 `sdk.dir`，然后分别调用 `scripts/build.sh assembleDebug` 与 `scripts/build.sh assembleRelease`
（有 `toolchain/` 用便携工具链，否则用 `PATH` 中的 `gradle`，再回退 `gradlew`）。

发布新版本：

```bash
# 1. 修改 android-app/app/build.gradle.kts 中的 versionCode / versionName
# 2. 提交
git commit -am "release: v1.0.1"
# 3. 打标签并推送（工作流自动构建并发布 Release）
git tag -a v1.0.1 -m "v1.0.1"
git push origin main v1.0.1
```

Release 资产为两个 APK（可直接安装）与各自的 `.sha256`：

- `NCMDownloader-<版本>-release.apk`：release 构建（非 debuggable，推荐日常使用）；
- `NCMDownloader-<版本>-debug.apk`：debug 构建（可调试）。

两个变体使用同一签名密钥，可互相覆盖安装。默认签名为仓库内测试签名
（`android-app/app/signing/ncmd-test.jks`，口令 `ncmdtest123`，仅用于测试分发）。如需正式签名，
在 GitHub 仓库 Secrets 中配置 `NCMD_KEYSTORE_BASE64`（keystore 的 base64）、
`NCMD_KEYSTORE_PASSWORD`、`NCMD_KEY_ALIAS`、`NCMD_KEY_PASSWORD`，工作流会自动解码并传给 Gradle。

## 签名与发布

debug / release 两个构建类型默认都使用仓库内测试签名 `android-app/app/signing/ncmd-test.jks`
（`ncmdtest123`），产物均可直接 `adb install`，且各版本签名一致、可覆盖升级。

如需使用自己的正式签名，用环境变量覆盖即可（无需改代码）：

```bash
export NCMD_KEYSTORE_FILE=/path/to/release.jks
export NCMD_KEYSTORE_PASSWORD=***
export NCMD_KEY_ALIAS=your-alias
export NCMD_KEY_PASSWORD=***
bash scripts/build.sh assembleRelease
```

```bash
keytool -genkeypair -v -keystore ncmd.jks -alias ncmd -keyalg RSA -keysize 2048 -validity 10000
# 在 app/build.gradle.kts 配置 signingConfigs 后：
bash scripts/build.sh assembleRelease
```
