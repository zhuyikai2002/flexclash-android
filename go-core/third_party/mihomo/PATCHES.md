# FlexClash 对 mihomo 的本地补丁

本目录是 `github.com/metacubex/mihomo` 的**补丁副本**，
通过 `go.mod` 的 `replace` 指令参与构建（ADR-031）。

```
replace github.com/metacubex/mihomo => ./third_party/mihomo
```

## 为什么要 replace 而不是直接改 `pkg/mod`

`pkg/mod` 是 Go 的**只读缓存**（`dr-xr-xr-x`）。直接改它的问题：

- `go mod verify` / `go mod tidy` / `clean -modcache` 会**静默还原**补丁，
  你以为修好了，其实下次构建又崩；
- 修改后哈希与 `go.sum` 不符，干净机器上构建直接失败；
- 无法版本化、无法 review，改了什么没人知道；
- 会影响本机**所有** Go 项目的 mihomo 依赖。

replace 的补丁进 Git，可 diff、可 review、换机器、清缓存都不丢。

## 补丁清单（3 处，均带 `[flexclash patch]` 标记）

| # | 文件 | 改动 | 目的 |
|---|---|---|---|
| 1 | `listener/sing_tun/server.go` | `New()` 的 defer 内 `l.Close()` 前加 `if l != nil` | **直接封堵崩溃点** |
| 2 | `listener/sing_tun/server.go` | `Close()` 入口判空 `if l == nil { return nil }` | 双保险，防止其它调用方传入 nil |
| 3 | `listener/listener.go` | `ReCreateTun` 中 `sing_tun.New` 失败时 `log.Errorln` | 让失败可见（原代码静默 return） |

## 上游缺陷原文

`listener/sing_tun/server.go`：

```go
136: func New(...) (l *Listener, err error) {
     ...            // 233-310：8 处 return nil, err —— 此时 l 仍是 nil
320:     l = &Listener{...}      // ← l 在这里才被分配
326:     defer func() {
327:         if err != nil {
328:             l.Close()       // ★ l == nil → server.go:671 l.closed = true 崩溃
```

上游错误地假设「`err != nil` 时 `l` 必已分配」。

### 真机实测栈（mihomo v1.19.32）

```
executor.go:108   updateListeners
 → executor.go:211
    → listener.go:528    lister, err := sing_tun.New(tunConf, tunnel)
      → server.go:549     New 的 return（命名返回值）
        → server.go:328   l.Close()        ← panic 点
          → server.go:671 l.closed = true   ← nil 解引用
```

## 补丁仍然必须保留（ADR-032 实证）

ADR-032 修好根因后，`sing_tun.New` 不再因强校验失败，
所以**这 3 处补丁目前都不会被触发**。

⚠️ 但**不能删**：
- ADR-032 的 Go 侧兜底（`AutoRedirect = false`）只覆盖本项目的调用路径；
  补丁 1/2 是上游的**通用**防御，能挡住任何我们没想到的
  `l == nil` 路径（如未来mihomo 新增的 `return err`）；
- 补丁 3 的日志是**判断上游是否已修复**的唯一依据。

**删除判据**（全部满足才可删）：
1. mihomo 上游 `New()` 的 defer 已有 `if l != nil`；
2. mihomo 上游 `Close()` 入口已有 nil 判断；
3. 真机 logcat 中不再出现 `[flexclash-patch] sing_tun.New failed`。

## 升级 mihomo 时的操作

1. 更新 `go.mod` 里的 `require` 版本；
2. 重新拷贝上游到本目录（覆盖）；
3. 检查上游是否已修复（看 `New()` 里 defer 是否已有判空）；
4. 若已修复 → 删除 `replace` 行与本目录，回归 ADR-030 的参数层防御；
   若未修复 → 重新应用这 3 处补丁。

**判据**：补丁 3 的日志 `[flexclash-patch] sing_tun.New failed` 不再出现，
且 ADR-030 的防御测试全绿 —— 说明既不崩溃也不丢失败信息。
