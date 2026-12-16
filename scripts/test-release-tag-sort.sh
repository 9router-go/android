#!/usr/bin/env bash
# Fixture test for the release workflow's newest-tag selector, a syntax gate
# for every shell block the workflow runs, a least-privilege gate for the
# token each workflow job's steps hold, and a one-invocation gate for the
# Gradle tasks ci.yml's build job runs.
#
# The resolve step ranks gateway tags with a jq selector, and a key that
# compares the patch alone picks v1.9.30 over v1.10.0 (0 < 30) and v1.99.99
# over v2.0.0 - the daily run then publishes an older tag as the channel's
# newest. This runs the selector release.yml actually ships (the program
# between the >>> and <<< markers), so the workflow cannot be edited into a
# regression without this step going red.
#
# The second half is the gate the selector test cannot be: bash -n over every
# `run:` step in the workflow, block or single-line, with GitHub's ${{ }}
# substitutions applied the way the runner applies them. An apostrophe in a
# jq `#` comment inside the single-quoted program closed that quote for the
# shell and the scheduled run died on `syntax error near unexpected token`
# before it resolved anything - a release job that had never once run, because
# nothing but a cron triggers it and no PR test reads the workflow's shell.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# GATE_ROOT points the gate at another copy of the tree: a scratch copy is
# how a planted defect is proven red without editing this repo's files.
ROOT="${GATE_ROOT:-$ROOT}"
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

# --- shell syntax gate -------------------------------------------------------
#
# Every `run:` step in every workflow, block or single-line, after the runner's
# own substitutions: an expression becomes its value for a scheduled run,
# which is what the broken block was parsed under. release.yml is not the
# whole surface - ci.yml is the workflow every pull request runs through, and
# a syntax error in one of its run blocks costs a red build before any check
# runs. The scripts the workflows call are parsed by nothing else, so they get
# the same bash -n: a script nobody parses is where the same apostrophe hides.
#
# The substitution has to be done in Python rather than sed because a block's
# expressions are not all the same shape - `${{ inputs.channel || '' }}` carries
# its own quotes, and a generic strip would leave the `if [ -n "" ]` shape
# that a real run sees.
syntax_bad=0
python3 - "$ROOT" <<'PY' || syntax_bad=1
import glob, os, re, subprocess, sys, tempfile
root = sys.argv[1]

def run_blocks(path):
    """Every run: step's shell in the file, as (line, shell)."""
    lines = open(path).read().split("\n")
    cur = None
    blocks = []
    for i, l in enumerate(lines):
        # A block's body is consumed before anything else looks at the line, so a
        # `run:` written inside a block's shell stays shell and is never read as
        # the next step's key.
        if cur is not None and (l.strip() == "" or l.startswith(cur[1] + " ")):
            cur.append((i, l))
            continue
        if cur is not None:
            if len(cur) > 2:
                blocks.append((cur[0] + 1, "\n".join(t[1] for t in cur[2:])))
            cur = None
        m = re.match(r"^(\s*)run:(.*)$", l)
        if m is None:
            continue
        value = m.group(2).strip()
        if value.startswith("|"):
            cur = [i, m.group(1)]
        # A single-line `run:` is a step's whole shell, so it gets the same
        # bash -n the block path gives - a one-line step is just as able to carry
        # the apostrophe that closes a jq program. A folded scalar (`run: >`) is
        # skipped: the indicator alone is not shell, and parsing it would redden
        # a workflow that is legal.
        elif value and not value.startswith(">"):
            if len(value) > 1 and value[0] == value[-1] and value[0] in "'\"":
                value = value[1:-1]
            blocks.append((i + 1, value))
    if cur is not None and len(cur) > 2:
        blocks.append((cur[0] + 1, "\n".join(t[1] for t in cur[2:])))
    return blocks

def parse_bad(text):
    """bash -n the shell, the same parser the runner uses. Returns (bad, stderr)."""
    with tempfile.NamedTemporaryFile("w", suffix=".sh", delete=False) as fh:
        fh.write(text + "\n")
        name = fh.name
    try:
        r = subprocess.run(["bash", "-n", name], capture_output=True, text=True)
        return r.returncode != 0, r.stderr.strip()
    finally:
        os.unlink(name)

failed = 0
workflows = sorted(glob.glob(os.path.join(root, ".github", "workflows", "*.yml")))
if not workflows:
    print("no workflow files under %s/.github/workflows" % root)
    sys.exit(1)
