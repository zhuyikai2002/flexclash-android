## FlexClash Android v{{VERSION}}

| 项目 | 值 |
|---|---|
| 版本号 | `{{VERSION}}` |
| versionCode | `{{CODE}}` |
| 内核 | `{{CORE_VERSION}}`（mihomo 1.19.32 补丁版） |
| ABI | 三个 per-ABI 包：`arm64-v8a` / `armeabi-v7a` / `x86_64` |
| minSdk | 26（Android 8.0） |
| targetSdk | 37 |

### 本版变化

- **内存看板断线自愈**：控制面 `/memory` 推送流断开后不再停更。客户端按 500 ms → 10 s 指数退避自动重连，连接稳定存活 5 秒后退避复位；主动停止内核或切换模式时关闭订阅，不会在后台空转重连。
- **长连接复用**：`/memory` 与 `/logs` 共用进程级 `OkHttpClient`，不再每次订阅都新建线程池；前后台切换与日志页反复进出时更省资源。
- **更准确的关闭语义**：旧 socket 的迟到回调不会影响新连接，主动关闭后也不会再被重新拉起。

### 该下载哪个

| 设备 | 选择 |
|---|---|
| 绝大多数现代真机（2017 年后） | `arm64-v8a` |
| 老旧 32 位 ARM 设备 | `armeabi-v7a` |
| 模拟器 / x86 平板 | `x86_64` |

不确定时在设备上执行 `adb shell getprop ro.product.cpu.abi` 查看。
三个包的 versionCode 完全一致，彼此覆盖安装不会触发降级拒绝。

### 校验签名

```bash
apksigner verify --print-certs flexclash-android-v{{VERSION}}-arm64-v8a.apk
```

签名指纹应与历史版本保持一致；若不一致，说明安装包来源非本仓库。
