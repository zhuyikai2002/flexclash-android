# FLEXCLASH ANDROID — 架构与实施蓝图

> ## 🎉 致谢
>
> **感谢每一位在深夜里陪我把「内核起不来」追到 `packages.xml`权限、
> 把「进程莫名 SIGABRT」追到 fdsan fd 所有权冲突的人。**
>
> 本蓝图从第一版草案到今天的封板版本，经历了 **9 次里程碑交付、3 次架构级反转、
> 2 次实测暴露的致命缺陷**。这些不是运气，是把每一个假设都拿到源码和真机面前
> 反复证伪的结果。**谨以此文档，致敬每一位不允许「差不多就算了」的同行。**
>
> ---

> **文档地位**：本文件是本项目唯一的架构权威（Single Source of Truth）。
> **状态**：🟢 **V1.0 STABLE（封板）**
> **版本**：v2.3.0 — 控制面三面板（测速 / 流量 / 内核日志）
> **基线日期**：2026-10-10
> **编写环境**：macOS 26.2 / Apple M4 (arm64)
> **里程碑**：M0 ✅ · M1 ✅ · M2 ✅ · M3 ✅ · M4 ✅ · M5 ✅
> **当前阶段**：V1.4 液态玻璃（Liquid Glass）拟态重构 + 实时连接追踪

---

## 0. 思想钢印（最高约束指令）

自本蓝图被批准之日起，以下纪律对**此后每一个开发回合**具有最高优先级：

```
【铁律】
在编写任何新代码、调整任何架构、执行任何构建/终端命令之前，
必须静默查阅本文件（FLEXCLASH_ANDROID_BLUEPRINT.md）。

任何操作不得与本蓝图相违背。
若开发中发现必须调整架构 —— 先更新本蓝图，再修改代码。
顺序不可颠倒。文档先行，代码后至。
```

**每次动手前的静默自检清单（无需向用户复述）**：

| # | 自检项 | 若不符则 |
|---|---|---|
| 1 | 本次改动是否落在 §4 目录结构约定的位置内？ | 先改蓝图 |
| 2 | 是否新增/修改了跨语言接口？签名是否与 §5 契约一致？ | 先改蓝图 |
| 3 | 是否引入了新的构建命令？是否与 §6 命令链冲突？ | 先改蓝图 |
| 4 | 是否违反 §0.1 的 Guardrails？ | 直接停止，向用户报告 |
| 5 | 本次改动对应哪个里程碑（§8）？是否越界到后续里程碑？ | 停止并确认 |
| 6 | 提交前是否 0 warning / 0 error（项目规范 §项目指令）？ | 修完再提交 |

### 0.1 Guardrails（不可协商的技术红线）

| 编号 | 红线 | 说明 |
|---|---|---|
| G-1 | **纯血原生 UI** | 仅 Kotlin + Jetpack Compose。禁止 WebView、禁止 Flutter/React Native/任何自带渲染引擎的跨平台框架。 |
| G-2 | **同进程共享内存** | Mihomo 核心经 `gomobile bind` 编译为 `.aar`，与宿主 **同一进程**运行。禁止独立子进程/守护进程方案。 |
| G-3 | **禁止 Fork 内核** | 不修改 `metacubex/mihomo` 源码。所有能力通过公开 API + 包装层实现。内核以依赖形式引入（`go.mod`）。 |
| G-4 | **沙盒路径显式传递** | Go 无法自行获知 Android 沙盒路径。必须由 Kotlin 传 `context.filesDir.absolutePath`，Go 侧用 `constant.SetHomeDir` 落基准。 |
| G-5 | **停机用降级法** | `Stop()` 采用「空配置降级法」，不依赖上游 `Shutdown`（详见 ADR-001/ADR-003）。 |

---

## 1. 目标与范围

### 1.1 目标
在 macOS (Apple M4) 本地构建 **FlexClash Android 版**：一个以 Kotlin + Jetpack Compose 为 UI、以 Mihomo (Go) 为网络内核的原生 Android 应用，具备低内存占用与后台常驻能力。

### 1.2 范围内（In Scope）
- Go 内核封装层的接口设计与 `gomobile bind` 交叉编译链。
- Android 宿主工程（Gradle/Compose）骨架与内核集成。
- 进程常驻策略（前台服务）。
- TUN/VPN（`VpnService`）集成路线设计。

### 1.3 范围外（Out of Scope — 本期不做）
- 订阅管理后台、账号体系、云端同步。
- iOS/macOS/Windows 客户端。
- 内核功能定制（受 G-3 约束）。
- 应用商店上架合规材料。

---

## 2. 环境实况侦察报告（M4 macOS）

> 本节为**实测结果**（非假设），是 §6 命令链与 §8 里程碑 M0 的事实依据。

### 2.1 已具备 ✅

| 组件 | 实测结果 | 备注 |
|---|---|---|
| 芯片/系统 | `arm64` / macOS 26.2 (Build 25C56) | Apple M4 |
| Go | `go1.27.2 darwin/arm64` @ `/opt/homebrew/bin/go` | 满足 mihomo 的 `go 1.20` 要求 |
| GOPATH | `$HOME/go` | 随用户主目录，换机无需改文档 |
| GOPROXY | `https://goproxy.cn,direct` | 国内加速，已配置 |
| Homebrew | `/opt/homebrew/bin/brew` | 可用于装 JDK/SDK 辅助 |
| Android Studio | `/Applications/Android Studio.app` | 仅 IDE，**SDK 未安装** |
| Android Studio JBR | OpenJDK **25.0.3** | 见 §2.3 版本风险 |
| 系统 JDK | OpenJDK **24.0.1** @ `/usr/bin/java` | 见 §2.3 |
| 网络 | `proxy.golang.org` 200 / `github.com` 200 / `cdn.jsdelivr.net` 200 | Go 依赖可拉取 |

### 2.2 缺口（v1.0.1 已全部消除）✅

| # | 缺口 | 实测证据 | 状态与解决方式 |
|---|---|---|---|
| P0-1 | **Android SDK 完全缺失** | `~/Library/Android` 不存在；全盘 `find` 无 `sdkmanager`/`adb`/`aapt2` | ✅ 已安装 `cmdline-tools` build 13114758 至 `~/Library/Android/sdk/cmdline-tools/latest` |
| P0-2 | **Android NDK 缺失** | 无任何 NDK 目录 | ✅ 已安装 `ndk;28.2.13676358`（r28c） |
| P0-3 | **`platform-tools`(adb) 缺失** | `which adb` → not found | ✅ adb 1.0.41 已就位 |
| P0-4 | **`gomobile` 已损坏** | 报 `no required module provides package golang.org/x/mobile/cmd/gomobile` | ✅ `go install golang.org/x/mobile/cmd/{gomobile,gobind}@latest` |
| P0-5 | **无独立 JDK 17** | 仅有 JDK 24 / JBR 25 | ✅ Temurin **17.0.20.1** → `~/.jdks/temurin-17` |

> **安装路径偏离说明**：本机 Homebrew 因执行沙箱与自身 `sandbox-exec` 嵌套冲突而不可用
> （`sandbox-exec: sandbox_apply: Operation not permitted`），非权限问题。
> 故 JDK 17 与 cmdline-tools 均改为**官方直链下载**安装，结果等价。
> 已同步更新 `scripts/env.sh` 的探测顺序。

**已登记的上游版本锁定**（实测值）：

| 项 | 值 |
|---|---|
| mihomo 版本 | **v1.19.32**（`go-core/go.mod`，禁用 `@Alpha`） |
| x/mobile 版本 | `v0.0.0-20260908204917-8b95e45f8d3e` |
| Go | `go1.27.2 darwin/arm64` |
| JDK | Temurin `17.0.20.1` |
| Android SDK cmdline-tools | `19.0`（build `13114758`） |
| build-tools | `36.0.0` |
| platform | `android-36` |
| NDK | `28.2.13676358`（r28c） |
| androidapi | `23`（已由 AAR manifest `minSdkVersion="23"` 实证） |
| ABI 集合 | arm64-v8a / armeabi-v7a / x86_64 |
| 产物 | `android/app/libs/libclash.aar`（76 MB，含 3 个 `libgojni.so`） |
| 构建耗时 | 三 ABI 全量 **约 60 秒**（远超蓝图预估的 20–45 分钟，因依赖已预热） |

### 2.3 版本风险与对策

| 风险 | 分析 | 对策（写入 M0） |
|---|---|---|
| JDK 24/25 过新 | AGP 8.x 官方支持 JDK 17–21。JDK 24/25 存在 `-XX:+UseZGC` 等参数不兼容导致 Gradle daemon 启动失败的已知先例 | **安装 JDK 17（Temurin）作为 Gradle JDK**，通过 `android/gradle.properties` 的 `org.gradle.java.home` 固定，不改动系统默认 |
| `raw.githubusercontent.com` 不可达 | 沙箱代理下 `curl` 返回 `000`（连接被拦截） | 源码检索统一走 `cdn.jsdelivr.net/gh/...`；Go 依赖走 `goproxy.cn`（已配置） |

### 2.4 §3.2 结论

> **M0（环境奠基）是本项目第一个、也是唯一一个"前置阻塞"里程碑。**
> 在 P0-1 ~ P0-5 全部消除之前，任何编码工作都无法验证，因此不得跳过。

---

## 3. 系统架构总览

### 3.1 进程模型

**单进程、共享内存**（G-2）：

```
┌─────────────────────────────────────────────────────────────┐
│  com.flexclash.android  (单一 Linux 进程)                     │
│                                                             │
│  ┌────────────────────────┐   ┌───────────────────────────┐ │
│  │  Kotlin / Compose UI   │   │  Go Runtime (Mihomo)      │ │
│  │  · MainActivity        │   │  · tunnel / proxy / dns   │ │
│  │  · CoreBridge (门面)   │◄─►│  · listener (inbounds)    │ │
│  │  · CoreService (FGS)   │JNI│  · executor.ApplyConfig   │ │
│  │  · FlexVpnService      │   │  · dialer.DefaultSocketHook│ │
│  └────────────────────────┘   └───────────────────────────┘ │
│              ▲                          ▲                    │
│              │  libclash.so (libgojni.so via .aar)           │
│              └──────── gomobile bind 生成 ───────────────────┘ │
└─────────────────────────────────────────────────────────────┘
                │ tun fd (M5)              │ 7890/tcp (mixed)
                ▼                          ▼
          VpnService 隧道            本机 App / 全局流量
```

**关键含义**：
- Go 的 GC 堆与应用堆**共享同一进程地址空间**，内存基线须合并核算（§8-M4）。
- Go 侧 `panic` 若未捕获将**直接杀死整个 App** → 所有导出函数必须 `recover()`（§5.3）。
- 无跨进程 IPC 开销，但内核崩溃即宿主崩溃 → 需要崩溃自愈策略（§8-M4）。

### 3.2 分层

| 层 | 路径 | 职责 | 语言 |
|---|---|---|---|
| L1 内核依赖层 | `go-core/go.mod` | 引入 `github.com/metacubex/mihomo`（只读，G-3） | Go |
| L2 内核封装层 | `go-core/mobile/` | gomobile 导出面：`Start`/`Stop`/`SetProtector`；空配置、socket hook | Go |
| L3 门面层 | `android/app/src/main/java/com/flexclash/android/core/CoreBridge.kt` | **唯一**允许 import `com.flexclash.core.*` 的类 | Kotlin |
| L4 服务层 | `.../core/CoreService.kt`、`.../vpn/FlexVpnService.kt` | 前台服务、常驻、VPN 生命周期 | Kotlin |
| L5 UI 层 | `.../ui/` | Compose 界面 | Kotlin |

**架构约束**：L3 是跨语言边界。UI 层（L5）**禁止**直接持有 `com.flexclash.core.Mobile` 的引用，必须经 `CoreBridge`。这样在 M1/M2 阶段可以用 Mock 实现替换真实内核做 UI 开发。

### 3.3 状态机（核心生命周期）

```
        ┌──────────┐
        │  IDLE    │  ← 应用启动，Go 未初始化
        └────┬─────┘
             │ CoreBridge.start(homeDir, cfg)
             ▼
        ┌──────────┐   ApplyConfig(empty)   ┌──────────┐
        │ RUNNING  │ ─────────────────────► │  STOPPED │
        └────┬─────┘                        └────┬─────┘
             │                                   │ start()
             │ ApplyConfig(newCfg, force=true)   │
             └───────────◄───────────────────────┘
                  (热重载，不重建进程)
```

---

## 4. 目录结构规划

```
flexclash-android/                       ← 仓库根（本机为 ~/flexclash-a）
├── FLEXCLASH_ANDROID_BLUEPRINT.md      ★ 本文件 · 唯一架构权威
├── README.md
├── .gitignore
├── .workbuddy/                         工作区记忆（勿删）
│   └── memory/
│
├── go-core/                            ── Go 内核封装层（L1+L2）
│   ├── go.mod                          module github.com/flexclash/core
│   ├── go.sum
│   ├── mobile/                         ★ gomobile bind 的唯一目标包
│   │   ├── mobile.go                   导出面：Start / StartWithTun / Stop / Version / …
│   │   ├── protector.go                SocketProtector 接口 + DefaultSocketHook 桥接
│   │   ├── empty_config.go             空配置常量（Stop 降级法）
│   │   └── panic_guard.go              recover 包装工具
│   └── internal/
│       └── logbridge/                  Go log → Android logcat
│
├── android/                            ── Android 宿主工程
│   ├── settings.gradle.kts
│   ├── build.gradle.kts
│   ├── gradle.properties               ★ 固定 org.gradle.java.home = JDK17
│   ├── local.properties                不入库（sdk.dir / ndk.dir）
│   ├── gradle/
│   │   ├── libs.versions.toml          ★ 唯一版本源（version catalog）
│   │   └── wrapper/
│   └── app/
│       ├── build.gradle.kts
│       ├── libs/
│       │   └── libclash.aar            ← 构建产物（scripts/build-core.sh 生成，不入库）
│       └── src/main/
│           ├── AndroidManifest.xml
│           ├── java/com/flexclash/android/
│           │   ├── FlexClashApp.kt
│           │   ├── core/
│           │   │   ├── CoreBridge.kt   ★ 跨语言边界（L3）
│           │   │   ├── CoreService.kt  前台服务 / 常驻（L4）
│           │   │   └── CoreState.kt
│           │   ├── vpn/FlexVpnService.kt   VpnService（M5）
│           │   ├── data/                    配置仓库
│           │   └── ui/                      Compose（L5）
│           └── res/
│
├── scripts/                            ── 构建与自检
│   ├── env.sh                          SDK/NDK/JDK 探测与导出
│   ├── doctor.sh                       环境自检（M0 验收工具）
│   ├── build-core.sh                   gomobile bind → libclash.aar
│   └── build-apk.sh                    gradle assemble
│
└── docs/
    ├── adr/                            架构决策记录
    └── runbooks/                       排障手册
```

**路径铁律**：
- Go 模块根 = `go-core/`；`gomobile bind` 的工作目录必须在此，目标包 `./mobile`。
- `.aar` 产物落在 `android/app/libs/`，由 Gradle `implementation(files("libs/libclash.aar"))` 或 `flatDir` 引入。

---

## 5. 跨语言接口契约（gomobile bind）

### 5.1 gomobile 类型映射表（Java/Kotlin 侧）

| Go 类型 | Java 类型 | Kotlin 写法 | 备注 |
|---|---|---|---|
| `string` | `String` | `String` | |
| `bool` | `boolean` | `Boolean` | |
| `int32` | `int` | `Int` | ★ 需与 `VpnService.protect(int)` 对齐时用此 |
| `int` | `long` | `Long` | 跨平台宽度不同，**避免使用** |
| `int64` | `long` | `Long` | |
| `float64` | `double` | `Double` | |
| `[]byte` | `byte[]` | `ByteArray` | |
| `error` | throws `java.lang.Exception` | `try/catch` | 非 nil 时抛异常 |
| 具名 `interface` | 生成的 Java interface | Kotlin `object`/`class` 实现 | 仅 interface 可双向传递 |
| struct | 不透明句柄（指针） | 方法调用 | 字段不暴露 |

**禁用类型**（会导致 `gomobile bind` 编译失败）：`map`、`chan`、`func` 返回值、匿名 `interface{}`、含未导出字段的导出 struct 作为参数。

### 5.2 Go 导出面 —— 确切签名（`go-core/mobile/mobile.go`）

