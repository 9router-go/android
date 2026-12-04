#!/usr/bin/env bash
# Fixture test for the release workflow's newest-tag selector.
#
# The resolve step ranks gateway tags with a jq selector, and a key that
# compares the patch alone picks v1.9.30 over v1.10.0 (0 < 30) and v1.99.99
# over v2.0.0 - the daily run then publishes an older tag as the channel's
# newest. This runs the selector release.yml actually ships (the program
# between the >>> and <<< markers), so the workflow cannot be edited into a
# regression without this step going red.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORKFLOW="$ROOT/.github/workflows/release.yml"

# The same shape the API answers with: a release is its tag plus its asset
# names, and only one named 9router-go-android-arm64 makes it a candidate.
# The list carries every rank trap: a two-digit patch (v1.9.30) that a
# patch-only key reads as newer than a two-digit minor (v1.10.0), a major
# bump that must beat both, and an exp pair that ranks exp.10 above exp.9 -
# exp.9 losing to exp.10 is the earlier form of this bug.
FIXTURE='[
  {"tag_name": "v1.9.30",       "assets": [{"name": "9router-go-android-arm64"}]},
  {"tag_name": "v1.10.0",       "assets": [{"name": "9router-go-android-arm64"}]},
  {"tag_name": "v2.0.0",        "assets": [{"name": "9router-go-android-arm64"}]},
  {"tag_name": "v1.9.18-exp.10","assets": [{"name": "9router-go-android-arm64"}]},
  {"tag_name": "v1.9.18-exp.9", "assets": [{"name": "9router-go-android-arm64"}]}
]'

# The selector is read out of the workflow rather than copied here: a copy
# would keep passing after the workflow's own selector was broken.
SELECTOR="$(awk '/^[[:space:]]*# >>> tag-selector$/ {seen=1; next}
                /^[[:space:]]*# <<< tag-selector$/ {seen=0}
                seen' "$WORKFLOW")"
if [ -z "$SELECTOR" ]; then
  echo "no # >>> tag-selector block in $WORKFLOW" >&2
  exit 1
fi

fail=0

# One channel at a time, the way a workflow_dispatch run resolves it.
check() {
  local channel="$1" want="$2"
  local got
  got="$(printf '%s' "$FIXTURE" | jq -r --arg c "$channel" "$SELECTOR")"
  if [ "$got" != "$want" ]; then
    echo "channel $channel: selector answered $got, expected $want" >&2
    fail=1
  else
    echo "channel $channel: $got"
  fi
}

check stable        v2.0.0
check experimental  v1.9.18-exp.10

# A scheduled run resolves both channels in one pass, and each channel gets
# its own newest tag: the matrix below the selector is built from both lines,
# so a single tag across the union drops one channel's release entirely.
both="$(printf '%s' "$FIXTURE" | jq -r --arg c "stable experimental" "$SELECTOR" | sort)"
want_both="$(printf 'v1.9.18-exp.10\nv2.0.0\n')"
if [ "$both" != "$want_both" ]; then
  echo "channels 'stable experimental': selector answered [$(echo "$both" | tr '\n' ' ')], expected [v1.9.18-exp.10 v2.0.0]" >&2
  fail=1
else
  echo "channels 'stable experimental': [$(echo "$both" | tr '\n' ' ')]"
fi

if [ "$fail" != 0 ]; then
  echo "release tag selector regression" >&2
  exit 1
fi
echo "release tag selector ranks every component"