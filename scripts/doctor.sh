#!/usr/bin/env bash
# FlexClash 环境自检（蓝图 §8-M0 验收工具）。
# 验收标准：全绿（每个 check 均为 OK）。
#
# 用法: bash scripts/doctor.sh

set -uo pipefail
cd "$(dirname "$0")/.." || { echo "[FATAL] 无法进入仓库根目录"; exit 1; }
# shellcheck source=scripts/env.sh
source scripts/env.sh >/dev/null 2>&1 || true

PASS=0
FAIL=0

ok()   { printf "  \033[32m✓\033[0m %-34s %s\n" "$1" "${2:-}"; PASS=$((PASS+1)); }
bad()  { printf "  \033[31m✗\033[0m %-34s %s\n" "$1" "${2:-}"; FAIL=$((FAIL+1)); }
head_() { printf "\n\033[1m%s\033[0m\n" "$1"; }

# ── 主机 ──────────────────────────────────────────────────────
head_ "主机 / 工具链"
if [ "$(uname -m)" = "arm64" ]; then
  ok "架构" "$(uname -m) (Apple Silicon)"
else
  bad "架构" "$(uname -m) — 期望 arm64"
fi

if command -v go >/dev/null 2>&1; then
  ok "Go" "$(go version | awk '{print $3}')"
else
  bad "Go" "未安装"
fi

if [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JV=$("$JAVA_HOME/bin/javac" -version 2>&1 | awk '{print $2}')
  case "$JV" in
    17.*) ok "JDK (Gradle)" "$JV @ $JAVA_HOME" ;;
    *)    bad "JDK (Gradle)" "$JV — 期望 17.x（AGP 8.x 支持 17–21）" ;;
  esac
else
  bad "JDK (Gradle)" "JAVA_HOME 无 javac: $JAVA_HOME"
fi

# ── Android SDK ───────────────────────────────────────────────
head_ "Android SDK"
if [ -d "$ANDROID_HOME" ]; then ok "ANDROID_HOME" "$ANDROID_HOME"; else bad "ANDROID_HOME" "缺失"; fi

if command -v sdkmanager >/dev/null 2>&1; then
  ok "sdkmanager" "$(sdkmanager --version 2>&1 | tail -1 | tr -d '\r')"
else
  bad "sdkmanager" "缺失"
fi

if command -v adb >/dev/null 2>&1; then
  ok "adb" "$(adb version 2>/dev/null | head -1)"
else
  bad "adb" "缺失"
fi

if [ -d "$ANDROID_HOME/platform-tools" ]; then ok "platform-tools" "已安装"; else bad "platform-tools" "缺失"; fi

BT=$(ls -1 "$ANDROID_HOME/build-tools" 2>/dev/null | sort -t. -k1,1n -k2,2n -k3,3n | tail -1)
if [ -n "$BT" ]; then ok "build-tools" "$BT"; else bad "build-tools" "缺失"; fi

PF=$(ls -1 "$ANDROID_HOME/platforms" 2>/dev/null | tail -1)
if [ -n "$PF" ]; then ok "platforms" "$PF"; else bad "platforms" "缺失"; fi

# ── NDK ───────────────────────────────────────────────────────
head_ "NDK"
if [ -n "$ANDROID_NDK_HOME" ] && [ -d "$ANDROID_NDK_HOME" ]; then
  ok "ANDROID_NDK_HOME" "$ANDROID_NDK_HOME"
  # gomobile 的 archNDK()（x/mobile cmd/gomobile/env.go:523）在 darwin/arm64 上
  # 同样返回 "x86_64"：自 NDK r24 起该目录内是 universal 二进制，无需 Rosetta。
  # 因此这里必须检查 darwin-x86_64，而不是 darwin-arm64。
  NDKCC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/darwin-x86_64/bin/clang"
  if [ -x "$NDKCC" ]; then
    ok "clang (darwin-x86_64)" "$("$NDKCC" --version 2>&1 | sed -n '2p' | sed 's/^ *//')"
  else
    bad "clang (darwin-x86_64)" "未找到 —— gomobile 无法交叉编译"
  fi
else
  bad "ANDROID_NDK_HOME" "缺失"
fi

# ── Go 侧 ─────────────────────────────────────────────────────
head_ "Go / gomobile"
if [ -x "$HOME/go/bin/gomobile" ]; then
  ok "gomobile binary" "$("$HOME/go/bin/gomobile" help 2>&1 | head -1 | cut -c1-48)"
else
  bad "gomobile binary" "缺失"
fi

if [ -f go-core/go.mod ]; then
  MV=$(grep -oE 'metacubex/mihomo v[0-9a-zA-Z.\-]+' go-core/go.mod | head -1 | awk '{print $2}')
  if [ -n "$MV" ]; then ok "mihomo 版本锁定" "$MV"; else bad "mihomo 版本锁定" "go.mod 未锁定"; fi
  if (cd go-core && go build ./... 2>/dev/null); then
    ok "go-core 编译" "OK"
  else
    bad "go-core 编译" "失败（go build ./...）"
  fi
else
  bad "go-core/go.mod" "缺失"
fi

# ── 产物 ──────────────────────────────────────────────────────
head_ "构建产物"
if [ -f android/app/libs/libclash.aar ]; then
  AAR="android/app/libs/libclash.aar"
  ok "libclash.aar" "$(du -h "$AAR" | awk '{print $1}')"
  for abi in arm64-v8a armeabi-v7a x86_64; do
    if unzip -l "$AAR" 2>/dev/null | grep -q "jni/$abi/libgojni.so"; then
      ok "  └ $abi" "libgojni.so"
    else
      bad "  └ $abi" "缺少 libgojni.so"
    fi
  done
  if unzip -l "$AAR" 2>/dev/null | grep -q "classes.jar"; then
    ok "  └ classes.jar" "存在"
  else
    bad "  └ classes.jar" "缺失"
  fi
else
  bad "libclash.aar" "未构建（执行 bash scripts/build-core.sh）"
fi

# ── 汇总 ──────────────────────────────────────────────────────
printf "\n\033[1m汇总\033[0m  通过 %d / 失败 %d\n" "$PASS" "$FAIL"
[ "$FAIL" -eq 0 ] || exit 1