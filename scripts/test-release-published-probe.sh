#!/usr/bin/env bash
# Fixture test for the release workflow's already-published probe, run through
# the resolve step that owns it.
#
# The defect: the probe built STATUS with `curl -sS ... || echo 000` and read
# anything that was not exactly 200 as "unpublished", so PUBLISH stayed true.
# 000 is what the fallback writes when the probe was never answered - DNS, a
# reset connection, a TLS failure - and it says nothing about the release. The
# run then published, `gh release create` answered HTTP 422 already_exists, and
# the daily release reddened after the whole build and sign had already run.
# Only a real 404 means the tag is absent; a 403 or a 5xx is an answer about
# this probe, not about the tag, and must not be read as either.
#
# This runs the resolve step release.yml actually ships - extracted from the
# workflow with the runner's own ${{ }} substitutions applied - against a stub
# curl, so the workflow cannot be edited back into the defect without this step
# going red. A copy of the block kept here would pass after the block was broken
# again, which is the same reasoning test-release-tag-sort.sh carries for the
# tag selector.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# GATE_ROOT points the gate at another copy of the tree: a scratch copy is how a
# planted defect is proven red without editing this repo's files.
ROOT="${GATE_ROOT:-$ROOT}"
WORKFLOW="$ROOT/.github/workflows/release.yml"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/probe-fixture.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

# --- the resolve step, as the runner would run it -----------------------------
python3 - "$WORKFLOW" "$WORK/resolve.sh" <<'PY' || exit 1
import re, sys

path, out = sys.argv[1], sys.argv[2]
lines = open(path).read().split("\n")

step = None
for i, l in enumerate(lines):
    if re.match(r"^\s*- id: resolve\s*$", l):
        step = i
        break
if step is None:
    print("no `- id: resolve` step in %s" % path)
    sys.exit(1)

run = None
for i in range(step, len(lines)):
    m = re.match(r"^(\s*)run:\s*\|\s*$", lines[i])
    if m:
        run = (i, len(m.group(1)))
        break
if run is None:
    print("the resolve step has no `run: |` block")
    sys.exit(1)

i, indent = run
body = []
for l in lines[i + 1:]:
    if l.strip() == "" or l.startswith(" " * indent):
        body.append(l[indent:])
    else:
        break
text = "\n".join(body)

# The substitutions the runner applies to a scheduled run: an expression becomes
# its value, and the dispatch payload expressions sit in a branch the schedule
# never takes.
text = text.replace("${{ inputs.channel || '' }}", "")
text = text.replace("${{ inputs.channel }}", "")
text = text.replace("${{ github.event_name }}", "schedule")
text = text.replace("${{ github.repository }}", "9router-go/android")
text = re.sub(r"\$\{\{ github\.event\.client_payload\.[A-Za-z]+ \}\}", "", text)
leftover = re.findall(r"\$\{\{[^}]*\}\}", text)
if leftover:
    print("unsubstituted expression left in the resolve step: %s" % leftover[0])
    sys.exit(1)
open(out, "w").write(text + "\n")
PY

# The step's own shell is what the runner parses, so it gets the same bash -n
# the workflow gate gives every run block.
bash -n "$WORK/resolve.sh"

# --- the stub curl ------------------------------------------------------------
# Two calls, and only two: the releases list the tag selector reads, and the
# already-published probe whose status STUB_STATUS names. Every probe call is
# logged, which is how the retry budget is measured rather than assumed.
cat > "$WORK/curl" <<'STUB'
#!/usr/bin/env bash
case "$*" in
  *"/releases?per_page=100"*) printf '%s' "${FIXTURE:?}" ;;
  *"/releases/tags/"*)
    printf '%s\n' "probe $*" >> "${PROBE_LOG:?}"
    printf '%s' "${STUB_STATUS:-000}" ;;
  *) echo "stub curl: unexpected arguments: $*" >&2; exit 99 ;;
esac
STUB
chmod +x "$WORK/curl"

