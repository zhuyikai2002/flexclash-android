# FlexClash 项目长期记忆

## 项目定位
FlexClash Android 版：Kotlin + Jetpack Compose 原生 UI，网络内核为 `github.com/metacubex/mihomo`（Go），
经 `gomobile bind` 编译为 `libclash.aar` 与宿主**同进程**运行。

## 工作模式：文档驱动
**唯一架构权威** = `/Users/rik/flexclash/FLEXCLASH_ANDROID_BLUEPRINT.md`
- 铁律：写代码 / 重构 / 执行构建命令前，必须先查蓝图。冲突以蓝图为准；需调整则**先改蓝图再改代码**。
- 重大取舍必须在蓝图 §10 新增 ADR，不得只改正文。

## 技术红线（Guardrails）
- G-1 纯原生 UI，禁 WebView / Flutter / RN。
- G-2 内核同进程，禁独立守护进程。
- G-3 禁 Fork mihomo 源码，只用公开 API。
- G-4 沙盒路径由 Kotlin 传 `context.filesDir.absolutePath`，Go 侧 `constant.SetHomeDir` 落基准。
- G-5 `Stop()` 用「空配置降级法」，不用上游 `Shutdown`。

## 环境基线（macOS 26.2 / Apple M4 arm64）—— M0 已达成
- Go 1.27.2 @ `/opt/homebrew/bin/go`；GOPATH=`/Users/rik/go`；GOPROXY=`https://goproxy.cn,direct`
- **Homebrew 不可用**（`sandbox-exec` 嵌套冲突）→ 一律用官方直链下载安装
- JDK 17 = Temurin 17.0.20.1 @ `~/.jdks/temurin-17`（Gradle 必须用它，勿用系统 JDK 24 / JBR 25）
- Android SDK @ `~/Library/Android/sdk`（cmdline-tools 19.0 / platform-tools / build-tools 36.0.0 / platforms android-36）
- NDK **28.2.13676358** @ `~/Library/Android/sdk/ndk/28.2.13676358`
- mihomo **v1.19.32**（`go-core/go.mod`，已锁死勿用 @Alpha）
- 环境自检：`bash scripts/doctor.sh`（应 19/0 全绿）

## 已知坑（勿重复踩）
- `raw.githubusercontent.com` 沙箱下不可达 → 一律用 `cdn.jsdelivr.net/gh/<owner>/<repo>@<ref>/<path>`
- **Apple Silicon 上 NDK 只有 `darwin-x86_64`，没有 darwin-arm64**；gomobile `archNDK()` 就是找 x86_64
  （x/mobile `cmd/gomobile/env.go:523-544`，r24+ 该目录是 universal 二进制）。检查 darwin-arm64 = 假阴性
- gomobile 生成的类 FQN = `com.flexclash.core.mobile.Mobile`（Go 包名 `mobile` 变二级包），不是 `com.flexclash.core.Mobile`
- Go 1.24+ 下 gomobile 要求 `go get -tool golang.org/x/mobile/cmd/gobind`，否则拒绝 bind
- `executor.Shutdown()` 只关 TUN，不关入站监听 → 不能当停机用
- `dialer.DefaultSocketHook` 不覆盖 → VpnService 模式无限回环
- gomobile 导出函数必须 `defer recover()` 包 panic，否则 JNI 边界 panic 直接杀进程
- `constant.SetHomeDir` 是无锁裸赋值（写包级全局 `Path`）→ 只能调一次，已用 `sync.Once` 封住
- **不要在 shell 脚本运行期间编辑它** —— bash 增量读取会执行错位

## 构建
- 内核：`bash scripts/build-core.sh`（`--single-abi` 冒烟）→ `android/app/libs/libclash.aar`（76MB / 3 ABI / 约60秒）
- APK：`bash scripts/build-apk.sh [--clean] [--lint]` → `android/app/build/outputs/apk/debug/app-debug.apk`
- 环境：`source scripts/env.sh`
- 自检：`bash scripts/doctor.sh`（应 19/0 全绿）

