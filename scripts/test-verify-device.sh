#!/usr/bin/env bash
# Fixture test for verify-device.sh's /health readiness check, extracted from
# the script the way the tag-selector gate reads release.yml's selector: a copy
# kept here would pass after the script's own check was edited back into an
# exact body compare.
#
# The defect it covers: readiness was `[ "$body" = '{"status":"ok"}' ]` while
# the app's own probe accepts a 200 (GatewayProbe.answersBlocking). One extra
# field in the gateway's /health body left the app reporting up while this
# script waited 25s and exited 1 claiming the gateway never started.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VERIFY="$ROOT/scripts/verify-device.sh"

PREDICATE="$(awk '/^[[:space:]]*# >>> health-ready$/ {seen=1; next}
                /^[[:space:]]*# <<< health-ready$/ {seen=0}
                seen' "$VERIFY")"
if [ -z "$PREDICATE" ]; then
  echo "no # >>> health-ready block in $VERIFY" >&2
  exit 1
fi
eval "$PREDICATE"

fail=0

ready() { # ready BODY WANT  ->  BODY is a /health body, WANT is ready|waiting
  local body="$1" want="$2" got
  if health_ready "$body"; then got=ready; else got=waiting; fi
  if [ "$got" != "$want" ]; then
    echo "body $body: answered $got, expected $want" >&2
    fail=1
  else
    echo "body $body: $got"
  fi
}

# The body the gateway writes today, and the bodies it may write after adding
# a field - the app stays up for both, so readiness must too.
ready '{"status":"ok"}'                    ready
ready '{"status":"ok","uptime":12}'        ready
ready '{"status":"ok","version":"v1.9.0"}' ready
# A trailing CR is what an adb shell leaves on a piped body; the field read
# survives it, an exact compare does not.
ready "$(printf '{"status":"ok"}\r')"      ready

# Not ok is not ready: the script waits rather than calling the gateway up.
ready '{"status":"error"}'                 waiting
ready 'not a json body'                    waiting
ready ''                                   waiting

if [ "$fail" != 0 ]; then
  echo "health readiness regression" >&2
  exit 1
fi
echo "health readiness accepts the status field"

# --- the default APK is the release one --------------------------------------
# A derived path that lands on the debug APK installs a binary nobody built in
# this run, and every check below then answers a question about stale output -
# the wrong-artifact case the derivation exists to prevent, measured when
# `find -print -quit` answered with a debug APK while a release one sat in the
# same tree. The selection is read out of the script the same way the health
# predicate above is, so a copy cannot pass after the script was edited back.
SELECT="$(awk '/^[[:space:]]*# >>> apk-select$/ {seen=1; next}
                /^[[:space:]]*# <<< apk-select$/ {seen=0}
                seen' "$VERIFY")"
if [ -z "$SELECT" ]; then
  echo "no # >>> apk-select block in $VERIFY" >&2
  exit 1
fi

select_fail=0
pick() { # pick debug|release|both|none -> the APK path the derivation takes
  local tree; tree="$(mktemp -d "${TMPDIR:-/tmp}/apk-fixture.XXXXXX")"
  case "$1" in
    debug)
      mkdir -p "$tree/app/build/outputs/apk/debug"
      : > "$tree/app/build/outputs/apk/debug/app-debug.apk" ;;
    release)
      mkdir -p "$tree/app/build/outputs/apk/release"
      : > "$tree/app/build/outputs/apk/release/app-release.apk" ;;
    both)
      mkdir -p "$tree/app/build/outputs/apk/debug" "$tree/app/build/outputs/apk/release"
      : > "$tree/app/build/outputs/apk/debug/app-debug.apk"
      : > "$tree/app/build/outputs/apk/release/app-release.apk" ;;
  esac
  local picked
  picked="$(APK="" ROOT="$tree" bash -c 'eval "$1"; printf "%s" "$APK"' _ "$SELECT")"
  rm -rf "$tree"
  printf '%s' "$picked"
}

expect() { # expect PICKED TAIL -> the picked path must end in TAIL (no TAIL = nothing picked)
  if [ -z "$1" ]; then
    if [ -z "$2" ]; then echo "apk-select picks nothing on a tree with no output"; return; fi
    echo "apk-select picked nothing, expected a path ending in $2" >&2
    select_fail=1
    return
  fi
  case "$1" in
    */"$2") echo "apk-select picks $1" ;;
    *) echo "apk-select picked '$1', expected a path ending in $2" >&2
       select_fail=1 ;;
  esac
}

# A tree with both outputs is the case that was broken: the release wins.
expect "$(pick both)"    "release/app-release.apk"
# A tree with only a debug build still installs it rather than failing.
expect "$(pick debug)"   "debug/app-debug.apk"
expect "$(pick release)" "release/app-release.apk"
# No output at all derives nothing, and the existing guard reports it.
expect "$(pick none)"    ""

if [ "$select_fail" != 0 ]; then
  echo "apk selection regression" >&2
  exit 1
fi
echo "the derived APK is the release one, with the debug as the fallback"