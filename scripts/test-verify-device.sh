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
# PKG is read by the predicate the `eval` below defines: shellcheck cannot
# trace a variable through eval, so it reads as unused. The value is the
# package the notification dump must name — the assertion the predicate makes.
# shellcheck disable=SC2034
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
# A named serial reaches the stub as `-s SN <cmd>`; strip it first so every
# case below matches the command the script actually asked for.
NAMED=0
if [ "${1:-}" = "-s" ]; then NAMED=1; shift 2; fi
case "$*" in
  "devices"*) printf '%s\n' "${STUB_DEVICES:-}"; exit 0 ;;
esac
# More than one device attached and no serial named: adb refuses the command
# with its own text. This is the refusal the one-device guard exists to answer
# before adb is asked anything else.
COUNT="$(printf '%s\n' "${STUB_DEVICES:-}" | grep -c ' device ' || true)"
if [ "$NAMED" = 0 ] && [ "$COUNT" -gt 1 ]; then
  echo "adb: more than one device/emulator" >&2
  exit 1
fi
# Nothing attached: adb's own answer stands, so a guard that fired here would
# redden every machine with no device plugged in.
if [ "$COUNT" -eq 0 ]; then
  echo "adb: no devices/emulators found" >&2
  exit 1
fi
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

stub_run() { # stub_run DIR APK FGS [DEVICES] -> the script's output plus its exit status
  local rc=0
  STUB_FGS="$3" STUB_DEVICES="${4:-}" PATH="$1:$PATH" bash "$VERIFY" --apk "$2" 2>&1 || rc=$?
  echo "rc=$rc"
  return "$rc"
}

# A serial named on the command line, and ANDROID_SERIAL, both reach the stub
# as `-s SN <cmd>` - the two ways the header names stay working, and the stub's
# own multi-device refusal is skipped for them.
serial_run() { # serial_run DIR APK DEVICES [ENV] -> a run that names a serial
  local env="${4:-}" rc=0
  if [ -n "$env" ]; then
    STUB_FGS=1 STUB_DEVICES="$3" PATH="$1:$PATH" ANDROID_SERIAL="$env" \
      bash "$VERIFY" --apk "$2" 2>&1 || rc=$?
  else
    STUB_FGS=1 STUB_DEVICES="$3" PATH="$1:$PATH" \
      bash "$VERIFY" --apk "$2" --serial R3CN30ABCDE 2>&1 || rc=$?
  fi
  echo "rc=$rc"
  return "$rc"
}

WORK="$(mktemp -d "${TMPDIR:-/tmp}/fgs-e2e.XXXXXX")"
printf 'not an apk\n' > "$WORK/dummy.apk"
STUB_DIR="$(stub_adb)"

# A one-device desk, the shape `adb devices -l` answers with: the serial, the
# state, then the -l detail. The guard must select this one and carry on.
DEVICES_ONE='List of devices attached
emulator-5556          device product:sdk_gphone64_arm64 model:Pixel device:emu64a transport_id:1'

UP_OUT="$(stub_run "$STUB_DIR" "$WORK/dummy.apk" 1 "$DEVICES_ONE")" || true
case "$UP_OUT" in
  *"ok   foreground service"*rc=0)
    echo "stub device with the ongoing notification: foreground service ok" ;;
  *)
    echo "stub run with the notification held an unexpected result:" >&2
    printf '%s\n' "$UP_OUT" >&2
    fgs_fail=1 ;;
esac

DOWN_OUT="$(stub_run "$STUB_DIR" "$WORK/dummy.apk" 0 "$DEVICES_ONE")" || true
case "$DOWN_OUT" in
  *"FAIL foreground service"*rc=1)
    echo "stub device with the notification dropped: foreground service FAILS, and the old services-dump-only check passed this same run" ;;
  *)
    echo "stub run without the notification held an unexpected result:" >&2
    printf '%s\n' "$DOWN_OUT" >&2
    fgs_fail=1 ;;
esac

rm -rf "$WORK"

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

# --- the one-device rule the header claims ------------------------------------
# The header says "Requires exactly one device: a multi-device `adb` answers to
# the wrong one", and nothing enforced it. With two devices attached and no
# serial, `adb` answered its own "more than one device/emulator" and the
# operator got no serial list and no pointer to the two ways to name one. The
# run must stop at the guard with that message; one device attached, or a
# serial named either way, must get past it. The stub adb answers the way a
# two-device desk does - including the refusal - so a green section is the
# whole script's behaviour, not a copy of the guard's logic.
one_fail=0