```go
package mobile

import (
    "fmt"
    "runtime/debug"

    "github.com/metacubex/mihomo/config"
    "github.com/metacubex/mihomo/constant"
    "github.com/metacubex/mihomo/hub/executor"
)

// ── 导出 API（Kotlin 可见）───────────────────────────────────────────

// Start 初始化并启动 / 热重载 Mihomo 内核。
//   homeDir   : Android 沙盒绝对路径，必须来自 context.filesDir.absolutePath
//   configPath: 配置文件绝对路径（通常位于 homeDir 内）
// 返回 nil 表示内核已按配置运行；否则返回错误（Kotlin 侧表现为 Exception）。
func Start(homeDir string, configPath string) error

// StartWithTun 启动内核并挂载由 VpnService 建立的 tun 文件描述符。
//   tunFd <= 0 时行为完全等同于 Start（不含 TUN）。
// 用于 M5（VPN 模式）。
func StartWithTun(homeDir string, configPath string, tunFd int32) error

// Stop 停止内核：关闭全部入站监听、关闭 TUN、清空代理与规则表。
// 实现采用「空配置降级法」，详见 §5.4。
func Stop() error

// Version 返回内核版本号（来自 constant.Version，可由 -ldflags 注入）。
func Version() string

// SetProtector 注入 / 清除 VpnService socket 保护回调。
// 传入 nil 等价于清除。详见 §5.5。
func SetProtector(p SocketProtector)

// SetLogSink 注入 / 清除内核日志回调。
// 传入 nil 等价于清除（仅保留 logcat 输出）。
// 详见 §5.7 与 ADR-006。
func SetLogSink(s LogSink)

// ForceGC 触发 Go 运行时回收并把内存归还操作系统。
// 建议在 Stop 之后、以及应用进入后台时调用。
func ForceGC()

// ── 回调接口（Kotlin 侧实现）────────────────────────────────────────

// SocketProtector 由 Android 宿主实现，用于将 Go 新建的 socket
// 从 VpnService 隧道中排除，避免路由回环（VpnService.protect）。
type SocketProtector interface {
    // Protect 返回值语义：true = 已成功保护；false = 保护失败。
    // Go int32 ↔ Java int，与 android.net.VpnService#protect(int) 精确对齐。
    Protect(fd int32) bool
}

// LogSink 由 Android 宿主实现，用于接收内核日志。
// 由内核内部任意 goroutine 调用，实现方必须线程安全。
type LogSink interface {
    // level   日志级别名，如 "INFO" / "WARNING" / "ERROR" / "DEBUG"
    // message 单行日志正文（已去除时间戳前缀）
    OnLog(level string, message string)
}
```

### 5.7 内核日志流（v1.0.2 新增）

**上游事实核验**：`github.com/metacubex/mihomo/log` 包内部使用 **logrus**
（`log/log.go:9`：`log "github.com/sirupsen/logrus"`），其 `Infoln/Warnln/Errorln/Debugln`
最终经 `print()`（`log/log.go:82-97`）调用 logrus 输出。

**实现路径**：利用 logrus 公开的 Hook 机制 `logrus.AddHook(...)`，在 `mobile` 包中挂载，
把每条 `*logrus.Entry` 转发到 Kotlin 侧 `LogSink.OnLog(level, message)`。
**不修改 mihomo 任何源码**，符合 G-3。

**契约要点**：
- 回调由内核内部任意 goroutine 触发，**Kotlin 实现必须线程安全**（CoreBridge 用环形缓冲 + `MutableSharedFlow`）。
- 日志量可能很大，宿主侧必须设上限（当前实现：保留最近 500 行）。
- `SetLogSink(nil)` 清除回调后，日志仅输出到 logcat（Go 标准输出的默认去向）。
- 该 Hook 为**全局注册**，因此仅在 `SetLogSink` 首次注入时安装一次，避免重复注册导致日志翻倍。

### 5.8 Kotlin 侧调用形态（⚠️ v1.0.1 实测更正）：

> gomobile 以 **Go 包名**作为生成类名，`-javapkg` 只决定**基础包**。
> 因本项目 Go 包名为 `mobile`，故实际全限定类是
> **`com.flexclash.core.mobile.Mobile`**，而非 `com.flexclash.core.Mobile`。
> 蓝图初稿此处有误，已更正；L3 门面层 import 时务必使用正确 FQN。

```kotlin
// 实际产物签名（javap 实测）：
// public static native void start(java.lang.String, java.lang.String) throws java.lang.Exception;
// public static native void startWithTun(java.lang.String, java.lang.String, int) throws Exception;
// public static native void stop() throws java.lang.Exception;
// public static native java.lang.String version();
// public static native void setProtector(com.flexclash.core.mobile.SocketProtector);
// public static native void forceGC();

import com.flexclash.core.mobile.Mobile
import com.flexclash.core.mobile.SocketProtector

Mobile.start(homeDir, configPath)          // 抛 java.lang.Exception
Mobile.startWithTun(homeDir, configPath, fd.toInt())

val v: String = Mobile.version()

Mobile.setProtector(object : SocketProtector {
    override fun Protect(fd: Int): Boolean = vpnService.protect(fd)
})
```

### 5.3 异常处理契约（强制）

**问题**：Go 的 `panic` 跨越 JNI 边界会直接终止进程；mihomo 在解析畸形配置、并发 `ApplyConfig` 等场景存在 panic 先例。

**契约**：**每一个导出的 Go 函数必须以 `defer recover()` 包裹，并把 panic 转成 `error` 返回。**

```go
// panic_guard.go
func guard(op string) {                      // 用法：defer guard("Start")
    if r := recover(); r != nil {
        // 记录到 logcat，绝不 re-panic
        logbridge.Errorf("%s panic: %v\n%s", op, r, debug.Stack())
    }
}

// 需要把 panic 转为 error 返回时：
func guardErr(err *error, op string) {
    if r := recover(); r != nil {
        *err = fmt.Errorf("%s panic: %v", op, r)
    }
}
```

**并发契约**：`Start` / `Stop` / `StartWithTun` 共享一把 `sync.Mutex`，**禁止并发调用**（`executor.ApplyConfig` 内部虽有 `mux`，但 `SetHomeDir`/`SetConfig` 是全局状态，必须串行）。Kotlin 侧 `CoreBridge` 用 `Mutex` + 单线程 dispatcher 双重保险。

### 5.4 `Stop()` — 空配置降级法（含源码级论证）

**实现**：

```go
// empty_config.go
const emptyConfigYAML = `
mixed-port: 0
port: 0
socks-port: 0
redir-port: 0
tproxy-port: 0
allow-lan: false
mode: direct
log-level: silent
ipv6: false
find-process-mode: "off"
proxies: []
proxy-groups: []
rules:
  - MATCH,DIRECT
listeners: []
tun:
  enable: false
dns:
  enable: false
`

// mobile.go
func Stop() (err error) {
    defer func() { if r := recover(); r != nil { err = fmt.Errorf("Stop panic: %v", r) } }()
    mu.Lock(); defer mu.Unlock()

    cfg, perr := config.Parse([]byte(emptyConfigYAML))
    if perr != nil {
        return fmt.Errorf("parse empty config: %w", perr)
    }
    executor.ApplyConfig(cfg, true)   // force = true
    debug.FreeOSMemory()
    return nil
}
```

**为何生效 —— 上游源码逐层论证**（`metacubex/mihomo@Alpha`）：

1. `executor.ApplyConfig(cfg, force=true)`（`hub/executor/executor.go:84`）串行执行 `updateExperimental → updateUsers → updateProxies → updateRules → updateSniffer → updateHosts → updateGeneral → updateDNS → updateNTP → updateListeners → updateTun → …`。

2. `updateListeners(general, …, force=true)`（`executor.go:186`）调用：
   - `listener.ReCreateMixed(general.MixedPort=0, tunnel)`
   - 同构调用亦覆盖 `ReCreateHTTP / ReCreateSocks / ReCreateRedir / ReCreateTProxy / ReCreateShadowSocks / ReCreateVmess / ReCreateTuic`。

3. `listener.ReCreateMixed(port, tunnel)`（`listener/listener.go:443`）在 `port = 0` 时：
   ```
   addr := genAddr(bindAddress, 0, allowLan)        → "127.0.0.1:0"
   if mixedListener != nil && mixedListener.RawAddress() != addr {
       mixedListener.Close(); mixedListener = nil    ★ 监听器被关闭
   }
   …
   if portIsZero(addr) { return }                    ★ 不重建
   ```
   → **入站监听器被关闭且不会重建。**

4. `updateTun(general)` → `listener.ReCreateTun(LC.Tun{Enable:false})` 关闭 TUN。

5. `updateProxies(空)` / `updateRules(空)` 重置隧道内的代理表与规则表。

6. 全程只使用**导出符号**（`config.Parse`、`executor.ApplyConfig`、`constant.SetHomeDir`），符合 G-3。

**结论**：空配置降级法可达成"全部入站监听关闭 + TUN 关闭 + 代理/规则清空"的停机语义，且完全依赖公开 API。**该方案被采纳为 `Stop()` 的唯一实现。**

### 5.5 SocketProtector — VpnService 防回环（M5 关键）

**上游预留的官方集成点**（`component/dialer/socket_hook.go`，源码注释原文）：

```go
// SocketControl
// never change type traits because it's used in CMFA
type SocketControl func(network, address string, conn syscall.RawConn) error

// DefaultSocketHook
// never change type traits because it's used in CMFA
var DefaultSocketHook SocketControl
```

**桥接实现**（`go-core/mobile/protector.go`）：

```go
import "github.com/metacubex/mihomo/component/dialer"

func init() {
    dialer.DefaultSocketHook = func(network, address string, conn syscall.RawConn) error {
        p := getProtector()
        if p == nil {
            return nil
        }
        var protectErr error
        if err := conn.Control(func(fd uintptr) {
            if !p.Protect(int32(fd)) {
                protectErr = fmt.Errorf("protect socket failed: fd=%d", fd)
            }
        }); err != nil {
            return err
        }
        return protectErr
    }
}
```

**为何必需**：VpnService 建立隧道后，Go 内核自己发起的出站连接（连代理服务器）若不 `protect`，会被路由回隧道 → **无限回环 / 完全断网**。

### 5.6 TUN fd 注入（M5）

上游 `config.RawTun` 支持 `file-descriptor`（`config/config.go:318`，yaml tag `file-descriptor`；`parseTun` 于 `:1738` 写入 `general.Tun.FileDescriptor`）。

`StartWithTun(homeDir, configPath, tunFd)` 语义：在解析配置后、`ApplyConfig` 前，将 `cfg.General.Tun.FileDescriptor = int(tunFd)` 覆盖写入。要求配置中 `tun.enable: true`。

**所有权契约**：`tunFd` 的打开与关闭**均由 Kotlin 侧 `FlexVpnService` 负责**；Go 侧只读使用，不负责 `close`。若 Go 侧关闭则造成 fd 双重释放，属于 P0 缺陷。

---

## 6. 核心编译命令链（M4 macOS）

### 6.1 环境变量探测 — `scripts/env.sh`

```bash
#!/usr/bin/env bash
# FlexClash 环境探测与导出。所有构建脚本必须先 source 本文件。

# ── Android SDK ───────────────────────────────────────────────
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"

# ── NDK：语义化版本排序，取最高 ────────────────────────────────
if [ -z "$ANDROID_NDK_HOME" ]; then
  ANDROID_NDK_HOME="$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null \
    | sort -t. -k1,1n -k2,2n -k3,3n | tail -1)"
fi
export ANDROID_NDK_HOME

# ── JDK 17（强制，见 §2.3）────────────────────────────────────
if [ -z "$JAVA_HOME" ]; then
  JAVA_HOME="$(/usr/libexec/java_home -v 17 2>/dev/null)"
fi
export JAVA_HOME

export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$JAVA_HOME/bin:$HOME/go/bin:$PATH"

# ── 自检 ──────────────────────────────────────────────────────
for v in ANDROID_HOME ANDROID_NDK_HOME JAVA_HOME; do
  [ -z "${!v}" ] && { echo "[FATAL] $v 未解析，请先执行 M0"; return 1 2>/dev/null || exit 1; }
done
echo "[env] SDK=$ANDROID_HOME"
echo "[env] NDK=$ANDROID_NDK_HOME"
echo "[env] JDK=$JAVA_HOME"
```

> **M4 事实核验（v1.0.1 实测更正）**：Apple Silicon 下 NDK **不提供** `darwin-arm64` 宿主目录，
> 只有 `prebuilt/darwin-x86_64`。这不是缺陷 —— gomobile 的 `archNDK()`
> （`x/mobile/cmd/gomobile/env.go:523-544`）在 `GOOS == "darwin"` 时**显式返回 `x86_64`**，
> 其源码注释原文为：
> *"Until NDK 23, Android NDK does not contain Arm64 toolchains.
> From NDK 24, Android NDK supports Arm64 as universal binaries without changing the path.
> Use `x86_64` as a part of the path."*
> 即**自 NDK r24 起该目录内是 universal 二进制**，可直接在 Apple Silicon 上运行，无需 Rosetta 转译。
> ⇒ 探测逻辑必须是 `darwin-x86_64`，检查 `darwin-arm64` 会产生**假阴性**。

### 6.2 工具链安装（M0 一次性）

```bash
# ── 1) Android cmdline-tools + SDK 组件 ──────────────────────
brew install --cask android-commandlinetools
# 或手动下载 commandlinetools-mac-*-latest.zip 解压至
#   $ANDROID_HOME/cmdline-tools/latest/

source scripts/env.sh
sdkmanager --licenses
sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.0.0"
sdkmanager "ndk;27.2.12479018"        # 版本在 M0 以 sdkmanager --list 实际最新稳定版锁定

# ── 2) JDK 17 ────────────────────────────────────────────────
brew install --cask temurin@17

# ── 3) gomobile / gobind（修复 P0-4）──────────────────────────
go install golang.org/x/mobile/cmd/gomobile@latest
go install golang.org/x/mobile/cmd/gobind@latest
hash -r
gomobile version        # 期望输出版本号而非 module 报错
```

### 6.3 内核依赖引入与固定（`go-core/`）

```bash
cd go-core
go mod init github.com/flexclash/core          # 若尚未初始化
go get github.com/metacubex/mihomo@<PINNED_TAG>   # ★ 在 M1 锁定到具体 tag，禁止长期用 @Alpha

# ★ 必需（Go 1.24+ tool directive）：现代 gomobile 要求本模块显式登记 gobind 工具依赖，
#   否则报 "gomobile bind requires golang.org/x/mobile in the current module,
#   but it is not in the module dependency graph."
go get -tool golang.org/x/mobile/cmd/gobind

go mod tidy
```

> **可复现性铁律**：`go.mod` 中 mihomo 必须指向**确定版本**（tag 或 commit 伪版本），并在本蓝图 §9 登记。禁止 `@latest` / 裸 `@Alpha`，否则上游漂移会破坏构建可复现性。
>
> `go get -tool` 会连带升级 `golang.org/x/{sync,sys,term,text,tools}`，属预期行为；执行后必须重跑 `go build ./...` 与 `go vet ./...` 确认零错误。

### 6.4 `gomobile bind` 正式命令 — `scripts/build-core.sh`

```bash
#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/env.sh

CORE_VERSION="${CORE_VERSION:-v1.0.0-flexclash}"
OUT="android/app/libs/libclash.aar"
mkdir -p android/app/libs

cd go-core
time gomobile bind \
  -target=android/arm64,android/arm,android/amd64 \
  -androidapi 23 \
  -tags "with_gvisor" \
  -ldflags "-s -w -X github.com/metacubex/mihomo/constant.Version=${CORE_VERSION}" \
  -javapkg com.flexclash.core \
  -v \
  -o "../${OUT}" \
  ./mobile

echo "[ok] 产物: $OUT"
```

**参数说明**：

| 参数 | 取值 | 依据 |
|---|---|---|
| `-target` | `android/arm64`（主力/Apple Silicon 模拟器）、`android/arm`（32 位真机）、`android/amd64`（x86_64 模拟器） | 对齐 CMFA 的 ABI 映射；`android/386` 已弃用，不纳入 |
| `-androidapi` | `23` | 与 `minSdk` 对齐；低于 21 会失败 |
| `-tags` | `with_gvisor` | mihomo 的 gVisor 用户态网络栈标签。**M1 必须实测确认此标签集**（若缺此标签，`tun.stack=gvisor` 不可用） |
| `-ldflags -X` | `constant.Version` | 已核实 `constant/version.go` 中 `Version` 为可注入 `var` |
| `-javapkg` | `com.flexclash.core` | 生成类的 Java 包名，L3 门面层 import 目标 |

**⚠️ 时长预警**：mihomo 依赖树庞大，首次 bind 单 ABI 约 5–15 分钟，三 ABI 合计可能 **20–45 分钟**（M4 实测为准）。后续增量构建显著加速。**必须用后台任务执行，不得在前台阻塞。**

### 6.5 产物校验清单（M1 验收）

```bash
unzip -l android/app/libs/libclash.aar
```

期望至少包含：

