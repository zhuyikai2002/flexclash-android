package mobile

import (
	"fmt"
	"net/netip"
	"runtime/debug"
	"strings"
	"sync"

	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/metacubex/mihomo/log"
)

var (
	// coreMu 串行化所有会改变内核全局状态的操作。
	// 契约（蓝图 §5.3）：Start / StartWithTun / Stop 禁止并发调用。
	coreMu sync.Mutex

	// homeOnce 保证 constant.SetHomeDir / SetConfig 只执行一次。
	//
	// 原因（已核验 v1.19.32 constant/path.go:62-69）：这两个函数是对包级全局
	// 变量 Path 的裸赋值，既无 sync.Once 保护，也不加锁。若在核心运行期间
	// 重复调用，mihomo 内部正在运行的 goroutine 读取 Path 会与之构成数据竞态。
	// 而 config 文件路径每次 Start 都通过 executor.ParseWithPath 显式传入，
	// 因此「仅设置一次」不影响配置文件切换的正确性。
	homeOnce sync.Once

	// heldFD 记录宿主（FlexVpnService）当前持有的 tun 文件描述符。
	//
	// 为什么需要它（ADR-025）：内核运行态的 gen.Tun.FileDescriptor 会在
	// Stop() 的「空配置降级法」后归零，但**宿主侧的隧道可能仍然存在**。
	// 此时若仅凭内核 fd 判断「有没有隧道」，Reload 就会走
	// `tun.enable = false` 分支，把正在服务的隧道关掉 —— 实机表现为
	// 全设备断网（tun0 仍在路由表里却无人转发）。
	//
	// 生命周期：由宿主在建立隧道后 SetHeldFD(fd)、拆除后 SetHeldFD(0)。
	// 用 int32 而非 int 以匹配 gomobile 绑定（gomobile 只支持 int32）。
	heldFD int32
)

// SetHeldFD 告知内核宿主当前持有的 tun fd；传 0 表示隧道已拆除。
//
// 必须在 StartWithTun 之前调用，这样 Reload 期间也能拿到真实状态。
// 幂等：重复设置同值无副作用。
func SetHeldFD(fd int32) {
	heldFD = fd
	if fd > 0 {
		log.Infoln("[flexclash] host-held tun fd registered: %d", fd)
	} else {
		log.Infoln("[flexclash] host-held tun fd cleared")
	}
}

// HeldFD 返回宿主当前持有的 tun fd；0 表示宿主未持有。
func HeldFD() int {
	return int(heldFD)
}

// ensureConfigRoots 补齐 config.Config 的全部根指针（ADR-028）。
//
// # 为什么必须存在
//
// `config.Config` 的多数根字段是**指针**：
//
//	type Config struct {
//	    General      *General   // ← nil 解引用就是本次 panic 的原因
//	    Controller   *Controller
//	    DNS          *DNS
//	    Profile      *Profile
//	    ...
//	}
//
// 而 `Tun` 是**值类型**，嵌在 `Inbound` 里：
//
//	type Inbound struct { ...; Tun LC.Tun; ... }
//
// 所以 V2.0.4 那句`cfg.General.Tun.Enable = true`
// 解引用的其实是 `cfg.General` 本身。
//
// 已核验 mihomo v1.19.32：config.go 中**没有任何 `General:` 初始化**，
// 只有 YAML 映射命中对应字段时才填充。
// 当用户导入的 YAML 不含任何顶层字段时，`ParseWithPath` **成功返回**，
// 但 `cfg.General` 为 nil → 进入ApplyConfig 前就已 panic：
//
//	StartWithTun panic: runtime error: invalid memory address or nil pointer dereference
//
// # 为什么用零值而不是报错
//
// 极简配置本身未必是错误输入（用户手写 YAML 时很常见）。
// 补一份零值后内核按默认行为运行（DIRECT 模式、无 tun），
// 好过让不受信输入把整个进程带崩 —— 宿主的 VPN 隧道会随之失联。
//
// # 调用时机
//
// 在**任何** cfg 字段访问之前：`start`、`Reload`、`forceController`。
func ensureConfigRoots(cfg *config.Config) {
	if cfg == nil {
		// 理论上不会发生（调用前都有 ParseWithPath 校验），
		// 但 panic 发生在不受信输入路径上，代价远高于多判一次。
		return
	}
	if cfg.General == nil {
		cfg.General = &config.General{}
		log.Warnln("[flexclash] config has no top-level section; General initialized to zero value")
	}
	if cfg.DNS == nil {
		cfg.DNS = &config.DNS{}
	}
	if cfg.Controller == nil {
		cfg.Controller = &config.Controller{}
	}
	if cfg.Profile == nil {
		cfg.Profile = &config.Profile{}
	}
	if cfg.Experimental == nil {
		cfg.Experimental = &config.Experimental{}
	}
	if cfg.IPTables == nil {
		cfg.IPTables = &config.IPTables{}
	}
	if cfg.NTP == nil {
		cfg.NTP = &config.NTP{}
	}
	if cfg.TLS == nil {
		cfg.TLS = &config.TLS{}
	}
}

