package mobile

import (
	"fmt"
	"runtime/debug"

	"github.com/metacubex/mihomo/log"
)

// recoverToError 把 panic 转换为 error 返回值，并打印完整调用栈。
//
// 契约（蓝图 §5.3）：Go 的 panic 跨越 JNI 边界会直接终止整个 Android 进程，
// 因为宿主与内核同进程（Guardrail G-2）。因此每一个导出的 Go 函数都必须
// 经过本守卫，绝不允许 panic 逃逸。
//
// 用法：
//
//	func Start(a string) (err error) {
//	    defer recoverToError("Start", &err)
//	    ...
//	}
func recoverToError(op string, err *error) {
	r := recover()
	if r == nil {
		return
	}
	stack := debug.Stack()
	log.Errorln("[flexclash] %s panic: %v\n%s", op, r, stack)
	*err = fmt.Errorf("%s panic: %v", op, r)
}

// recoverToVoid 用于无返回值导出函数的 panic 守卫。
func recoverToVoid(op string) {
	r := recover()
	if r == nil {
		return
	}
	log.Errorln("[flexclash] %s panic: %v\n%s", op, r, debug.Stack())
}