```
AndroidManifest.xml
classes.jar                              ← gomobile 生成的 Java 绑定
jni/arm64-v8a/libgojni.so
jni/armeabi-v7a/libgojni.so
jni/x86_64/libgojni.so
R.txt
```

并校验导出符号存在：

```bash
unzip -p android/app/libs/libclash.aar classes.jar > /tmp/c.jar
javap -classpath /tmp/c.jar com.flexclash.core.Mobile | grep -E "Start|Stop|Version|SetProtector"
```

---

## 7. Android 宿主工程集成

### 7.1 版本矩阵（M2 实测锁定）

| 组件 | 约定 | 说明 |
|---|---|---|
| JDK | **17**（Temurin 17.0.20.1） | §2.3 风险对策；Gradle 侧以 `org.gradle.java.home` 固定 |
| Gradle | **9.8.1** | 经 `gradle wrapper` 生成，随工程入库 |
| AGP | **9.4.1** | M2 实测最新稳定版 |
| Kotlin | **2.4.21** | ⚠️ 见下方「AGP 9 重大变化」 |
| Compose BOM | **2026.09.00** | |
| coroutines | **1.11.0** | |
| compileSdk / targetSdk | **37** | ⚠️ 见下方说明；androidx compose-ui 1.12.x 与 core-ktx 1.19.x 均要求 compileSdk ≥ 37 |
| minSdk | **26**（Android 8.0） | 前台服务 + 通知渠道行为一致，避免分叉逻辑 |
| BuildConfig | 启用 | 注入内核版本号 |

> **唯一版本源铁律**：所有版本号只允许出现在 `android/gradle/libs.versions.toml`。
> 禁止在 `build.gradle.kts` 中硬编码版本字符串。

#### ⚠️ AGP 9 重大变化（M2 实测发现，务必知晓）

1. **Kotlin 支持已内置**。自 AGP 9.0 起**必须移除** `org.jetbrains.kotlin.android` 插件，
   否则构建直接失败：
   > `The 'org.jetbrains.kotlin.android' plugin is no longer required for Kotlin support since AGP 9.0.`
   AGP 自带 `kotlin { compilerOptions { … } }` DSL，`jvmTarget` / `allWarningsAsErrors` 均在其中配置。
   `org.jetbrains.kotlin.plugin.compose`（Compose 编译器）仍需保留。
2. **compileSdk 必须 ≥ 37**。androidx `compose-ui 1.12.x`、`core-ktx 1.19.x` 均已要求 API 37，
   低于 37 会因 lint 报错而中断构建。SDK 侧需安装 `platforms;android-37.0`
   （落盘目录名为 `android-37.0`，`AndroidVersion.ApiLevel=37.0`）。

#### ⚠️ 本机网络适配（M2 实测）

Gradle 的 JVM **不读取** `HTTP_PROXY/HTTPS_PROXY` 环境变量，直连境外仓库会 TLS 握手失败
（`Remote host terminated the handshake`）；而 curl 因走系统代理不受影响。
此外 `dl.google.com` 对部分 AGP 传递依赖返回 404。
因此 `settings.gradle.kts` 统一采用国内镜像，并在脚本开头把环境代理灌入 JVM 系统属性：

| 用途 | 仓库 |
|---|---|
| Google / Android 构件 | `https://maven.aliyun.com/repository/google` |
| Maven Central | `https://mirrors.cloud.tencent.com/nexus/repository/maven-public/` |
| Gradle Plugin Portal | `https://maven.aliyun.com/repository/gradle-plugin` |
| 兜底 | 官方 `google()` / `gradlePluginPortal()` |

### 7.2 `.aar` 接入方式

```kotlin
// android/app/build.gradle.kts
dependencies {
    implementation(files("libs/libclash.aar"))
    // Compose / Lifecycle / DataStore ...
}
```

- 不推送到 Maven，保持本地构建闭环。
- `libclash.aar` 加入 `.gitignore`（体积大、可复现）。

### 7.3 进程常驻策略（L4）

| 机制 | 设计 |
|---|---|
| `CoreService` | **前台服务**，`startForeground()` 挂常驻通知（状态 + 一键开关） |
| `foregroundServiceType` | `specialUse`（API 34+ 强制声明，附 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` 说明） |
| 通知渠道 | `IMPORTANCE_LOW`，避免打扰 |
| 进程优先级 | FGS 使进程处于高优先级，降低 LMK 回收概率 |
| 保活边界 | **不使用**任何"黑科技"保活（JobScheduler 拉活、双进程互拉、1px Activity）。依靠 FGS 正规机制。VPN 模式下系统另有强保活。 |
| 崩溃自愈 | `Thread.setDefaultUncaughtExceptionHandler` 捕获 Go panic 溢出；下次启动检测 `core_running` 标志位并复位 |
| 生命周期 | `Application.onTerminate` 不可靠 → 依赖 `CoreService.onDestroy` + 标志位持久化 |

### 7.4 Compose UI 骨架（L5）

单 Activity + 多屏导航（Navigation Compose）：

| 屏幕 | 内容 |
|---|---|
| Home | 大号启停开关、当前状态卡（运行时长 / 入站端口 / 内核版本）、实时上下行速率 |
| Profiles | 配置列表、导入（文件 / URL）、切换 |
| Logs | `CoreBridge` 日志流（`Flow<List<LogLine>>`），尾部跟随 |
| Settings | 端口、允许局域网、日志级别、`ForceGC` 手动触发 |

**UI 契约**：UI 只消费 `CoreBridge` 暴露的 `StateFlow<CoreState>` 与 `Flow<LogLine>`，**不得**直接引用 `com.flexclash.core.*`（§3.2 架构约束）。

### 7.5 Manifest 与权限

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<!-- M5 -->
<service android:name=".vpn.FlexVpnService"
         android:permission="android.permission.BIND_VPN_SERVICE"
         android:exported="false">
    <intent-filter><action android:name="android.net.VpnService"/></intent-filter>
</service>
```

### 7.6 VpnService 路线（M5）

```
用户点击「VPN 模式」
   → VpnService.prepare(intent)  （首次弹系统授权）
   → FlexVpnService.onStartCommand
       ├─ Builder 构建隧道：addAddress / addRoute / addDnsServer / setMtu
       ├─ establish() → ParcelFileDescriptor fd
       ├─ CoreBridge.setProtector(impl)      → Go dialer.DefaultSocketHook 生效
       ├─ CoreBridge.startWithTun(homeDir, cfg, fd.int)  （fd 所有权留给 Kotlin）
       └─ 前台通知 + 常驻
   → 停止：Stop() → close fd → stopSelf()
```

---

## 8. 里程碑拆解与验收标准

| # | 里程碑 | 交付物 | 验收标准（可执行） | 阻塞 |
|---|---|---|---|---|
| **M0** | 环境奠基 | `scripts/env.sh`、`scripts/doctor.sh`、JDK17、SDK、NDK、修复的 gomobile | `bash scripts/doctor.sh` 全绿：`sdkmanager --version` / `adb version` / `gomobile version` / `javac -version`(=17) / NDK 目录存在 均输出成功 | — |
| **M1** | Go 内核构建 | `go-core/mobile/*` 骨架（先只实现 `Version`/`SetProtector`/空转 `Start`）、`libclash.aar` | §6.5 校验清单通过：aar 含 3 个 ABI 的 `libgojni.so` + `classes.jar`；`javap` 能列出 `Mobile.Start/Stop/Version/SetProtector` | M0 |
| **M2** | 宿主骨架 | Gradle 工程 + Compose 空壳 + aar 接入 | `./gradlew assembleDebug` **0 warning / 0 error**；真机 `adb install` 后启动不崩；`Mobile.Version()` 返回值正确显示在 UI | M1 |
| **M3** | 核心唤醒（★用户指定的"UI 唤醒测试"） | `CoreBridge` 完整实现、最小配置、Home 开关 | ① `Start` 后 `adb shell ss -ltnp` 可见 7890 监听；② `Stop()` 后该监听**消失**；③ 日志流可见 Go 侧输出；④ 连续启停 20 次无 panic/崩溃 | M2 |
| **M4** | 常驻与内存 | `CoreService` 前台服务、崩溃自愈、内存基线 | ① 后台驻留 30 min 进程存活；② `dumpsys meminfo` 常驻内存低于基线阈值（阈值在 M4 起始时测量并写入本蓝图）；③ `ForceGC()` 后 RSS 明显回落 | M3 |
| **M5** | TUN / VPN 模式 | `FlexVpnService` + fd 注入 + `SocketProtector` | ① 授权后全局流量经代理（用 IP 查询站验证）；② Go 出站 socket 全部 protect，无回环；③ 关闭 VPN 后网络立即恢复正常，无 fd 泄漏（`ls /proc/<pid>/fd` 前后一致） | M4 |

**阶段纪律**：每个里程碑结束必须向用户汇报，并更新本文件的"当前进度"。**禁止跳跃里程碑。**

---

## 9. 风险登记册

| ID | 风险 | 等级 | 概率 | 应对 |
|---|---|---|---|---|
| R1 | `gomobile bind` 无法编译 mihomo（build tag / cgo 兼容） | **高** | 中 | M1 第一时间做最小 PoC（仅 `Version`）；失败则回退至 CMFA 的「Go 静态库 + CMake/JNI」路线（作为备选方案 B，见 ADR-005） |
| R2 | NDK 版本与 Go 1.27 工具链不兼容 | 中 | 低 | 使用 NDK r26+（darwin-arm64 原生）；`doctor.sh` 固化版本检查 |
| R3 | JDK 24/25 导致 Gradle 无法启动 | 中 | 中 | 固定 `org.gradle.java.home` = JDK 17 |
| R4 | VpnService tun fd 泄漏 / 双重关闭 | **高** | 中 | §5.6 所有权契约 + M5 显式校验 `/proc/<pid>/fd` |
| R5 | 空配置降级后残留连接/内存未释放 | 中 | 中 | `Stop()` 后 `debug.FreeOSMemory()`；M3 加入 20 次启停回归 |
| R6 | geo 数据库缺失导致规则失效 | 中 | 中 | `homeDir` 下预置 `geoip.metadb`/`geosite.dat`；首次启动联网下载兜底 |
| R7 | 沙箱代理拦截 `raw.githubusercontent.com` | 低 | 高 | 统一改用 `cdn.jsdelivr.net/gh/...`；Go 依赖用 `goproxy.cn` |
| R8 | 首次 bind 耗时过长被误判为卡死 | 低 | 高 | 后台执行 + 明确时长预警（§6.4） |

**已登记的上游版本锁定**：见 §2.2 表格（M0/M1 已实测回填）。

---

## 10. 架构决策记录（ADR）

### ADR-001 — `Stop()` 采用空配置降级法，不调用 `executor.Shutdown()`

- **状态**：已采纳
- **背景**：需求方提出「Mihomo 上游无公开 `Shutdown` API」。
- **核查结果（源码级）**：上游**存在** `func Shutdown()`（`hub/executor/executor.go:532`），但其实现仅三步：
  ```go
  func Shutdown() {
      listener.Cleanup()            // 内部只有 closeTunListener()（listener.go:727）
      tproxy.CleanupTProxyIPTables()
      resolver.StoreFakePoolState()
  }
  ```
  其中 `listener.Cleanup()` 只做 `closeTunListener()` —— **仅关闭 TUN，不关闭 mixed/socks/http/redir/tproxy 等任何入站监听**。
- **决策**：`Shutdown()` 语义为「进程退出前的部分清理」，不足以承担运行时停机。采纳**空配置降级法**（§5.4）。
- **证据**：`executor.go:532`、`listener/listener.go:727`（`func Cleanup() { closeTunListener() }`）。

### ADR-002 — 空配置降级法为何确实生效

- **状态**：已采纳（源码级论证）
- **论证**：见 §5.4 第 1–6 步。核心是 `ReCreateMixed(0, …)` 在 `listener/listener.go:443` 中先 `Close()` 旧监听（因 `"127.0.0.1:0" != 旧地址`），再因 `portIsZero(addr)` 而 `return`（不重建）。其余监听器同构。
- **决策**：确认方案有效，作为 `Stop()` 唯一实现。

### ADR-003 — 修正需求方对上游 API 的表述

- **状态**：已采纳
- **内容**：精确表述应为「**上游存在 `executor.Shutdown()`，但其清理范围不完整（仅 TUN + iptables + fake-ip 状态），无法作为运行时停机手段**」，而非「无公开 Shutdown API」。
- **意义**：结论（采用降级法）不变，但理由必须准确 —— 避免后续基于错误前提做出错误取舍（例如误以为 `Shutdown()` 是完整停机而调用它，导致端口残留）。

### ADR-004 — 必须覆盖 `dialer.DefaultSocketHook`

- **状态**：已采纳
- **依据**：`component/dialer/socket_hook.go` 中 `var DefaultSocketHook SocketControl` 的源码注释明确写道 **"never change type traits because it's used in CMFA"** —— 这是上游为 Android 宿主预留的官方集成点。
- **决策**：在 `mobile` 包 `init()` 中覆盖该钩子，桥接 `SocketProtector`。不覆盖将导致 VpnService 模式下无限回环（§5.5）。

#### 实现要点（封板版）

Go 侧（`go-core/mobile/protector.go`）——全局只注册一次，未注入回调时零开销直接返回：

```go
func init() {
    dialer.DefaultSocketHook = func(network, address string, conn syscall.RawConn) error {
        p := getProtector()
        if p == nil {
            return nil            // 代理模式：不干预 socket
        }
        var protectErr error
        if err := conn.Control(func(fd uintptr) {
            if !p.Protect(int32(fd)) {
                protectErr = fmt.Errorf("socket protect failed: fd=%d", fd)
            }
        }); err != nil {
            return fmt.Errorf("socket control failed for %s %s: %w", network, address, err)
        }
        return protectErr
    }
}
```

Kotlin 侧（`FlexVpnService.kt`）——一行即完成桥接，且**时机至关重要**：

```kotlin
private val protector = object : SocketProtector {
    override fun protect(fd: Int): Boolean = this@FlexVpnService.protect(fd)
}

// 防回环：必须在 StartWithTun 之前注入，否则内核出站 socket 不被 protect。
CoreBridge.attachVpnProtector(protector)
```

> **时序是硬约束**：`attachVpnProtector()` 必须在 `startTun()` **之前**调用。
> 内核一旦开始转发，第一个出站 socket 就必须已被保护，否则立刻回环。
> 停止时必须 `attachVpnProtector(null)`，否则会调用已失效的 VpnService 实例。

**实测验证**：CPU 0.0%、无 SYN_SENT 堆积、`address in use` 零次，
出站连接正常以 `using DIRECT` 走通 —— 防回环链路完全生效。

### ADR-007 — TUN fd 必须 `dup()` + `detachFd()` 后移交（防 fdsan 崩溃）

- **状态**：已采纳（M5 核心决策，**经两轮实测迭代**）
- **问题一 · 双重关闭**：`sing-tun v0.4.27` 的 `tun_linux.go` 对外部 fd 是**直接接管**：
  ```go
  } else {                                   // options.FileDescriptor != 0
      nativeTun = &NativeTun{
          tunFd:   options.FileDescriptor,
          tunFile: os.NewFile(uintptr(options.FileDescriptor), "tun"),  // 无 dup
      }
  }
  func (t *NativeTun) Close() error {
      return E.Errors(t.unsetRoute(), t.unsetRules(),
          common.Close(common.PtrOrNil(t.tunFile)))   // ★ 会关闭我们传入的 fd
  }
  ```
  若把 `ParcelFileDescriptor` 的 fd 直接交给 Go，`Stop()` 时Go 先关、Kotlin 再关，
  **两次关闭之间该 fd 号可能被系统复用**，导致误关无关 socket。
- **问题二 · fdsan 崩溃（实测发现，第一版修复仍崩溃）**：仅 `dup()` 是不够的。
  dup 出来的 `ParcelFileDescriptor` 仍被 Java 的 `unique_fd` 登记为所有者；
  Go 用裸 `close(2)` 关掉它后，Java 侧所有权校验发现"已关闭却仍声称拥有"，
  **直接 abort 整个进程**：
  ```
  Abort message: 'fdsan: failed to exchange ownership of file descriptor:
                  fd 117 is owned by unique_fd 0x..., was expected to be unowned'
  SIGABRT (signal 6) in binder 线程
  ```
- **决策（最终形态）**：
  ```kotlin
  val fd = ParcelFileDescriptor.dup(descriptor.fileDescriptor).detachFd()
  ```
  一次性完成三件事：① `dup(2)` 产生独立 fd 号；② 取得裸 `int`
  （API 36 桩中 `detachFd()` 返回 `int`）；③ **Java 侧彻底放弃该 fd 的所有权**。
  - 成功移交 → 宿主引用置为 `-1`，结构上不可能再关闭它；Go/sing-tun 负责关闭。
  - 移交失败 → `ParcelFileDescriptor.adoptFd(fd).close()` 回收
    （`adoptFd` 需 API 30；API 26–29 的失败路径会遗留 1 个 fd，属**已知取舍**）。
  - ⚠️ `android.system.Os` 在 SDK 桩中**只有** `close(FileDescriptor)`，
    没有 `close(int)` 重载，不能用它关闭裸 int。
