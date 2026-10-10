#!/usr/bin/env bash
# FlexClash 构建环境探测与导出（蓝图 §6.1）。
# 所有构建脚本必须先 source 本文件。
#
# 用法:  source scripts/env.sh
#
# 说明: Homebrew 在本机受执行沙箱限制无法运行（sandbox-exec 嵌套冲突），
#      因此 JDK 17 采用 Temurin 官方 tarball 安装至 ~/.jdks/temurin-17。
#      详见 blueprints §2.3 与变更日志。

# ── Android SDK ────────────────────────────────────────────────
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"

# ── NDK：按语义化版本排序取最高（兼容 BSD sort，不依赖 -V）──────
# 注意：本文件必须兼容调用方的 `set -u`，所有可能未预置的变量一律用 :- 兜底。
if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "${ANDROID_NDK_HOME:-}" ]; then
  ANDROID_NDK_HOME="$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null \
    | sed 's#.*/##' \
    | sort -t. -k1,1n -k2,2n -k3,3n \
    | tail -1)"
  if [ -n "$ANDROID_NDK_HOME" ]; then
    ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$ANDROID_NDK_HOME"
  fi
fi
export ANDROID_NDK_HOME

# ── JDK 17（AGP 8.x 官方支持区间 17–21，见蓝图 §2.3）───────────
if [ -z "${JAVA_HOME:-}" ] || [ ! -d "${JAVA_HOME:-}" ]; then
  if [ -d "$HOME/.jdks/temurin-17/Contents/Home" ]; then
    JAVA_HOME="$HOME/.jdks/temurin-17/Contents/Home"
  else
    JAVA_HOME="$(/usr/libexec/java_home -v 17 2>/dev/null)"
  fi
fi
export JAVA_HOME

# ── PATH ──────────────────────────────────────────────────────
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$JAVA_HOME/bin:$HOME/go/bin:$PATH"

# ── 自检 ──────────────────────────────────────────────────────
_env_fail() {
  echo "[FATAL][env] $1" >&2
  return 1 2>/dev/null || exit 1
}

[ -d "${ANDROID_HOME:-}" ]        || _env_fail "ANDROID_HOME 不存在: ${ANDROID_HOME:-}（先执行 M0）"
[ -d "${ANDROID_NDK_HOME:-}" ]   || _env_fail "ANDROID_NDK_HOME 不存在（先执行 sdkmanager 'ndk;...'）"
[ -d "${JAVA_HOME:-}" ]          || _env_fail "JAVA_HOME 不存在: ${JAVA_HOME:-}（先安装 Temurin 17）"
[ -x "$HOME/go/bin/gomobile" ] || _env_fail "gomobile 不存在（先执行 go install golang.org/x/mobile/cmd/gomobile@latest）"

if [ "${FLEXCLASH_ENV_QUIET:-0}" != "1" ]; then
  echo "[env] ANDROID_HOME=$ANDROID_HOME"
  echo "[env] ANDROID_NDK_HOME=$ANDROID_NDK_HOME"
  echo "[env] JAVA_HOME=$JAVA_HOME"
  echo "[env] gomobile=$(command -v gomobile)"
fi