// sanitizeTunForSingTun 剔除会让上游 sing_tun.New 崩溃的字段（ADR-030）。
//
// # 上游缺陷
//
// listener/sing_tun/server.go 的 New() 结构是：
//
//	136: func New(...) (l *Listener, err error) {
//	     ...              // 233-310：8 处 return nil, err —— 此时 l 仍是 nil
//	320:     l = &Listener{...}       // ← l 在这里才被分配
//	326:     defer func() {
//	327:         if err != nil {
//	328:             l.Close()    // ★ l == nil → 第一行 l.closed = true 即 panic
//
// # 为什么不能注入 DNS.Listen（已实测）
//
// 对照实验证明 `dns.listen` 为空**不会**导致 New 失败 ——
// sing_tun.New 根本不读 cfg.DNS.Listen，它只解析 tun 自己的 DNSHijack。
// DNS 监听在 dns/server.go:83 处理，addr == "" 时静默 return，只打日志。
//
// 而 ADR-023 已让 VpnService.Builder.addDnsServer("198.18.0.2") 接管全设备
// DNS，再让内核自己 listen 会产生第二个 DNS 入口，语义重复且无必要。
//
// # 本函数的策略
//
// 与其依赖上游兜底，不如在 ApplyConfig 之前**主动剔除**这些字段：
// 它们都是可选的（省略即使用默认行为），保留它们只会让整份配置崩掉。
// 逐项预检后剔除，比事后捕获 panic 更可控—— panic 发生在 sing 库的
// goroutine 边界，recover 未必抓得到。
func sanitizeTunForSingTun(cfg *config.Config) {
	t := &cfg.General.Tun

	// ③ auto-redirect 强制 false（ADR-032）。
	//
	// 上游 server.go:437-443 的强校验：
	//
	//	if options.AutoRedirect {
	//	    ...
	//	    if !options.AutoRoute {
	//	        return nil, E.New("`auto-route` is required by `auto-redirect`")
	//	    }
	//
	// 而 ADR-024 为了绕开「netlink 被Google 封禁」已把 AutoRoute 置false。
	// 两者叠加 ⇒sing_tun.New 必然失败 ⇒ TUN 完全起不来
	// （真机日志：`[flexclash-patch] sing_tun.New failed:
	//   auto-route is required by auto-redirect`）。
	//
	// auto-redirect 依赖 tun.NewAutoRedirect（netlink/nftables/iptables），
	// Android 无 root 且 netlink 被封，本就不可用；
	// 路由与 DNS 劫持由宿主VpnService.Builder 负责（ADR-016/023）。
	// 因此强制 false **不损失任何功能**，只是消除必然失败的分支。
	//
	// 这一层是 Go 侧兜底：即便某条路径绕过了 Kotlin 的 ConfigSanitizer，
	// 也不会在这里被上游拒绝。
	if t.AutoRedirect {
		log.Warnln("[flexclash] auto-redirect -> false " +
			"(conflicts with forced auto-route=false; Android 下必须 disable, ADR-032)")
		t.AutoRedirect = false
	}

	// ① dns-hijack：上游对每项做 netip.ParseAddrPort，失败即 return nil → panic。
	//    合法值形如 "0.0.0.0:53" / "tcp://0.0.0.0:53" / "any:53"。
	//    逐项校验，只剔除非法项，保留合法的（它们承担 DNS 劫持职责）。
	if len(t.DNSHijack) > 0 {
		valid := make([]string, 0, len(t.DNSHijack))
		for _, d := range t.DNSHijack {
			if isValidDNSHijack(d) {
				valid = append(valid, d)
			} else {
				log.Warnln("[flexclash] dropped invalid dns-hijack entry %q "+
					"(upstream would panic on it, ADR-030)", d)
			}
		}
		if len(valid) == 0 {
			// ★ 不能留空切片语义不清：显式置空并依赖 TUN 的 Inet4Address 推导
			// （server.go:293 会自动为每个 Inet4 地址加 :53）。
			t.DNSHijack = nil
		} else {
			t.DNSHijack = valid
		}
	}

	// ② include/exclude uid range、port range、mac address（ADR-030）：
	//    这些字段的**字符串解析**在上游 New() 里同样发生在 l 分配之前，
	//    解析失败即 return nil → panic。
	//    它们在 Android 上**一律无意义**（VpnService 不支持按 uid/mac/port 分流），
	//    直接清空最干净，也不会改变实际分流行为。
	//    字段名取自 listener/config/tun.go（已逐个核对，含 Range 后缀）。
	if len(t.IncludeUIDRange) > 0 || len(t.ExcludeUIDRange) > 0 ||
		len(t.IncludeUID) > 0 || len(t.ExcludeUID) > 0 {
		log.Warnln("[flexclash] cleared tun uid filters " +
			"(unsupported on Android, upstream would panic, ADR-030)")
		t.IncludeUID = nil
		t.ExcludeUID = nil
		t.IncludeUIDRange = nil
		t.ExcludeUIDRange = nil
	}
	if len(t.ExcludeSrcPort) > 0 || len(t.ExcludeSrcPortRange) > 0 ||
		len(t.ExcludeDstPort) > 0 || len(t.ExcludeDstPortRange) > 0 {
		log.Warnln("[flexclash] cleared tun port filters " +
			"(unsupported on Android, upstream would panic, ADR-030)")
		t.ExcludeSrcPort = nil
		t.ExcludeSrcPortRange = nil
		t.ExcludeDstPort = nil
		t.ExcludeDstPortRange = nil
	}
	if len(t.IncludeMACAddress) > 0 || len(t.ExcludeMACAddress) > 0 {
		log.Warnln("[flexclash] cleared tun mac filters " +
			"(unsupported on Android, upstream would panic, ADR-030)")
		t.IncludeMACAddress = nil
		t.ExcludeMACAddress = nil
	}
}

