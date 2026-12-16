#!/usr/bin/env bash
# >>> help
# Proves the packaged APK works on a real device: installs it, starts the host,
# and checks the four things only a device can show - the child process, its
# listener, the foreground service, and a clean crash buffer.
#
# README carried this as prose. Prose is read once and then trusted; a script
# is run every time. The checks below are the ones that measured the difference
# between "the APK built" and "the gateway is serving", and each one that can
# fail without the others does.
#
# Usage:
#   bash scripts/verify-device.sh [--apk PATH] [--port 20130] [--serial SN]
#                                 [--no-install] [--keep]
#
# Requires exactly one device: a multi-device `adb` answers to the wrong one.
# `--serial` names it; `ANDROID_SERIAL` sets the same thing the way adb reads it.
# <<< help
set -euo pipefail

PKG="go.ninerouter.app"
ACTIVITY="$PKG/.AppHostActivity"
PORT="20130"
APK=""
SERIAL="${ANDROID_SERIAL:-}"
INSTALL=1
KEEP=0

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

usage() { echo "$1 needs a value" >&2; exit 2; }

while [ $# -gt 0 ]; do
  case "$1" in
    --apk)        [ $# -ge 2 ] || usage "$1"; APK="$2"; shift 2 ;;
    --port)       [ $# -ge 2 ] || usage "$1"; PORT="$2"; shift 2 ;;
    --serial)     [ $# -ge 2 ] || usage "$1"; SERIAL="$2"; shift 2 ;;
    --no-install) INSTALL=0; shift ;;
    --keep)       KEEP=1; shift ;;
    -h|--help)    awk '/^[[:space:]]*# >>> help$/{seen=1;next} /^[[:space:]]*# <<< help$/{seen=0} seen' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done

# >>> apk-select
# The default APK path is derived, not hardcoded: an assembleRelease run has to
# be pointed at by hand rather than silently testing a debug build.
if [ -z "$APK" ]; then
  # `find -print -quit` answers in directory order, which is unsorted: with a
  # debug and a release APK both present the stale debug one can be picked -
  # the exact wrong-artifact case this derivation exists to prevent, and a
  # run that proves nothing about the build under test. The release path is
  # named first, so a tree that has one installs the release; only a tree
  # with no release build falls back to any APK.
  APK="$(find "$ROOT/app/build/outputs/apk/release" -name '*.apk' -print -quit 2>/dev/null || true)"
  [ -n "$APK" ] || APK="$(find "$ROOT/app/build/outputs/apk" -name '*.apk' -print -quit 2>/dev/null || true)"
fi
# <<< apk-select
if [ ! -f "$APK" ]; then
  echo "no APK at $APK; run ./gradlew :app:assembleDebug (or pass --apk)" >&2
  exit 1
fi

ADB=(adb)

# The binary the checks below exercise is not always the APK passed in: the
# downgrade branch continues past the refusal, and --no-install skips the
# install entirely, so both test the package already on the device. Naming
# the tested path in the summary is the difference between "the newly built
# APK passed five checks" and "the installed one did" for the operator who
# reads only the summary.
TESTED_APK="$APK"
installed_apk() { # installed_apk -> the device's path for $PKG, or nothing
  "${ADB[@]}" shell pm path "$PKG" 2>/dev/null | tr -d '\r' | head -1
}

PASS=()
FAIL=()
check() { # check NAME  ->  runs the command group, appends to PASS/FAIL
  # A closure, not `sh -c '...'`: the checks call probe_health, $PORT and
  # $ADB, and quoting them into a separate shell string hides every one of
  # those from the subshell (functions are not exported). This way the group
  # runs in this shell, where the array and the function are visible.
  # `local rc=0; "$@" || rc=$?` rather than `if "$@"; then`: under `set -e`
  # a failing command in an `if` condition is exempt, but the assignment of
  # its status to a local on the same line makes the whole line the failing
  # one on some bash versions, and the run aborts before the summary prints.
  local name="$1"; shift
  local rc=0
  "$@" || rc=$?
  if [ "$rc" -eq 0 ]; then PASS+=("$name"); else FAIL+=("$name  [rc=$rc]"); fi
}

