#!/usr/bin/env bash
# Fetches the gateway binary this APK bundles.
#
# The app does not build the gateway. It embeds a released one: the gateway
# repository publishes 9router-go-android-arm64 on every tag, and the APK ships
# that file as lib9router.so in the native library directory, which is the only
# place Android lets an app exec() from since API 29.
#
# The version comes from gradle.properties, so the pin and the build cannot
# disagree. A tag that does not exist, or that published no Android asset, fails
# here rather than producing an APK that cannot start its gateway.
set -euo pipefail

REPO="${GATEWAY_REPO:-luqman-v1/9router-go}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="$ROOT/app/src/main/jniLibs/arm64-v8a"

VERSION="$(sed -n 's/^gatewayVersion=//p' "$ROOT/gradle.properties" | tr -d '\r' | tail -1)"
if [ -z "$VERSION" ]; then
  echo "gatewayVersion is not set in gradle.properties" >&2
  exit 1
fi

TAG="v$VERSION"
[ "${VERSION#v}" != "$VERSION" ] && TAG="$VERSION"

mkdir -p "$DEST"
URL="https://github.com/$REPO/releases/download/$TAG/9router-go-android-arm64"

echo "gateway $VERSION from $REPO ($TAG)"
if ! curl -fsSL -o "$DEST/lib9router.so" "$URL"; then
  echo "no 9router-go-android-arm64 at $URL" >&2
  echo "check that $TAG exists on $REPO and published the Android asset" >&2
  exit 1
fi
chmod +x "$DEST/lib9router.so"

# The checksum file is published beside the binary. Verifying it here means a
# truncated download fails at build time rather than at the first request on a
# phone, which is where an unverified image would otherwise surface.
SUMS="$(mktemp)"
trap 'rm -f "$SUMS"' EXIT
if curl -fsSL -o "$SUMS" "https://github.com/$REPO/releases/download/$TAG/SHA256SUMS.txt"; then
  WANT="$(grep ' 9router-go-android-arm64$' "$SUMS" | awk '{print $1}' | head -1)"
  if [ -n "$WANT" ]; then
    # sha256sum is coreutils, shasum is perl; a machine has one or the other.
    # Both are stripped to hex because MSYS prefixes the digest with a backslash
    # when it mangles the path it was handed.
    GOT="$( { sha256sum "$DEST/lib9router.so" 2>/dev/null || shasum -a 256 "$DEST/lib9router.so"; } \
            | awk '{print $1}' | tr -cd '0-9a-f' )"
    if [ "$WANT" != "$GOT" ]; then
      echo "checksum mismatch for lib9router.so" >&2
      echo "  expected $WANT" >&2
      echo "  got      $GOT" >&2
      rm -f "$DEST/lib9router.so"
      exit 1
    fi
    echo "sha256 verified"
  fi
else
  echo "warning: $TAG published no SHA256SUMS.txt; the binary is unverified" >&2
fi

echo "wrote $DEST/lib9router.so ($(wc -c < "$DEST/lib9router.so") bytes)"