TWO_DEVICES='List of devices attached
emulator-5556          device product:sdk_gphone64_arm64 model:Pixel device:emu64a transport_id:1
R3CN30ABCDE            device product:rolex model:Redmi_4 device:santoni transport_id:2'

# Nothing attached: adb's own "no devices" answer is still the honest one, and
# a guard that failed here would redden every machine with no device plugged in
# - CI runs this file, not the device script, but the workstation does not
# either.
NO_DEVICES='List of devices attached
'

# The foreground-service section above cleaned up its fixture, and the runs
# below need an APK path that exists all the way through the summary.
DUMMY="$(mktemp "${TMPDIR:-/tmp}/dummy.XXXXXX.apk")"
# Its own stub: the crash section's stub replaced the adb this script put on
# PATH and removed it, so the one-device runs below put a fresh one back.
ONE_STUB="$(stub_adb)"

expect_out() { # expect_out OUT NAME -> the run must stop before install
  case "$1" in
    *"== install ="*)
      echo "$2: the run reached install past the guard:" >&2
      printf '%s\n' "$1" >&2
      one_fail=1 ;;
  esac
  case "$1" in
    *emulator-5556*)
      case "$1" in
        *R3CN30ABCDE*) echo "$2: the guard names both serials" ;;
        *) echo "$2: the guard named only the first device" >&2; one_fail=1 ;;
      esac ;;
    *) echo "$2: the guard named no serials" >&2
       printf '%s\n' "$1" >&2
       one_fail=1 ;;
  esac
  case "$1" in
    *--serial*ANDROID_SERIAL*|*ANDROID_SERIAL*--serial*)
      echo "$2: the guard names both ways to pick a device" ;;
    *) echo "$2: the guard did not name --serial and ANDROID_SERIAL" >&2
       printf '%s\n' "$1" >&2
       one_fail=1 ;;
  esac
}

TWO_RC=0
TWO_OUT="$(stub_run "$ONE_STUB" "$DUMMY" 1 "$TWO_DEVICES")" || TWO_RC=$?
expect_out "$TWO_OUT" "two devices, no serial"
if [ "$TWO_RC" -eq 0 ]; then
  echo "two devices, no serial: the run exited 0 without testing a device" >&2
  one_fail=1
else
  echo "two devices, no serial: exit $TWO_RC at the guard, not adb's refusal"
fi

# A serial named either way reaches the stub as `-s SN <cmd>`, which is the
# only difference a named serial makes at the guard - it skips the count.
FLAG_OUT="$(serial_run "$ONE_STUB" "$DUMMY" "$TWO_DEVICES" "")"
case "$FLAG_OUT" in
  *"== install ="*rc=0)
    echo "--serial: a two-device desk with a named serial still runs" ;;
  *) echo "--serial on a two-device desk held an unexpected result:" >&2
     printf '%s\n' "$FLAG_OUT" >&2
     one_fail=1 ;;
esac

ENV_OUT="$(serial_run "$ONE_STUB" "$DUMMY" "$TWO_DEVICES" "R3CN30ABCDE")"
case "$ENV_OUT" in
  *"== install ="*rc=0)
    echo "ANDROID_SERIAL: a two-device desk with a named serial still runs" ;;
  *) echo "ANDROID_SERIAL on a two-device desk held an unexpected result:" >&2
     printf '%s\n' "$ENV_OUT" >&2
     one_fail=1 ;;
esac

ONE_OUT="$(stub_run "$ONE_STUB" "$DUMMY" 1 "$DEVICES_ONE")" || true
case "$ONE_OUT" in
  *"== install ="*rc=0)
    echo "one device: the guard selects it and the run continues" ;;
  *) echo "one device held an unexpected result:" >&2
     printf '%s\n' "$ONE_OUT" >&2
     one_fail=1 ;;
esac

ZERO_OUT="$(stub_run "$ONE_STUB" "$DUMMY" 1 "$NO_DEVICES")" || true
case "$ZERO_OUT" in
  *"no devices"*|*"adb: "*)
    echo "no device: adb's own answer stands, the run stops outside the guard" ;;
  *) echo "no device held an unexpected result:" >&2
     printf '%s\n' "$ZERO_OUT" >&2
     one_fail=1 ;;
esac

