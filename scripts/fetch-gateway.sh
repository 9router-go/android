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

# The version is resolved, not pinned: the app is a companion to whatever the
# gateway last released, so a new tag on the gateway repository is what starts
# a new app build. GATEWAY_VERSION overrides the lookup for a reproducible
# build (a release job, or reproducing a report against an older tag).
if [ -n "${GATEWAY_VERSION:-}" ]; then
  # The pin is interpolated into the download URL and into the version code the
  # build derives from it, so the shape is checked here: a value with a space
  # fails inside curl with an URL-shaped error, and a `-exp` tag with no number
  # fails in tagToVersionCode (app/build.gradle) after the whole release job
  # already fetched, built cloudflared and decoded the keystore - a late,
  # expensive failure whose message names the version, not this variable.
  # The release workflow pins v1.9.18-exp.10, so an experimental tag with its
  # number stays legal; the v prefix stays optional, as the tag itself may
  # carry it or not.
  if ! printf '%s' "$GATEWAY_VERSION" | grep -Eq '^v?[0-9]+\.[0-9]+\.[0-9]+(-exp\.[0-9]+)?$'; then
    echo "GATEWAY_VERSION must match ^v?[0-9]+\.[0-9]+\.[0-9]+(-exp\.[0-9]+)?$, got '$GATEWAY_VERSION'" >&2
    echo "set GATEWAY_VERSION=v<major>.<minor>.<patch>[-exp.<n>] to override the gateway release" >&2
    exit 1
  fi
  TAG="$GATEWAY_VERSION"
else
  # Unauthenticated api.github.com answers 60 requests per hour per egress IP,
  # a limit GitHub Actions runners share with every other tenant's jobs, so
  # the lookup carries the token when one is present (CI exports it) and falls
  # back to an unauthenticated request when it is not (a local run).
  AUTH=()
  if [ -n "${GITHUB_TOKEN:-}" ]; then
    AUTH=(-H "Authorization: Bearer $GITHUB_TOKEN")
  fi
  # /releases, not /releases/latest: the gateway publishes experimental tags
  # as prereleases, and "latest" skips those - it answered v1.9.17 while
  # v1.9.18-exp.6 was the newest tag. The first entry of the list is the newest.
  # Every call below retries a transient failure (5xx, 429, a socket timeout):
  # a runner sharing an egress IP meets those hourly, and the diff under a red
  # run is then blameless. The budget caps the total time the retries may take.
  TAG="$(curl -fsSL --retry 3 --retry-delay 2 --retry-all-errors --retry-max-time 60 \
    "${AUTH[@]}" "https://api.github.com/repos/$REPO/releases?per_page=1" \
    | sed -n 's/.*"tag_name": *"\([^"]*\)".*/\1/p' | head -1)"
  if [ -z "$TAG" ]; then
    echo "could not resolve the latest release on $REPO" >&2
    echo "set GATEWAY_VERSION=v<tag> to build without the lookup" >&2
    exit 1
  fi
fi
VERSION="${TAG#v}"

mkdir -p "$DEST"
URL="https://github.com/$REPO/releases/download/$TAG/9router-go-android-arm64"

echo "gateway $VERSION from $REPO ($TAG)"
if ! curl -fsSL --retry 3 --retry-delay 2 --retry-all-errors --retry-max-time 60 \
     -o "$DEST/lib9router.so" "$URL"; then
  # curl writes what arrived before the connection died (measured: 844 KB of
  # 134 MB on an interrupted fetch), so the destination has to go: a later
  # build would otherwise ship a truncated gateway binary, and on the device
  # that reads as the W^X/EACCES problem rather than a failed download - the
  # same reason the checksum branch below rm -f's its output.
  rm -f "$DEST/lib9router.so"
  # A dropped connection or a throttled request lands here too, not only a
  # missing asset, so the message names both rather than calling a network
  # failure a 404.
  echo "no complete 9router-go-android-arm64 at $URL" >&2
  echo "the transfer failed or the asset is missing: check that $TAG exists on $REPO and published the Android asset, then re-run" >&2
  exit 1
fi
chmod +x "$DEST/lib9router.so" 2>/dev/null || \
  echo "note: chmod unavailable; the build output stays as go build left it" >&2
# The version file is written after the checksum verifies, never before:
# root build.gradle prefers it over the gradle.properties fallback, so a file
# naming a version whose binary failed verification would be the next build's
# answer (the AGENTS.md §6 landmine), manufactured by this script.

# The checksum file is published beside the binary. Verifying it here means a
# truncated download fails at build time rather than at the first request on a
# phone, which is where an unverified image would otherwise surface.
SUMS="$(mktemp)"
trap 'rm -f "$SUMS"' EXIT
if curl -fsSL --retry 3 --retry-delay 2 --retry-all-errors --retry-max-time 60 \
   -o "$SUMS" "https://github.com/$REPO/releases/download/$TAG/SHA256SUMS.txt"; then
  WANT="$(grep ' 9router-go-android-arm64$' "$SUMS" | awk '{print $1}' | head -1 || true)"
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
  else
    echo "warning: no 9router-go-android-arm64 line in SHA256SUMS.txt; the binary is unverified" >&2
  fi
else
  echo "warning: $TAG published no SHA256SUMS.txt; the binary is unverified" >&2
fi

printf '%s\n' "$VERSION" > "$ROOT/gateway-version.txt"

echo "wrote $DEST/lib9router.so ($(wc -c < "$DEST/lib9router.so") bytes)"
