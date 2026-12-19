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

- **连接列表断线自愈**：控制面 `/connections` 断开后不再停在最后一帧。客户端会按 500 ms → 10 s 指数退避自动重连，连接稳定存活 5 秒后退避复位；内核停止或应用退到后台时主动断开，不会在后台空转重连。
- **更少的线程池抖动**：`OkHttpClient` 改为进程级复用，前后台切换不再反复创建和销毁调度器线程池。
- **更准确的连接状态**：断线回调会清空 socket，`isConnected` 不再在连接已经消失时仍报告 true；旧 socket 的迟到回调也不会影响新连接。
- **流量基准重置**：每次重连重新建立累计字节基准，内核重启后速率不会停在最后一帧。
- **CI**：`workflow lint` 作业复用 `go-core/go.sum` 的 Go 模块缓存，不再每次运行都报 `Restore cache failed`。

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
