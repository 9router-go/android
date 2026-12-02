#!/usr/bin/env bash
# Builds the cloudflared this APK bundles as libcloudflared.so.
#
# The gateway spawns cloudflared to publish a tunnel. On Android the only
# directory an app may exec() from is its native library directory, so the
# binary has to ship inside the APK — a copy under the data directory fails with
# EACCES before the process starts.
#
# Cloudflare's own cloudflared-linux-arm64 asset is dynamically linked against
# glibc and does not run under Bionic, which is why the gateway names it only so
# a download attempt resolves a URL. A static build has no libc to resolve, so
# Android's linker never enters the picture. That is the same reason the gateway
# binary itself is built CGO_ENABLED=0 GOOS=linux GOARCH=arm64.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VERSION="${CLOUDFLARED_VERSION:-2026.11.2}"
SRC="${CLOUDFLARED_SRC:-$ROOT/.build/cloudflared-src}"
DEST="$ROOT/app/src/main/jniLibs/arm64-v8a"
OUT="$DEST/libcloudflared.so"
# A plausible cloudflared is tens of megabytes. A truncated download or a build
# that failed halfway both land here, and both would otherwise reach a phone as
# a tunnel that never starts.
MIN_BYTES=$((8 * 1024 * 1024))
if [ ! -f "$SRC/cmd/cloudflared/main.go" ]; then
  echo "cloning cloudflared $VERSION into $SRC"
  rm -rf "$SRC"
  mkdir -p "$(dirname "$SRC")"
  git clone --depth 1 --branch "$VERSION" https://github.com/cloudflare/cloudflared "$SRC"
fi
echo "building cloudflared $VERSION for linux/arm64 (static)"
mkdir -p "$DEST"
(
  cd "$SRC"
  CGO_ENABLED=0 GOOS=linux GOARCH=arm64 \
    go build -trimpath -ldflags="-s -w" -o "$OUT" ./cmd/cloudflared
)
chmod +x "$OUT" 2>/dev/null || \
  echo "note: chmod unavailable; the build output stays as go build left it" >&2
SIZE="$(wc -c < "$OUT" | tr -d ' ')"
if [ "$SIZE" -lt "$MIN_BYTES" ]; then
  echo "libcloudflared.so is only $SIZE bytes; the build did not produce a usable binary" >&2
  rm -f "$OUT"
  exit 1
fi
echo "wrote $OUT ($SIZE bytes)"
