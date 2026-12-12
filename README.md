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

### 换机构建必读：JDK 17 绑定

`android/gradle.properties` 刻意**不写** `org.gradle.java.home`——绝对路径入库会让其他人
直接构建失败。本机需自行在用户级配置里锁定 JDK 17：

```bash
mkdir -p ~/.gradle
cat >> ~/.gradle/gradle.properties <<'EOF'
org.gradle.java.home=/path/to/temurin-17/Contents/Home
EOF
```

AGP 9.x 支持 JDK 17–21；系统 JDK 24 / Android Studio 自带 JBR 25 会触发 Gradle 启动失败。

## 发布流程

发布由 GitHub Actions 全自动完成，**不产出未签名或 debug 签名的包**。

### 触发方式

```bash
# 推荐：打标签即发布
git tag v0.1.0
git push origin v0.1.0
```

也可在 Actions 页面手动触发 `Release` workflow，并指定版本号。

### 流水线做了什么

`release.yml` 在 `ubuntu-latest` 上依次完成：

1. 安装 JDK 17 / Go 1.27.2 / Android SDK（`platforms;android-37.0`、`build-tools;37.0.0`、`ndk;28.2.13676358`）
2. `scripts/build-core.sh` 交叉编译三 ABI 内核 → `libclash.aar`（内含 gofmt / go vet / go build 三重预检）
3. 从 Secrets 还原专用 release keystore，`./gradlew assembleRelease` 签名出包
4. `apksigner verify` 校验签名 + `aapt2` 校验版本元数据 + 校验 `libgojni.so` 与 `assets/config.yaml`
5. 创建 GitHub Release 并附 APK

版本号规则：`versionName` 取自标签（`v0.1.0` → `0.1.0`），`versionCode` 取提交总数，
保证跨版本单调递增——否则已安装用户无法覆盖升级。

### 必需的仓库 Secrets

| Secret | 用途 |
|---|---|
| `FLEXCLASH_KEYSTORE_BASE64` | release keystore 的 base64 |
| `FLEXCLASH_KEYSTORE_PASSWORD` | keystore 口令 |
| `FLEXCLASH_KEY_ALIAS` | 密钥别名 |
| `FLEXCLASH_KEY_PASSWORD` | 密钥口令 |

keystore 本体**不得入库**（`.gitignore` 已排除 `*.jks` / `*.keystore`）。
一旦丢失，已发布版本将永远无法升级，务必离线备份。

### 日常 CI

`ci.yml` 在每次 push / PR 时做轻量校验（不打包）：`gofmt`、`go vet`、`go build`、
`go test ./mobile/...`、`actionlint`、`shellcheck -S warning`。