say() { printf '%s\n' "$*"; }

# >>> device-select
# The header requires exactly one device: a multi-device `adb` answers to the
# wrong one, and with two attached and no serial `adb` refuses the command with
# its own "more than one device/emulator" - text that names no serial and no
# way out, under set -e, before the first check runs. Enumerate here instead,
# so the script is the one that says it: one device is selected and used, more
# than one stops the run with the list and the two ways to name one, and
# nothing attached falls through to adb's own answer, which is the honest one
# for that case. A serial already named - by --serial or ANDROID_SERIAL -
# skips this entirely, exactly as before.
select_device() { # select_device -> sets SERIAL, or exits 2 listing the devices
  [ -n "$SERIAL" ] && return 0
  local list devices serial state rest first="" count=0
  # A device in any non-empty state holds the transport: adb refuses to choose
  # between an offline one and a ready one, so both count here.
  list="$(adb devices -l 2>/dev/null || true)"
  while read -r serial state rest; do
    [ -n "${serial:-}" ] || continue
    [ "$serial" = "List" ] && continue
    [ -n "${state:-}" ] || continue
    devices+="  $serial  $state"$'\n'
    [ -n "$first" ] || first="$serial"
    count=$((count + 1))
  done <<< "$list"
  case "$count" in
    0) return 0 ;;
    1) SERIAL="$first"; return 0 ;;
  esac
  say "$count devices attached; name the one to test:" >&2
  printf '%s' "$devices" >&2
  say "  pick one: --serial SN   (or ANDROID_SERIAL=SN)" >&2
  exit 2
}
# <<< device-select

select_device
[ -n "$SERIAL" ] && ADB+=( -s "$SERIAL" )

# 1. The listener. The gateway binds loopback on $PORT and answers /health.
#    DNS is broken in an adb shell (/etc/resolv.conf absent, lookups go to
#    [::1]:53), so the IP is spelled out - a hostname here fails for a reason
#    that has nothing to do with the gateway.
#    wget, not curl: an Android shell carries no curl (measured on a Redmi 4:
#    `which curl` answers nothing), while toybox ships wget. `-q -O-` writes
#    the body to stdout, which is both the status probe and the JSON check.
probe_health() {
  "${ADB[@]}" shell "wget -q -O- http://127.0.0.1:$PORT/health" 2>/dev/null
}

# >>> health-ready
# Readiness is the status field, not the whole body. The app's own probe
# accepts a 200 (GatewayProbe.answersBlocking), so the gateway is free to add
# a field to /health tomorrow and keep working - an exact body compare here
# is stricter than the app, and the day a field appears this script waits 25s
# and reports a gateway that never started while the device serves fine.
# Read out of this script by scripts/test-verify-device.sh, not copied there.
health_ready() { # health_ready BODY -> 0 when /health says status ok
  printf '%s' "$1" | grep -q '"status":"ok"'
}
# <<< health-ready

# The status line, not the body: `-S --spider` prints the response headers.
# grep -q, never grep -c: -c prints 0 when nothing matches and "0" is a
# non-empty string, so `[ -n "$(grep -c ...)" ]` answered ok on a gateway
# that refused the connection. The exit status is the only honest signal.
probe_health_200() {
  "${ADB[@]}" shell "wget -q -S --spider http://127.0.0.1:$PORT/health 2>&1 | grep -q 'HTTP/1.1 200'"
}

say "== device =="
"${ADB[@]}" get-state
"${ADB[@]}" shell getprop ro.product.device
"${ADB[@]}" shell getprop ro.build.version.release

