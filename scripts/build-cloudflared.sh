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
  # A transient network failure used to abort the build here with nothing in
  # the diff to blame, the way a throttled download does: the clone is retried
  # a bounded number of times, two seconds apart, before the script gives up.
  for attempt in 1 2 3; do
    if [ "$attempt" -gt 1 ]; then
      echo "clone attempt $((attempt - 1)) failed; retrying" >&2
      sleep 2
    fi
    if git clone --depth 1 --branch "$VERSION" https://github.com/cloudflare/cloudflared "$SRC"; then
      break
    fi
    rm -rf "$SRC"
  done
  if [ ! -f "$SRC/cmd/cloudflared/main.go" ]; then
    echo "could not clone cloudflared $VERSION after 3 attempts" >&2
    exit 1
  fi
fi
# Android has no /etc/resolv.conf, so Go's resolver falls back to [::1]:53,
# where nothing listens. Every lookup in the process then fails with
# "connection refused" - including the one that reaches
# api.trycloudflare.com - and a quick tunnel never gets a URL.
#
# cloudflared's own --dns-resolver-addrs cannot fix this: it configures the
# WARP virtual DNS service for tunneled private traffic, not the process's
# outbound lookups, and it is registered only on `tunnel run`, which the
# gateway does not invoke for a quick tunnel.
#
# So the resolver is replaced here, once, from an environment variable the app
# sets to its own forwarder. Written on every run, because a cached clone would
# otherwise keep a build from before the patch.
cat > "$SRC/cmd/cloudflared/zz_android_dns.go" <<'GO'
package main

import (
	"context"
	"net"
	"os"
	"strings"
	"time"
)

// Reads the app-provided forwarder address and installs it as this process's
// resolver. No-op when the variable is unset, which leaves every other
// platform on its normal /etc/resolv.conf path.
func init() {
	addrs := strings.Split(os.Getenv("TUNNEL_DNS_RESOLVER_ADDRS"), ",")
	if len(addrs) == 0 {
		return
	}
	upstream := strings.TrimSpace(addrs[0])
	if upstream == "" {
		return
	}
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			d := net.Dialer{Timeout: 4 * time.Second}
			return d.DialContext(ctx, "udp", upstream)
		},
	}
}
GO

# The same gap, in a second place: cloudflared builds its own resolver for the
# tunnel's DNS service and dials whatever Go's default is - [::1]:53 - through
# an explicit `net.Dial`, so replacing net.DefaultResolver does not reach it.
# This is the lookup of region1.v2.argotunnel.com that runs after the URL is
# issued, and it fails with the same "connection refused". The dial function is
# swapped for one that rewrites the address first.
cat > "$SRC/ingress/origins/zz_android_dial.go" <<'GO'
package origins

import (
	"net"
	"os"
	"strings"
)

// androidDNSOverride is the forwarder address the app passes, or "".
func androidDNSOverride() string {
	addrs := strings.Split(os.Getenv("TUNNEL_DNS_RESOLVER_ADDRS"), ",")
	if len(addrs) == 0 {
		return ""
	}
	return strings.TrimSpace(addrs[0])
}

// androidDial redirects every dial to the app's forwarder when one is set.
func androidDial(network, address string) (net.Conn, error) {
	if override := androidDNSOverride(); override != "" {
		address = override
	}
	return net.Dial(network, address)
}
GO

# Wire it in. A cached clone keeps this line from a previous run of the same
# script, so it is applied unconditionally. The match stops at the closing
# brace rather than the end of line: upstream ends its lines with CRLF, and a
# `$`-anchored pattern never sees past that carriage return.
sed -i 's/dialFunc: net\.Dial}/dialFunc: androidDial}/' "$SRC/ingress/origins/dns.go"
grep -q 'dialFunc: androidDial' "$SRC/ingress/origins/dns.go" || {
  echo "could not wire the android dial function into ingress/origins/dns.go" >&2
  exit 1
}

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