// isValidDNSHijack 复刻上游 server.go:279-287 的解析规则。
//
//	若含 "://" 取其后半段
//	"any" → "0.0.0.0"
//	netip.ParseAddrPort 必须成功
func isValidDNSHijack(d string) bool {
	if d == "" {
		return false
	}
	if idx := strings.Index(d, "://"); idx >= 0 {
		d = d[idx+3:]
	}
	d = strings.Replace(d, "any", "0.0.0.0", 1)
	_, err := netip.ParseAddrPort(d)
	return err == nil
}

// Start 初始化并启动 / 热重载 Mihomo 内核。
//
//	homeDir   Android 沙盒绝对路径，必须来自 context.filesDir.absolutePath
//	configPath 配置文件绝对路径，通常位于 homeDir 内
//
// 返回 nil 表示内核已按配置运行；否则返回 error（Kotlin 侧表现为 Exception）。
// 重复调用即为热重载：内核进程与 Go 运行时保持不变，仅替换配置。
func Start(homeDir string, configPath string) (err error) {
	defer recoverToError("Start", &err)
	return start(homeDir, configPath, 0)
}

// StartWithTun 启动内核并挂载由 VpnService 建立的 tun 文件描述符。
//
//	tunFd > 0  时覆盖配置中的 tun.file-descriptor；<= 0 时行为等同 Start。
//
// 所有权契约（蓝图 §5.6）：tunFd 的打开与关闭均由 Kotlin 侧 FlexVpnService
// 负责，Go 侧只读使用，绝不 close，否则将造成 fd 双重释放。
func StartWithTun(homeDir string, configPath string, tunFd int32) (err error) {
	defer recoverToError("StartWithTun", &err)
	return start(homeDir, configPath, int(tunFd))
}

