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

- 沿用 FlexClash 猫脸应用图标，并更新圆形自适应图标、通知图标及快捷设置磁贴图标。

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
