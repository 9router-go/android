#!/usr/bin/env bash
# Fixture test for .gitignore's signing-material rules.
#
# AGENTS.md §5 asks the committer to run `git check-ignore -v
# signing-config.properties` and `*.jks` before every commit, but a note
# nobody runs is not a guard. The release workflow decodes
# RELEASE_KEYSTORE_B64 into 9router-release.jks plus a plaintext
# signing-config.properties at the repository root on every release run, so a
# single .gitignore edit that drops those two names makes that material
# commit-visible - and a keystore in the history is compromised for good. This
# runs the §5 check as the gate instead of the note: ignored by .gitignore, and
# never tracked.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# GATE_ROOT points the gate at another copy of the tree: a scratch copy is
# how a planted defect is proven red without editing this repo's files.
ROOT="${GATE_ROOT:-$ROOT}"

fail=0

# The two names release.yml writes at the repo root must be ignored, and by
# .gitignore: a global exclude or info/exclude answering for them would leave
# the pattern edit that drops them revertable.
for path in 9router-release.jks signing-config.properties; do
  hit="$(git -C "$ROOT" check-ignore -v -- "$path" 2>/dev/null)" || hit=""
  case "$hit" in
    *.gitignore:*) echo "$path is ignored by .gitignore" ;;
    "") echo "$path is not ignored; a release run or a force-add commits it" >&2
        fail=1 ;;
    *) echo "$path is ignored by something other than .gitignore: $hit" >&2
       fail=1 ;;
  esac
done

# An ignored file that is already tracked stays tracked: the rules guard the
# next accidental add, and one that already landed has to be named here.
tracked="$(git -C "$ROOT" ls-files -- '*.jks' '*.keystore' 'signing-config.properties')"
if [ -n "$tracked" ]; then
  echo "tracked files match the signing-material patterns:" >&2
  printf '%s\n' "$tracked" >&2
  fail=1
else
  echo "no tracked file matches *.jks, *.keystore or signing-config.properties"
fi

# The rules are pattern-wide, not name-wide: signing material under any
# directory is the same private material. A scratch copy of the rules proves
# that direction without touching this tree.
scratch="$(mktemp -d "${TMPDIR:-/tmp}/gitignore-signing.XXXXXX")"
mkdir -p "$scratch/repo/nested"
cp "$ROOT/.gitignore" "$scratch/repo/.gitignore"
git -C "$scratch/repo" init -q

ignored() { git -C "$scratch/repo" check-ignore -q -- "$1"; }

for path in nested/app.keystore nested/signing-config.properties; do
  if ignored "$path"; then
    echo "$path is ignored"
  else
    echo "$path is not ignored; signing material outside the root stays committable" >&2
    fail=1
  fi
done
rm -rf "$scratch"

if [ "$fail" != 0 ]; then
  echo "signing-material ignore rules regression" >&2
  exit 1
fi
echo "the release keystore and its credentials stay ignored"