## Android 侧版本矩阵（M2 实测锁定，蓝图 §7.1 为准）
- Gradle **9.8.1** / AGP **9.4.1** / Kotlin **2.4.21** / Compose BOM **2026.09.00**
- compileSdk=targetSdk=**37** / minSdk=**26** / coroutines 1.11.0
- **AGP 9.0 起 Kotlin 支持内置**，`org.jetbrains.kotlin.android` 插件必须移除（否则构建直接失败）；
  Compose 编译器插件仍保留。`kotlin { compilerOptions { … } }` 由 AGP 自带 DSL 提供。
- **compileSdk 必须 ≥ 37**（androidx compose-ui 1.12.x / core-ktx 1.19.x 硬性要求）

## Gradle 网络（本机必配）
Gradle 的 JVM 不读 HTTP_PROXY/HTTPS_PROXY，直连境外仓库 TLS 握手失败；
dl.google.com 对部分 AGP 传递依赖返回 404。`settings.gradle.kts` 已固化：
阿里云 google 镜像 + 腾讯云 public 镜像 + 阿里云 gradle-plugin + `applyProxyFromEnv()`。

## 当前状态
- **V1.0 STABLE 封板**（2026-10-10，commit `4c3a2c5`，48 文件 / 4716 行）
- M0–M5 全部完成，M5 TUN/VPN 已通过模拟器验收
- 编译内核**必须**用 `-tags "with_gvisor cmfa"`，缺 cmfa 则 TUN 必失败（ADR-009）
- 已知限制：gVisor 无法回写 ICMP echo reply → **ping 不通**，TCP/UDP 正常

## M5 fd 所有权铁律（勿改）
```kotlin
val fd = ParcelFileDescriptor.dup(pfd.fileDescriptor).detachFd()  // 三件事一次做完
```
- 不 `detachFd()` → Java 仍持有所有权，Go 裸 close 后 **fdsan SIGABRT 杀进程**
- `detachFd()` 在 API36 桩中返回 **int**（不是 FileDescriptor）
- `android.system.Os` 只有 `close(FileDescriptor)`，**没有** `close(int)`
- 失败路径用 `ParcelFileDescriptor.adoptFd(fd).close()`（API 30+）

## 调试陷阱（本机）
- shell 的 `grep`/`cat` 被沙箱 shim 拦截会**静默无输出** → 改用 Read/Grep 工具
- `toybox nc` **不支持 `-z`**，误用会以为"没发包"
- 验证隧道前**务必做对照实验**（先确认无 VPN 时外网可达），否则会把"环境无网"当成"隧道故障"
- 加 `cmfa` 标签会使 Go 构建缓存失效 → 触发数GB 全量重编译，磁盘不足会直接失败
- **内存实测（release）**：PSS 71.5MB（Code 41.3MB 主导 / Native 11.1MB / Java 2.2MB）；
  debug 时 157MB。阈值：PSS ≤ 80MB 且堆 ≤ 20MB。8 分钟后台漂移仅 0.5%，无泄漏。
- **`.so` 已彻底 strip**（`-s -w` 一直生效，nm 符号数 0）。72MB 是真实代码体积，
  别再试图 strip；要瘦只能走 **ABI split / App Bundle**。
- `signingConfigs["internal"]` 复用 `~/.android/debug.keystore`，保证 release 可安装验收。

## 磁盘
Go 构建缓存（`~/Library/Caches/go-build`）约 4.5GB，是隐形大户。
若磁盘吃紧且无需重编 Go，`go clean -cache` 可立即释放。

## 模拟器（M3/M4 验收用，可复用）
- AVD `flexclash36`（API 36 / arm64-v8a / pixel_6），系统镜像 `system-images;android-36;default;arm64-v8a`
- 启动：`emulator -avd flexclash36 -no-window -no-audio -no-boot-anim -no-snapshot-load -gpu swiftshader_indirect -port 5554`
  **必须用受管后台任务**，`nohup &` 会随 shell 退出被连带杀掉
- 屏幕 1080x2400；启停按钮中心 **(540,749)**（稳妥做法是用 `uiautomator dump` 动态取 bounds，勿硬编码）
- 验证端口：`adb shell ss -ltn | grep 7890`（可用）
- **Go 侧日志不进 logcat 的 `Go` tag**，验证日志链路要看 UI 面板
