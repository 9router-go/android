#!/usr/bin/env bash
# Fixture test for the GATEWAY_VERSION pin scripts/fetch-gateway.sh accepts.
#
# The script interpolates the override straight into the download URL, so a
# malformed pin only fails where the URL is used: a value carrying a space dies
# inside curl with an URL-shaped error, and a `-exp` tag with no number builds
# fine and then dies in tagToVersionCode (app/build.gradle) after the whole
# release job already fetched, built cloudflared and decoded the keystore - a
# late, expensive failure whose message names the version, not the variable
# that carried it. A pin is one line on a workflow or an operator's command
# line; the shape is checkable before any byte moves.
#
# Every case runs with a curl stub on PATH that records being called, so the
# assertions answer both halves: the pin is refused, and refused before the
# download. The valid pins assert the opposite - the stub is reached - so the
# guard cannot be widened until the release job's own pin (v1.9.18-exp.10, the
# shape .github/workflows/ci.yml passes on every pull request) is refused too.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ROOT="${GATE_ROOT:-$ROOT}"
if [ ! -f "$ROOT/scripts/fetch-gateway.sh" ]; then
  echo "no scripts/fetch-gateway.sh under $ROOT" >&2
  exit 1
fi

# The fixture always runs against a scratch copy of the script, never the
# checked-out one: the stub curl answers a failure, and the script's own
# "no asset at" branch rm -f's the downloaded binary - the very file
# app/build.gradle:253 demands the release assemble finds. Against the real
# tree the test would delete the gateway CI just fetched.
SCRATCH="$(mktemp -d)"
trap 'rm -rf "$SCRATCH"' EXIT
mkdir -p "$SCRATCH/scripts"
cp "$ROOT/scripts/fetch-gateway.sh" "$SCRATCH/scripts/fetch-gateway.sh"
SCRIPT="$SCRATCH/scripts/fetch-gateway.sh"

# The expected shape, spelled here as well as in the script's message: the
# optional v prefix, three dot-separated numbers, and the experimental suffix
# with its number.
SHAPE='^v?[0-9]+\.[0-9]+\.[0-9]+(-exp\.[0-9]+)?$'

fail=0

# The stub answers the download the way a fetch that reached the network and
# found nothing does, so a pin that clears validation lands in the script's own
# "no asset at" branch (exit 1) rather than being mistaken for a refusal.
STUB="$(mktemp -d)"
CALLS="$STUB/curl-calls"
cat > "$STUB/curl" <<EOF
#!/usr/bin/env bash
printf '%s\n' "\$*" >> "$CALLS"
echo "stub curl: \$*" >&2
exit 22
EOF
chmod +x "$STUB/curl"

run_pin() {
  # A pin is checked in a subshell so one case's failure does not end the run.
  set +e
  out="$(PATH="$STUB:$PATH" GATEWAY_VERSION="$1" bash "$SCRIPT" 2>&1)"
  rc=$?
  set -e
}

expect_refused() {
  local pin="$1"
  run_pin "$pin"
  : > "$CALLS"
  if [ "$rc" != 1 ]; then
    echo "pin '$pin' exited $rc, expected 1 - the guard does not refuse it" >&2
    [ -n "$out" ] && echo "  output: $out" >&2
    fail=1
    return
  fi
  # The message has to name the variable and the expected shape: "curl: (3) URL
  # malformed" names neither, and a line naming only the value tells an operator
  # nothing about what a legal pin looks like.
  if ! printf '%s' "$out" | grep -q 'GATEWAY_VERSION'; then
    echo "pin '$pin' was refused without naming GATEWAY_VERSION:" >&2
    echo "  $out" >&2
    fail=1
    return
  fi
  # The message has to name the variable and the expected shape: "curl: (3) URL
  # malformed" names neither, and a line naming only the value tells an operator
  # nothing about what a legal pin looks like. Backslashes are stripped from
  # both sides so the check answers about the shape, not about which side
  # escaped its dots.
  if ! printf '%s' "$out" | tr -d '\\' | grep -qF "$(printf '%s' "$SHAPE" | tr -d '\\')"; then
    echo "pin '$pin' was refused without naming the expected shape $SHAPE:" >&2
    echo "  $out" >&2
    fail=1
    return
  fi
  if [ -s "$CALLS" ]; then
    echo "pin '$pin' was refused after the download started (curl was called)" >&2
    fail=1
    return
  fi
  echo "pin '$pin' refused before any download: $(printf '%s' "$out" | head -1)"
}

expect_resolved() {
  local pin="$1"
  : > "$CALLS"
  run_pin "$pin"
  if [ ! -s "$CALLS" ]; then
    echo "valid pin '$pin' never reached the download (curl was not called)" >&2
    [ -n "$out" ] && echo "  output: $out" >&2
    fail=1
    return
  fi
  if ! grep -q "$pin" "$CALLS" 2>/dev/null && ! grep -q "${pin#v}" "$CALLS" 2>/dev/null; then
    echo "valid pin '$pin' reached the download with a different URL:" >&2
    echo "  $(cat "$CALLS")" >&2
    fail=1
    return
  fi
  echo "valid pin '$pin' reached the download as $(head -1 "$CALLS" | awk '{print $NF}')"
}

# Three malformed pins: the three ways a hand-typed value goes wrong. The space
# is the one curl reports as a URL error; the two bad tags build a URL fine and
# fail later, in the version-code derivation that the release job reaches only
# after the fetch, the cloudflared build and the keystore decode.
expect_refused 'v1.9.18 exp.10'
expect_refused 'v1.9.18-exp'
expect_refused '1.9'
# A leading v is optional on both sides of the same tag, so a valid pin in
# either spelling must clear the guard: the release job pins with the v, an
# operator reproducing an older build may not.
expect_resolved 'v1.9.18-exp.10'
expect_resolved '1.9.18'

rm -rf "$STUB"

if [ "$fail" != 0 ]; then
  echo "the GATEWAY_VERSION pin guard is missing or wrong" >&2
  exit 1
fi
echo "every malformed GATEWAY_VERSION is refused before the download"