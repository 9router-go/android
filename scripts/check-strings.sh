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
cd "$(dirname "$0")/.."

python - <<'PY'
import os, re, sys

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

scan = [os.path.join(root, 'app/src/main'), os.path.join(root, 'app/src/test')]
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
for line in open(strings, encoding='utf-8'):
    m = re.match(r'\s*<(string|plurals) name="([A-Za-z_][A-Za-z0-9_]*)"', line)
    if m:
        declared[m.group(2)] = m.group(1)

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