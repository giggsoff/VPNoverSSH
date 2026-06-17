#!/usr/bin/env bash
#
# Rebuilds app/libs/tun2socks.aar from the upstream tun2socks `engine` package
# using gomobile, with native libraries linked for 16 KB page alignment
# (required by Android 15+ / 16 KB-page devices).
#
# The pinned dependency version lives in go.mod (see bind.go for why the engine
# package is imported there). The produced AAR exposes the same engine.Engine /
# engine.Key Java API the app already uses.
#
# Prerequisites:
#   - Go (matching go.mod)
#   - Android SDK with an NDK r27+ installed (r27 defaults to 16 KB alignment)
#   - gomobile + gobind (installed automatically below if missing)
#
# Usage: ./build.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT="$SCRIPT_DIR/../app/libs/tun2socks.aar"

# Android SDK / NDK location.
: "${ANDROID_HOME:=${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
NDK_VERSION="${NDK_VERSION:-27.2.12479018}"
export ANDROID_HOME
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/$NDK_VERSION}"

if [ ! -d "$ANDROID_NDK_HOME" ]; then
  echo "NDK not found at $ANDROID_NDK_HOME" >&2
  echo "Install it with: sdkmanager \"ndk;$NDK_VERSION\"  (any r27+ works)" >&2
  exit 1
fi

# Make sure gomobile/gobind are on PATH.
export PATH="$PATH:$(go env GOPATH)/bin"
command -v gomobile >/dev/null 2>&1 || go install golang.org/x/mobile/cmd/gomobile@latest
command -v gobind   >/dev/null 2>&1 || go install golang.org/x/mobile/cmd/gobind@latest

cd "$SCRIPT_DIR"
gomobile init

# minSdk 26 matches app/build.gradle. Bind the upstream engine package directly.
# -extldflags ...max-page-size=16384 links the native libs with 16 KB-aligned
# LOAD segments (NDK r27 supports but does not default to this; r28 will).
gomobile bind \
  -target=android \
  -androidapi 26 \
  -ldflags="-extldflags=-Wl,-z,max-page-size=16384" \
  -o "${OUT}" \
  github.com/xjasonlyu/tun2socks/v2/engine

# gomobile also emits a -sources.jar next to the AAR; the app doesn't use it.
rm -f "${OUT%.aar}-sources.jar"

echo
echo "Wrote ${OUT}"
echo "Verify 16 KB alignment with:"
echo "  unzip -p \"${OUT}\" jni/arm64-v8a/libgojni.so > /tmp/libgojni.so && objdump -p /tmp/libgojni.so | grep LOAD"
