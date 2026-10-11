# FlexClash 订阅/断网诊断指引（V2.0.2）

## 一句话操作

安装新包 → 导入你的真实订阅 → 点「一键连接」→ 抓日志：

```bash
adb logcat -c
# 在 App 里导入订阅并点连接，然后：
adb logcat -d | grep -E "Probe|ProfileImporter|ProxyClient|GoLog" > flexclash-diag.txt
```

把这��� `flexclash-diag.txt` 发回来即可。**订阅 URL 本身不会出现在日志里**
（`ProfileImporter.redact()` 只保留 scheme://host），可以放心分享。

---

## 探针会打印什么

### ① 订阅下载层（识别 Base64 乱码）
```
[Probe] HTTP status=200
[Probe] Content-Type=text/plain
[Probe] payload(200)=dm1lc3M6Ly85MS4yLjovMzg0My...
[Probe] flags: proxies=false groups=false providers=false base64=true looksYaml=false
[Probe] VERDICT=★ 订阅返回的是 Base64 编码串，未解码 —— 内核无法解析，需在宿主侧先解码为 YAML
```

**关键判读**：

| `VERDICT` | 含义 | 后果 |
|---|---|---|
| `标准 Clash YAML` | 正常 | 继续看探针 ② |
| `★ 订阅返回的是 Base64 编码串` | 机场只给了 Base64 节点串 | **内核完全无法解析** → 策略树为空 |
| `★ 既非 YAML 也非 Base64` | 返回了 HTML 错误页/登录页 | 订阅链接失效或被风控 |
| `依赖 proxy-providers` | 是 YAML 但节点在 provider 里 | 继续看探针 ②的 provider 状态 |

### ② 内核解析层（识别 Provider 失败）
```
[Probe] provider '机场订阅' type=Proxy nodes=0 vehicle=http updatedAt=<never>
[Probe] ★ provider '机场订阅' 节点数为 0 —— 通常是机场订阅 URL 在 provider 内再次拉取失败（鉴权/超时/被墙）
[Probe] proxies 总条目=7 识别为组=1 组内节点合计=2 DIRECT=true REJECT=true
[Probe]   组 'GLOBAL' type=Selector nodes=2 now=DIRECT 样例节点=DIRECT(Direct), REJECT(Reject)
[Probe] ★ 组内节点几乎为 0 —— 说明订阅未生效或节点都在 proxy-providers 里（provider 未拉到）
```

**关键判读**：
- `updatedAt=<never>` + `nodes=0` → provider **从未成功拉取**，最常见原因是
  订阅 URL 需要特定 `User-Agent`，或该 URL 在当前网络下被阻断。
- `组内节点合计=2` 且样例只有 `DIRECT/REJECT` → **订阅完全没生效**。

### ③ 配置覆盖层（识别 DNS/TUN 被订阅冲掉 —— 断网根因）
```
[Probe] config=config-vpn.yaml size=2198 vpnMode=true dns.enable=true enhanced-mode=fake-ip
        dns.listen=0.0.0.0:53 fake-ip-range=198.18.0.1/16 upstream≈4
[Probe] tun.enable=true stack=gvisor dns-hijack=[dns-hijack:,- any:53]
[Probe] DNS/隧道配置自洽：fake-ip 已启用且198.18.0.2 在网段内、DNS 劫持已开
```

**这是断网最关键的一段。** 机场订阅几乎都自带 `dns:` / `tun:` 块，会覆盖我们的兜底配置。
若看到以下告警，基本就定位到了：

| 告警 | 断网机理 |
|---|---|
| `★ dns.enable=false` | 内核 DNS 不启动，但 Builder 仍 `addDnsServer("198.18.0.2")` → 全设备解析失败 |
| `★ 订阅完全没有 dns 块` | 回退 mihomo 默认（DNS 关闭）→ 同上 |
| `★ 缺 enhanced-mode` | 未启用 fake-ip |
| `★ fake-ip-range=xxx 不含 198.18.0.2` | Builder 的 DNS 落在 fake-ip 网段外，无人应答 |
| `★ dns-hijack 未含 any:53` | 应用直连 8.8.8.8 的查询绕过 fake-ip，映射表对不上 |

正常情况会打印 `DNS/隧道配置自洽：...`。

---

## 附带的额外线索

```
[Probe] mode=direct MATCH/FINAL规则数=1 proxy-providers=0行 顶层 proxies=0行
```
- `mode=rule` 才是正常（`direct` = 全直连，节点根本用不上）
- `顶层 proxies=0行` + `proxy-providers=0行` → 配置里根本没定义任何节点

---

## 如果探针指向 Base64（最可能的情况）

需要在宿主侧加一步「Base64 → YAML/URI 列表」的解码。这是**产品级缺失**：
主流机场在 `User-Agent` 不是 `clash.meta` 时会返回 Base64，而我们的 UA 恰好是
`clash.meta/v1.19.32 android`，但**部分机场即便识别该 UA 也仍返回 Base64**。

拿到日志确认后，我会实现自动解码 + 单节点链接（`vmess://` / `ss://` / `trojan://`）
自动转成 mihomo `proxies:` 块的兜底路径。
---

## V2.0.3 新增：配置净化器（无需用户操作，已自动生效）

导入订阅时会在**落盘前**自动改写 Android 不兼容项，日志里会出现：

```
[Probe] Sanitize: 已改写 6 项 1611B → 1647B
[Probe]   1. auto-route → false（netlink 在 Android 被禁，必须由 VpnService 接管）
[Probe]   2. auto-detect-interface → false（同上）
[Probe]   3. strict-route → false（同上）
[Probe]   4. tun.stack: system → gvisor（工程仅编译 with_gvisor）
[Probe]   5. path: /sdcard/.config/rules/xxx.yaml → /data/user/0/<pkg>/files/.config/rules/xxx.yaml
[Probe]   6. path: /storage/emulated/0/Android/data/... → /data/user/0/<pkg>/files/providers/xxx.yaml
```

**看到 `Sanitize: 无需改写`** = 你的订阅本来就兼容（少见，机场订阅几乎都违规）。

### 净化了什么，为什么必须

| 项 | 违规后果 | 依据 |
|---|---|---|
| `auto-route: true` | netlink 注入系统路由表 → `netlink socket in Android is banned by Google` | Google 在 Android 上封禁非系统应用的 netlink socket |
| `auto-detect-interface: true` | 出站 socket 绑到 tun0 自身 → 回环 | 同 ADR-004防回环 |
| `strict-route: true` | 依赖 netlink 策略路由规则 | 同上 |
| `tun.stack: system/mixed` | 这些实现需要 netlink 创建网卡 | 工程仅编译 `-tags with_gvisor` |
| `path: /sdcard/...` | Scoped Storage 下 `permission denied`，规则集/ASN 全线加载失败 | Android 10+ 分区存储 |

⚠️ **宿主自带的兜底配置救不了这个场景**：One-Tap 冷启动走
`StartWithTun` → `ParseWithPath(订阅文件)` → `ApplyConfig`，
订阅的 tun 段在该路径下是权威的（ADR-015 的「整体继承」只发生在 Reload 路径）。

### 若仍看到旧报错

必须**删除旧订阅重新导入** —— 净化发生在导入时，已落盘的旧文件不会被追溯修改。