// start 是 Start / StartWithTun 的共同实现。
func start(homeDir string, configPath string, tunFd int) error {
	if homeDir == "" {
		return fmt.Errorf("homeDir must not be empty")
	}
	if configPath == "" {
		return fmt.Errorf("configPath must not be empty")
	}

	coreMu.Lock()
	defer coreMu.Unlock()

	// G-4：沙盒穿透基准只能由宿主显式传入，Go 侧无法自行获知。
	homeOnce.Do(func() {
		constant.SetHomeDir(homeDir)
		constant.SetConfig(configPath)
		log.Infoln("[flexclash] home dir set to %s", homeDir)
	})

	cfg, perr := executor.ParseWithPath(configPath)
	if perr != nil {
		return fmt.Errorf("parse config %s: %w", configPath, perr)
	}

	// ★★ ADR-028：解析成功 ≠ 结构完整。极简配置会让 General 等根指针为 nil，
	// 后续任何字段访问都会 panic。必须在**第一次访问 cfg 之前**补齐。
	ensureConfigRoots(cfg)
	sanitizeTunForSingTun(cfg)

	if tunFd > 0 {
		// 注入 VpnService 建立的 fd。
		//
		// ★★ V2.0.4（ADR-025）：必须**同时强制 Enable = true**。
		//
		// 原实现在这里只搬 fd，并把「配置中需已声明 tun.enable: true」
		// 当成前提 —— 但订阅是**不可信输入**，机场配置普遍写
		// `tun: {enable: false, ...}`（作者本意是让普通用户别开 TUN）。
		// 于是：fd 有效但 Enable 为 false → updateTun 不创建 TUN listener
		// → 隧道形同虚设；而宿主 Builder 的 addRoute("0.0.0.0", 0)
		// 已经把系统全部流量交给 tun0 → **tun0 黑洞，DNS 与连接全灭**。
		//
		// 实机症状：日志 `no live tun; forcing tun.enable=false`，
		// 浏览器抛 UnknownHostException。
		//
		// 判据依据：宿主能拿到 fd 这件事本身，就证明 VpnService 已建立隧道。
		// 内核没有理由拒绝 —— 路由与 DNS 劫持均由 Builder 负责（ADR-008/023），
		// 内核侧不需要 auto-route。
		cfg.General.Tun.FileDescriptor = tunFd
		cfg.General.Tun.Enable = true
		// 与宿主侧保持一致：宿主持有 fd == 隧道存在。
		heldFD = int32(tunFd)
		log.Infoln("[flexclash] tun file descriptor injected: %d (enable forced true)", tunFd)
	}

	// force = true：强制按配置重建全部入站监听器。
	executor.ApplyConfig(cfg, true)

	// ★ 配置应用之后再覆写并拉起控制面（订阅是不可信输入）。
	forceController(cfg)
	log.Infoln("[flexclash] core applied config: %s", configPath)
	return nil
}

// Stop 停止内核：关闭全部入站监听、关闭 TUN、清空代理与规则表。
//
// 实现采用「空配置降级法」（蓝图 §5.4 / ADR-002），不调用上游
// executor.Shutdown()——后者只清理 TUN 与 iptables，不会关闭入站监听。
//
// 幂等：可在未启动状态下安全重复调用。
func Stop() (err error) {
	defer recoverToError("Stop", &err)

	coreMu.Lock()
	defer coreMu.Unlock()

	// ★ 必须清空：宿主持有 fd 的语义是「隧道存在」，
	// Stop 后隧道已拆除，若不清空会让后续 Reload 误判并强行继承一个
	// 已失效的隧道配置（ADR-025）。
	heldFD = 0

	cfg, perr := config.Parse([]byte(emptyConfigYAML))
	if perr != nil {
		return fmt.Errorf("parse empty config: %w", perr)
	}

	executor.ApplyConfig(cfg, true)

	// 把 Go 堆内存归还操作系统，降低后台常驻时的内存基线。
	debug.FreeOSMemory()
	log.Infoln("[flexclash] core stopped via empty-config degradation")
	return nil
}

// Version 返回内核版本号（constant.Version，由 gomobile bind 的
// -ldflags -X 注入，见 scripts/build-core.sh）。
func Version() (v string) {
	defer func() {
		if v == "" {
			v = constant.Version
		}
		recoverToVoid("Version")
	}()
	return constant.Version
}

// ForceGC 触发 Go 运行时回收并把内存归还操作系统。
// 建议在 Stop 之后、以及应用进入后台时调用。
func ForceGC() {
	recoverToVoid("ForceGC")
	debug.FreeOSMemory()
}