if [ "$INSTALL" = 1 ]; then
  say "== install =="
  # -r keeps data; without it an upgrade wipes DATA_DIR and the operator's
  # dashboard password.
  # A refusal is not always benign. INSTALL_FAILED_VERSION_DOWNGRADE means the
  # device carries a newer versionCode than this APK - which happens exactly
  # when the local build is a PR pin (or any older tag) and the device has had
  # an exp build installed. Continuing past it tests the APK already on the
  # device, not the one just built, so every check below answers a question
  # about a binary nobody produced in this run. That is why only this one
  # refusal is tolerated; every other failure stops the run.
  INSTALL_OUT="$("${ADB[@]}" install -r "$APK" 2>&1)" || {
    if printf '%s' "$INSTALL_OUT" | grep -q "INSTALL_FAILED_VERSION_DOWNGRADE"; then
      say "note: device carries a newer versionCode; testing the installed APK instead"
      say "      (uninstall with \`adb uninstall $PKG\` first to test this one)"
      INSTALLED_NAME="$("${ADB[@]}" shell dumpsys package "$PKG" | sed -n 's/.*versionName=\([^ ]*\).*/\1/p' | tr -d '\r' | head -1)"
      [ -n "$INSTALLED_NAME" ] && say "      installed versionName: $INSTALLED_NAME"
      TESTED_APK="$(installed_apk || true)"
    else
      say "install failed:" >&2
      say "$INSTALL_OUT" >&2
      exit 1
    fi
  }
else
  # --no-install: the checks run against whatever the device already carries.
  TESTED_APK="$(installed_apk || true)"
fi
[ -n "$TESTED_APK" ] || TESTED_APK="$APK"

# The crash buffer holds tombstones and Java crashes since device boot, so
# `logcat -d -b crash` answers about history, not this run: one crash from an
# earlier install of this package - or a previous --no-install run - reddens
# the check below on a binary whose own run crashed nothing. Clearing here,
# after install and before the start, makes the window the check measures
# begin with this run.
"${ADB[@]}" logcat -b crash -c

# The gateway's own log, printed when the gateway did not come up.
#
# `2>/dev/null` used to sit on the cat: run-as needs a debuggable package, so
# on a release APK the refusal text was swallowed and this branch - the one
# that runs exactly when the gateway did not start - printed nothing. The
# refusal text is the diagnostic, so it is captured now, and when nothing can
# be read at all the reason is named instead.
# Read out of this script by scripts/test-gateway-log-diagnostic.sh.
# >>> log-diagnostic
gateway_log_diagnostic() { # gateway_log_diagnostic LOG_OUT ACTIVE_DIR -> stderr
  case "$1" in
    *[![:space:]]*) printf '%s\n' "$1" >&2; return ;;
  esac
  printf '%s\n' "gateway log unreadable: run-as needs a debuggable build, and the default path is files/data - DATA_DIR is operator-configurable (DataDirStore)" >&2
  if [ -n "$2" ]; then
    printf '%s\n' "active DATA_DIR from shared prefs: $2" >&2
  else
    printf '%s\n' "active DATA_DIR unknown: shared_prefs/data_dir_store.xml unreadable" >&2
  fi
}
# <<< log-diagnostic

# The active DATA_DIR as the app's own prefs name it. The shared prefs file is
# read through run-as (a release build refuses, and returns nothing), and the
# active entry's path is matched inside its own JSON object - the path of a
# non-active entry must never be reported as the live one.
active_data_dir() { # active_data_dir -> the prefs' active path, or nothing
  local xml
  xml="$("${ADB[@]}" shell run-as "$PKG" cat shared_prefs/data_dir_store.xml 2>/dev/null || true)"
  [ -n "$xml" ] || return 0
  printf '%s' "$xml" | tr '}' '\n' | grep '"active":true' \
    | grep -o '"path":"[^"]*"' | head -1 | sed 's/^"path":"//;s/"$//'
}

