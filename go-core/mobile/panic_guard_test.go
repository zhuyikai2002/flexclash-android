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

// TestSanitizeTunForSingTun（ADR-030）
//
// 覆盖上游 sing_tun.New 的 8 条 nil-crash 路径：
// dns-hijack 解析失败 + uid/port/mac 过滤器的字符串解析。
// 断言 sanitizeTunForSingTun 之后，cfg 中不残留任何会让上游 return nil 的值。
func TestSanitizeTunForSingTun(t *testing.T) {
	dir := t.TempDir()
	constant.SetHomeDir(dir)

	// 该配置包含**全部**会触发上游崩溃的字段，且值全是无法解析的垃圾。
	// 用户的真实配置里出现过 dns-hijack，所以这不是假想场景。
	const hostile = `
mixed-port: 7890
mode: rule
proxies: []
proxy-groups: []
rules:
  - MATCH,DIRECT
tun:
  enable: true
  stack: gvisor
  mtu: 1500
  dns-hijack:
    - not-a-valid-addr
    - 999.999.999.999:53
    - any:53
    - tcp://any:53
  include-uid-range: ["not-a-range"]
  exclude-uid-range: ["999999999999-abc"]
  include-mac-address: ["zz:zz:zz:zz:zz:zz"]
  exclude-mac-address: ["not-a-mac"]
  exclude-dst-port-range: ["abc-def"]
`
	// ★ 注意：`exclude-src-port` 是 uint16，YAML 反序列化阶段就会拒绝，
	// 根本到不了上游 —— 这类字段**不需要**在 Go 侧防御。
	// 能穿过 YAML 层、真正在上游 New() 里被 strconv/ParseAddrPort
	// 解析失败的，只有 Range 与 MACAddress 这几个 []string 字段。
	path := filepath.Join(dir, "hostile.yaml")
	if err := os.WriteFile(path, []byte(hostile), 0o600); err != nil {
		t.Fatalf("write: %v", err)
	}
	cfg, err := parseForTest(path)
	if err != nil {
		t.Fatalf("parse: %v", err)
	}
	tun := &cfg.General.Tun
	if len(tun.DNSHijack) == 0 {
		t.Fatal("夹具失效：dns-hijack 未被解析")
	}

	sanitizeTunForSingTun(cfg)
	tun = &cfg.General.Tun

	// 非法 dns-hijack 必须被剔除，合法的必须保留
	for _, d := range tun.DNSHijack {
		if !isValidDNSHijack(d) {
			t.Fatalf("★ 残留非法 dns-hijack: %q", d)
		}
	}
	if len(tun.DNSHijack) != 2 {
		t.Errorf("合法项应保留 2 条（any:53 / tcp://any:53），实得 %d: %v",
			len(tun.DNSHijack), tun.DNSHijack)
	}
	// 全部过滤器必须清空
	if len(tun.IncludeUIDRange) != 0 || len(tun.ExcludeUIDRange) != 0 ||
		len(tun.IncludeMACAddress) != 0 || len(tun.ExcludeMACAddress) != 0 ||
		len(tun.ExcludeDstPortRange) != 0 {
		t.Fatal("★ 残留会被上游解析失败的过滤字段")
	}
	t.Logf("净化后 dns-hijack=%v，所有过滤器已清空", tun.DNSHijack)
}

// TestIsValidDNSHijack（ADR-030）：与上游 server.go:279-287 规则一致。
func TestIsValidDNSHijack(t *testing.T) {
	cases := []struct {
		in   string
		want bool
	}{
		{"any:53", true},
		{"tcp://any:53", true},
		{"0.0.0.0:53", true},
		{"udp://1.1.1.1:53", true},
		{"", false},
		{"not-a-valid-addr", false},
		{"999.999.999.999:53", false},
		{"any", false}, // 缺端口
		{"1.1.1.1", false},
	}
	for _, c := range cases {
		if got := isValidDNSHijack(c.in); got != c.want {
			t.Errorf("isValidDNSHijack(%q) = %v, want %v", c.in, got, c.want)
		}
	}
}

// TestSanitizeTunAutoRedirectConflict（ADR-032）
//
// 真机 bug 的精确复现：订阅写 `auto-redirect: true`，
// 而 ADR-024 已把 `auto-route` 强制为 false → 上游 server.go:441
// 返回 "auto-route is required by auto-redirect" → TUN 完全起不来。
//
// 断言：sanitizeTunForSingTun 之后 AutoRedirect 必须为 false，
// 且不与 AutoRoute 形成任何矛盾组合。
func TestSanitizeTunAutoRedirectConflict(t *testing.T) {
	dir := t.TempDir()
	constant.SetHomeDir(dir)

	const hostile = `
mixed-port: 7890
mode: rule
proxies: []
proxy-groups: []
rules:
  - MATCH,DIRECT
tun:
  enable: true
  stack: gvisor
  auto-route: true
  auto-redirect: true
  auto-detect-interface: true
`
	path := filepath.Join(dir, "conflict.yaml")
	if err := os.WriteFile(path, []byte(hostile), 0o600); err != nil {
		t.Fatalf("write: %v", err)
	}
	cfg, err := parseForTest(path)
	if err != nil {
		t.Fatalf("parse: %v", err)
	}
	if cfg.General.Tun.AutoRedirect != true {
		t.Fatal("夹具失效：auto-redirect 未被解析为 true")
	}

	sanitizeTunForSingTun(cfg)
	tun := &cfg.General.Tun

	if tun.AutoRedirect {
		t.Fatal("★ auto-redirect 未被强制为 false（上游 441 行会直接拒绝）")
	}
	// 上游的判定条件：AutoRedirect && !AutoRoute → error。
	// 现在 AutoRedirect 为 false，该分支永远进不去。
	if tun.AutoRedirect && !tun.AutoRoute {
		t.Fatal("★ 仍存在 AutoRedirect=true && AutoRoute=false 的矛盾组合")
	}
	t.Logf("净化后 AutoRedirect=%v AutoRoute=%v（矛盾组合已消除）",
		tun.AutoRedirect, tun.AutoRoute)
}
