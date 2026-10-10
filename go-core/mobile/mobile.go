package mobile

import (
	"fmt"
	"runtime/debug"
	"sync"

	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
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
