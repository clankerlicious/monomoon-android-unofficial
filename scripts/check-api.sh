#!/usr/bin/env bash
# Every framework member this port's own code touches, checked against the API
# level the manifest promises.
#
# `javac -bootclasspath android-35/android.jar` is how the app is built, so it
# compiles a call that only exists on a newer Android than the `minSdkVersion`
# claim without a word of complaint, and the mismatch surfaces on someone's phone
# as a NoSuchMethodError on a thread with nothing left to do but die: 0.6.0 shipped
# `Files.readAllBytes(Path.of(...))` - `java.nio.file` is API 26, `Path.of` is API 34
# - and an Android 13 Poco X3 Pro could not open the launcher at all (issue-1).
#
# The database is the one the SDK ships for lint, so this reads the same table
# Android Studio's NewApi check reads, offline.
#
# Usage: scripts/check-api.sh [classes-dir]     default: the build's own classes
# A newer-than-floor member is only allowed if scripts/api-floor.txt names it with
# the version test that guards it; anything else fails the build.
set -eu
LOCAL="${LOCAL:-$(cd "$(dirname "$0")/.." && pwd)/../monomoon-build}"
CLASSES="${1:-$LOCAL/build/classes}"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
ALLOW="$(cd "$(dirname "$0")" && pwd)/api-floor.txt"
DB=""
for d in "$SDK"/platforms/*/data/api-versions.xml; do
	[ -f "$d" ] && DB="$d"
done
[ -d "$CLASSES" ] || { echo "check-api: no classes at $CLASSES (build first)" >&2; exit 2; }
[ -n "$DB" ] || { echo "check-api: no api-versions.xml under $SDK/platforms" >&2; exit 2; }
FLOOR="$(sed -n 's/^[[:space:]]*minSdkVersion: *\([0-9.]*\).*/\1/p' \
	"$LOCAL/tmpl/apktool.yml" 2>/dev/null || true)"
FLOOR="${FLOOR:-24}"
echo "==> api floor"
echo "    $(find "$CLASSES" -name '*.class' | wc -l) classes against a minimum of API $FLOOR" \
	"($(basename "$(dirname "$(dirname "$DB")")"))"
python3 - "$DB" "$CLASSES" "$FLOOR" "$ALLOW" <<'PY'
import os, re, subprocess, sys
from xml.etree import ElementTree as ET
db, classes, floor, allowfile = sys.argv[1], sys.argv[2], float(sys.argv[3]), sys.argv[4]

def level(el, default):
    # Numbers, but the databases write 36.1-style levels and extension ids too.
    try:
        return float(el.get("since"))
    except (TypeError, ValueError):
        return default

api = {}
for c in ET.parse(db).getroot().findall("class"):
    e = {"since": level(c, 1.0), "members": {}, "up": []}
    for m in c.findall("method"):
        e["members"][m.get("name")] = level(m, e["since"])
    for f in c.findall("field"):
        e["fields"] = e.get("fields", {})
        e["members"][f.get("name")] = level(f, e["since"])
    for p in c.findall("extends") + c.findall("implements"):
        e["up"].append(p.get("name"))
    api[c.get("name")] = e

def declared(owner, key, seen=None):
    """Where a member really comes from: a call inherited from a grandparent is as
    old as the grandparent, and half of what this port calls (View.setEnabled on a
    Button, InputStream.close on anything) is inherited, so the graph is walked."""
    seen = seen or set()
    e = api.get(owner)
    if e is None or owner in seen:
        return None
    seen.add(owner)
    if key in e["members"]:
        return e["members"][key]
    for up in e["up"]:
        v = declared(up, key, seen)
        if v is not None:
            return v
    return None

# javap prints the declared owner and the whole descriptor, which is what the
# database keys on. `(params)return` has to be captured whole: matching only to the
# closing paren drops every method with a return value, and the check then passes
# for the wrong reason. Constructors print quoted.
REF = re.compile(r"// (InterfaceMethod|Method|Field) "
                 r"([\w$/]+)\.\"?(<init>|<clinit>|[\w$<>]+)\"?:(\S*)$")
found = {}
for root, _, files in os.walk(classes):
    for fn in files:
        if not fn.endswith(".class"):
            continue
        path = os.path.join(root, fn)
        who = os.path.relpath(path, classes)
        out = subprocess.run(["javap", "-p", "-c", path], capture_output=True,
                             text=True).stdout
        for line in out.splitlines():
            m = REF.search(line.strip())
            if not m:
                continue
            kind, owner, name, desc = m.groups()
            if not owner.startswith(("android/", "java/", "javax/")):
                continue
            key = name if kind == "Field" else name + desc
            found.setdefault((owner, key), set()).add(who)

allow = {}
if os.path.exists(allowfile):
    for ln in open(allowfile, encoding="utf-8"):
        ln = ln.split("#", 1)[0].strip()
        if ln:
            spec, _, why = ln.partition(" ")
            allow[spec] = why.strip()

bad, unknown, waived = [], [], 0
for (owner, key), users in sorted(found.items()):
    lvl = declared(owner, key)
    spec = "%s.%s" % (owner, key)
    if lvl is None:
        # libcore hides some declarations behind classes the database does not
        # list at all - StringBuilder.setLength lives on AbstractStringBuilder -
        # so this is a gap in the table, not a verdict. The class's own level is
        # printed because that is what decides whether a human can dismiss it.
        e = api.get(owner)
        unknown.append((spec, sorted(users)[0],
                        "class since %g" % e["since"] if e else "class unknown"))
    elif lvl > floor:
        if spec in allow or owner in allow:
            waived += 1
        else:
            bad.append((lvl, spec, sorted(users)))

for lvl, spec, users in bad:
    print("    API %g: %s" % (lvl, spec))
    for u in users:
        print("             used by %s" % u)
for spec, who, why in unknown:
    print("    ?? %s is not in the database (%s; %s)" % (spec, who, why))
print("    %d framework members used; %d newer than the floor, allowed behind a"
      " version test" % (len(found), waived))
if unknown:
    print("    %d of them the database does not know: the floor cannot be vouched"
          " for those" % len(unknown))
if bad:
    print("    %d of them have no guard in %s" % (len(bad), os.path.basename(allowfile)))
    sys.exit(1)
print("    nothing reaches past API %g without a version test" % floor)
PY