if ! bash -n "$VERIFY"; then
  echo "$VERIFY does not parse" >&2
  one_fail=1
fi

rm -rf "$ONE_STUB" "$DUMMY"

if [ "$one_fail" != 0 ]; then
  echo "one-device rule regression" >&2
  exit 1
fi
echo "the one-device rule the header claims is enforced"

# --- the summary names the APK the checks actually ran -----------------------
# The downgrade branch continues past INSTALL_FAILED_VERSION_DOWNGRADE and
# tests the package already on the device, and --no-install skips the install
# entirely - but the summary printed `apk: $APK`, the path of the APK that was
# refused (or never installed). An operator reading only the summary believes
# the newly built binary passed every check. The stub's install emits the
# refusal and its pm path answers a device path: the summary must name that
# path, not the --apk argument.
tested_fail=0
stub_adb_tested() { # stub_adb_tested -> a fake adb refusing the downgrade install
  cat > "$STUB_DIR/adb" <<'STUB'
#!/usr/bin/env bash
case "$*" in
  "get-state") echo device ;;
  "shell getprop ro.product.device") echo rolex ;;
  "shell getprop ro.build.version.release") echo 10 ;;
  "install -r "*)
    printf 'Failure [INSTALL_FAILED_VERSION_DOWNGRADE]\n' >&2; exit 1 ;;
  "shell pm path "*) printf 'package:/data/app/~~dQ9r3g==/go.ninerouter.app-xY7==/base.apk\r\n' ;;
  "shell dumpsys package "*) printf '    versionName=2.0.0\r\n' ;;
  "shell am start"*) exit 0 ;;
  *"wget -q -O-"*) echo '{"status":"ok"}' ;;
  *wget*) exit 0 ;;
  *"ps -A"*) echo "u0_a123  1234  987 9router-go" ;;
  *"dumpsys activity services"*) echo "ServiceRecord{... go.ninerouter.app}" ;;
  *"dumpsys notification"*) printf 'NotificationRecord(...)\n    pkg=go.ninerouter.app\n' ;;
  *logcat*) exit 0 ;;
  "shell am force-stop"*) exit 0 ;;
  *) exit 0 ;;
esac
STUB
  chmod +x "$STUB_DIR/adb"
}

expect_tested() { # expect_tested LABEL OUT APK -> the summary names the device path
  local out="$1" apk="$2"
  case "$out" in
    *"apk: package:/data/app/~~dQ9r3g==/go.ninerouter.app-xY7==/base.apk"*rc=0)
      echo "the summary names the device path the checks ran against" ;;
    *)
      echo "run held an unexpected result:" >&2
      printf '%s\n' "$out" >&2
      tested_fail=1
      return ;;
  esac
  case "$out" in
    *"apk: $apk"*)
      echo "the summary still names the APK that was not installed" >&2
      tested_fail=1 ;;
  esac
}

TESTED_APK_FILE="$(mktemp "${TMPDIR:-/tmp}/tested-apk.XXXXXX")"
printf 'newer build bytes\n' > "$TESTED_APK_FILE"
STUB_DIR="$(mktemp -d "${TMPDIR:-/tmp}/stub-tested.XXXXXX")"
stub_adb_tested

DOWNGRADE_OUT="$(PATH="$STUB_DIR:$PATH" bash "$VERIFY" --apk "$TESTED_APK_FILE" 2>&1; echo "rc=$?")"
expect_tested "$DOWNGRADE_OUT" "$TESTED_APK_FILE"

SKIP_OUT="$(PATH="$STUB_DIR:$PATH" bash "$VERIFY" --apk "$TESTED_APK_FILE" --no-install 2>&1; echo "rc=$?")"
expect_tested "$SKIP_OUT" "$TESTED_APK_FILE"

rm -rf "$STUB_DIR" "$TESTED_APK_FILE"

if [ "$tested_fail" != 0 ]; then
  echo "tested-apk summary regression" >&2
  exit 1
fi
echo "the summary names the installed APK when the build was refused or skipped"

# --- the help output is the whole header, not a line range -------------------
# -h answered with `sed -n '2,16p' "$0"`: a hardcoded range over the script's
# own header comment. The block is exactly the length the range assumes today,
# so an edit that adds a usage line - a new option, one more explanation -
# silently truncates the help or prints a line of the wrong comment, and
# nothing tests the output. The block is marked with sentinels and printed
# between them, the same pattern the predicates above are read with.
#
# The fixture is the edit the range cannot survive: a copy of the script with
# one usage line added, whose --help must still answer with the whole header.
help_fail=0

