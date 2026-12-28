#!/bin/sh
# every <string>/<plurals> declared in values/strings.xml must be read by
# code or layout. A declaration nobody reads is dead weight the app ships,
# and the corpus is big enough that it regresses silently - this is the check
# that keeps it at zero rather than a clean-up somebody repeats by hand.
#
# Python, not grep+comm: R.string.foo and @string/foo must be matched with
# name boundaries, otherwise a prefix match (R.string.log_read before
# log_reader) hides an orphan that is really gone.
set -e
# $0 reached through a symlink names the link's directory, not this script's:
# cd there and the Python blocks die on an unhandled FileNotFoundError
# traceback instead of the repo's tree. Resolve this file's real location
# first, the POSIX way (readlink -f is not POSIX), and fail cleanly when the
# tree below it is absent.
self=$0
while [ -L "$self" ]; do
    dir=$(CDPATH='' cd -P "$(dirname "$self")" && pwd)
    target=$(readlink "$self")
    case $target in
        /*) self=$target ;;
        *) self=$dir/$target ;;
    esac
done
root=$(CDPATH='' cd -P "$(dirname "$self")/.." && pwd || echo "")
[ -f "$root/app/src/main/res/values/strings.xml" ] || {
    echo "check-strings.sh: app/src/main/res/values/strings.xml not found under $root" >&2
    exit 1
}
cd "$root"

python - <<'PY'
import os, re, sys
import xml.etree.ElementTree as ET

root = os.getcwd()
used = set()
# android.R.string.ok is the framework's string, not the app's: \b matches
# between '.' and 'R', so a framework reference counted the framework's name
# as a used app string - the next developer who uses the framework trio
# yes/no/ok gets 'referenced but not declared' and a red build on correct
# code, and a genuinely orphaned app string the same name never gets reported.
# The lookbehind keeps the R. anchored to a Kotlin name boundary.
pat_code = re.compile(r'(?<![\w.])R\.(?:string|plurals)\.([A-Za-z_][A-Za-z0-9_]*)')
pat_xml  = re.compile(r'@(?:string|plurals)/([A-Za-z_][A-Za-z0-9_]*)')

# The self-check the pattern needs: an app string matches, a framework one
# does not. Both cases are the ones the app already writes.
assert pat_code.findall('getString(R.string.log_refresh)') == ['log_refresh'], pat_code
assert pat_code.findall('setNegativeButton(android.R.string.yes, null)') == [], pat_code

# Only shipped surfaces count as readers. A string whose only reference is a
# test is dead weight the app ships, and the CI gate must answer about the
# release artifact, not the test tree - AGENTS.md's corpus goal is a gate over
# what the APK carries.
scan = [os.path.join(root, 'app/src/main')]
for d in scan:
    if not os.path.isdir(d):
        continue
    for dp, _, fs in os.walk(d):
        for f in fs:
            if not f.endswith(('.kt', '.xml')):
                continue
            text = open(os.path.join(dp, f), encoding='utf-8', errors='replace').read()
            for m in pat_code.finditer(text):
                used.add(m.group(1))
            for m in pat_xml.finditer(text):
                used.add(m.group(1))

strings = os.path.join(root, 'app/src/main/res/values/strings.xml')
declared = {}
# A line-anchored regex silently drops a legal declaration whose name is not
# its first attribute (<string formatted="false" name="x">) or that spans
# lines, so a reference to one reads as "referenced but not declared" and a
# dead-weight string the regex skips is never reported. Parse the XML.
for el in ET.parse(strings).getroot().iter():
    if el.tag in ('string', 'plurals'):
        name = el.get('name')
        if name:
            declared[name] = el.tag

orphan = sorted(n for n in declared if n not in used)
missing = sorted(n for n in used if n not in declared)
if orphan or missing:
    # Both directions matter: a declaration nothing reads ships dead weight,
    # and a layout referencing a name that is not declared fails aapt with the
    # same "an edit removed a string in use" cause. Report both, exit 1.
    for n in orphan:
        print('declared but unused: %s (%s)' % (n, declared[n]))
    for n in missing:
        print('referenced but not declared: %s' % n)
    sys.exit(1)
print('strings.xml: %d declared, %d referenced, 0 orphan' % (len(declared), len(used)))
PY

# The strings check only covers values/strings.xml: the same dead weight ships
# as a drawable, a layout, a menu, a dimen or a style nobody reads, and lint
# cannot fail on it (issue #211). The second pass is the same idea over the
# resource tree - a file or a value nothing references is deleted, not shipped.
python - <<'PY'
import os, re, sys

root = os.getcwd()
res = os.path.join(root, 'app/src/main/res')

blob = []
for d in (os.path.join(root, 'app/src/main'), os.path.join(root, 'app/src/test')):
    for dp, _, fs in os.walk(d):
        for f in fs:
            if f.endswith(('.kt', '.xml')):
                blob.append(open(os.path.join(dp, f), encoding='utf-8', errors='replace').read())
blob = '\n'.join(blob)

def used_names(cat):
    code = re.compile(r'\bR\.%s\.([A-Za-z_][A-Za-z0-9_]*)' % cat)
    xml = re.compile(r'@%s/([A-Za-z_][A-Za-z0-9_.]*)' % cat)
    return code.findall(blob) + xml.findall(blob)

dead = []

# File-backed resources: one dead name per set of variant files.
for cat in ('drawable', 'layout', 'menu', 'mipmap'):
    used = set(used_names(cat))
    dirs = [d for d in os.listdir(res) if d == cat or d.startswith(cat + '-')]
    declared = {}
    for d in dirs:
        folder = os.path.join(res, d)
        if not os.path.isdir(folder):
            continue
        for f in os.listdir(folder):
            name, ext = os.path.splitext(f)
            if ext == '.xml' or ext in ('.png', '.webp', '.9.png', '.jpg'):
                declared.setdefault(name, []).append(os.path.join(d, f))
    for name in sorted(set(declared) - used):
        dead.append((cat, name, sorted(declared[name])))

# values entries.
dimens, styles = set(), set()
for d in os.listdir(res):
    if not d.startswith('values'):
        continue
    folder = os.path.join(res, d)
    for f in os.listdir(folder):
        if not f.endswith('.xml'):
            continue
        text = open(os.path.join(folder, f), encoding='utf-8').read()
        dimens |= set(re.findall(r'<dimen name="([A-Za-z_][A-Za-z0-9_]*)"', text))
        styles |= set(re.findall(r'<style name="([^"]+)"', text))

used_dimens = set(used_names('dimen'))
for name in sorted(dimens - used_dimens):
    dead.append(('dimen', name, []))

# A style is referenced by @style/dotted, R.style_underscored, or as the
# parent of another style; a parent that only dead styles inherit is caught on
# the next pass, once the children are gone.
used_styles = set()
for ref in set(used_names('style')) | set(re.findall(r'parent="([^"]+)"', blob)):
    used_styles.add(ref)
    used_styles.add(ref.replace('.', '_'))
# Style names carry dots and R.style references carry underscores
# (R.style.AppTheme_Modal for @style/AppTheme.Modal), so the comparison runs
# in the underscore space both sides convert to.
for name in sorted(styles):
    if name.replace('.', '_') not in used_styles:
        dead.append(('style', name, []))

if dead:
    for cat, name, files in dead:
        print('unreferenced %s: %s%s' % (cat, name, (' (%s)' % ', '.join(files)) if files else ''))
    print('%d unreferenced resources' % len(dead))
    sys.exit(1)
print('resources: 0 unreferenced')
PY