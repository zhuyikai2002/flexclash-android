package mobile

import (
	"strings"
	"sync"

	"github.com/sirupsen/logrus"
)

// LogSink 由 Android 宿主实现，用于接收内核日志。
//
// 调用时机：由内核内部任意 goroutine 触发，实现方必须线程安全。
// 性能约束：日志量可能很大，宿主侧需设上限（见 CoreBridge 的环形缓冲）。
type LogSink interface {
	// level   日志级别名，如 "INFO" / "WARNING" / "ERROR" / "DEBUG"
	// message 单行日志正文
	OnLog(level string, message string)
}

var (
	logSinkMu sync.RWMutex
	logSink   LogSink
	hookOnce  sync.Once
)

// SetLogSink 注入或清除内核日志回调。传入 nil 等价于清除
// （清除后日志仍会输出到 logcat，仅不再回调宿主）。
func SetLogSink(s LogSink) {
	defer recoverToVoid("SetLogSink")
	logSinkMu.Lock()
	logSink = s
	logSinkMu.Unlock()
}

func getLogSink() LogSink {
	logSinkMu.RLock()
	defer logSinkMu.RUnlock()
	return logSink
}

// flexClashHook 基于 logrus 公开的 Hook 扩展点，把内核日志转发到宿主。
//
// 上游事实：mihomo 的 log/log.go 使用 `log "github.com/sirupsen/logrus"`，
// 其 Infoln/Warnln/Errorln/Debugln 最终经 print() 调用 logrus 输出。
// 因此挂 logrus hook 即可捕获全量日志，且无需修改 mihomo 源码（G-3）。
//
// 详见蓝图 §5.7 与 ADR-006。
type flexClashHook struct{}

// Levels 覆盖全部级别。
func (h *flexClashHook) Levels() []logrus.Level { return logrus.AllLevels }

// Fire 将单条日志按行拆分后回调宿主，避免多行日志撕裂 UI 行。
func (h *flexClashHook) Fire(e *logrus.Entry) error {
	s := getLogSink()
	if s == nil {
		return nil
	}

	level := e.Level.String()
	for _, line := range strings.Split(strings.TrimRight(e.Message, "\n"), "\n") {
		s.OnLog(level, line)
	}
	return nil
}

// init 中安装 hook。logrus 的 AddHook 是全局注册且无法摘除，
// 故全程只安装一次；未注入 LogSink 时 Fire 直接返回 nil，开销可忽略。
func init() {
	hookOnce.Do(func() {
		logrus.AddHook(&flexClashHook{})
	})
}