for path in workflows:
    rel = os.path.relpath(path, root)
    for line, body in run_blocks(path):
        text = re.sub(r"\$\{\{\s*inputs\.channel \|\| ''\s*\}\}", "", body)
        text = re.sub(r"\$\{\{[^}]*\}\}", "schedule", text)
        bad, err = parse_bad(text)
        if bad:
            print("%s run step at line %d does not parse:\n%s" % (rel, line, err))
            failed = 1
    # No apostrophe heuristic on top of this: an apostrophe in a shell comment,
    # or a balanced `printf '%s'`, is legal and would flag green blocks. bash -n
    # is the precise check - it is the same parser the runner uses.

# The scripts CI and operators execute, parsed by nothing until now.
scripts = sorted(glob.glob(os.path.join(root, "scripts", "*.sh")))
if not scripts:
    print("no scripts under %s/scripts" % root)
    sys.exit(1)
for path in scripts:
    rel = os.path.relpath(path, root)
    bad, err = parse_bad(open(path).read())
    if bad:
        print("%s does not parse:\n%s" % (rel, err))
        failed = 1
sys.exit(failed)
PY
if [ "$syntax_bad" != 0 ]; then
  echo "a workflow or a script has a shell block that does not parse" >&2
  exit 1
fi
# --- authentication gate -----------------------------------------------------
#
# The already-published probe answers the API with the token the step has, or
# GitHub answers 401 for every tag: the probe then reports "not published" on a
# tag that is, the publish job runs `gh release create` over it, and the
# documented recovery path (`gh release upload --clobber`) can never be reached.
# GitHub redacts a secret to `***` in its UI logs, so a literal `***` in an
# Authorization header is that mistake rather than a credential.
if grep -nF 'Bearer ***' "$WORKFLOW"; then
  echo "release.yml probes the API with a redacted bearer literal, which answers 401" >&2
  exit 1
fi
echo "release workflow probe carries a real token"

# The third half is the gate neither of the first two can be: `permissions:`
# is the only thing that bounds the token a job's steps hold, and a workflow
# that declares nothing inherits the repository default - which on a shared
# organisation default is `contents: write` for every job that checks code
# out, including one that only compiles. ci.yml had no block at all, so its
# build job held the token that creates a release while it compiled and
# uploaded an APK. release.yml scopes its write to the publish job that makes
# the release, and this is what keeps an edit from moving it back.
permissions_bad=0
python3 - "$ROOT" <<'PY' || permissions_bad=1
import glob, os, re, sys

root = sys.argv[1]

# The one job that legitimately holds a write: it creates the release, edits
# the prerelease flag and deletes stale assets. Every other job compiles,
# resolves a tag or downloads an artifact and needs nothing.
WRITERS = {("release.yml", "publish")}

WRITE = ("write", "write-all")


def blocks(text):
    """(prologue, {job: body lines}) for one workflow file.

    The prologue is everything above `jobs:`, which is where a workflow-level
    key such as `permissions:` lives - it is not part of any job.
    """
    pre, jobs, cur, in_jobs = [], {}, None, False
    for line in text.split("\n"):
        if re.match(r"^jobs:\s*$", line):
            in_jobs = True
            continue
        # The next top-level key ends the jobs section.
        if in_jobs and line and not line.startswith(" "):
            in_jobs = False
        if in_jobs:
            m = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", line)
            if m:
                cur = m.group(1)
                jobs[cur] = []
                continue
            if cur is not None:
                jobs[cur].append(line)
        else:
            pre.append(line)
    return pre, jobs


def scope(lines, indent):
    """The permissions block at `indent`, or None when the file has none.

    Returns the scope as GitHub models it: one access per scope name, so an
    inline `permissions: read-all` becomes every scope at read and a block
    becomes exactly the names it lists.
    """
    pat = re.compile(r"^" + re.escape(indent) + r"permissions:\s*(.*)$")
    body_indent = indent + "  "
    for i, line in enumerate(lines):
        m = pat.match(line)
        if m is None:
            continue
        inline = m.group(1).strip()
        if inline and inline != "{}":
            return {"*": "write" if inline == "write-all" else "read"}
        out = {}
        j = i + 1
        while j < len(lines) and lines[j].startswith(body_indent):
            k = re.match(r"^" + body_indent + r"([A-Za-z0-9_-]+): (\S+)", lines[j])
            if k is None:
                break
            out[k.group(1)] = k.group(2)
            j += 1
        return out
    return None


