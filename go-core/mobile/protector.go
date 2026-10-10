package mobile

import (
	"fmt"
	"sync"
	"syscall"

	"github.com/metacubex/mihomo/component/dialer"
)

// SocketProtector 由 Android 宿主（Kotlin）实现，用于把 Go 侧新建的 socket
// 从 VpnService 隧道中排除。
//
// gomobile 类型映射：Go int32 -> Java int，与 android.net.VpnService#protect(int)
// 精确对齐。
//
// 存在意义（蓝图 §5.5 / ADR-004）：上游 component/dialer/socket_hook.go 中
//
//	type SocketControl func(network, address string, conn syscall.RawConn) error
//	var DefaultSocketHook SocketControl
//
// 其源码注释原文为 "never change type traits because it's used in CMFA"，
// 即这是上游为 Android 宿主预留的官方集成点。不覆盖它，VpnService 模式下
// 内核发起的出站连接会被路由回隧道，造成无限回环与完全断网。
type SocketProtector interface {
	// Protect 返回 true 表示 socket 已成功排除在隧道之外；false 表示失败。
	Protect(fd int32) bool
}

var (
	protectorMu sync.RWMutex
	protector   SocketProtector
)

// SetProtector 注入或清除 socket 保护回调。传入 nil 等价于清除。
func SetProtector(p SocketProtector) {
	protectorMu.Lock()
	protector = p
	protectorMu.Unlock()
}

func getProtector() SocketProtector {
	protectorMu.RLock()
	defer protectorMu.RUnlock()
	return protector
}

func init() {
	dialer.DefaultSocketHook = func(network, address string, conn syscall.RawConn) error {
		p := getProtector()
		if p == nil {
			// 非 VPN 模式（或尚未注入回调）：不干预 socket。
			return nil
		}

		var protectErr error
		if err := conn.Control(func(fd uintptr) {
			if !p.Protect(int32(fd)) {
				protectErr = fmt.Errorf("socket protect failed: fd=%d", fd)
			}
		}); err != nil {
			return fmt.Errorf("socket control failed for %s %s: %w", network, address, err)
		}
		return protectErr
	}
}