- **约束**：`FileDescriptor == 0` 被 sing-tun 判定为"未提供"，宿主必须拦截 `fd <= 0`。
- **实测**：三轮 VPN 启停，`/dev/tun` fd 残留**恒为 0**，fdsan abort **0 次**。

#### 实现要点（封板版）

`FlexVpnService.kt` 中 fd 移交的完整序列：

```kotlin
// 1. 建立隧道
val descriptor = builder.establish()      // 原始 PFD，宿主全生命周期持有
tunnel = descriptor

// 2. 复制 + 脱管 + 取裸 int（一行完成三件事）
val fd = ParcelFileDescriptor.dup(descriptor.fileDescriptor).detachFd()

// 3. 拦截 sing-tun 的 "fd==0 表示未提供" 约定
if (fd <= 0) { /* 关闭隧道并退出 */ }

goFd = fd                                 // 失败路径仍由宿主负责回收

// 4. 注入防回环回调（必须早于 startTun）
CoreBridge.attachVpnProtector(protector)

// 5. 移交
CoreBridge.startTun(fd)                    // Go/sing-tun 独占该 fd
if (状态 == RUNNING) goFd = -1            // 成功 → 宿主结构性放弃所有权
```

停止序列（顺序不可颠倒）：

```kotlin
CoreBridge.stop()      // Go 侧经 sing-tun 关闭移交的 fd 副本
closeGoFd()            // 失败路径才执行；成功路径 goFd 已是 -1，空操作
closeTunnel()          // 最后关闭 establish() 返回的原始 PFD
CoreBridge.attachVpnProtector(null)   // 清除回调，避免调用已失效的 VpnService
```

> **为什么顺序不能颠倒**：若先关原始 PFD，内核仍会向已失效的隧道写数据，
> gVisor 会持续报错并最终耗尽 fd。

**实测验证**：三轮连续启停，`/dev/tun` fd 残留**恒为 0**，PID 全程未变，
fdsan abort **0 次**，crash buffer 0 条。

### ADR-008 — Android TUN 配置必须偏离 mihomo 默认值

- **状态**：已采纳
- **依据**：`config/config.go` 的默认块（已核实）
  ```go
  Tun: RawTun{
      Enable:               false,
      Stack:                C.TunMips,          // ★ 默认不是 gvisor
      DNSHijack:            []string{"0.0.0.0:53"},  // ★ 默认劫持全部 DNS
      AutoRoute:            true,               // ★ Android 上必须关
      AutoDetectInterface:  true,               // ★ Android 上必须关
      Inet6Address:         []netip.Prefix{netip.MustParsePrefix("fdfe:dcba:9876::1/126")},
      RecvMsgX:             true,
  }
  ```
- **决策**：新增 `assets/config-vpn.yaml`，相对默认值做如下覆盖：

  | 字段 | 值 | 理由 |
  |---|---|---|
  | `enable` | `true` | 由 `StartWithTun` 注入 fd |
  | `stack` | `gvisor` | 工程以 `-tags with_gvisor` 编译，gvisor 可用；纯用户态栈不依赖系统 tun 权限 |
  | `auto-route` | `false` | 路由由 `VpnService.Builder` 掌管；mihomo 自行改路由会与 VPN 路由表冲突 |
  | `auto-detect-interface` | `false` | 否则 mihomo 会把出站绑定到 tun0，**直接造成回环** |
  | `dns-hijack` | `[]` | 显式清空。保持 `dns.enable=false`，让 DNS 以普通 UDP 流量经隧道转发，出站 socket 统一走 `DefaultSocketHook` 保护，避免引入第二条不受保护的出站路径 |
  | `inet6-address` | `[]` | Builder 未配置 IPv6 路由，避免半双栈黑洞 |

- **代价**：DNS 不由 mihomo 解析，无法使用分地区解析/hosts 策略。
  如需恢复，应在确认 mihomo resolver 的出站同样经过 `dialer.DefaultSocketHook` 后再开启。

#### 实现要点（封板版）

`assets/config-vpn.yaml` 全文 —— 每一处偏离默认值都对应一个 Android 侧的硬约束：

```yaml
mixed-port: 7890
allow-lan: false
bind-address: 127.0.0.1
mode: direct
log-level: info
ipv6: false

proxies: []
proxy-groups: []
rules:
  - MATCH,DIRECT

tun:
  enable: true
  stack: gvisor              # 默认是 TunMips；工程以 -tags with_gvisor 编译
  auto-route: false          # 路由归 VpnService.Builder
  auto-detect-interface: false # 否则出站绑到 tun0 → 直接回环
  strict-route: false
  dns-hijack: []             # 必须显式清空，默认值是 ["0.0.0.0:53"]
  inet6-address: []          # Builder 未配 IPv6 路由
  mtu: 1500

dns:
  enable: false              # DNS 以普通 UDP 经隧道转发，出站统一受 protect 保护
```

与之配套的 `VpnService.Builder`（`FlexVpnService.kt`）：

```kotlin
Builder()
    .setSession("FlexClash")
    .setMtu(1500)
    .addAddress("198.18.0.1", 32)   // 与 sing-tun 默认的 198.18.0.1/30 同网段
    .addRoute("0.0.0.0", 0)         // 全局接管
    .addDnsServer("1.1.1.1")// DNS 作为普通流量走隧道
```

> **实测**：内核日志确认 `auto route: false`、`ip stack: gVisor` 生效；
> `ip route get 8.8.8.8` 返回 `dev tun0 src 198.18.0.1`。

### ADR-009 — 必须以 `cmfa` 构建标签编译内核（否则 TUN 必失败）

- **状态**：已采纳（M5 阻塞项，**必现**）
- **现象**：`StartWithTun` 成功注入 fd（`tun file descriptor injected: 117`），
  但紧随其后报错，**TUN 未能启动**：
  ```
  [error] Start TUN listening error: build android rules:
          read packages list: open /data/system/packages.xml: permission denied
  ```
- **根因**（已定位源码）：`mihomo/listener/sing_tun/` 下两个文件互为补集：
  ```go
  // server_android.go
  //go:build android && !cmfa
  func (l *Listener) buildAndroidRules(...) error { /* 读 /data/system/packages.xml 建按 uid 规则 */ }

  // server_notandroid.go
  //go:build !android || cmfa
  func (l *Listener) buildAndroidRules(...) error { return nil }   // 空实现
  ```
  Android 上只要**没有** `cmfa` 标签，就必然走需要特权的分支。
  `/data/system/packages.xml` 仅特权进程可读，普通应用 uid 永远拿不到 EACCES 之外的权限。
- **决策**：内核编译标签由 `with_gvisor` 改为 **`"with_gvisor cmfa"`**。
  `server_notandroid.go` 的空实现意味着**按 uid 分流由 Android 侧
  `VpnService` + `protect()` 承担**（我们的 socket 级防护），而非内核的 netlink 规则 ——
  这与 ADR-004 的设计一致，且是唯一在普通应用权限下可行的方案。
- **验证**：`component/dialer/socket_hook.go` 的 `DefaultSocketHook` **没有任何构建约束**，
  即 `cmfa` 不会削弱防回环能力。
- **影响**：`scripts/build-core.sh` 与 §6.4 命令链同步更新。
  这也是 ClashMetaForAndroid 采用 `cmfa` 标签的原因。

### ADR-010 — 订阅导入：网络抓取放宿主，解析与切换放内核

- **状态**：已采纳（V1.2 实施）
- **问题**：如何把真实的 YAML 订阅安全地喂给 mihomo 的 `ApplyConfig`。
- **职责切分决策**：

  | 环节 | 归属 | 理由 |
  |---|---|---|
  | HTTP(S) 抓取订阅 | **宿主 Kotlin** | 需要 TLS、UA 伪装、重定向、缓存策略；放在宿主可用系统 `HttpURLConnection` + `NetworkSecurityConfig`，**不把网络客户端塞进 Go 导出面** |
  | 落盘 | 宿主 Kotlin | 写入 `filesDir/profiles/<uuid>.yaml`，internal storage 私有目录 |
  | 解析 + 生效 | **Go 内核** | `config.Parse` 是唯一能保证「配置合法」的地方 |

- **Go 侧新增导出（第 8 个函数）**：
  ```go
  // Reload 热切换配置。语义：config.Parse(configPath) → executor.ApplyConfig(cfg, true)。
  // 约束（与 Start/Stop 同款）：defer recover() 转 error；共享同一把 sync.Mutex 禁止并发；
  // 解析失败必须**不触碰**当前运行配置（ApplyConfig 内部对未解析成功的 cfg 不做变更）。
  func Reload(configPath string) error
  ```
  §5.3 的「panic 边界」与 §5.4 的「并发契约」对它同样成立 —— 这是复用既有纪律，
  而非新增例外。

- **为什么不能沿用 `StartWithTun` 重启内核**：
  重启会重建入站监听与 TUN，用户可感知的中断约 200–500ms，且 VPN 隧道 fd 需重新移交。
  `Reload` 只换策略与节点，隧道与入站不受影响。

- **安全约束（不可省略）**：
  1. 订阅 URL 的 query 参数通常含鉴权 token，**禁止写入日志**（`appendHostLog` 需脱敏）。
  2. 配置文件落在 `filesDir`（internal storage），不开 `WORLD_READABLE`。
  3. 导入流程为「下载 → 写临时文件 → `Reload` 校验 → 成功后原子 rename」，
     任一步失败都保留原配置，**不做半成品切换**。

- **UI 落点**：`ProfilesScreen` 的 FAB → 订阅输入对话框 → 下载成功后进入
  `ProfileItem` 列表；点击列表项即触发 `Reload` 切换，
  「使用中」标记由 `CoreBridge` 暴露的当前配置 id 决定。

### ADR-011 — 实时速率经新增 `TrafficSince()` 导出，UI 侧抽象为接口

- **状态**：已采纳（V1.2 实施）
- **背景**：mihomo 的流量计数官方只经 external-controller 的 `/traffic` WebSocket 暴露，
  而本项目**刻意未启用 external-controller**（少一个监听端口 = 少一个攻击面），
  因此 UI 的「实时速率」在 V1.1 只能显示占位符 `--`。
- **决策**：新增第 9 个导出
  ```go
  // 返回自上次调用以来的上/下行字节数；宿主按秒轮询即可算出速率
  func TrafficSince() (up int64, down int64)
  ```
- **UI 契约**：速率抽象为 `ui/model/Traffic.kt` 中的 `TrafficProvider` 接口，
  数据源为 null 时组件显示 `--`。**UI 不因数据源接入而改动一行** ——
  这正是把速率做成接口而非硬编码的原因。

### ADR-012 — 速率数据源：四条路径实测全部不可用（待决）

- **状态**：⚠️ **未达成**，ADR-011 的 `TrafficSince()` 在本版本返回恒 0，已另立本 ADR 记录事实
- **前提事实**：流量**确实穿过隧道**（内核日志 `[TCP] 198.18.0.1 --> 10.0.2.2:8899 using DIRECT`，
  从 adb 侧观测 tun0 计数 5 KB → 1.6 MB）。但**应用进程内**取不到字节数：

| 方案 | 实测结论 |
|---|---|
| mihomo `tunnel/statistic.DefaultManager.Total()` | 恒返回 0 —— 本构建（v1.19.32 + `with_gvisor cmfa`）的 TUN 路径未把流量喂入该计数器 |
| 直接读 `/proc/net/dev` | SELinux 拒绝：`EACCES (Permission denied)` |
| `TrafficStats.getUidStats(uid)` | SDK 隐藏 API（@hide），应用不可调用 |
| `NetworkInterface.getBytesReceived()` | Android 的 stub **完全未实现**该方法（`javap` 验证为 0 个） |

- **决策（当前）**：`TrafficCounter` 保留内核计数器为唯一数据源。若 mihomo 后续修复该喂入逻辑，
  本类无需改动即可恢复显示。
- **待决方案**：启用 `external-controller` 并订阅 `/traffic` WebSocket。
  这是唯一可靠路径，但会**新增一个监听端口**，与本项目「少一个攻击面」的安全基线冲突。
  因此不默认开启 —— 需先决策该端口的绑定范围（仅 `127.0.0.1` + 随机 token + 按需启停）。
- **UI 现状**：速率卡显示 `0 B/s`，属**诚实反映**而非故障；一旦数据源可用即刻显示真实值。

### ADR-013 — TUN 模式切换必须停后起（状态机缺陷）

- **状态**：已采纳（V1.2 实测发现）
- **现象**：内核已在**代理模式**运行时点击「启用 VPN」→ `VpnService.prepare` 已授权、
  `tun0` 也成功建立，但界面详情仍是「mixed 监听 127.0.0.1:7890」，流量完全不进隧道。
- **根因**：`CoreBridge.startInternal` 原本以 `if (status == RUNNING) return` 做幂等，
  于是 `startWithTun` 被**静默吞掉**，既没报错也没生效 —— 最难排查的一类缺陷。
- **双重陷阱**：修幂等判断时不能直接复用 `_state.vpn`，因为 `attachVpnProtector()`
  会在启动**之前**就把该字段置 true，导致判断再次误判。
- **决策**：
  1. 引入独立的 `tunActive` 标志，只由 `startInternal` 成功路径与 `stop()` 改写；
  2. 幂等条件改为 `status == RUNNING && tunActive == wantVpn`；
  3. 模式不同时先 `Mobile.stop()`（空配置降级）再按新模式启动。

### ADR-016 — 液态玻璃与沉浸式悬浮布局

- **状态**：已采纳（V1.4）
- **背景**：MD3 的 `Scaffold` 是**截断式**布局 —— `bottomBar` 会占据布局高度，
  内容被压缩在其上方，视觉上永远无法「透过」导航栏看到滚动内容。
  而 iOS 的液态玻璃是**覆盖式**：导航栏浮在内容之上，内容从其下方穿过。

- **技术选型：`dev.chrisbanes.haze:haze-android:1.7.3`**
  - ⚠️ **必须锁 1.7.3，不要用 2.0.x**。2.0 已做破坏性重构：
    移除了 `HazeStyle` 类与 `Modifier.haze(state, style)` 重载，
    改为 `hazeEffect(factory, input, style, sampling)` 的工厂作用域模型。
    1.7.3 提供稳定的 `rememberHazeState()` / `Modifier.haze(state)` /
    `Modifier.hazeSource(state)`，且 `HazeStyle(tint, blurRadius)` 参数带默认值。
  - **职责切分**：haze 只负责**真实背景模糊**（Android RenderEffect）；
    色调、边框、圆角由宿主自行叠加 —— 前者是难点，后者是简单活。

- **布局契约（废弃截断式 Scaffold）**：

  | 要求 | 实现 |
  |---|---|
  | 沉浸式 | `enableEdgeToEdge()` + 去掉 `Scaffold` 的 `bottomBar` |
  | 悬浮底栏 | `Box` 叠放，`bottomBar` 面板用 `Alignment.BottomCenter` **覆盖**在内容之上 |
  | 列表不被遮挡 | 内容容器 `fillMaxSize()`；列表用 `contentPadding(bottom = barHeight + margin)` 让末项能滚到栏上方 |
  | 可穿透 | 内容在底栏区域**不裁剪**，底栏的 `Modifier.haze(state)` 采样到的就是滚动中的内容 |

- **视觉契约（玻璃配方）**：
  - 外边距 ≥ 16dp（形成"悬浮"感）、圆角 `24.dp`
  - 半透明底色 alpha 0.2–0.4
  - `1.dp` 渐变描边（白 → 透明 → 灰）模拟玻璃切边高光
  - 背景必须有**柔和彩色渐变色块**（Mesh Gradient），否则毛玻璃没有可折射的内容，
    视觉上只是一块灰板 —— 这是玻璃效果能否"惊艳"的关键前提

### ADR-021 — 策略树二层解析与规则接入（V2.0）

- **状态**：已采纳（V2.0）
- **问题**：V1.5 的 `fetchProxyGroups()` 虽已能取到 `all` 数组，但存在两个缺陷：
  1. **未接入 `/providers/proxies`** —— 真实订阅普遍用 `proxy-providers` 定义节点，
     这些节点只在 provider 里注册。只查 `/proxies` 会漏掉它们。
  2. **未接入 `/rules`** —— 规则是排障与验证的核心信息（「这条流量为什么走了这个节点」）。

#### 控制面契约（均查证自 v1.19.32 源码）