bad = 0
for path in sorted(glob.glob(os.path.join(root, ".github", "workflows", "*.yml"))):
    rel = os.path.basename(path)
    pre, jobs = blocks(open(path).read())
    wf = scope(pre, "")
    for name, body in sorted(jobs.items()):
        own = scope(body, "    ")
        if wf is None and own is None:
            print("%s job '%s' declares no permissions block; it inherits the "
                  "repository default, which is contents: write on a shared "
                  "organisation default" % (rel, name))
            bad = 1
            continue
        # A job's own block overrides the workflow's per scope name.
        effective = dict(wf or {})
        effective.update(own or {})
        writable = sorted(s for s, a in effective.items() if a in WRITE)
        if writable and (rel, name) not in WRITERS:
            print("%s job '%s' holds %s and is not the publish job that "
                  "creates the release" % (rel, name, writable))
            bad = 1
        elif not writable and (rel, name) in WRITERS:
            # The other direction: a publish job that lost its write answers
            # "HTTP 403: Resource not accessible by integration" on
            # `gh release create`, which reads as a broken checkout or a
            # missing tag and is neither.
            print("%s job '%s' is the publisher and holds no write scope" % (rel, name))
            bad = 1
        else:
            print("%s job '%s': %s" % (rel, name,
                  sorted("%s=%s" % kv for kv in effective.items())))
sys.exit(bad)
PY
if [ "$permissions_bad" != 0 ]; then
  echo "a workflow job holds a wider token than its work needs" >&2
  exit 1
fi
echo "every workflow job's token is scoped to contents: read but publish"

# --- maven mirror gate -------------------------------------------------------
#
# ci.yml's 429 fix (run #26: kotlin-gradle-plugin-1.9.24.pom refused in the
# configure phase) is the init.d mirror plus the robolectric ~/.m2 cache, and
# a job that runs ./gradlew without them re-buys the same failure. release.yml
# runs the same suite in its build job - the daily cron and every dispatch
# build - so the assertion below is what keeps a workflow edit from dropping
# the mirror back out of a job that compiles.
mirror_bad=0
python3 - "$ROOT" <<'PY' || mirror_bad=1
import glob, os, re, sys

root = sys.argv[1]

def jobs_of(path):
    """{job name: its raw YAML body lines} for every job under jobs:."""
    out, current, in_jobs = {}, None, False
    for line in open(path).read().split("\n"):
        if re.match(r"^jobs:\s*$", line):
            in_jobs = True
            continue
        # The next top-level key ends the jobs section.
        if in_jobs and line and not line.startswith(" "):
            in_jobs = False
        m = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", line) if in_jobs else None
        if m:
            current = m.group(1)
            out.setdefault(current, [])
        elif current is not None:
            out[current].append(line)
    return out

bad = 0
for path in sorted(glob.glob(os.path.join(root, ".github", "workflows", "*.yml"))):
    rel = os.path.relpath(path, root)
    for name, body in sorted(jobs_of(path).items()):
        text = "\n".join(body)
        if "./gradlew" not in text:
            continue
        if "cp .github/gradle/maven_central_mirror.gradle" not in text \
                or "~/.gradle/init.d" not in text:
            print("%s job '%s' runs ./gradlew without installing the Maven Central mirror; a configure-phase 429 reddens it with no code change under it" % (rel, name))
            bad = 1
sys.exit(bad)
PY
if [ "$mirror_bad" != 0 ]; then
  echo "a workflow job invoking ./gradlew lacks the Maven Central mirror" >&2
  exit 1
fi
echo "every ./gradlew job installs the mirror"

# --- one Gradle invocation gate ---------------------------------------------
#
# Every ./gradlew invocation re-runs the whole configuration phase, and this
# project's configuration is not free: the root build.gradle reads
# gateway-version.txt, app/build.gradle evaluates the versionCode derivation
# closure, and AGP configures itself. ci.yml ran five separate invocations -
# compile, tests, lint, both APK assembles - so the job paid that phase five
# times on a run that had already spent its budget on the SDK install, the Go
# build and the Robolectric cache restore, and the standalone Compile step was
# pure duplication (testDebugUnitTest compiles main anyway). The build job now
# runs one invocation carrying every task, so the phase runs once while Gradle
# still names the failing task in its exception and attribution survives. This
# gate is what keeps a later edit from splitting the job back into per-check
# invocations.
gradle_bad=0
python3 - "$ROOT" <<'PY' || gradle_bad=1
import os, re, sys

