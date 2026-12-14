#!/usr/bin/env bash
# Device-free fixture test for verify-device.sh's gateway-log diagnostic,
# extracted from the script through # >>> log-diagnostic markers the way the
# tag-selector gate reads release.yml's selector.
#
# The defect it covers: the diagnostic was `run-as ... cat files/data/
# gateway.log 2>/dev/null | tail -30`. run-as needs a debuggable package, so
# on a release APK the whole pipeline printed nothing - in the branch that
# runs exactly when the gateway did not start. Nothing here needs a device:
# the function takes the captured log and the active dir, which is the only
# part a device is needed for.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VERIFY="$ROOT/scripts/verify-device.sh"

DIAGNOSTIC="$(awk '/^[[:space:]]*# >>> log-diagnostic$/ {seen=1; next}
                   /^[[:space:]]*# <<< log-diagnostic$/ {seen=0}
                   seen' "$VERIFY")"
if [ -z "$DIAGNOSTIC" ]; then
  echo "no # >>> log-diagnostic block in $VERIFY" >&2
  exit 1
fi
eval "$DIAGNOSTIC"

fail=0

contains() { # contains DESC LOG ACTIVE WANT  ->  the diagnostic mentions WANT
  local desc="$1" log="$2" active="$3" want="$4" got
  got="$(gateway_log_diagnostic "$log" "$active" 2>&1 || true)"
  if printf '%s' "$got" | grep -q "$want"; then
    echo "ok: $desc"
  else
    echo "FAIL: $desc - the diagnostic did not mention '$want', printed:" >&2
    printf '%s\n' "$got" >&2
    fail=1
  fi
}

# What the old 2>/dev/null pipeline answered in the branch it was written for.
contains "an unreadable log names the debuggable build" \
  "" "go.ninerouter.app" "debuggable"
contains "an unreadable log names the path it tried" \
  "" "" "files/data"
# A run-as refusal is text too: the capture prints it instead of hiding it.
contains "the run-as refusal text is printed, not swallowed" \
  "run-as: Package 'go.ninerouter.app' is not debuggable" "" "not debuggable"
# The active DATA_DIR comes from the shared prefs; the default path is not
# reported as the live one when the operator has picked another folder.
contains "the active DATA_DIR from the prefs is named" \
  "" "/storage/emulated/0/9router" "/storage/emulated/0/9router"
# Whitespace-only capture (an empty adb answer) is unreadable, not a log.
contains "a blank capture still names why" \
  "  " "" "log unreadable"
# A log that could be read is printed rather than replaced by the why line.
contains "a readable log is printed" \
  "gateway: listening on 127.0.0.1:20130" "" "listening on 127.0.0.1:20130"

if [ "$fail" != 0 ]; then
  echo "gateway log diagnostic regression" >&2
  exit 1
fi
echo "the gateway log diagnostic always says why"