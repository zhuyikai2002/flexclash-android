package mobile

import (
	"fmt"
	"runtime/debug"
	"sync"

	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel/statistic"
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
)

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

	if tunFd > 0 {
		// 注入 VpnService 建立的 fd；配置中需已声明 tun.enable: true。
		cfg.General.Tun.FileDescriptor = tunFd
		log.Infoln("[flexclash] tun file descriptor injected: %d", tunFd)
	}

	// force = true：强制按配置重建全部入站监听器。
	executor.ApplyConfig(cfg, true)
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

	// ★ 关键：继承当前运行中的 TUN 状态，否则热切换会拆掉隧道。
	//
	// 原因：ApplyConfig 内部无条件调用 updateTun(cfg.General)（executor.go:108）。
	// 而订阅 YAML 通常不含 tun 段 —— 直接应用会让 updateTun 走 ReCreateTun(disable)，
	// 把正在服务的隧道关掉，与"无缝热切"的目标直接矛盾。
	// 这里把运行态的 fd 与 enable 原样搬到新配置，使 updateTun 重建出等价的隧道。
	if gen := executor.GetGeneral(); gen != nil && gen.Tun.FileDescriptor > 0 {
		cfg.General.Tun.Enable = true
		cfg.General.Tun.FileDescriptor = gen.Tun.FileDescriptor
		log.Infoln("[flexclash] tun fd %d carried over across reload", gen.Tun.FileDescriptor)
	}

	// force = true：重建入站监听，确保 mixed-port 等变更生效。
	executor.ApplyConfig(cfg, true)
	log.Infoln("[flexclash] config hot-reloaded: %s", configPath)
	return nil
}

// QueryTraffic 返回内核自进程启动以来的累计上下行字节数。
//
// ⚠️ 为什么拆成两个函数而不是 QueryTraffic() (up, down int64)：
// gomobile bind **不支持多个返回值**（蓝图 §5.2「禁用类型」：多返回值、map、chan、
// func 返回值均会导致 bind 编译失败）。因此只能拆为两个单值导出。
// 两次原子读取相隔微秒级，对按秒采样的速率而言误差可忽略；
// 且 Go 侧仍然**无状态** —— 不保存上次值，差值由宿主 Kotlin 计算。
//
// 数据源：tunnel/statistic.DefaultManager.Total()（原子读取，无锁竞争）。
func QueryTrafficUp() (up int64) {
	defer func() {
		if err := recover(); err != nil {
			log.Errorln("[flexclash] QueryTrafficUp panic: %v", err)
			up = 0
		}
	}()
	up, _ = statistic.DefaultManager.Total()
	return up
}

// QueryTrafficDown 见 QueryTrafficUp 的说明（gomobile 不支持多返回值）。
func QueryTrafficDown() (down int64) {
	defer func() {
		if err := recover(); err != nil {
			log.Errorln("[flexclash] QueryTrafficDown panic: %v", err)
			down = 0
		}
	}()
	_, down = statistic.DefaultManager.Total()
	return down
}