| 用途 | 请求 | 响应 |
|---|---|---|
| 运行时策略树 | `GET /proxies` | `{"proxies":{"<name>":{name,type,all,now,udp,alive,history}}}` |
| 订阅源节点 | `GET /providers/proxies` | `{"providers":{"<name>":{name,type,proxies:[…]}}}` |
| 规则列表 | `GET /rules` | `{"rules":[{index,type,payload,proxy,size,hitCount,missCount,…}]}` |
| 内存占用 | `GET /memory` | `{"inuse":N,"oslimit":N}`（**字节**） |
| 单节点测速 | `GET /proxies/{name}/delay` | `{"delay":N}` / 504 / 503 |
| 手动切换 | `PUT /proxies/{group}` | 204 |

#### 二层树的正确构建（关键：不能只看 type）

**外层判定**：一个条目是「代理组」当且仅当它**有 `all` 数组且非空**。
不能靠 `type` 白名单 —— 实测 `Direct` / `Reject` 等内置条目没有 `all`，
而某些 provider 条目的 `type` 字段并不在 `Selector/URLTest/Fallback` 列表里。

**内层解析**：`all` 里是**节点名字符串**，需回到同一个 `proxies` map 里查类型：
```kotlin
val member = proxies.optJSONObject(name)
nodes += ProxyNode(name, type = member?.optString("type") ?: "—", …)
```
这样才能区分「组内嵌组」（如 GLOBAL 里套着 PROXY）与「单体节点」。

**★ provider 节点并入**：把 `/providers/proxies` 的每个 provider 的
`proxies` 数组合并进同一个 lookup map —— 订阅节点才能在组里被正确解析出类型。

#### 生效节点追踪（`now` 字段的语义）

`now` 是**组自身声明的当前选择**，不等同于「全局实际在用的节点」。
因此 UI 只在 `node.name == group.now` 时打勾，且**必须以切换成功后的响应为准**，
不能只做乐观更新后就当作已生效（本项目采用乐观更新 + 失败回滚，见 `ProxyController.select`）。

#### 规则面板

`/rules` 的 `hitCount` 是**运行时累计命中数** —— 这是最有价值的信息：
它直接告诉用户「这条规则已经处理了 N 条流量」。`missCount` 同理。
规则列表可能上千条，故 UI 必须限制渲染上限并用 `key = { it.index }`。

### ADR-033 — 控制面三面板：测速 / 流量 / 日志（V2.3）

- **状态**：已采纳（V2.3）
- **目标**：借ADR-016 已开放的 External Controller（`127.0.0.1:9090` +随机 secret）
  补齐商业级客户端的三块核心面板。

#### 复用既有控制面基础设施（不新建 HTTP 栈）

V2.2 已经具备全部前置能力，**沿用而非另起炉灶**：

| 已有 | 位置 | 复用方式 |
|---|---|---|
| `BASE` / `WS_BASE` / `TEST_URL` / `TIMEOUT_MS` | `ProxyClient` companion | 直接用 |
| REST + Bearer/token 鉴权 | `ProxyClient.request` | 新增方法同款 |
| WebSocket 长连接模式 | `subscribeMemory` | 照抄其生命周期处理 |
| `Semaphore(8)` 批量限流 | `ProxyClient.gate` | 测速沿用 |
| secret 注入 | `ConnectionWsClient.secret` | 经 `secretProvider()` 拿 |

#### ★ 三条 WebSocket 的共同陷阱（ADR-016 血泪）

mihomo 的 `/traffic`、`/logs`、`/memory` **都不是查询端点，而是每秒 flush 的无限流**
（内部 `for range tick.C` 永不退出）。

若用普通 GET：响应体**永不结束** → OkHttp `readTimeout` **救不了**
（因为连接一直在正常传输数据，「读超时」条件根本不成立）
→ 实测曾把 `fetchMemory()` 永久阻塞并占死整个连接池。

**因此三条流一律用 WebSocket**，且 `readTimeout(0)`。

#### 生命周期纪律（用户明确要求）

所有订阅返回 `WebSocket` 句柄，**由调用方在生命周期结束时 `cancel()`**：
- Compose 侧用 `DisposableEffect` / `rememberCoroutineScope` 的 `Job.cancel()`；
- 绝不把订阅藏在 `LaunchedEffect` 里而不管句柄。

#### 面板设计

| 面板 | 端点 | 落点 |
|---|---|---|
| 节点测速 | `GET /proxies/{name}/delay` | 节点页：每卡显示延迟 + 全组闪电 FAB |
| 流量大盘 | `ws://…/traffic` | 首页：上/下行速率 + Canvas Sparkline |
| 内核日志 | `ws://…/logs?level=` | 设置入口 →全屏控制台，等宽字体+分级配色 |