root = sys.argv[1]

def jobs_of(path):
    """{job name: its raw YAML body lines} for every job under jobs:."""
    out, current, in_jobs = {}, None, False
    for line in open(path).read().split("\n"):
        if re.match(r"^jobs:\s*$", line):
            in_jobs = True
            continue
        # The next top-level key ends the jobs section.
        if in_jobs and line and not line.startswith(" "):
            in_jobs = False
        m = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", line) if in_jobs else None
        if m:
            current = m.group(1)
            out.setdefault(current, [])
        elif current is not None:
            out[current].append(line)
    return out

def steps_of(body):
    """Each step of a job as one text block; a step starts at its list dash.

    YAML comments at the step-list indent are dropped rather than glued to
    the step above them: a prose comment between two steps naming another
    step's command is not an invocation, and counting one reddens the gate
    for a comment.
    """
    chunks, cur = [], None
    for line in body:
        if re.match(r"^      #", line):
            continue
        if re.match(r"^      - ", line):
            if cur is not None:
                chunks.append(cur)
            cur = [line]
            continue
        if cur is not None:
            cur.append(line)
    if cur is not None:
        chunks.append(cur)
    return ["\n".join(chunk) for chunk in chunks]

def step_name(text):
    m = re.search(r"^\s*- name: (\S.*)$", text, re.M)
    return m.group(1).strip() if m else "<unnamed step>"

CI = os.path.join(root, ".github", "workflows", "ci.yml")
if not os.path.exists(CI):
    print("no ci.yml under %s/.github/workflows" % root)
    sys.exit(1)

bad = 0
for name, body in sorted(jobs_of(CI).items()):
    hits = [s for s in steps_of(body) if "./gradlew" in s]
    if len(hits) > 1:
        for step in hits:
            print("ci.yml job '%s' step '%s' runs ./gradlew on its own" % (name, step_name(step)))
        print("ci.yml job '%s' pays the configuration phase %d times, once per invocation" % (name, len(hits)))
        bad = 1
    elif hits:
        print("ci.yml job '%s': one Gradle invocation (%s)" % (name, step_name(hits[0])))
sys.exit(bad)
PY
if [ "$gradle_bad" != 0 ]; then
  echo "ci.yml's build job re-runs the configuration phase once per Gradle invocation" >&2
  exit 1
fi
echo "ci.yml runs every Gradle task in one invocation"

# --- job timeout-minutes gate -------------------------------------------------
#
# Neither workflow declared timeout-minutes, so a hung step - the `yes |
# sdkmanager` bootstrap, a wedged cloudflared go build - runs GitHub's default
# 360 minutes and holds the runner slot the whole time. Every job must name a
# bound so a real hang reds the run instead of squatting on the queue. The
# values are sized per workflow in each file (CI carries the SDK install and
# both Gradle passes, release the Go build and the keystore decode), which is
# why this gate checks presence rather than the number itself.
timeout_bad=0
python3 - "$ROOT" <<'PY' || timeout_bad=1
import glob, os, re, sys

root = sys.argv[1]

def jobs_of(path):
    """{job name: its raw YAML body lines} for every job under jobs:."""
    out, current, in_jobs = {}, None, False
    for line in open(path).read().split("\n"):
        if re.match(r"^jobs:\s*$", line):
            in_jobs = True
            continue
        if in_jobs and line and not line.startswith(" "):
            in_jobs = False
        m = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", line) if in_jobs else None
        if m:
            current = m.group(1)
            out.setdefault(current, [])
        elif current is not None:
            out[current].append(line)
    return out

bad = 0
for path in sorted(glob.glob(os.path.join(root, ".github", "workflows", "*.yml"))):
    rel = os.path.relpath(path, root)
    for name, body in sorted(jobs_of(path).items()):
        if "timeout-minutes:" not in "\n".join(body):
            print("%s job '%s' declares no timeout-minutes; a hung step runs GitHub's 360-minute default and holds the runner" % (rel, name))
            bad = 1
sys.exit(bad)
PY
if [ "$timeout_bad" != 0 ]; then
  echo "a workflow job carries no timeout-minutes bound" >&2
  exit 1
fi
echo "every workflow job is bounded by timeout-minutes"

echo "every workflow and every script parses"