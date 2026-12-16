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

# --- the foreground-service check names the ongoing notification --------------
# A ServiceRecord alone proves the ActivityManager holds a service, not that it
# went foreground: the old check was one non-empty `dumpsys activity services`,
# and a service registered and never started passed it. The predicate is read
# out of the script the way the health and apk-select ones are, so this cannot
# pass after the script's own check was edited back to the dump alone.
FGS="$(awk '/^[[:space:]]*# >>> foreground-service$/ {seen=1; next}
                /^[[:space:]]*# <<< foreground-service$/ {seen=0}
                seen' "$VERIFY")"
if [ -z "$FGS" ]; then
  echo "no # >>> foreground-service block in $VERIFY" >&2
  exit 1
fi
PKG="go.ninerouter.app"
eval "$FGS"

fgs_fail=0
expect_fgs() { # expect_fgs SERVICES NOTIF WANT -> the predicate's answer
  local services="$1" notif="$2" want="$3" got
  if fgs_running "$services" "$notif"; then got=running; else got=stopped; fi
  if [ "$got" != "$want" ]; then
    echo "services '$services' + notif '$notif': answered $got, expected $want" >&2
    fgs_fail=1
  else
    echo "services '$services' + notif '$notif': $got"
  fi
}

NOTIF='NotificationRecord(...)
    pkg=go.ninerouter.app'

# Both assertions name the service: the answer is running.
expect_fgs "ServiceRecord{... go.ninerouter.app}" "$NOTIF" running
# The dump alone is the old check's hole: registered, never foreground.
expect_fgs "ServiceRecord{... go.ninerouter.app}" "" stopped
expect_fgs "ServiceRecord{... go.ninerouter.app}" "Quota: none" stopped
# A notification with no service record is not a foreground service either.
expect_fgs "" "$NOTIF" stopped

# The whole script against a stub adb, which is the only substitute for the
# Redmi 4 run this host cannot do: the stub answers the way the device did, and
# the summary line is the evidence. STUB_FGS=0 deletes the notification the
# foreground service must hold - the old check passed that run, this one fails
# it.
stub_adb() { # stub_adb -> a directory holding a fake adb on PATH
  local dir; dir="$(mktemp -d "${TMPDIR:-/tmp}/stub-adb.XXXXXX")"
  cat > "$dir/adb" <<'STUB'
#!/usr/bin/env bash
case "$*" in
  "get-state") echo device ;;
  "shell getprop ro.product.device") echo rolex ;;
  "shell getprop ro.build.version.release") echo 10 ;;
  install*) exit 0 ;;
  "shell am start"*) exit 0 ;;
  *"wget -q -O-"*) echo '{"status":"ok"}' ;;
  *wget*) exit 0 ;;
  *"ps -A"*) echo "u0_a123  1234  987 9router-go" ;;
  *"dumpsys activity services"*) echo "ServiceRecord{... go.ninerouter.app}" ;;
  *"dumpsys notification"*)
    if [ "${STUB_FGS:-1}" = 1 ]; then
      printf 'NotificationRecord(...)\n    pkg=go.ninerouter.app\n'
    else
      echo "No notifications"
    fi ;;
  *logcat*) exit 0 ;;
  "shell am force-stop"*) exit 0 ;;
  *) exit 0 ;;
esac
STUB
  chmod +x "$dir/adb"
  printf '%s' "$dir"
}

stub_run() { # stub_run DIR APK FGS -> the script's stdout+stderr and exit status
  STUB_FGS="$3" PATH="$1:$PATH" bash "$VERIFY" --apk "$2" 2>&1
  echo "rc=$?"
}

WORK="$(mktemp -d "${TMPDIR:-/tmp}/fgs-e2e.XXXXXX")"
printf 'not an apk\n' > "$WORK/dummy.apk"
STUB_DIR="$(stub_adb)"

UP_OUT="$(stub_run "$STUB_DIR" "$WORK/dummy.apk" 1)"
case "$UP_OUT" in
  *"ok   foreground service"*rc=0)
    echo "stub device with the ongoing notification: foreground service ok" ;;
  *)
    echo "stub run with the notification held an unexpected result:" >&2
    printf '%s\n' "$UP_OUT" >&2
    fgs_fail=1 ;;
esac

DOWN_OUT="$(stub_run "$STUB_DIR" "$WORK/dummy.apk" 0)"
case "$DOWN_OUT" in
  *"FAIL foreground service"*rc=1)
    echo "stub device with the notification dropped: foreground service FAILS, and the old services-dump-only check passed this same run" ;;
  *)
    echo "stub run without the notification held an unexpected result:" >&2
    printf '%s\n' "$DOWN_OUT" >&2
    fgs_fail=1 ;;
