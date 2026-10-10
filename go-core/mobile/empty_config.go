package mobile

// emptyConfigYAML 是「空配置降级法」使用的降级配置（蓝图 §5.4 / ADR-002）。
//
// 有效性论证（metacubex/mihomo v1.19.32，已逐行核验）：
//
//  1. executor.ApplyConfig(cfg, force=true) 会调用 updateListeners(..., true)，
//     后者依次调用 listener.ReCreateMixed/ReCreateSocks/... 且传入端口 0。
//  2. listener.ReCreateMixed(port=0, ...) 中：
//     addr = genAddr(bindAddress, 0, allowLan) == "127.0.0.1:0"，
//     与既有监听地址不等 -> mixedListener.Close(); mixedListener = nil；
//     随后 portIsZero(addr) 为真 -> return（不再重建）。
//     ⇒ 入站监听被关闭。
//  3. updateTun(general) -> listener.ReCreateTun(Tun{Enable:false}) 关闭 TUN。
//  4. updateProxies(空) / updateRules(空) 重置隧道的代理表与规则表。
//
// 注意：本方案刻意不使用 executor.Shutdown()——其实现仅调用
// listener.Cleanup()，而后者只做 closeTunListener()，不会关闭任何入站
// 监听（listener/listener.go:727）。详见 ADR-001。
//
// 字段选择原则：只保留确有必要且在 v1.19.32 中稳定支持的字段，其余全部交由
// config.Parse 填充默认值，最大限度降低解析失败风险。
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
proxies: []
proxy-groups: []
rules:
  - MATCH,DIRECT
tun:
  enable: false
dns:
  enable: false
`