// Reload 热切换配置文件，不重启内核。
//
// 与 Start 的区别（这是本函数存在的理由）：
//
//   - Start 会重建全部入站监听；Reload 不会。
//   - StartWithTun 会重建 TUN 并要求宿主重新移交 fd；Reload 完全不碰 TUN。
//
// 因此在 VPN 模式下切换节点组时，用户侧隧道与连接**无感**，无 200–500ms 中断。
//
// 事务性保证：先 ParseWithPath 校验，**解析失败直接返回 error 且不触碰当前运行配置**；
// 只有解析成功才调用 ApplyConfig。因此一次失败的导入不会把内核置于半新半旧的状态。
//
// 约束（复用既有纪律，非例外）：
//   - §5.3 panic 边界：defer recoverToError 转 error 返回。
//   - §5.4 并发契约：与 Start/Stop 共享 coreMu，禁止并发调用。
func Reload(configPath string) (err error) {
	defer recoverToError("Reload", &err)

	if configPath == "" {
		return fmt.Errorf("configPath must not be empty")
	}

	coreMu.Lock()
	defer coreMu.Unlock()

	// 先校验。ParseWithPath 失败时内核仍运行旧配置 —— 这正是"原子替换"的含义。
	cfg, perr := executor.ParseWithPath(configPath)
	if perr != nil {
		return fmt.Errorf("parse config %s: %w", configPath, perr)
	}

	// ★★ ADR-028：与 start 同一理由 —— 导入的是用户手写配置，
	// Reload 是三条通道共同的落盘后校验路径，同样可能拿到空壳配置。
	ensureConfigRoots(cfg)
	sanitizeTunForSingTun(cfg)

	// ★ 关键：继承当前运行中的 TUN 状态，否则热切换会拆掉隧道。
	//
	// 原因：ApplyConfig 内部无条件调用 updateTun(cfg.General)（executor.go:108）。
	// 而订阅 YAML 通常不含 tun 段 —— 直接应用会让 updateTun 走 ReCreateTun(disable)，
	// 把正在服务的隧道关掉，与"无缝热切"的目标直接矛盾。
	// 这里把运行态的 fd 与 enable 原样搬到新配置，使 updateTun 重建出等价的隧道。
	// ★★ V2.0.4（ADR-025）：判据从「内核运行态 fd」扩展为
	// 「内核 fd **或** 宿主持有 fd」，两者任一成立即视为隧道存在。
	//
	// 原判据 gen.Tun.FileDescriptor > 0 在 Stop() 的空配置降级后会归零。
	// 而用户的实际时序是：Stop → 立刻 One-Tap 重连 → 此时若订阅里写
	// `tun: {enable: false}`，Reload 就会走 else 分支强制 Enable=false，
	// 紧随其后的 StartWithTun 若命中幂等跳过，就再没人把 Enable 拉起来
	// → 全程黑洞。宿主持有 fd 是更强的证据（隧道确实存在），
	// 必须参与判据，否则会出现「明明有隧道却按无隧道处理」。
	gen := executor.GetGeneral()
	if gen != nil && (gen.Tun.FileDescriptor > 0 || HeldFD() > 0) {
		// ★ 必须**整体**继承 TUN 配置，而不是只搬 FileDescriptor。
		//
		// 原因：LC.Tun 有 Equal() 比较（listener/config/tun.go:106 会逐字段比对），
		// updateTun 发现差异就会 ReCreateTun —— 而 Android 上重建 TUN 需要 netlink，
		// 普通应用被 SELinux 拒绝：
		//   Start TUN listening error: create NetworkUpdateMonitor:
		//   netlink socket in Android is banned by Google
		// 整体赋值使 Equal() 为真，updateTun 不再重建，隧道与出站均无感。
		tun := gen.Tun
		tun.Enable = true
		if tun.FileDescriptor <= 0 {
			// 内核态 fd 已失效但宿主仍持有 —— 复用宿主 fd 重新拉起隧道。
			tun.FileDescriptor = HeldFD()
		}
		cfg.General.Tun = tun
		log.Infoln("[flexclash] tun config inherited (fd %d, stack %s) across reload",
			gen.Tun.FileDescriptor, gen.Tun.Stack)
	} else {
		// ★ 无活动隧道时**必须强制关闭 tun**（状态污染修复）。
		//
		// 否则在代理模式下激活一份含 `tun.enable: true` 的订阅时，
		// sing-tun 会尝试创建 /dev/net/tun 并失败（普通应用无权限），
		// 却仍把状态标记为「已启用」。随后 StartWithTun 传入真实 fd 时，
		// LC.Tun.Equal() 判定配置未变（FileDescriptor 不参与比较）→ 跳过重建
		// → 日志里完全没有 `[TUN] Tun adapter listening at`，
		// 隧道形同虚设、tun0 RX 恒为 0、流量全部进不来。
		cfg.General.Tun.Enable = false
		log.Infoln("[flexclash] no live tun; forcing tun.enable=false in reloaded config")
	}

	// force = true：重建入站监听，确保 mixed-port 等变更生效。
	executor.ApplyConfig(cfg, true)

	// ★ 与 start 同款：热切换的订阅同样不可信，控制面必须重新覆写并保持存活。
	forceController(cfg)
	log.Infoln("[flexclash] config hot-reloaded: %s", configPath)
	return nil
}