esac

rm -rf "$STUB_DIR" "$WORK"

if [ "$fgs_fail" != 0 ]; then
  echo "foreground service regression" >&2
  exit 1
fi
echo "the foreground-service check holds the ongoing notification"

# --- the crash check measures this run, not the buffer's history -------------
# The crash buffer holds tombstones and Java crashes since device boot, so
# `logcat -d -b crash` answers about history: one crash from an earlier install
# of this package - or a previous --no-install run - reddens the check below on
# a binary whose own run crashed nothing. The script clears the buffer once
# before it starts the app, so the check measures this run only.
#
# The fixture: a stub adb whose crash dump is pre-seeded with a line naming the
# package. STUB_CLEAR=1 is what the script does - it wipes the dump on
# `logcat -b crash -c` and the check passes; STUB_CLEAR=0 skips the wipe and the
# same run fails the check. The pair is the difference the clear makes,
# measured rather than asserted.
crash_fail=0
stub_adb_crash() { # stub_adb_crash -> a fake adb with a stateful crash buffer
  cat > "$STUB_DIR/adb" <<'STUB'
#!/usr/bin/env bash
case "$*" in
  "get-state") echo device ;;
  "shell getprop ro.product.device") echo rolex ;;
  "shell getprop ro.build.version.release") echo 10 ;;
  install*) exit 0 ;;
  "shell am start"*) exit 0 ;;
  *"wget -q -O-"*) echo '{"status":"ok"}' ;;
  *wget*) exit 0 ;;
  *"ps -A"*) echo "u0_a123  1234  987 9router-go" ;;
  *"dumpsys activity services"*) echo "ServiceRecord{... go.ninerouter.app}" ;;
  *"dumpsys notification"*) printf 'NotificationRecord(...)\n    pkg=go.ninerouter.app\n' ;;
  "logcat -b crash -c")
    if [ "${STUB_CLEAR:-1}" = 1 ]; then : > "${STUB_CRASH_FILE:?}"; fi ;;
  "logcat -d -b crash") cat "${STUB_CRASH_FILE:-/dev/null}" ;;
  *logcat*) exit 0 ;;
  "shell am force-stop"*) exit 0 ;;
  *) exit 0 ;;
esac
STUB
  chmod +x "$STUB_DIR/adb"
}

CRASH_FILE="$(mktemp "${TMPDIR:-/tmp}/crash-dump.XXXXXX")"
printf '08-01 12:00:00.000  1234  1234 F FATAL EXCEPTION in go.ninerouter.app\n' > "$CRASH_FILE"
CRASH_APK="$(mktemp "${TMPDIR:-/tmp}/crash-apk.XXXXXX")"
printf 'not an apk\n' > "$CRASH_APK"
STUB_DIR="$(mktemp -d "${TMPDIR:-/tmp}/stub-crash.XXXXXX")"
stub_adb_crash

CLEARED_OUT="$(STUB_CRASH_FILE="$CRASH_FILE" STUB_CLEAR=1 PATH="$STUB_DIR:$PATH" bash "$VERIFY" --apk "$CRASH_APK" 2>&1; echo "rc=$?")"
case "$CLEARED_OUT" in
  *"ok   no crash this run"*rc=0)
    echo "stub device with a pre-seeded crash buffer, cleared before the checks: no crash this run ok" ;;
  *)
    echo "run with the crash clear held an unexpected result:" >&2
    printf '%s\n' "$CLEARED_OUT" >&2
    crash_fail=1 ;;
esac

printf '08-01 12:00:00.000  1234  1234 F FATAL EXCEPTION in go.ninerouter.app\n' > "$CRASH_FILE"
STALE_OUT="$(STUB_CRASH_FILE="$CRASH_FILE" STUB_CLEAR=0 PATH="$STUB_DIR:$PATH" bash "$VERIFY" --apk "$CRASH_APK" 2>&1; echo "rc=$?")"
case "$STALE_OUT" in
  *"FAIL no crash this run"*rc=1)
    echo "the same pre-seeded buffer without the clear fails the check, and the script exits 1" ;;
  *)
    echo "run without the crash clear held an unexpected result:" >&2
    printf '%s\n' "$STALE_OUT" >&2
    crash_fail=1 ;;
esac

rm -rf "$STUB_DIR" "$CRASH_APK" "$CRASH_FILE"

if [ "$crash_fail" != 0 ]; then
  echo "crash buffer regression" >&2
  exit 1
fi
echo "the crash check measures this run, not the device's crash history"