FIXDIR="$(mktemp -d "${TMPDIR:-/tmp}/help-copy.XXXXXX")"
mkdir -p "$FIXDIR/scripts"
# The insert lands inside the usage block, under the option list: the edit a
# new option makes.
sed '/^#   bash scripts\/verify-device\.sh/a #                                 [--wait] wait for readiness' \
    "$VERIFY" > "$FIXDIR/scripts/verify-device.sh"

# What --help answered on the edited copy.
GOT="$(bash "$FIXDIR/scripts/verify-device.sh" --help)"
# The copy's whole header: every comment line after the shebang, the sentinels
# excluded the way --help's extraction excludes them, prefixes stripped.
WANT="$(awk '/^#!/{next}
             /^[[:space:]]*# >>> help$/{next}
             /^[[:space:]]*# <<< help$/{next}
             /^#/{print}
             /^[^#]/{exit}' "$FIXDIR/scripts/verify-device.sh" | sed 's/^# \{0,1\}//')"

if [ "$GOT" != "$WANT" ]; then
  echo "one added usage line changed --help; it printed:" >&2
  printf '%s\n' "$GOT" >&2
  echo "while the header reads:" >&2
  printf '%s\n' "$WANT" >&2
  help_fail=1
else
  echo "help prints the whole header on a copy with an added usage line"
fi

# The block itself is marked, and the shipped script answers with exactly it.
HELP_BLOCK="$(awk '/^[[:space:]]*# >>> help$/{seen=1;next}
                    /^[[:space:]]*# <<< help$/{seen=0}
                    seen' "$VERIFY")"
if [ -z "$HELP_BLOCK" ]; then
  echo "no # >>> help block in $VERIFY" >&2
  exit 1
fi
if [ "$(bash "$VERIFY" --help)" != "$(printf '%s\n' "$HELP_BLOCK" | sed 's/^# \{0,1\}//')" ]; then
  echo "--help does not print the block between the sentinels" >&2
  help_fail=1
else
  echo "--help prints the block between the sentinels"
fi

rm -rf "$FIXDIR"

if [ "$help_fail" != 0 ]; then
  echo "help output regression" >&2
  exit 1
fi
echo "the help output is the whole header, not a line range"

# --- an option missing its value names the option -----------------------------
# `APK="$2"; shift 2` under `set -u` answers `$2: unbound variable` and exit 1
# when the option is the last argument - shell noise that names no option. The
# unknown-option arm above already answers exit 2 with the flag named, and the
# three value options must answer the same way instead of dying in the shell.
opt_fail=0
usage_out() { # usage_out ARGS... -> the script's stderr plus a trailing rc=N
  local out rc=0
  out="$(bash "$VERIFY" "$@" 2>&1 >/dev/null)" || rc=$?
  printf '%s\nrc=%s' "$out" "$rc"
}
expect_usage() { # expect_usage OPTION [PREFIX-ARGS...] -> exit 2 naming OPTION
  local option="$1"; shift
  local out
  out="$(usage_out "$@" "$option")"
  case "$out" in
    *"$option needs a value"*rc=2)
      echo "$option with no value: exit 2 naming the option" ;;
    *)
      printf '  %s with no value answered: %s\n' "$option" "$(printf '%s' "$out" | tr '\n' '|')" >&2
      opt_fail=1 ;;
  esac
}
# Each option as the final argument.
expect_usage --apk
expect_usage --port
expect_usage --serial
# The same hole one pair later: the first shift 2 consumed its value, the next
# option is last.
expect_usage --port --apk /nonexistent/x.apk
expect_usage --serial --port 20130
# A complete invocation still parses: the loop consumes every pair and the run
# reaches the missing-APK guard (exit 1), not a usage error.
out="$(usage_out --apk /nonexistent/x.apk --port 20130 --serial sn --no-install --keep)"
case "$out" in
  *"no APK at"*rc=1)
    echo "a complete invocation parses and answers the missing-APK guard" ;;
  *)
    printf '  a complete invocation answered: %s\n' "$(printf '%s' "$out" | tr '\n' '|')" >&2
    opt_fail=1 ;;
esac

if [ "$opt_fail" != 0 ]; then
  echo "option parsing regression" >&2
  exit 1
fi
echo "an option with no value is answered with exit 2 and the option named"