# The shape the API answers with: a release is its tag plus its asset names, and
# only one named 9router-go-android-arm64 makes it a candidate. One stable tag
# keeps the matrix a single entry, so the assertion reads one publish flag.
# The quotes in the fixture are literal JSON content, not shell syntax, and the
# stub reads the variable only through a quoted expansion — SC2089/SC2090 warn
# about re-evaluation that cannot happen here.
# shellcheck disable=SC2089
FIXTURE='[{"tag_name":"v2.0.0","assets":[{"name":"9router-go-android-arm64"}]}]'
# shellcheck disable=SC2090
export FIXTURE

PROBE_LOG="$WORK/probe.log"
export PROBE_LOG

run_step() { # run_step STATUS -> the step's stdout+stderr followed by rc=N
  local status="$1" rc=0
  : > "$PROBE_LOG"
  : > "$WORK/github_output"
  STUB_STATUS="$status" PATH="$WORK:$PATH" \
    GITHUB_OUTPUT="$WORK/github_output" \
    bash "$WORK/resolve.sh" > "$WORK/out" 2>&1 || rc=$?
  cat "$WORK/out"
  echo "rc=$rc"
}

fail=0
expect_fail() { # expect_fail STATUS NEEDLE -> the step must exit non-zero naming NEEDLE
  local out; out="$(run_step "$1")"
  case "$out" in
    *"$2"*rc=[1-9]*)
      echo "probe answers $1: the step fails naming $2" ;;
    *)
      echo "probe answers $1: the step did not fail naming $2:" >&2
      printf '%s\n' "$out" >&2
      fail=1 ;;
  esac
  if [ -s "$WORK/github_output" ]; then
    echo "probe answers $1: the failed step still wrote a matrix" >&2
    cat "$WORK/github_output" >&2
    fail=1
  fi
}

expect_publish() { # expect_publish STATUS WANT -> the step emits publish=WANT
  local out; out="$(run_step "$1")"
  case "$out" in
    *rc=0*)
      case "$(cat "$WORK/github_output")" in
        *"\"publish\":$2"*)
          echo "probe answers $1: the step emits publish=$2" ;;
        *)
          echo "probe answers $1: the matrix did not carry publish=$2:" >&2
          cat "$WORK/github_output" >&2
          fail=1 ;;
      esac ;;
    *)
      echo "probe answers $1: the step did not succeed:" >&2
      printf '%s\n' "$out" >&2
      fail=1 ;;
  esac
}

# A 404 is the one answer that means the tag is unpublished, and it still
# publishes - the probe's own purpose.
expect_publish 404 true
# A 200 is a published tag: publish=false, so the later job re-uploads instead
# of answering HTTP 422 already_exists.
expect_publish 200 false

# A transport failure answers 000 and says nothing about the release. It is
# retried, and the resolve step then fails naming the probe instead of emitting
# a matrix that publishes over a release that exists.
expect_fail 000 "was not answered"

# A status that is neither 200 nor 404 is an answer about the probe, not about
# the tag: a 403 from a throttled or unauthenticated call must not be read as
# "unpublished" either.
expect_fail 403 "was not answered"

# The retry budget, measured: the 000 path asks three times and then gives up,
# and an answered probe asks once - a run that retries forever would hold the
# resolve job instead of reddening it.
run_step 000 >/dev/null 2>&1 || true
attempts="$(grep -c probe "$PROBE_LOG" || true)"
if [ "$attempts" = 3 ]; then
  echo "an unanswered probe is attempted 3 times before the step fails"
else
  echo "an unanswered probe was attempted $attempts times, expected 3" >&2
  fail=1
fi
run_step 404 >/dev/null 2>&1 || true
attempts="$(grep -c probe "$PROBE_LOG" || true)"
if [ "$attempts" = 1 ]; then
  echo "an answered probe is attempted once"
else
  echo "an answered probe was attempted $attempts times, expected 1" >&2
  fail=1
fi

if [ "$fail" != 0 ]; then
  echo "already-published probe regression" >&2
  exit 1
fi
echo "the already-published probe fails the resolve when it cannot answer"