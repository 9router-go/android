#!/usr/bin/env bash
# Fixture test for .gitignore's release-artifact rules.
#
# The release workflow writes the signed APK and SHA256SUMS.txt at the
# repository root, and .gitignore's own header names the failure those two
# files cause when nothing ignores them: a 100 MB APK committed into a pull
# request. A local assembleRelease followed by `git add -A` does exactly
# that, so the guard has to be the ignore rules themselves, proven here the
# way CI runs them.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# GATE_ROOT points the gate at another copy of the tree: a scratch copy is
# how a planted defect is proven red without editing this repo's files.
ROOT="${GATE_ROOT:-$ROOT}"

fail=0

# The two artifacts the release workflow writes at the repo root must be
# ignored, and by .gitignore: a global exclude or info/exclude answering for
# them would leave the pattern edit that keeps them out revertable.
for path in 9router-go.apk SHA256SUMS.txt; do
  hit="$(git -C "$ROOT" check-ignore -v -- "$path" 2>/dev/null)" || hit=""
  case "$hit" in
    *.gitignore:*) echo "$path is ignored by .gitignore" ;;
    "") echo "$path is not ignored; a release build followed by git add -A commits it" >&2
        fail=1 ;;
    *) echo "$path is ignored by something other than .gitignore: $hit" >&2
       fail=1 ;;
  esac
done

# An ignored file that is already tracked stays tracked: the rules guard the
# next accidental add, and one that already landed has to be named here.
tracked="$(git -C "$ROOT" ls-files -- '*.apk' 'SHA256SUMS.txt')"
if [ -n "$tracked" ]; then
  echo "tracked files match the release-artifact patterns:" >&2
  printf '%s\n' "$tracked" >&2
  fail=1
else
  echo "no tracked file matches *.apk or SHA256SUMS.txt"
fi

# The checksum rule is root-anchored so a real checksum fixture anywhere else
# stays trackable, while an APK is ignored wherever it is written. A scratch
# copy of the rules proves both directions without touching this tree.
scratch="$(mktemp -d "${TMPDIR:-/tmp}/gitignore-fixture.XXXXXX")"
mkdir -p "$scratch/repo/nested" "$scratch/repo/app/build/outputs/apk/release"
cp "$ROOT/.gitignore" "$scratch/repo/.gitignore"
git -C "$scratch/repo" init -q

ignored() { git -C "$scratch/repo" check-ignore -q -- "$1"; }

if ignored 9router-go.apk; then
  echo "an apk at the root is ignored"
else
  echo "an apk at the root is not ignored" >&2
  fail=1
fi
if ignored app/build/outputs/apk/release/app-release.apk; then
  echo "an apk in a build tree is ignored"
else
  echo "an apk in a build tree is not ignored" >&2
  fail=1
fi
if ignored SHA256SUMS.txt; then
  echo "SHA256SUMS.txt at the root is ignored"
else
  echo "SHA256SUMS.txt at the root is not ignored" >&2
  fail=1
fi
if ignored nested/SHA256SUMS.txt; then
  echo "nested/SHA256SUMS.txt is ignored, but a checksum fixture outside the root must stay trackable" >&2
  fail=1
else
  echo "a checksum fixture outside the root stays trackable"
fi
rm -rf "$scratch"

if [ "$fail" != 0 ]; then
  echo "release-artifact ignore rules regression" >&2
  exit 1
fi
echo "the release APK and its checksum are ignored at the root"