// controllerSecret 由宿主注入的高强度随机串（UUID），用于 external-controller 鉴权。
// 必须在 Start / StartWithTun 之前设置，否则控制面会以空 secret 无鉴权启动。
var controllerSecret = ""

// controllerAddr 强绑环回地址。
//
// ★为何不让配置说了算：订阅是**不可信输入**。若允许 YAML 指定
// external-controller，恶意订阅可写入 `external-controller: 0.0.0.0:9090`
// 且 `secret: ""`，从而在设备上开出一个无鉴权的完整控制 API
// （可改配置、装外部控制器、切全局模式）。故此处强制覆盖。
const controllerAddr = "127.0.0.1:9090"

// SetControllerSecret 注入 external-controller 的鉴权密钥。
//
// 宿主应在进程初始化时生成一次高强度随机 UUID（java.util.UUID.randomUUID()）并调用本函数。
// 空字符串会被拒绝 —— 不接受「无鉴权的控制面」。
func SetControllerSecret(secret string) (err error) {
	defer recoverToError("SetControllerSecret", &err)
	if secret == "" {
		return fmt.Errorf("controller secret must not be empty")
	}
	controllerSecret = secret
	log.Infoln("[flexclash] external-controller secret registered (%d chars)", len(secret))
	return nil
}

// forceController 覆写控制面配置并显式拉起控制面。
//
// 必须在 ApplyConfig 之后调用。
//
// 关键点：mihomo 的 external-controller **不是** 由 ApplyConfig 启动的 ——
// ApplyConfig 的注释明确写着 "dispatch configure to all parts without ExternalController"，
// 它只在配置阶段读取 Controller，监听端口由上层启动流程（hub.Start）创建。
// 我们走的是 executor 直调路径，不经过 hub.Start，因此必须自己调用
// route.ReCreateServer 才会有监听。
//
// 安全：订阅是不可信输入，若允许 YAML 指定 external-controller，恶意订阅可写
// `external-controller: 0.0.0.0:9090` + `secret: ""`，从而在设备上开出一个
// 无鉴权的完整控制 API（改配置、装外部控制器、切全局模式）。
// 故地址恒为环回，secret 恒为宿主注入的随机 UUID。
func forceController(cfg *config.Config) {
	// ★★ ADR-028：cfg 本身为 nil 时不能解引用 —— 原实现只判了 cfg.Controller，
	// 若 cfg 为 nil，`cfg.Controller` 这一步就已经 panic。
	if cfg == nil {
		return
	}
	if cfg.Controller == nil {
		cfg.Controller = &config.Controller{}
	}
	cfg.Controller.ExternalController = controllerAddr
	cfg.Controller.Secret = controllerSecret
	// TLS / Unix / Pipe 变体一并清空，杜绝订阅借其它通道开控制面。
	cfg.Controller.ExternalControllerTLS = ""
	cfg.Controller.ExternalControllerUnix = ""
	cfg.Controller.ExternalControllerPipe = ""

	// 显式拉起控制面（环回 + 随机 secret）。
	route.ReCreateServer(&route.Config{
		Addr:     controllerAddr,
		TLSAddr:  "",
		UnixAddr: "",
		PipeAddr: "",
		Secret:   controllerSecret,
	})
	log.Infoln("[flexclash] external-controller started at %s (secret %d chars)",
		controllerAddr, len(controllerSecret))
}
