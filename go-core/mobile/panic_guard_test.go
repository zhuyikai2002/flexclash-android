package mobile

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/metacubex/mihomo/constant"
)

// TestStartWithTun_NilDefenses（ADR-028）
//
// 背景：用户导入高度精简的本地 YAML 后点连接，实机抛
//
//	StartWithTun panic: runtime error: invalid memory address or nil pointer dereference
//
// 本测试用一组「语法合法但结构残缺」的 YAML 驱动完整的 start() 路径，
// 断言**不panic**。它是回归护栏：任何人在 start/Reload 里新增裸解引用，
// 这个测试都会立刻失败。
func TestStartWithTun_NilDefenses(t *testing.T) {
	dir := t.TempDir()
	constant.SetHomeDir(dir)
	_ = SetControllerSecret("test-secret-for-guard")

	cases := []struct {
		name string
		yaml string
	}{
		{"只有 proxies 空数组", "proxies: []\n"},
		{"完全空映射", "{}\n"},
		{"仅注释", "# nothing here\n"},
		{"显式 general null", "general: ~\n"},
		{"显式 dns null", "dns: ~\n"},
		{"显式 controller null", "controller: ~\n"},
		{"显式 profile null", "profile: ~\n"},
		{"多个字段同时 null", "general: ~\ndns: ~\ncontroller: ~\nprofile: ~\n"},
		{"未知顶层键", "totally-unknown-key: 42\n"},
		{"正常最小配置", "mixed-port: 7890\n"},
	}

	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			path := filepath.Join(dir, "guard.yaml")
			if err := os.WriteFile(path, []byte(c.yaml), 0o600); err != nil {
				t.Fatalf("write config: %v", err)
			}

			// tunFd=12345 是**不存在的 fd**：本测试只验证「结构解引用不 panic」，
			// 不要求隧道真的建起来（sing-tun 会在 ReCreateTun 阶段自行处理）。
			err := StartWithTun(dir, path, 12345)

			// 唯一不可接受的结局是 panic —— 它会被 recoverToError 转成 error，
			// 所以这里只断言「没有因nil 解引用而失败」。
			if err != nil {
				t.Logf("返回 error（可接受，只要不是 nil dereference）：%v", err)
				if isNilDereference(err) {
					t.Fatalf("★ 仍发生 nil pointer dereference：%v", err)
				}
			}
		})
	}
}

// isNilDereference 识别 panic 消息是否来自空指针解引用。
func isNilDereference(err error) bool {
	if err == nil {
		return false
	}
	msg := err.Error()
	return contains(msg, "nil pointer dereference") ||
		contains(msg, "invalid memory address")
}

func contains(s, sub string) bool {
	for i := 0; i+len(sub) <= len(s); i++ {
		if s[i:i+len(sub)] == sub {
			return true
		}
	}
	return false
}

// TestEnsureConfigRoots_RootsNeverNil（ADR-028）
//
// 直接单测防御函数本身：任何输入下返回的 cfg 都不应残留 nil 根指针。
func TestEnsureConfigRoots_RootsNeverNil(t *testing.T) {
	// 先从真实解析拿一个 cfg，再用反射式「清空所有指针」模拟最坏情况。
	dir := t.TempDir()
	constant.SetHomeDir(dir)
	path := filepath.Join(dir, "c.yaml")
	_ = os.WriteFile(path, []byte("mixed-port: 7890\n"), 0o600)

	cfg, err := parseForTest(path)
	if err != nil {
		t.Fatalf("parse: %v", err)
	}
	// 人为把 General 置 nil，模拟「上游某天不再兜底」的最坏情况
	cfg.General = nil
	cfg.DNS = nil
	cfg.Controller = nil
	cfg.Profile = nil

	ensureConfigRoots(cfg)

	if cfg.General == nil {
		t.Fatal("★ General 仍为 nil")
	}
	if cfg.DNS == nil {
		t.Fatal("★ DNS 仍为 nil")
	}
	if cfg.Controller == nil {
		t.Fatal("★ Controller 仍为 nil")
	}
	if cfg.Profile == nil {
		t.Fatal("★ Profile 仍为 nil")
	}
	// 核心场景：Tun 字段现在必须可安全读写
	cfg.General.Tun.Enable = true
	cfg.General.Tun.FileDescriptor = 12345
	if !cfg.General.Tun.Enable {
		t.Fatal("Tun.Enable 写入失败")
	}
	t.Log("所有根指针已补齐，Tun 字段可安全读写")
}