say "== start =="
"${ADB[@]}" shell am start -n "$ACTIVITY" >/dev/null
# The port is refused for about 3 s and answers from ~4 s (measured): the
# activity polls /health with a 20 s budget before navigating. A fixed sleep
# would either wait 4 s every run or fail on a cold boot.
say "waiting for the gateway to listen on $PORT..."
waited=0
until health_ready "$(probe_health 2>/dev/null || true)"; do
  sleep 1; waited=$((waited + 1))
  if [ "$waited" -ge 25 ]; then
    say "gateway did not answer /health on port $PORT within ${waited}s" >&2
    say "gateway log:" >&2
    # files/data, not files: the gateway resolves its log from DATA_DIR, which
    # is GatewayLaunch.logFile -> File(DataDirStore.fallbackDir(filesDir),
    # "gateway.log") (AGENTS §6). Reading files/gateway.log printed "No such
    # file or directory" and the 2>/dev/null ... || true swallowed it, so this
    # branch existed to show one diagnostic and showed nothing. The refusal
    # text is captured (2>&1) and the active DATA_DIR is resolved from the
    # shared prefs, so a release APK or a custom data dir still names why.
    LOG_OUT="$("${ADB[@]}" shell run-as "$PKG" cat files/data/gateway.log 2>&1 | tail -30 || true)"
    ACTIVE_DIR="$(active_data_dir || true)"
    gateway_log_diagnostic "$LOG_OUT" "$ACTIVE_DIR"
    exit 1
  fi
done
say "listening after ${waited}s"

# >>> foreground-service
# A ServiceRecord in `dumpsys activity services` proves the ActivityManager
# holds one, not that the service ever went foreground: a service registered
# and never started passes the old non-empty dump, which is the one assertion
# that distinguishes a running gateway from a killed one. startForeground must
# post the ongoing notification - the system removes it when the service stops
# and stops the service when the notification is cancelled - so a record in
# the notification dump naming this package is the artifact a foreground
# service cannot be without. The services dump stays as the second assertion:
# it still catches a service record whose notification belongs to something
# else.
# shortcut: any notification naming the package counts. The app posts exactly
# one (GatewayNotification.kt, the gateway's foreground notification - there is
# no other .notify site), and the ongoing flag's dump format moves between
# Android releases, so this is the shape that measures the same thing on every
# device. Read out of this script by scripts/test-verify-device.sh, not
# copied there.
fgs_running() { # fgs_running SERVICES_NOTIF -> 0 when both name a foreground service
  [ -n "$1" ] && printf '%s' "$2" | grep -q "$PKG"
}
# <<< foreground-service

say "== checks ="
check "health: 200"            probe_health_200
check "health: json status ok" health_ready "$(probe_health)"
check "gateway process"        [ -n "$("${ADB[@]}" shell "ps -A -o PID,PPID,NAME | grep -i 9router | grep -v grep")" ]
check "foreground service"     fgs_running \
  "$("${ADB[@]}" shell dumpsys activity services "$PKG")" \
  "$("${ADB[@]}" shell dumpsys notification --noredact)"
check "no crash this run"      [ -z "$("${ADB[@]}" logcat -d -b crash | grep "$PKG")" ]

if [ "$KEEP" = 0 ]; then
  say "== stop =="
  # force-stop is SIGKILL, which cuts a SQLite write mid-transaction - the app's
  # own stop path does not, because it asks the gateway to drain first
  # (AGENTS §4.4). This script cannot take that path: GatewayService is
  # exported="false", so no shell `am` intent reaches it, and the graceful stop
  # needs the in-app button or the notification action.
  # The consequence is bounded and stated rather than hidden: this run's checks
  # have already been recorded, and a stop that loses a drain is a start fresh
  # away, not a corrupt gateway. Use --keep to leave the gateway running and stop
  # it from the app when the drain matters.
  "${ADB[@]}" shell am force-stop "$PKG" >/dev/null 2>&1 || true
fi

say "== summary =="
for p in "${PASS[@]:-}"; do [ -n "$p" ] && say "  ok   $p"; done
for f in "${FAIL[@]:-}"; do [ -n "$f" ] && say "  FAIL $f"; done
say "  apk: $TESTED_APK"
say "  port: $PORT"

# A red check is a red script: CI has no device, but a person running this does
# and must not read a FAIL line as a pass.
[ "${#FAIL[@]}" -eq 0 ]