#!/usr/bin/env bash
# FlexClash Go 内核交叉编译：gomobile bind -> android/app/libs/libclash.aar
# 严格遵循蓝图 §6.4。
#
# 用法: bash scripts/build-core.sh [--single-abi]
#   --single-abi  仅编译当前主机 arm64 对应的 android/arm64，用于快速冒烟验证
#
# 注意：首次编译 mihomo 依赖树庞大，三 ABI 合计可能耗时 20–45 分钟。
#       建议以后台任务方式执行。

set -euo pipefail
cd "$(dirname "$0")/.."
# shellcheck source=scripts/env.sh
source scripts/env.sh

OUT="android/app/libs/libclash.aar"
TARGETS="android/arm64,android/arm,android/amd64"
# cmfa 标签不可省略：否则 mihomo 的 server_android.go 会尝试读 /data/system/packages.xml
# 构建按 uid 的 netlink 规则，普通应用 uid 无权限，TUN 必定启动失败（蓝图 ADR-009）。
TAGS="with_gvisor cmfa"
[ "${1:-}" = "--single-abi" ] && TARGETS="android/arm64"

CORE_VERSION="${CORE_VERSION:-flexclash-mihomo-v1.19.32}"
BUILD_TIME="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# ── 预检：格式 / 静态检查 ────────────────────────────────────
echo "──[preflight] gofmt"
UNFMT="$(gofmt -l go-core/mobile)"
if [ -n "$UNFMT" ]; then
  echo "[FATAL] 以下文件未格式化: $UNFMT"; exit 1
fi
echo "   OK"

echo "──[preflight] go vet"
(cd go-core && go vet ./...)
echo "   OK"

echo "──[preflight] go build (host)"
(cd go-core && go build ./...)
echo "   OK"

echo "──[preflight] gobind 工具依赖"
if ! grep -q '^tool golang.org/x/mobile/cmd/gobind' go-core/go.mod; then
  echo "   缺失，正在登记 …"
  (cd go-core && go get -tool golang.org/x/mobile/cmd/gobind && go build ./...)
fi
echo "   OK"

# ── 交叉编译 ─────────────────────────────────────────────────
mkdir -p "$(dirname "$OUT")"
cd go-core

echo "──[bind] targets=$TARGETS  androidapi=23  tags=$TAGS"
echo "──[bind] mihomo=$CORE_VERSION  buildTime=$BUILD_TIME"
echo "──[bind] 开始编译，请耐心等待（首次可能 20–45 分钟）…"

# -s -w：剥离 DWARF 与符号表。
#       实测：产出的 .so 状态为 stripped，nm 符号数 0，无 DWARF 段 —— Go 侧已彻底剥离，
#       72MB 是 mihomo + tailscale/wgengine 的真实代码体积，不是未剥离的调试符号。
#
# 关于 -trimpath / -buildid=：
#   -trimpath 是 go build 级 flag（不是链接器 flag），放进 -ldflags 会让链接器直接报错；
#   gomobile bind 未暴露该开关。经 GOFLAGS 注入虽可行，但会使Go 构建缓存整体失效、
#   触发数GB 临时空间的��量重编译，收益（仅去除路径字符串）不成比例，故默认不启用。
#   如需在磁盘充裕的机器上发布，可执行：GOFLAGS=-trimpath bash scripts/build-core.sh

time gomobile bind \
  -target="$TARGETS" \
  -androidapi 23 \
  -tags "$TAGS" \
  -ldflags "-s -w -X github.com/metacubex/mihomo/constant.Version=${CORE_VERSION} -X github.com/metacubex/mihomo/constant.BuildTime=${BUILD_TIME}" \
  -javapkg com.flexclash.core \
  -v \
  -o "../${OUT}" \
  ./mobile

cd ..

# ── 产物校验（蓝图 §6.5）─────────────────────────────────────
echo
echo "──[verify] 产物内容"
unzip -l "$OUT"

TMPJAR="$(mktemp -d)"
unzip -o -q "$OUT" classes.jar -d "$TMPJAR"
echo
echo "──[verify] 导出符号"
# 注意：gomobile 以 Go 包名（mobile）作为类名，-javapkg 仅决定基础包，
# 因此 FQN 是 com.flexclash.core.mobile.Mobile，而非 com.flexclash.core.Mobile。
"$JAVA_HOME/bin/javap" -classpath "$TMPJAR/classes.jar" com.flexclash.core.mobile.Mobile
echo
echo "──[verify] SocketProtector 接口"
"$JAVA_HOME/bin/javap" -classpath "$TMPJAR/classes.jar" com.flexclash.core.mobile.SocketProtector
rm -rf "$TMPJAR"

echo
echo "──[verify] AAR manifest minSdk"
unzip -p "$OUT" AndroidManifest.xml

echo
echo "[OK] 构建完成: $OUT"