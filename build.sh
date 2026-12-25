#!/usr/bin/env bash
# ============================================================================
#  ColorOS 17 Wired CarPlay - build script (Linux / macOS)
#
#  Requires an Android NDK with an aarch64-linux-android35 clang++ toolchain
#  (tested with NDK r29). Set ANDROID_NDK_HOME (or ANDROID_NDK_ROOT).
#  Output: bin/carplay_usb_daemon
# ============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK" ]; then
    echo "[ERROR] ANDROID_NDK_HOME is not set" >&2
    exit 1
fi

HOST_TAG="linux-x86_64"
case "$(uname -s)" in
    Darwin) HOST_TAG="darwin-x86_64" ;;
esac
CXX="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin/aarch64-linux-android35-clang++"
if [ ! -x "$CXX" ]; then
    echo "[ERROR] NDK clang++ not found: $CXX" >&2
    exit 1
fi

mkdir -p "$ROOT/bin"
OUT="$ROOT/bin/carplay_usb_daemon"
echo "[BUILD] compiler: $CXX"
"$CXX" -std=c++17 -O2 -Wall -Wextra -fPIE -pie -pthread -static-libstdc++ \
    "$ROOT/src/carplay_usb_daemon.cpp" \
    "$ROOT/src/usb_host_iap2.cpp" \
    "$ROOT/src/iap2_protocol.cpp" \
    "$ROOT/src/airplay_carplay_session.cpp" \
    "$ROOT/src/iphone_stack.cpp" \
    -o "$OUT" -ldl
echo "[BUILD] OK: $OUT ($(stat -c %s "$OUT" 2>/dev/null || wc -c < "$OUT") bytes)"
