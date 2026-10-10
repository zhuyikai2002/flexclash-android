# FlexClash Android

Kotlin + Jetpack Compose 原生 UI，Mihomo (Go) 作为同进程网络内核。

> **架构权威文档：[`FLEXCLASH_ANDROID_BLUEPRINT.md`](FLEXCLASH_ANDROID_BLUEPRINT.md)**
> 所有开发必须先查阅该蓝图；架构变更须先改蓝图再改代码。

## 目录结构

```
go-core/                 Go 内核封装层（gomobile bind 的目标）
  mobile/                导出面：Start / StartWithTun / Stop / Version / SetProtector / ForceGC
android/                 Android 宿主工程
  app/libs/libclash.aar  构建产物（由脚本生成，不入库）
scripts/                 env.sh / doctor.sh / build-core.sh
```

## 快速开始

```bash
# 0) 环境自检
bash scripts/doctor.sh

# 1) 构建 Go 内核 -> libclash.aar（首次 20–45 分钟，建议后台执行）
bash scripts/build-core.sh

# 2) 快速冒烟：仅编译单一 arm64 ABI
bash scripts/build-core.sh --single-abi
```

## 工具链

| 组件 | 版本 | 位置 |
|---|---|---|
| Go | 1.27.2 darwin/arm64 | `/opt/homebrew/bin/go` |
| JDK | Temurin 17.0.20.1 | `~/.jdks/temurin-17` |
| Android SDK | — | `~/Library/Android/sdk` |
| NDK | 28.2.13676358 | `~/Library/Android/sdk/ndk` |
| mihomo | v1.19.32 | `go-core/go.mod` |

> 本机 Homebrew 受执行沙箱限制不可用，JDK 17 采用 Temurin 官方 tarball 安装。