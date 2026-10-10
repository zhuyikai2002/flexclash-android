#!/usr/bin/env bash
# 构建 Android debug APK（蓝图 §4 约定的宿主构建入口）。
#
# 用法: bash scripts/build-apk.sh [--clean] [--lint]
#   --clean  先执行 clean
#   --lint   同时运行 lintDebug（工程已开启 warningsAsErrors，lint 警告即失败）
#
# 产物: android/app/build/outputs/apk/debug/app-debug.apk

set -euo pipefail
cd "$(dirname "$0")/.."
# shellcheck source=scripts/env.sh
source scripts/env.sh

DO_CLEAN=0
DO_LINT=0
for arg in "$@"; do
  case "$arg" in
    --clean) DO_CLEAN=1 ;;
    --lint)  DO_LINT=1 ;;
    *) echo "[FATAL] 未知参数: $arg"; exit 1 ;;
  esac
done

# 依赖前置：libclash.aar 必须已由 build-core.sh 生成
if [ ! -f android/app/libs/libclash.aar ]; then
  echo "[FATAL] 缺少 android/app/libs/libclash.aar，请先执行: bash scripts/build-core.sh"
  exit 1
fi

# JDK 17 锁定（gradle.properties 已固定 org.gradle.java.home，此处仅作兜底校验）
EXPECT_JDK_MAJOR=17
ACTUAL_JDK_MAJOR="$("$JAVA_HOME/bin/javac" -version 2>&1 | awk '{print $2}' | cut -d. -f1)"
if [ "$ACTUAL_JDK_MAJOR" != "$EXPECT_JDK_MAJOR" ]; then
  echo "[FATAL] Gradle 需JDK $EXPECT_JDK_MAJOR，当前为 $ACTUAL_JDK_MAJOR"
  exit 1
fi

cd android

[ "$DO_CLEAN" -eq 1 ] && ./gradlew clean

TASKS=("assembleDebug")
[ "$DO_LINT" -eq 1 ] && TASKS+=("lintDebug")

echo "──[apk] ./gradlew ${TASKS[*]}"
./gradlew "${TASKS[@]}"

APK="app/build/outputs/apk/debug/app-debug.apk"
echo
echo "──[apk] 产物校验"
[ -f "$APK" ] || { echo "[FATAL] 未生成 $APK"; exit 1; }
ls -lh "$APK"

echo
echo "──[apk] ABI 与内核库"
unzip -l "$APK" | grep -E "libgojni\.so" || { echo "[FATAL] APK 内缺少 libgojni.so"; exit 1; }

echo
echo "──[apk] 内核配置是否随包"
unzip -l "$APK" | grep -E "assets/config\.yaml" || { echo "[FATAL] APK 内缺少 assets/config.yaml"; exit 1; }

echo
echo "[OK] APK: $(cd "$(dirname "$APK")" && pwd)/$(basename "$APK")"