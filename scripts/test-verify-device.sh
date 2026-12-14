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