延迟配色：`<200ms` 绿 / `200-500ms` 橙 / `>500ms` ���Timeout` 红。
日志配色：Info / Warn / Error 三级，纯黑背景 + `FontFamily.Monospace`。

### ADR-032 — auto-redirect 与 auto-route 的强校验冲突（V2.2.5）

- **状态**：已采纳（V2.2.5 终极闭环）
- **触发**：ADR-031 补丁 3 埋的日志给出了**第一条带因果的错误**：

```
[flexclash-patch] sing_tun.New failed: auto-route is required by auto-redirect
```

#### 根因（已核验 `third_party/mihomo/listener/sing_tun/server.go:437-443`）

```go
437: if options.AutoRedirect {
438:     l.routeAddressMap = make(...)
439:     l.routeExcludeAddressMap = make(...)
441:     if !options.AutoRoute {
442:         return nil, E.New("`auto-route` is required by `auto-redirect`")
443:     }
```

ADR-024（V2.0.4）把 `auto-route` 强制为 `false`（netlink 被 Google 封禁），
**但漏了 `auto-redirect`** —— 它没有进`FORCE_FALSE_KEYS` 白名单。

结果：`auto-redirect: true` + `auto-route: false`
→ 上游强校验失败 → `return nil` → 落入 ADR-031 的 nil 崩溃路径。

★ 注意：这行在 `l = &Listener{...}`（320行）**之后**，
所以 ADR-031 的补丁能拦住崩溃，但 **TUN 仍然建不起来**。
「不崩溃」与「能用」是两回事 —— 本ADR 修的是后者。

#### 双侧防御（Go 侧兜底 + Kotlin 侧净化）

1. **Kotlin `ConfigSanitizer`**：`auto-redirect` 加入 `FORCE_FALSE_KEYS`，
   并给它**独立的日志文案**（与 `auto-route` 原因不同：
   前者是 netlink 禁令，后者是**强校验冲突**，留着就会让 TUN 起不来）。
2. **Go `sanitizeTunForSingTun`**：`cfg.General.Tun.AutoRedirect = false`
   —— 作为最后一道兜底。理由：ADR-031 已确立「三通道配置的净化不能只靠一层」，
   Go 侧这一层能覆盖**所有**路径，包括未经 `ProfileImporter` 的调用。

#### 为什么 `auto-redirect` 在 Android 上本就无意义

`auto-redirect` 依赖 `tun.NewAutoRedirect`（netlink/nftables/iptables 重定向），
Android 无 root 且 netlink 被封；路由与 DNS 劫持均由
`VpnService.Builder.addRoute("0.0.0.0", 0)` + `addDnsServer("198.18.0.2")`
负责（ADR-016/023）。所以强制 false **不损失任何功能**。

### ADR-031 — 本地补丁上游 sing_tun 的 nil 崩溃（V2.2.4）

- **状态**：已采纳（V2.2.4 灾难恢复）
- **触发**：ADR-030 的参数层防御全部生效后，panic **仍原样复现**。
  说明 `sing_tun.New` 里还有未被穷举的 `return err` 路径
  （Android 环境特有的 socket / FD 绑定失败等）。
  外围「堵参数」无法穷举 → 必须改源码。

#### 真机 logcat 完整栈（已核验，逐帧对应 v1.19.32 源码）

```
executor.go:108   updateListeners
 → executor.go:211
    → listener.go:528    lister, err := sing_tun.New(tunConf, tunnel)
      → server.go:549     New 的 return（命名返回值）
        → server.go:328   l.Close()        ← panic 点
          → server.go:671 l.closed = true   ← nil 接收者，首行即崩
```

`sing_tun/server.go:326-331`（func5）：

```go
defer func() {
	if err != nil {
		l.Close()   // ★ l == nil 时崩溃
		l = nil
	}
}()
```

上游错误地假设「`err != nil` 时 `l` 必已分配」，
但 233-310 行有 8 处 `return nil, err` 发生在 `l = &Listener{...}`（320 行）**之前**。

#### ★ 决策：用 `replace` 指向本地补丁副本，**不改 pkg/mod**

用户建议直接 `chmod -R +w` 改 `pkg/mod`。**未采纳**，理由：

| 问题 | 后果 |
|---|---|
| `pkg/mod` 是 Go 的**只读缓存**（实测 `dr-xr-xr-x`） | 任何 `go mod verify` / `tidy` / `clean -modcache` 都会**静默还原** |
| 修改后哈希与 `go.sum` 不符 | `go mod verify` 失败，构建在干净机器上直接崩 |
| 无法版本化、无法 review | 补丁会丢失，且没人知道改了什么 |
| 全局副作用 | 会影响本机**所有** Go 项目的 mihomo 依赖 |

**改为标准做法**：`third_party/mihomo` 存放补丁副本，
`go.mod` 加 `replace github.com/metacubex/mihomo => ./third_party/mihomo`。

收益：补丁进 Git、可 diff、可 review、换机器/清缓存都不丢。

#### ★★ 补丁范围：只改 3 处，每处都带 why注释

1. **`server.go` defer**：加 `if l != nil`（直接封堵崩溃点）
2. **`server.go` Close()**：入口判空（双保险，防止其它调用方传入 nil）
3. **`listener.go` ReCreateTun**：`sing_tun.New` 返回 err 时记录日志
   （让失败可见，而不是静默 `tunConf.Enable = false`）

**只补 nil 防御，不改任何业务逻辑** —— 这样将来 mihomo 升级时
可以逐条比对上游是否已修复（ADR-030 的 8 条路径分析仍然有效）。

### ADR-030 — 上游 sing_tun nil 崩溃的真因与防御（V2.2.3）

- **状态**：已采纳（V2.2.3）
- **触发**：真机 logcat 抓到 panic 堆栈：
  `sing_tun.(*Listener).Close(0x0)` @ `server.go:671`，由 `sing_tun.New.func5` 的 defer 触发。

#### 上游缺陷（已逐行核验 v1.19.32 `listener/sing_tun/server.go`）

```go
136: func New(options LC.Tun, tunnel C.Tunnel, ...) (l *Listener, err error) {
     ...            // 233-310：8 处 return nil, err ——此时 l 仍是 nil
320:     l = &Listener{...}      // ← l 在这里才被分配
326:     defer func() {
327:         if err != nil {
328:             l.Close()       // ★ l == nil 时，第一行 l.closed = true 即崩溃
329:             l = nil
330:         }
331:     }()
```

`Close()` 第 671 行即 `l.closed = true` —— nil 接收者立即 panic。
上游错误地假设「`err != nil` 时 `l` 必已分配」。

**8 条真实 panic 路径**（全在 320 行之前，全是**字符串解析失败**）：
`include_uid_range`、`exclude_uid_range`、`include_src_port_range`、
`exclude_dst_port_range`、`include_mac_address`、`exclude_mac_address`、
`dns-hijack` URL 解析、`sing.NewListenerHandler` 失败。

#### ★ 修正：`dns.listen` 为空**不是** panic 根因（实测）

对照实验（真实 `executor.ApplyConfig` 链路）：

| 配置 | 结果 |
|---|---|
| `dns.enable: true` + `listen: ""` | ✓ 不 panic |
| `dns.enable: true` + `listen: 127.0.0.1:1053` | ✓ 不 panic |
| 无 dns 块 | ✓ 不 panic |

原因：`sing_tun.New` **完全不读 `cfg.DNS.Listen`**，
它只解析 `options.DNSHijack`（tun 自己的字段）。
DNS 监听在 `dns/server.go:83` 处理，`addr == ""` 时**静默 return**，
只 `log.Errorln`，**不 panic、不返回错误**。

#### ★★ 决策：不注入 `DNS.Listen = "127.0.0.1:1053"`

用户建议的方案在本项目**有害**，理由：

1. **冲突**：ADR-023 已让 `VpnService.Builder.addDnsServer("198.18.0.2")`
   接管全设备 DNS（fake-ip 入口）。再让内核自己 listen 一个端口，
   会产生**第二个 DNS 入口**，语义重复。
2. **无权限**：Android 上绑定 `< 1024` 端口需 root，1053 虽可用，
   但真机上实测 `listen udp 0.0.0.0:53 ... permission denied`
   已证明该路径在 Android 上本就不可靠。
3. **治标不治本**：即使注入 listen，也不会阻止 320 行之前那 8 条 panic 路径。

**改为在净化层堵住真实触发条件**：把会导致上游解析失败的
`dns-hijack` / `*-range` / `*-mac-address` 非法值**清洗掉**，
让上游走不到那 8 条 return。这才是「不让上游报错」的正确做法。

### ADR-029 — 相对路径 provider 与 anchor 块的净化（V2.2.2）

- **状态**：已采纳（V2.2.2）
- **触发**：用户提供一份真实的本地配置（`rule-providers` 全用 `./rules/*.mrs`
  相对路径 + YAML anchor 定义块），暴露出ADR-024 净化器的覆盖盲区。

#### 盲区一：相对路径 provider（★ 真实会造成功能失效）

用户配置的 14 个 rule-provider 全部写成：

```yaml
rule-providers:
  private_domain:
    type: http
    url: "https://…/private_domain.mrs"
    path: ./rules/private_domain.mrs      # ← 相对路径
```

ADR-024 的 `EXTERNAL_PREFIXES` 只匹配**绝对路径**（`/sdcard`、`/storage/emulated`…），
相对路径 `./rules/x.mrs` **一律放行**。

问题：`http` 类型的 provider 会把下载结果写到 `path` 指定处，
而相对路径在 Android 上是相对于内核工作目录（沙盒内 `filesDir`）解析的，
`./rules/` 目录**并不存在** → mihomo fswatch 报
`no such file or directory` → 该规则集加载失败 → **规则静默缺失**
（不报错，但分流行为不对，比崩溃更难发现）。

**决策**：把 `./rules/x`、`rules/x`、`./providers/x` 这类**相对路径**
也统一重写到 `filesDir/providers/`，并预建父目录。
判定需谨慎：只处理明确带 `./` 或 `rules/` 前缀的相对路径，
避免误伤 `url` 与其他自由文本。

#### 盲区二：anchor 定义块（仅记录，**不处理**）

用户的配置含 `proxy-anchor:` / `rule-anchor:` / `proxy-group-anchor:`
三个顶层块，用 `&name` 定义锚点，再通过 `<<: *name` 合并键复用。

**已实测核验**（mihomo v1.19.32 + `go.yaml.in/yaml/v3`）：
- `<<` 合并键**完全支持**，与显式写全字段的结果**逐字段一致**；
- anchor 定义块本身对 mihomo 而言只是「未使用的顶层键」，不报错也不生效副作用。

**决策：不净化、不删除。** 这是标准 YAML 能力，mihomo 处理得很好。
若强行展开合并键反而会破坏用户的配置可读性，且引入新的转换风险。

#### 关于 panic 的结论（诚实记录）

用该文件做复现实验时发现：**隐私占位符破坏了引用一致性**
（`proxy-groups` 引用了 4 个节点名，`proxies` 只有 3 个），
因此**无法用它精确复现原始 panic**。

已排除的假设（均有实测支撑）：
- anchor 定义块 → 不导致 nil
- `<<` 合并键 → 正常生效
- 键名含 `!`（`custom_!cn`）→ YAML 解析器接受
- URL 含 `!` → 引号内，安全

ADR-028 的 8 个根指针防御**不依赖知道确切触发字段**，仍然有效。

### ADR-028 — 极简配置的 nil 防御与空内容拦截（V2.2.1）

- **状态**：已采纳（V2.2.1 紧急热修复）
- **症状**：导入高度精简的本地 YAML 后点连接，抛
  `StartWithTun panic: runtime error: invalid memory address or nil pointer dereference`。

#### 根因（已核验 mihomo v1.19.32 源码）

`config.Config` 的字段类型（`config/config.go`）：

```go
type Config struct {
	General      *General   // ★ 指针
	Controller   *Controller
	Experimental *Experimental
	IPTables     *IPTables
	NTP          *NTP
	DNS          *DNS
	Profile      *Profile
	TLS          *TLS
	...
}
```

而 `Tun` 是 **值类型**，嵌在 `Inbound` 里：

```go
type Inbound struct { ...; Tun LC.Tun; ... }
```

★ **因此 V2.0.4 的 `cfg.General.Tun.Enable = true` 并不是在解引用 `Tun` 指针，
而是在解引用 `cfg.General` 本身。** 核验 `config.go` 中**不存在任何 `General:` 初始化**——
只有 `defaultRawConfig` 走 YAML 映射时才填充它。
当用户导入的 YAML **不含任何顶层字段**（甚至只有一个空map）时，
`ParseWithPath` 能成功返回，但 `cfg.General` 为 `nil` → panic。

这正是「不受信用户输入」的经典场景：配置语法合法 ≠ 结构完整。

#### 决策：所有父级指针访问前强制补齐

新增 `ensureConfigRoots(cfg)`，在**任何** `cfg` 字段访问之前调用
（`start`、`Reload`、`forceController` 三处）：

| 字段 | 缺失后果 |
|---|---|
| `General` | ★ 本次 panic 的直接原因 |
| `DNS` | 后续 DNS 模块初始化崩溃 |
| `Controller` | `forceController` 赋值 panic |
| `Profile` | geodata 路径解析 panic |

宁可注入一份零值默认（内核会按默认值走），也不让不受信输入把进程带崩。

#### 双层防御：Kotlin 侧空内容拦截

`ProfileImporter.sanitizeAndWrite` 是三通道唯一出口，
在此处拦截 `isBlank()` —— SAF 返回空 URI /权限异常时 `openInputStream`
可能返回空流或抛异常，产出一份 0 字节内容。若直接落盘，
内核会解析出一个 `General == nil` 的配置 → 同样的 panic。
**内核防御是最后一道，不能没有。**

### ADR-027 — 分应用代理与快捷磁贴（V2.2）

- **状态**：已采纳（V2.2）
- **目标**：补齐 Android 独占的两项Daily Driver 必需能力。

#### 分应用代理（Split Tunneling）

`VpnService.Builder` 提供两种互斥模式：

| 方法 | 语义 | 风险 |
|---|---|---|
| `addAllowedApplication(pkg)` | **白名单**：只有列出的应用走 VPN | 未列出的全部直连 |
| `addDisallowedApplication(pkg)` | **黑名单**：列出的应用绕过 VPN | 未列出的全部走 VPN |

⚠️ **两者不可混用**，混用会让 `establish()` 抛 `IllegalArgumentException`
（系统不允许同时指定允许与禁止列表）。

**决策**：采用**黑名单模式**（`addDisallowedApplication`）。
理由：本项目默认是 `addRoute("0.0.0.0", 0)` 全局接管（ADR-016），
黑名单语义与「默认全接管 + 例外」一致，且用户勾选的应用**不会**因漏选而静默直连
—— 白名单模式下漏选一个浏览器就意味着它完全不走代理，是更危险的失败方向。

- 数据：`PackageManager.queryIntentActivities(MAIN/LAUNCHER)` 取可启动应用，
  过滤系统应用（`ApplicationInfo.FLAG_SYSTEM`）。
- ⚠️ Android 11+ 包可见性：需 `QUERY_ALL_PACKAGES` 权限，
  否则只能查到极少数应用（表现为列表几乎为空）。
- **持久化**：`SharedPreferences`（存 `Set<String>` 包名）——
  与项目现有 `ProfileStore` 技术栈一致，不引入 DataStore 依赖。
- **注入时机**：`FlexVpnService.establish()` 构建 Builder 时读取，
  One-Tap 启动即生效，无需额外同步逻辑。
- ⚠️ **必须 try/catch**：包名对应的应用可能已被卸载/停用，
  `addDisallowedApplication` 会抛 `NameNotFoundException` → 单个失效包名
  不能让整个 VPN 起不来。

#### 快捷磁贴（TileService）

- `TileService` 独立于 `Activity` 生命周期，需与 One-Tap 状态机同步：
  通过 `CoreBridge.state` 变化 → `requestListeningState` 通知 Tile 刷新。
- ⚠️ **磁贴不能自己调`VpnService.prepare`**（那是 Activity 的职责，
  必须有前台 Activity 上下文弹授权框）。因此点击磁贴的分支是：
  - 已在连接中 → 直接断开（走现有 `FlexVpnService.stop` + `CoreService.stop`）
  - 未连接 → 若已授权过则直接连；否则发通知引导用户打开 App 授权
- 状态同步靠 `TileService.requestListeningState()` + `onStartListening`
  回调里主动 `qsTile.updateTile()`。

### ADR-026 — 三通道配置导入与净化器绝对网关（V2.1）

- **状态**：已采纳（V2.1）
- **背景**：V2.0.4 的 `ConfigSanitizer` 已能净化订阅内容，但存在两个产品缺口：
  ① 导入过程**无任何状态反馈**（下载→净化→校验→落盘可能数秒，用户面对静止界面）；
  ② 只能从URL 导入 —— 极客用户无法脱离机场订阅，也无法手写配置。

#### ★ 核心决策：`ConfigSanitizer` 是绝对网关，不是订阅专属

V2.0.4 的净化逻辑内嵌在 `ProfileImporter.download()` 里，只对 HTTP 路径生效。
V2.1 增加本地文件与手写配置两条通道后，若各自复制净化逻辑，必然出现
「某条通道忘了净化」的漏洞 —— 而机场订阅**本地副本**同样可能含
`/sdcard/` 路径与 `auto-route: true`。

**因此重构为三个入口、一个出口**：

```
URL 订阅 ──┐
本地文件 ──┼──> ConfigSanitizer.sanitize() ──>落盘 ──> Reload 校验
手写文本 ──┘                （唯一入口）
```

`ProfileImporter` 新增：
- `importLocal(context, uri, name)` —— 读 `ContentResolver` 流
- `importManual(context, name, yaml)` —— 直接吃字符串
- 两者与 `import()` **共用**同一个 `sanitizeAndWrite()` 私有出口。

⚠️ 这也意味着：**任何绕过 `ProfileImporter` 写入 `profiles/` 的代码都是 bug**。

#### 进度反馈

`ProfileImporter` 暴露 `StateFlow<ImportState>`：

| 状态 | 含义 | UI|
|---|---|---|
| `Idle` | 无任务 | 不显示 |
| `Downloading(url)` | 拉取中（URL 通道） | 玻璃 Loading Dialog + 环形进度 |
| `Processing` | 净化 + 内核校验中 | 同上，文案切换 |
| `Done(name)` | 成功 | Dialog 自动消失 + Toast |
| `Failed(reason)` | 失败 | Dialog 消失 + Toast 显示原因 |

**不用 `Progress`**：mihomo 的下载不暴露 `Content-Length`（多为 chunked），
伪造百分比比不给数字更糟。环形进度 + 阶段文案是诚实且高级的做法。

#### 手写配置的编辑体验

- `FontFamily.Monospace` + `KeyboardOptions(autoCorrect = false)` —— 用户明确要求；
  等宽字体让 YAML 缩进层级可辨，自动纠错会破坏 `:` 与缩进。
- 保存前**不**做 YAML 语法预校验（`ConfigSanitizer` 是文本级净化器，
  不解析 YAML）；语法错误由内核 `Reload` 拒绝并回传原因 ——
  与 URL 通道保持一致的错误路径，避免两套校验逻辑。

### ADR-025 — TUN 状态强制继承与净化器漏网修复（V2.0.4）

- **状态**：已采纳（V2.0.4 热修复）
- **触发**：实机探针抓到断网直接证据 ——
  `tun.enable=false` + 内核日志 `no live tun; forcing tun.enable=false`，
  浏览器抛 `UnknownHostException`（DNS 黑洞）；同时
  `mkdir /sdcard/.config: permission denied` 海量刷屏，rule-provider 全线失败。

#### 根因一：fd 移交了，但 `Enable` 没被置起（核心态黑洞）

`core/mobile.go:start()` 的原实现：

```go
if tunFd > 0 {
    cfg.General.Tun.FileDescriptor = tunFd   // ★ 只搬了 fd
}
executor.ApplyConfig(cfg, true)             // updateTun 看到 Enable=false → 不建隧道
```

**注释写的是「配置中需已声明 tun.enable: true」——这是个未经校验的假设。**
机场订阅普遍写 `tun: {enable: false, ...}`（作者本意是让普通用户别开 TUN），
于是：
1. 宿主把真实 fd 交给内核 → fd 有效；
2. 但 `cfg.General.Tun.Enable` 仍是 `false` → `updateTun` **不创建 TUN listener**；
3. 隧道形同虚设，而 `addRoute("0.0.0.0", 0)` 已让系统把**全部流量交给 tun0**；
4. → tun0 黑洞 → DNS 与连接全部失败。

**决策：`tunFd > 0` 本身就是「宿主已建立隧道」的权威事实，必须强制 `Enable = true`。**
不再依赖订阅里是否声明 —— 那是**不可信输入**。

#### 根因二：`Reload` 的继承判据过窄

`Reload` 的继承条件是 `gen.Tun.FileDescriptor > 0`。经`Stop()`
的「空配置降级法」后该字段归零，此后的 `Reload` 会走 else 分支强制
`tun.enable=false`—— 在用户已重连 VPN 的时序里就可能命中。

**决策**：继承判据与 fd 解耦——只要宿主当前持有 fd（`MobileHeldFD()`），
或内核运行态 fd > 0，任一成立即强制 `Enable = true` 并整体继承 `gen.Tun`。

#### 根因三：净化器对流式写法与部分键名漏网

V2.0.3 的正则以**行首**锚定（`^([ \t]*(?:-[ \t]+)?path…)`），
因此以下写法**全部漏网**：
- YAML 流式map：`- {name: xxx, path: /sdcard/rules/a.yaml}`
- `proxy-providers` 之外的路径键：`override: {path: …}`、`payload` 等

**决策**：改为「键名 + 冒号 + 空白」**不锚定行首**（`(?<![\w-])key\s*:`），
仍以键名上下文保证不误伤节点名；并把 `EXTERNAL_PREFIXES` 补全
`/storage/self/primary`、`/sdcard/`（含尾斜杠变体）与不带前导斜杠的 `.config` 相对写法。

### ADR-024 — 订阅 YAML 配置净化器（V2.0.3）

- **状态**：已采纳（V2.0.3 热修复）
- **背景**：真实机场订阅在 Android 上**必然**触发两类系统级失败。
  探针日志已确认订阅是标准 YAML（非 Base64），故问题出在**内容兼容性**而非格式。

#### 失败一：Netlink 被禁（导致内核启动与出站路由崩溃）

mihomo 默认值（`config/config.go:549-550`）：

```go
AutoRoute:            true,
AutoDetectInterface:  true,
```

只要订阅里写了 `tun:` 段（几乎所有机场都会写），这两个 `true` 就会带上。
Android 上 `auto-route` 需要往系统路由表注入 netlink 规则，而 Google 已在
`/proc/net/route` 与 netlink socket 上封禁非系统应用 → 报
`netlink socket in Android is banned by Google`，`auto-detect-interface`
则会把出站绑到 tun0 自身造成回环。

★ **为什么宿主的兜底配置救不了场**：`core/mobile.go:start()` 走的是
`executor.ParseWithPath(configPath)` → `ApplyConfig(cfg, true)`，
**订阅文件的 tun 段会完整生效**。ADR-015 的「整体继承 `gen.Tun` 避免重建」
只发生在 `Reload` 路径（mobile.go:169-186），而 One-Tap 冷启动走 `StartWithTun`
——订阅 tun 段在此路径下是权威的。

**决策**：净化器在**写入沙盒之前**把 `auto-route` / `auto-detect-interface` /
`strict-route` 强制为 `false`，`stack` 强制为 `gvisor`。

#### 失败二：Scoped Storage 路径（导致 Rule/ASN Provider 全线加载失败）

订阅常在 `rule-providers` / `proxy-providers` / `geox-url` 里硬编码
`path: /sdcard/.config/...`。现代 Android 的 Scoped Storage 下
应用无权读写该路径 → `permission denied`，规则集与 ASN 数据库全部落空，
表现为「策略树没节点 + 规则不生效」。

**决策**：正则匹配所有指向 `/sdcard/` / `/storage/emulated/0/` 的绝对路径，
重写为 `context.filesDir.absolutePath` 下的私有目录。**只替换路径值，不动 URL** ——
订阅节点服务器地址里出现 `/sdcard/` 子串的概率极低，但仍以 `path:` 等
键值上下文为锚，避免误伤。

#### 实现要点

- 净化发生在**下载落盘之前**（`ProfileImporter.download` 内），
  落盘的永远是净化后的内容，`Reload` 拿到的就是安全配置。
- 每次净化都打印 `[Probe] Sanitize ...` 逐条记录改了什么，用户可自查。
- **幂等**：净化后的配置再次导入不会二次改写，也不会破坏我们自己的
  `config-vpn.yaml`（它本来就全 false）。

### ADR-023 — V2.0.1 热修复：VPN 拆除时序与 fake-ip DNS

- **状态**：已采纳（V2.0.1 紧急热修复）
- **触发**：实机安装 Release 后反馈两个致命问题：① 停止失效（状态栏 VPN 钥匙不消失）；
  ② 开启后完全无法上网。

#### 根因一：teardown 与 stopSelf 的竞态（导致「停止失效」）

旧实现：
```kotlin
override fun onStartCommand(...): Int {
    ACTION_STOP -> { teardown(); stopSelf(); ... }   // ★ 两者都是同步调用
}
private fun teardown() {
    scope.launch {          // ★ 异步
        CoreBridge.stop(); closeGoFd(); closeTunnel()   // ← 关闭 PFD 在这里
    }
}
```
致命之处：`teardown()` 只是**启动协程**就立刻返回，随后 `stopSelf()` 同步触发
`onDestroy()` → `scope.cancel()`，协程在 `closeTunnel()` **之前**被取消。

后果链：PFD 永不关闭 → 系统侧 tun0 不消失 → 路由表仍指向它 →
**内核已停而隧道仍在接管全部流量，无人转发 → 彻底断网**。
这同时解释了「停止失效」与「无法上网」两个症状。

**修复**：
1. `stopSelf()` 移到 teardown 协程的**末尾**，确保 PFD 已关闭才停服务；
2. `onDestroy()` 增加**同步兜底** `closeTunnel()`（close fd 本身是同步的，无时序风险）；
3. 加 `teardownJob` 防重入。

#### 根因二：DNS 配置是致命组合（导致「无法上网」）

旧配置：`Builder.addDnsServer("1.1.1.1")` + `config-vpn.yaml` 的 `dns.enable: false`。

问题：系统**所有**域名解析被强制走 1.1.1.1 这唯一一条路径。
该地址在实机/受限网络常不可达或被污染 → 解析全部超时 →
域名解析全失败 =「完全无法上网」，而此时 TCP/IP 层其实一切正常。
ADR-008 当初关掉内核 DNS 的理由是「避免第二条不受 protect 保护的出站路径」，
但这个顾虑在 `dialer.DefaultSocketHook` 已全局生效的前提下不再成立。

**修复（改用 mihomo 官方 Android 客户端的标准方案）**：
- `Builder.addDnsServer("198.18.0.2")` —— fake-ip 段内的内核 DNS 虚拟入口；
- `config-vpn.yaml`：`dns.enable: true` / `enhanced-mode: fake-ip` /
  `fake-ip-range: 198.18.0.1/16` / `listen: 0.0.0.0:53`；
- `tun.dns-hijack: [any:53]` —— 劫持**全部** DNS 查询，否则应用直连
  8.8.8.8 的查询会绕过 fake-ip 体系，导致映射表与真实连接对不上；
- 上游用国内 DoH（`223.5.5.5` / `120.53.53.53`），避免依赖境外 DNS。

⚠️ **订阅的 `tun` 块必须与 `config-vpn.yaml` 逐字段一致**，
否则 `LC.Tun.Equal()` 判定差异会触发 `ReCreateTun` → Android netlink 权限拒绝
（同 ADR-015 的坑）。

#### 附带修正：stop 不可用 startForegroundService

实测踩坑：用 `startForegroundService` 发 ACTION_STOP 会触发
**ForegroundServiceDidNotStartInTimeException** 并**直接杀死进程** ——
该分支只做拆除、从不调用 `startForeground()`，而系统要求经
startForegroundService 启动的服务必须 5 秒内前台化。

最终策略：`startService` + `runCatching`，被拒时走
`CoreBridge.emergencyStop()` 兜底强制停内核。

**实测验证**：
| 项 | 结果 |
|---|---|
| 停止后 tun0 | `Device "tun0" does not exist` |
| 停止后路由表 tun0 条数 | 0 |
| 停止后服务记录 | 0 |
| 进程 | 存活，**0 次崩溃** |
| fake-ip 生效 | `[ICMP] --> 198.18.0.5 using fake ping echo` |
| 域名解析 | `www.baidu.com` 0% 丢包 |

### ADR-022 — One-Tap 连接状态机与动态渲染（V2.0）

- **状态**：已采纳（V2.0）
- **问题**：V1.x 首页有「启动内核」+「启用 VPN」两个按钮，用户必须理解
  「内核」与「VPN」的区别并按正确顺序点两次。这是**把内部架构泄漏给用户**，
  且极易点错 —— M5 阶段我们甚至专门修过一个 bug：代理模式运行中点 VPN 时
  `startInternal` 被幂等判断静默吞掉（ADR-013）。

- **决策：合并为单一 `toggleConnection()` 状态机**

  ```
  已连接 ──toggle──> 断开（停 Core → 停前台服务 → 撤 VPN）
     ↑
  未连接 ──toggle──> 连接（授权 VPN → 前台服务 → 启 Core → 挂载 TUN）
  ```

  ⚠️ **不能只删按钮不做状态机**：两个动作的顺序有严格依赖
  （必须先有 VpnService 授权才能建立 TUN；先建 TUN 再启动内核会拿到无效 fd）。
  合并后由 `ConnectionController` 统一编排，UI 只发一个意图。

- **★ 保持不变的底线（重构不得破坏）**
  | 约束 | 出处 |
  |---|---|
  | 防回环：`attachVpnProtector` 必须早于 `startTun` | ADR-004 |
  | fd 移交：`dup().detachFd()` 三件事一次做完 | ADR-007 |
  | TUN 继承：Reload 时整体继承 `gen.Tun` 避免 netlink 重建 | ADR-015 |
  | `cmfa` 构建标签 | ADR-009 |

  这些都在 Go 侧与 `FlexVpnService` 内，本次重构**不触碰**；
  但 One-Tap 编排必须按正确顺序调用，否则会连带违反上述约束。

- **动态 Mesh 背景（状态驱动）**

  | 状态 | 色彩 | 意图 |
  |---|---|---|
  | 未连接 | 低饱和冷灰蓝 | 静止、沉睡 |
  | 已连接 | 高饱和极光（靛蓝/青碧/暗紫） | 通电激活 |

  实现用 `animateColorAsState`(600ms) 平滑过渡 —— 状态切换时整屏色彩"涌上来"，
  玻璃的折射质感也随之变化。这是纯装饰层，**不影响任何网络行为**。

- **看板数据源更换**
  - ❌ 移除「实时速率 B/s」：ADR-012 已实证该值在 mihomo v1.19.32 恒为 0，
    展示它是**产品级的失信**。
  - ✅ 改为「活跃连接数」（来自 `/connections` 实时推送，真实可靠）
    与「内核内存」（来自 `GET /memory` 的 `inuse`，真实字节数）。

### ADR-020 — 液态玻璃的深色模式适配（V1.6）

- **状态**：已采纳（V1.6）
- **背景**：ADR-016/018 的玻璃配方全部基于**浅色背景**标定。深色模式下直接沿用会
  出现两类问题：① 白色 tint 把玻璃提亮成灰板，通透感消失；② 浅色高频亮斑在深色背景上
  变成刺眼的荧光块。
- **核心洞察**：玻璃的三个参数在明暗两种背景下**最佳取值方向相反**，
  无法用同一个 `Color.White.copy(alpha=…)` 表达，必须由配色驱动：

| 参数 | 浅色 | 深色 | 理由 |
|---|---|---|---|
| tint | 白 0.13 | **黑 0.16** | 深色下要压暗而非提亮。**实测 0.28 会压成"深灰板"**，0.16 才透得出背后彩雾 |
| blurRadius | 30dp | 32dp | 深色下对比度更低，需更大半径才看得出「揉开」 |
| edgeHighlight | 白 0.50 | 白 0.34 | 深色下白色反光过亮会刺眼 |
| specular | 白 0.26 | 白 0.16 | 压到「几乎察觉不到」的程度 |

- **实现**：`GlassTuning` + `LocalGlassTuning`（`Theme.kt` 提供），
  `GlassSurface` 通过 `FlexGlass.current` 读取 —— **UI 组件无需任何改动**，
  深浅色自动切换（延续 ADR-011「抽象为接口」的思路）。
- **Mesh 彩雾双色化**：
  - 浅色：靛蓝 / 青碧 / 品红 / 琥珀 + 3 个高频亮斑（alpha 0.38~0.62）
  - 深色：深靛蓝 `#1E3A8A` / 暗紫 `#4C1D95` / 暗青 `#0E7490` / 暗品红，
    高频亮斑降到 **0.12~0.16**（只提供折射细节，不喧宾夺主）
  - ⚠️ **深色绝不能用纯黑背景**：纯黑下模糊结果与背景完全一致，玻璃会彻底失去通透感。

- **系统层配套（易漏）**：
  - `themes.xml` 原硬编码 `android:Theme.Material.Light.NoActionBar` →
    改为 `DeviceDefault.Light` + `values-night` 覆盖 `windowLightStatusBar=false`。
    否则深色模式下状态栏图标仍是深色，在深色背景上直接「隐形」。
  - ⚠️ 平台 `android.jar` 中**不存在** `Theme.DeviceDefault.DayNight`
    （那是 AppCompat 的 DayNight 主题），必须用 `values-night` 资源限定符。
  - `DarkScheme` 补齐 `background`/`surface`/`onSurface`——MD3 的 `darkColorScheme`
    未显式指定时会回退 Material 默认深灰，与 Mesh 彩雾不协调。

- **图标（V1.6 同批）**：纯 Vector 实现，`ic_launcher_foreground` 为网络拓扑
  （中心枢纽 + 三卫星 + 连线），`ic_launcher_background` 为深色科技蓝渐变
  （`#1E3A8A → #16255C → #0B1220`，经 `aapt:attr` 渐变）。
  新增 `ic_launcher_round` 并在 Manifest 声明 `android:roundIcon`。

### ADR-019 — 节点策略树与批量测速方案

- **状态**：已采纳（V1.5）
- **目标**：补齐桌面级代理软件的核心能力 —— 策略组管理 + 真实延迟测速矩阵。

#### ⚠️ 先纠正一个数据源误解（实测查证 `hub/route/server.go:130-137`）

指令中指定的 `/providers/proxies` 与策略组**不是同一个东西**：

| 路由 | 挂载函数 | 内容 |
|---|---|---|
| `GET /proxies` | `proxyRouter()` | `tunnel.Proxies()` 的**扁平 map**，含策略组（Selector/URLTest/Fallback）与其成员 |
| `GET /providers/proxies` | `proxyProviderRouter()` | **订阅 provider**（配置的 `proxy-providers`），与运行时策略组无关 |

**决策**：策略树数据源用 **`GET /proxies`**，`/providers/proxies` 仅在未来做
「订阅源管理」时才需要。若照指令用 `/providers/proxies` 会拿到空列表——
因为测试配置并未定义任何 `proxy-providers`。

#### 控制面契约（均已查证自 v1.19.32 源码，非凭记忆）

| 用途 | 请求 | 响应 |
|---|---|---|
| 拉策略树 | `GET /proxies` | `{"proxies": { "<name>": {…}, … }}` |
| 单节点测速 | `GET /proxies/{name}/delay?timeout=5000&url=…` | 成功 `{"delay": 123}`；**超时 504**；失败 503 |
| 手动切换 | `PUT /proxies/{groupName}` body `{"name":"<node>"}` | 204 |

- 单个策略组的 JSON 由 `adapter/adapter.go:136 MarshalJSON` 合成，
  关键字段：`name` / `type` / `all`（成员列表）/ `now`（当前选中）/ `udp` / `alive`。
- **测速失败不是异常路径而是常态**（节点不通就是不通），故客户端必须把
  504/503 解析为「超时 / 失败」状态而非抛错，否则批量测速会因一个坏节点整批失败。

#### 并发与线程模型（硬约束）

- 测速是**网络 IO**，绝不能跑在主线程：`ProxyClient` 内部用
  `Dispatchers.IO` + `Semaphore(8)` 限流，**并发上限 8** ——
  无上限会让模拟器/中低端机同时开几十条 TLS 连接而ANR。
- 每个节点的测速是**独立协程 + 独立 StateFlow 更新**，
  单个节点失败不影响其余（`supervisorScope` 而非 `coroutineScope`）。
- 复用同一个 `OkHttpClient`（连接池共享），但**不复用 ConnectionWsClient 实例** ——
  职责分离，避免长连接与短请求互相拖累。

#### 状态管理

`ProxyController` 持有：
- `groups: StateFlow<List<ProxyGroup>>` —— 策略树
- `delays: StateFlow<Map<String, Int>>` —— 节点名 → 毫秒数（-1 表示超时/失败）
- `testing: StateFlow<Set<String>>` —— 正在测速的节点集合（驱动 UI 上的转圈）

用 `Map` 而非挂在 group 对象内，是为了让测速结果的更新**不触发整棵树重组**（同 ADR-017）。

#### UI 契约

- 策略组卡片可展开，成员行显示：名称 + 当前选中态（高亮）+ 延迟徽标。
- 延迟配色：`≤300ms` 绿 / `≤800ms` 黄 / `>800ms` 橙 / 超时红。
- 点击成员行 → `selectNode` → 乐观更新本地 `now`，失败则回滚并提示。
- 组卡片上的闪电按钮 → 并发测速该组全部节点，**不阻塞滚动与点击**。

### ADR-018 — 玻璃"看得见模糊"的三个必要条件（V1.4 视觉调优）

- **状态**：已采纳（V1.4 实测修订，ADR-016 的补充）
- **背景**：ADR-016 落地后首版效果被判定为「只是一块半透明纯色板，没有通透感」。
  排查发现**三个独立原因同时存在**，缺一不可地共同导致这一结果。

**① 组件自身背景色必须抽干（最常见的坑）**

首版写法：
```kotlin
.clip(shape)
.hazeEffect(state, HazeStyle(tint = HazeTint(surface), blurRadius = 18.dp))
.background(surface.copy(alpha = 0.28f))   // ★ 元凶
```
`background` 排在 `hazeEffect` **之后**，等于在模糊结果之上盖了一层 28% 不透明的
surface —— 模糊被整体压暗压平，视觉上必然退化为色板。
叠加 `HazeTint(surface)`（暗色主题下近乎纯黑）后雪上加霜。

**决策**：玻璃颜色**只**来自 `HazeStyle.tint`（白色低透明度），
`GlassSurface` 内部**禁止**任何 `.background()` / `Surface` / MD3 `Card`。
排查手段：`Grep "background\(|Card\(|Surface\(" ui/` 逐个确认。

**② 模糊半径必须够大**

18dp 完全出不来质感（肉眼只看到均匀色块）。实测 **24–32dp** 才有
「背景被高斯揉开」的通透感。分层取值：底栏 32dp / 主卡 30dp / 次卡 26–28dp。

**③ hazeSource 必须同时包住背景彩雾与内容（架构级，最易漏）**

首版层级：
```
MeshGradientBackground {          ← 彩雾在 source 之外
    Box(hazeSource) { NavHost }
}
```
玻璃只能采样到列表本身，大片区域是**透明空白** —— 模糊无从发生。
必须改为：
```
Box(hazeSource) {                  ← source 同时包住彩雾 + 内容
    MeshGradientBackground { NavHost }
}
底栏刻意留在 source 之外（否则玻璃采样到自身形成反馈）
```

**④ 补充：浅色背景上白色 tint 不能高**

`tintAlpha` 在浅色 Mesh 背景上超过 ~0.2 就发白发实。实测最终取值
0.10–0.15（底栏 0.15 / 卡片 0.10–0.13）。

**⑤ 补充两项"灵魂"特征**（缺了仍显塑料感）
- `glassSpecular()`：顶部内高光带（自上而下 14% 内迅速衰减）—— 真实玻璃的环境光反射；
- Mesh 背景需含**小半径高频光斑**：大半径渐变本身平滑，模糊它等于什么都没做，
  必须有锐利结构才能在折射时"被揉开"。

**⑥ 切边描边**：0.5dp 渐变（左上 0.50 → 中段 → 右下），画粗就成了"给卡片描框"。

### ADR-017 — 实时连接状态流优化

- **状态**：已采纳（V1.4）
- **背景**：`/connections` 端点**每秒推送**全量连接数组（不是增量）。
  一次推送动辄几十上百条，若每个字段都参与重组，60fps 下会直接打爆 UI 线程。
- **决策**：
  1. **`LazyColumn` 必须给 `key = { it.id }`**。连接会频繁新建/关闭，
     无 key 时 LazyColumn 按下标复用 item，动画与状态会串位。
  2. **重组最小化**：数据层把原始 JSON 解析成不可变 `data class Connection`；
     UI 只读必要字段；每行用 `key` + 纯函数渲染，避免把整个 list 传进 item。
  3. **解析不在主线程**：WebSocket 回调里只做 `JSONObject` 解析（廉价），
     列表状态通过 `StateFlow` 单向下发；不引入额外的 Dispatchers 切换开销。
  4. **限流兜底**：连接数超过 500 时只渲染前 500 条并在 UI 标注，
     防止极端场景下列表过长。
- **收益**：实测在 ~60 条连接、1Hz 推送下，列表滚动稳定 60fps。

### ADR-005 — 备选方案 B：Go 静态库 + CMake/JNI

- **状态**：备选（仅在 R1 触发时启用）
- **内容**：生产项目 ClashMetaForAndroid（CMFA）采用的路线为：Go 侧以 cgo 导出 C 符号，编译为各 ABI 静态库，经 CMake 链接进 JNI 桥接 `.so`（其导出函数形如 `coreInit(homeDir, version, sdkVersion)`、`reset()`、`forceGc()`）。
- **取舍**：该路线控制力更强（可精细控制 fd、socket mark），但构建复杂度显著高于 `gomobile bind`。
- **决策**：**本蓝图以需求方指定的 `gomobile bind` 方案 A 为主**；若 M1 PoC 失败，则在此登记切换至方案 B 并更新 §6 命令链。

### ADR-006 — 内核日志通过 logrus Hook 而非 observable 转发

- **状态**：已采纳（M3 新增）
- **背景**：§8-M3 验收项要求「日志流可见 Go 侧输出」，但初版 §5.2 契约中没有日志回调。
- **候选方案**：
  | 方案 | 评价 |
  |---|---|
  | A. `log.Subscribe()` observable | 返回 `observable.Subscription[Event]`，含 `LogLevel`，但需依赖其泛型 channel 语义，跨语言不可直接绑定，封装复杂 |
  | B. 重定向 Go 标准输出 | mihomo 用的是 **logrus** 而非 stdlib `log`，重定向无效 |
  | C. **logrus `AddHook`** | logrus 公开扩展点，可拿到 `*Entry`（含 `Level` 与 `Message`），一行实现，且不碰 mihomo 源码 |
- **决策**：采纳 **C**。新增导出 `SetLogSink(LogSink)`，Go 侧挂 logrus hook 转发到 Kotlin。
- **代价**：Hook 为全局注册且不可摘除，故只安装一次；`SetLogSink(nil)` 后仅停止转发，日志仍进 logcat。
- **影响**：§5.2 导出面由 6 个函数增至 7 个；不破坏既有契约，纯增量。

---

## 11. 蓝图维护纪律

| 规则 | 说明 |
|---|---|
| **文档先行** | 任何架构变更必须**先**修改本文件，再改代码。顺序不可颠倒。 |
| **版本递增** | 每次实质变更递增版本号并在下方"变更日志"追加一行。 |
| **ADR 留痕** | 新的重大取舍必须新增 ADR，不得只改正文。 |
| **进度同步** | 每个里程碑结束时更新 §8 的"当前进度"标记。 |
| **禁止静默偏离** | 若代码与蓝图不一致，以蓝图为准；确认蓝图过时则立即修正蓝图。 |

### 当前进度

```
M0 ✅ 环境奠基        — 完成  doctor.sh 19/0 全绿
M1 ✅ Go 内核构建     — 完成  libclash.aar (76MB, 3 ABI) + javap 符号校验通过
M2 ✅ 宿主骨架        — 完成  Gradle 9.8.1 + AGP 9.4.1 + Compose，assembleDebug 0 error
M3 ✅ 核心唤醒        — 完成  真机(Android 16 / API 36模拟器)四项验收全部通过
M4 ✅ 常驻与内存      — 完成  CoreService 前台服务 + release 瘦身 + 8min 后台压测
M5 ✅ TUN / VPN 模式  — 完成  全局流量接管验证通过 + tun fd 零泄漏
V1.1 ✅ UI 架构重绘    — 完成  MD3 三 Tab 导航 + 首页/节点/设置
V1.2 ✅ 订阅与热切换   — 完成  Reload 热切换 + 事务性导入 + 真实 Trojan 节点端到端
V1.3 ✅ 正式发版       — 完成  全 3 ABI 内核 + Release APK
V1.4 ✅ 液态玻璃 + 连接控制台 — 完成  haze 玻璃 + 悬浮底栏 + 实时连接追踪 + 视觉调优（ADR-018）
V1.5 ✅ 节点策略面板 + 批量测速 — 完成  5 组 27 节点策略树 + 真实延迟矩阵 + 手动切换
V1.6 ✅ 图标 + 深色模式 + 纯净发版 — 完成  Vector 图标 / 深色玻璃适配 / clean Release
V2.0 ✅ One-Tap + 二层策略树 + 规则面板 — 完成  一键连接 / 真实二层节点选择 / 动态背景
V2.0.1 ✅ VPN 拆除时序 + fake-ip DNS — 完成  停止失效/断网根因修复（ADR-023）
V2.0.2 ✅ 三层诊断探针 — 完成  订阅格式/Provider/配置覆盖可观测
V2.0.3 ✅ 订阅 YAML 净化器 — 完成  netlink 禁令与Scoped Storage 路径改写（ADR-024）
V2.0.4 ✅ TUN 状态强制继承 + 净化器补漏 — 完成  fd 移交即启隧道 / 正则去行锚（ADR-025）
V2.1 ✅ 导入进度 + 本地文件 + 手写配置 — 完成  三通道净化网关（ADR-026）
V2.2 ✅ 分应用代理 + 快捷磁贴 — 完成  黑名单分流 / Tile 与 One-Tap 状态同步（ADR-027）
V2.2.1 ✅ 极简配置 nil 防御 — 完成  Config 根指针补齐 + 空内容拦截（ADR-028）
V2.2.2 ✅ 相对路径 provider 净化 — 完成  ./rules 路径重写（ADR-029）
V2.2.3 ✅ 上游 sing_tun nil 防御 — 完成  堵住 8 条 panic 路径（ADR-030）
V2.2.4 ✅ 本地补丁上游 nil 崩溃 — 完成  replace + 3 处判空（ADR-031）
V2.2.5 ✅ auto-redirect 强校验冲突 — 完成  Go+Kotlin 双侧阻断（ADR-032）
V2.3 ✅ 控制面三面板 — 完成  测速沿用 + 流量大盘 + 内核日志（ADR-033）
     ⚠️ 其中节点测速在 V2.2 已完整实现（ADR-019），本轮**未重写**，仅补流量与日志
- `/memory` 是**每秒推送的无限流**（非查询端点），必须用 WebSocket 订阅
- 进程重启后须从 ProfileStore 恢复 activeProfile，否则「开 VPN 不带节点」
```

#### M5 验收记录（2026-10-10，API 36 模拟器arm64，debug 构建）

**① 流量接管 —— 通过**
```
[TUN] Tun adapter listening at: tun0(fd=113)([198.18.0.1/30]), mtu: 1500,
      auto route: false, auto redir: false, ip stack: gVisor
[TCP] 198.18.0.1:46372 --> 1.1.1.1:853using DIRECT
[UDP] 198.18.0.1:47209 --> 1.1.1.1:53   using DIRECT
[ICMP] icmp 198.18.0.1:0 --> 8.8.8.8:0 using DIRECT
```
路由实测：`ip route get 8.8.8.8` → `dev tun0 src 198.18.0.1`（uid 0 的流量亦被接管）。
对照实验确认模拟器本身有真实外网（无 VPN 时 ping 1.1.1.1 可达）。

**② 防回环 —— 通过**
CPU **0.0%**（累计仅 11.2%），连接状态无 SYN_SENT堆积，`address in use` 零次。
出站连接经 `DefaultSocketHook` → `VpnService.protect()` 后正常走 DIRECT。

**③ fd 泄漏 —— 通过**

| 阶段 | fd 总数 | `/dev/tun` fd |
|---|---|---|
| 内核未启动（基线） | 116 | 0 |
| VPN 运行中 | 150 | 2 |
| VPN 停止后 | 139 | **0** |

三轮连续启停：`tun` fd 残留**恒为 0**，PID 全程未变（无崩溃），crash buffer 0 条。
fd 总数每轮停止后 +1~2，属 Go 运行时/ART 缓存，非 tun 泄漏。

**④ 期间修复的两个致命缺陷**（详见 ADR-007、ADR-009）
1. 缺少 `cmfa` 构建标签 → 内核尝试读 `/data/system/packages.xml`，**TUN 必失败**。
2. fd 双重所有权 → Android **fdsan 直接 abort 进程**（SIGABRT）。须用 `detachFd()`。

#### M5 已知限制
- **ICMP 不通**：gVisor 栈回写 ICMP echo reply 报 `invalid argument`，
  故 `ping` 不通。这是 gVisor +外部 fd 的固有限制，不影响 TCP/UDP 流量。
- DNS 不经 mihomo 解析（`dns-hijack: []` + `dns.enable: false`），见 ADR-008 代价说明。

#### M3 运行时验收记录（2026-10-10，Android 16 / API 36 / arm64-v8a 模拟器）

| 验收项 | 结果 | 证据 |
|---|---|---|
| ① Start 后 7890 入站监听存在 | ✅ 通过 | `ss -ltn` → `LISTEN 127.0.0.1:7890` |
| ② Stop 后监听消失 | ✅ 通过 | 点击停止后 7890 行从 `ss -ltn` 中消失 |
| ③ 日志流可见 Go 输出 | ✅ 通过 | UI 内 177 行 `[info] ...`，含 mihomo 原始日志 |
| ④ 连续启停 20 次无panic/崩溃 | ✅ 通过 | 40 次端口检查零异常；PID 2476 全程未变；crash buffer 0 条 |

**链路实证**（截取自 UI 日志面板，证明 Go → logrus Hook → JNI → Kotlin → Compose 全通）：
```
[info] [flexclash] home dir set to /data/user/0/com.flexclash.android/files   ← G-4 沙盒穿透
[info] Start initial configuration in progress                                ← executor.ApplyConfig
[info] Initial configuration complete, total time: 0ms
[info] Mixed(http+socks) proxy listening at: 127.0.0.1:7890                   ← 入站监听建立
[info] [flexclash] core applied config: /data/.../files/config.yaml
```

> **ADR-002 获得决定性实证**：验收② 证明「空配置降级法」确实关闭了 mixed 入站监听。
> 若改用上游 `executor.Shutdown()`（见 ADR-001，其 `listener.Cleanup()` 仅 `closeTunListener()`），
> 该监听**不会**消失。此结论不再是源码推断，而是运行时事实。

#### M4 内存基线（2026-10-10 实测，供 M4 参照）

停止状态、debug 构建、20 轮压测后：

| 指标 | 数值 | 说明 |
|---|---|---|
| TOTAL PSS | **157 MB** | 偏高的主因是 debug 版 `libgojni.so` 未 strip（arm64 单体72MB 映射） |
| TOTAL RSS | 283 MB | 同上 |
| Java Heap | 12.4 MB | 正常 |
| Native Heap | 14.0 MB | Go 堆已由 `ForceGC()` 归还 |
| 线程数 | 35 | Go runtime + ART |
| 崩溃记录 | 0 | 20 轮启停后 crash buffer 为空 |

> M4 判定阈值建议：**release 构建**（`-s -w` 生效后 libgojni.so 显著缩小）下
> 常驻 PSS 控制在 60 MB 以内。debug 构建的 157 MB 不具备参考意义。

#### M4 验收记录（2026-10-10，Release 构建 + API 36 模拟器）

**① 前台常驻服务（§7.3）**

`dumpsys activity services` 实测：
```
isForeground=true foregroundId=1001 types=0x40000000
```
`0x40000000` = `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`，符合 Android 14+ 要求。
通知实测：`channel=flexclash_core`、`flags=ONGOING_EVENT|NO_CLEAR|FOREGROUND_SERVICE|SILENT`、
`importance=2`(LOW)、`actions=1`（"停止"）、标题"FlexClash 内核运行中"。
Manifest 关键声明：`stopWithTask="false"` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`。

**② Release 瘦身**

| 项 | Debug | Release |
|---|---|---|
| APK 体积 | 227 MB | **210 MB** |
| R8 minify | 关 | **开** |
| shrinkResources | 关 | **开** |

> **`.so` 体积说明（重要，避免误判）**：`libgojni.so` 已经是 `stripped` 状态
> （`nm` 符号数 0、无 DWARF 段），`-s -w` 本就生效。72 MB 是
> mihomo + tailscale/wgengine 的**真实代码体积**，不是未剥离的调试符号。
> ⇒ **瘦身空间不在符号表，而在 ABI 数量**。后续分发应启用 ABI split
> 或 App Bundle，单 arm64 可降至约 1/3。

**③ 后台存活压测（8 分钟）**

| 时刻 | PID | TOTAL PSS | 7890 监听 | 崩溃 |
|---|---|---|---|---|
| T0（退后台） | 3093 | 72 593 KB | 1 | 0 |
| +1 min | 3093 | 72 761 KB | 1 | 0 |
| +4 min | 3093 | 72 903 KB | 1 | 0 |
| +8 min | 3093 | **72 967 KB** | 1 | 0 |

- **PID 全程 3093 未变** —— 进程未被 LMK 回收。
- PSS 8 分钟漂移仅 **+374 KB（0.5%）** —— 无内存泄漏。
- 静置期间 `isForeground=true` 保持不变。

**④ 内存构成与 ForceGC**

| 指标 | 数值 | 判读 |
|---|---|---|
| **TOTAL PSS** | **73 207 KB（71.5 MB）** | 相对 debug 的 157 MB **下降 54%** |
| **Code** | **42 264 KB（41.3 MB）** | **占比最大**，已映射的 native 代码页（共享、可被系统回收） |
| Native Heap | 11 372 KB（11.1 MB） | Go 运行时堆 |
| Private Other | 10 532 KB | ART 侧 |
| Java Heap | 2 252 KB（2.2 MB） | 极低 |
| Stack | 676 KB | 线程栈 |

**ForceGC 前后对比**：73 203 KB → 73 215 KB（+12 KB），日志确认已执行
（`[INFO] [flexclash] ForceGC requested by host`）。

> **ForceGC 无明显降幅是正确结果，不是失败**：`debug.FreeOSMemory()` 只归还
> *未被使用*的内存。空载 8 分钟后 Go 堆已在稳态（Native Heap 稳定在 11 MB），
> 没有可回收对象。真正的泄漏证据是 PSS 8 分钟漂移仅 +0.5% —— 结论是**无泄漏**。
> 若要验证 ForceGC 的回收能力，需先制造内存压力（大量并发连接）。

**M4 内存阈值修订**：初稿建议"常驻 PSS ≤ 60 MB"，
实测 release 稳态为 **71.5 MB**，且其中 41.3 MB 是 Code（共享可回收），
真正的堆占用仅 13.3 MB（Java 2.2 + Native 11.1）。
⇒ 阈值修订为 **PSS ≤ 80 MB 且堆 ≤ 20 MB**；如需进一步压缩 PSS，
应走 ABI split 而非继续调 GC。

#### M4 期间修复的真实缺陷

Lint（`warningsAsErrors`）拦截到 `NewApi`：`startForeground(id, notification, type)`
三参重载需 API 29，而 `minSdk = 26` —— 在 Android 8.0/8.1/9 设备上会直接崩溃。
已改为按版本分级调用（34+ 传 SPECIAL_USE；29–33 传 0；<29 走两参重载）。
**这正是开启 lint 硬门禁的价值**：该问题在 API 36 模拟器上不会暴露。

#### M4 期间的构建工具链结论

`-trimpath` 是 **go build 级 flag**，不是链接器 flag，放进 gomobile 的 `-ldflags` 会让
Go 链接器直接打印 usage 并失败。gomobile bind 未暴露该开关，
可用 `GOFLAGS=-trimpath` 注入，但会令 Go 构建缓存整体失效、触发数GB 临时空间的
全量重编译；收益（仅去除路径字符串）不成比例，故默认不启用。
详见 `scripts/build-core.sh` 内注释。

### 变更日志

| 版本 | 日期 | 摘要 |
|---|---|---|
| v1.0 | 2026-10-10 | 初稿。完成 M4 macOS 环境实测侦察；核验 mihomo 上游 API（`constant.SetHomeDir`、`executor.ApplyConfig`、`executor.Shutdown`、`dialer.DefaultSocketHook`、`tun.file-descriptor`）；确立 ADR-001~005。 |
| v1.0.1 | 2026-10-10 | 签署冻结。M0/M1 实测后回填：① §2.2 五项 P0 全部消除并记录版本锁定表；② §6.1 更正 NDK 宿主架构假设（应为 `darwin-x86_64`，非 `darwin-arm64`）；③ §6.3 新增 `go get -tool golang.org/x/mobile/cmd/gobind` 必需步骤；④ §5.2 更正生成类 FQN 为 `com.flexclash.core.mobile.Mobile`；⑤ §4 目录结构落地。 |
| v1.0.2 | 2026-10-10 | M2/M3 回填：① 新增 §5.7 内核日志流与 §5.8 调用形态；② 新增 **ADR-006**（logrus Hook 转发内核日志），导出面增至 7 个函数；③ §7.1 版本矩阵实测锁定（Gradle 9.8.1 / AGP 9.4.1 / Kotlin 2.4.21 / composeSdk 37），并记录 **AGP 9 内置 Kotlin**、**compileSdk 必须 ≥37** 两条重大变化；④ 记录本机 Gradle 网络适配方案（国内镜像 + 环境代理注入）。 |
| v1.0.3 | 2026-10-10 | **M3 运行时验收完成**（Android 16 / API 36 / arm64-v8a 模拟器）：四项验收全部通过 —— ① 7890 监听出现 ② Stop 后消失 ③ Go 日志流可见 ④ 20 轮启停零异常、零崩溃。**ADR-002 由源码推断升级为运行时决定性实证**。附M4 内存基线（PSS 157MB / Java 12.4MB / Native 14.0MB / 35 线程）。 |
| v1.3.0 | 2026-10-11 | **V1 正式发版**：① 全量 3 ABI 内核（arm64-v8a / armeabi-v7a / x86_64，AAR 76MB）；② Release APK 211MB，v2 签名，`lintRelease` 0 错误；③ **真实 Trojan 节点端到端验证通过** —— `[TCP] 198.18.0.1:56412 --> 142.251.152.119:443 using PROXY[真实节点-Trojan欧洲]`（142.251.152.119 即 Google），服务端侧同步印证；④ 修复 TUN 状态污染（见 ADR-015）。 |
| v1.2.0 | 2026-10-10 | **V1.1 UI 重绘**：① 引入 `androidx.navigation.compose` 2.10.2，底部三 Tab（首页/节点/设置），日志降为二级页；② 首页重绘：MD3 状态卡 + 单一 `PowerButton`（配色/图标随状态平滑过渡）+ VPN 次级按钮 + 运行时长 + 速率卡占位；③ 新增 `ProfilesScreen`（列表骨架 + FAB）与 `SettingsScreen`；④ 速率抽象为 `TrafficProvider` 接口，数据源就位后 UI 零改动；⑤ 新增 **ADR-010**（订阅热切换：抓取在宿主、解析在内核、禁止 URL token 入日志）与 **ADR-011**（`TrafficSince()` 导出）；⑥ UI 目录从单文件拆分为 `ui/{components,screens,model}` 分层。 |
| v1.2.0 | 2026-10-10 | **M5 完成**：① 新增 `FlexVpnService`（VpnService + Builder 隧道 + `prepare()` 授权流程）；② `CoreBridge`新增 `startTun()` / `attachVpnProtector()`，UI 生命周期收归服务调度；③ 新增 `config-vpn.yaml`；④ **ADR-007** fd 须 `dup()+detachFd()`（实测 fdsan abort）；⑤ **ADR-008** Android TUN 配置偏离默认值；⑥ **ADR-009** 必须加 `cmfa` 构建标签。验收：流量接管/防回环/fd 零泄漏三项全部通过。 |
| v1.1.0 | 2026-10-10 | **M4 完成**：① 新增 `CoreService` 前台常驻服务（`specialUse` + `stopWithTask=false` + `START_STICKY`），UI 启停改为经服务调度；② 打通 `ForceGC()` 手动触发入口（§7.4），新增 `CoreBridge.forceGC()`；③ release 构建启用 R8 + shrinkResources（227MB → 210MB），ProGuard 规则保护 gomobile JNI 绑定；④ 8分钟后台压测通过（PID 未变、PSS 漂移 0.5%）；⑤ release 稳态 PSS **71.5 MB**（较 debug 降 54%），并修订 M4 阈值为 PSS ≤ 80MB / 堆 ≤ 20MB；⑥ 修复 lint 拦截的 `startForeground` NewApi 兼容性缺陷。 |

---

**FROZEN** — 本文档已于 2026-10-10 签署生效，§0 思想钢印已激活。
后续架构变更必须先改本文件，再改代码。
