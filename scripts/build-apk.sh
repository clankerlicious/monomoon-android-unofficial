#!/usr/bin/env bash
# Assemble MONOMOON.apk: Godot 4.6.3 release template + our dex/assets/manifest,
# then zipalign + apksigner. Run inside scripts/with-fhs.sh (jdk + unzip + zip).
#
# Usage: scripts/with-fhs.sh scripts/build-apk.sh [--adb-backup]
#   --adb-backup  also set android:debuggable, which is what Android 14+
#                 requires before BackupManagerService will let `adb backup`
#                 touch a sideloaded app at all (see ENGINE-FINDINGS.md).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
. "$ROOT/scripts/local.sh"

case "${1:-}" in
	--adb-backup) export ADB_BACKUP=1 ;;
	"") ;;
	*) echo "usage: $0 [--adb-backup]" >&2; exit 2 ;;
esac

# Inputs that belong to a machine rather than to a repository: the Godot
# export template to start from and the engine library built from the same
# version. third_party/HOWTO.md explains where both come from.
TPL_APK="${TPL_APK:-$LOCAL/android_release.apk}"
SO="$LOCAL/libgodot.android.arm64-v8a.release.so"
KEY="$LOCAL/monomoon.keystore"
# One version for the port, in VERSION. The code is derived so it can never
# disagree with the name: 0.1.0 -> 100, 0.1.2 -> 102, 1.0.0 -> 10000. The
# template manifest carries no version at all, so this build supplies both.
VERSION="$(tr -d '[:space:]' < VERSION)"
case "$VERSION" in
	[0-9]*.[0-9]*.[0-9]*) ;;
	*) echo "VERSION must be major.minor.patch, got '$VERSION'" >&2; exit 1 ;;
esac
VCODE=$(( 10#$(cut -d. -f1 <<< "$VERSION") * 10000 \
	+ 10#$(cut -d. -f2 <<< "$VERSION") * 100 \
	+ 10#$(cut -d. -f3 <<< "$VERSION") ))
export VERSION VCODE
if [ ! -f "$TPL_APK" ]; then
	echo "missing Godot export template: $TPL_APK" >&2
	echo "  (4.6.3-stable; see third_party/HOWTO.md, or set TPL_APK)" >&2
	exit 1
fi
BT="$HOME/Android/Sdk/build-tools/36.1.0"
JAR="$HOME/Android/Sdk/platforms/android-35/android.jar"
B="$LOCAL/build"
OUT="$B/MONOMOON-$VERSION.apk"
[ -n "${ADB_BACKUP:-}" ] && OUT="$B/MONOMOON-$VERSION.adbbackup.apk"

echo "==> javac"
rm -rf "$B/classes" "$B/dex" "$B/stubs"
mkdir -p "$B/classes" "$B/dex" "$B/stubs"
# compile-only stubs for the template's GodotApp (runtime impl comes from
# the template's classes.dex; stubs are never packaged)
javac -source 1.8 -target 1.8 -Xlint:none -nowarn -bootclasspath "$JAR" \
	-d "$B/stubs" $(find stubs -name "*.java")
javac -source 1.8 -target 1.8 -Xlint:none -nowarn -bootclasspath "$JAR" \
	-cp "$B/stubs" -d "$B/classes" app/*.java
find "$B/classes" -name '*.class' > "$B/list.txt"
# javac cannot see this and neither can d8: a call that only exists on a newer
# Android than minSdkVersion compiles, ships, and dies on the customer's phone.
"$ROOT/scripts/check-api.sh" "$B/classes"
"$BT/d8" --lib "$JAR" --release --min-api 24 --output "$B/dex" @"$B/list.txt"

echo "==> apktool d"
rm -rf "$B/tpl"
mkdir -p "$B/tpl"
echo android | apktool d -f -q "$TPL_APK" -o "$B/tpl"

echo "==> manifest patch"
python3 - "$B/tpl/AndroidManifest.xml" <<'PY'
import os, re, sys
p = sys.argv[1]
s = open(p, encoding="utf-8").read()
# The application id. The template ships Godot's placeholder `com.godot.game`,
# which every Godot export on the planet also claims: two of them on one device
# cannot coexist, and neither can their `.<something>` provider authorities.
# The Java classes stay where they are (com.monomoon.droid, plus the template's
# own org.godotengine and com.godot.game code) - an application id does not
# have to be a package that exists.
PKG = "unofficial.android.monomoon"
if 'package="com.godot.game"' not in s:
    raise SystemExit('template manifest does not carry package="com.godot.game"')
s = s.replace('package="com.godot.game"', 'package="%s"' % PKG, 1)
s = s.replace('android:label="@string/godot_project_name_string"', 'android:label="MONOMOON"')
# The template ships no version attributes, so the installed app would report
# versionName 1.0 forever and every release would look identical in Settings.
if "android:versionName" in s:
    raise SystemExit("manifest already carries android:versionName; patch it instead of adding a second")
m = re.search(r"<manifest\b[^>]*>", s)
if not m:
    raise SystemExit("no <manifest> element")
tag = m.group(0)
if tag.endswith("/>"):
    raise SystemExit("unexpected self-closing <manifest> element")
s = s[:m.start()] + tag[:-1] + ' android:versionCode="%s" android:versionName="%s">' % (
	os.environ["VCODE"], os.environ["VERSION"]) + s[m.end():]
# adb backup must be able to carry the saves, and the template turns it off
if 'android:allowBackup="true"' not in s:
    s2 = s.replace('android:allowBackup="false"', 'android:allowBackup="true"')
    if s2 == s:
        raise SystemExit("no allowBackup attribute to enable")
    s = s2
# ... and it should carry the saves, not the re-installable pack and caches
for attr, rule in (("android:fullBackupContent", "@xml/backup_rules"),
                   ("android:dataExtractionRules", "@xml/data_extraction_rules")):
    if attr not in s:
        s2 = s.replace('android:allowBackup="true"',
                       'android:allowBackup="true" %s="%s"' % (attr, rule), 1)
        if s2 == s:
            raise SystemExit("cannot attach " + attr)
        s = s2
# Android 14+ (compat change 171032338, on since targetSdk 31) ignores
# allowBackup for the adb transport unless the app is debuggable or
# privileged. Only this variant opts into that.
if os.environ.get("ADB_BACKUP") and 'android:debuggable=' not in s:
    s2 = s.replace('android:allowBackup="true"',
                   'android:allowBackup="true" android:debuggable="true"', 1)
    if s2 == s:
        raise SystemExit("cannot mark debuggable")
    s = s2
# run our GodotApp subclass (fullscreen + touch overlay) instead of the stock one
s = s.replace('android:exported="false" android:launchMode="singleInstancePerTask" android:name="com.godot.game.GodotApp"',
              'android:exported="false" android:launchMode="singleInstancePerTask" android:name="com.monomoon.droid.MMonoApp"')
if "com.monomoon.droid.MMonoApp" not in s:
    raise SystemExit("GodotApp activity node not found in manifest")
alias = re.search(r"\n\s*<activity-alias[^>]*com\.godot\.game\.GodotAppLauncher.*?</activity-alias>", s, re.S)
if alias:
    s = s.replace(alias.group(0), """
        <activity android:exported="true" android:name="com.monomoon.droid.MainActivity">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
            <intent-filter>
                <action android:name="android.intent.action.VIEW"/>
                <action android:name="android.intent.action.SEND"/>
                <category android:name="android.intent.category.DEFAULT"/>
                <data android:mimeType="application/zip"/>
                <data android:mimeType="application/octet-stream"/>
            </intent-filter>
        </activity>
        <provider android:authorities="%s.documents" android:exported="true" android:grantUriPermissions="true" android:label="MONOMOON" android:name="com.monomoon.droid.MMonoProvider" android:permission="android.permission.MANAGE_DOCUMENTS">
            <intent-filter>
                <action android:name="android.content.action.DOCUMENTS_PROVIDER"/>
            </intent-filter>
        </provider>""" % PKG)
else:
    # already patched (idempotent rebuild from an edited tree)
    if "MMonoProvider" not in s:
        raise SystemExit("neither launcher alias nor our provider found in manifest")
# Landscape, from the first frame, and this step runs whether the node came from the
# template alias or from a manifest an earlier build left behind. The game activity is
# landscape because the engine template says so; the launcher is ours and defaulted to the
# device, so a cold start flashed a portrait window on the way into a game that never is.
la = re.search(r'<activity android:exported="true" android:name="com\.monomoon\.droid\.MainActivity"([^>]*?)/?>', s)
if not la:
    raise SystemExit("launcher activity node not found in manifest")
if "android:screenOrientation=" not in la.group(1):
    # Inside the tag, right after the name: inserting at the end of the match would land
    # past the `>`, where apktool reassembles it as text and aapt2 never sees an attribute.
    s = s[:la.start(1)] + ' android:screenOrientation="landscape"' + s[la.start(1):]
# The two authorities the template derives from the old id. Godot's Java asks
# for `getPackageName() + ".fileprovider"` at runtime, so shipping the old
# literal would have the engine hand back URIs no provider answers to; the
# androidx one is looked up the same way by whatever library boots initialisers.
s = s.replace('android:authorities="com.godot.game.', 'android:authorities="%s.' % PKG)
if "com.godot.game." in s:
    raise SystemExit("manifest still carries a com.godot.game. name: "
                     + [l for l in s.splitlines() if "com.godot.game." in l][0].strip()[:120])
if 'package="%s"' % PKG not in s:
    raise SystemExit("application id not applied")
if "INTERNET" in s:
    raise SystemExit("template unexpectedly requests INTERNET")
open(p, "w", encoding="utf-8").write(s)
PY

echo "==> payload"
mkdir -p "$B/tpl/unknown"
cp "$B/dex/classes.dex" "$B/tpl/unknown/classes2.dex"
mkdir -p "$B/tpl/assets/patch"
cp assets/patch/* "$B/tpl/assets/patch/"
# The Moon for the second panel (MMonoSecondScreen): the game's own Moon art with its
# dark teal field keyed to true black. An APK asset rather than a resource because this
# build adds to the template's resources by patching them, which is not a thing worth
# doing for a bitmap the Java reads once through AssetManager.
mkdir -p "$B/tpl/assets/moon"
cp assets/moon/* "$B/tpl/assets/moon/"
if [ -d assets/icon ]; then
	rm -rf "$B/tpl"/res/mipmap-*
	cp -r assets/icon/mipmap-* "$B/tpl/res/"
fi
mkdir -p "$B/tpl/res/xml"
cp assets/backup/backup_rules.xml assets/backup/data_extraction_rules.xml "$B/tpl/res/xml/"
# Custom engine build (disable_path_overrides=no) so --main-pack can load
# the runtime-installed pack; drop non-arm64 ABIs. The stock template library
# silently ignores --main-pack, so shipping it would produce an APK that
# installs, shows a splash, and never finds the game.
if [ ! -f "$SO" ]; then
	echo "missing $SO" >&2
	echo "build it first: see third_party/HOWTO.md" >&2
	exit 1
fi
cp "$SO" "$B/tpl/lib/arm64-v8a/libgodot_android.so"
rm -rf "$B/tpl/lib/armeabi-v7a" "$B/tpl/lib/x86" "$B/tpl/lib/x86_64"

echo "==> apktool b"
apktool b -f -q "$B/tpl" -o "$B/unsigned.apk"

echo "==> zipalign + sign"
# The key lives with the machine, not the repository: whoever publishes keeps
# their own, and rebuilding with a different one cannot update an install. Its
# password lives with the machine too - `MONOMOON_KS_PASS`, or a `.pass` file
# beside the key, named after it (`monomoon.keystore` → `monomoon.pass`) -
# because a passphrase written here is a passphrase in everyone's copy of the
# port. Neither set means the key has no password, which apksigner accepts for a
# keystore made elsewhere; keytool cannot create one like that, so a key created
# here gets a random password, written down next to it rather than fixed in text.
PASSFILE="${KEY%.*}.pass"
if [ ! -f "$KEY" ]; then
	KSPASS="${MONOMOON_KS_PASS:-$(head -c 24 /dev/urandom | base64 | cut -c1-20)}"
	printf '%s' "$KSPASS" > "$PASSFILE" && chmod 600 "$PASSFILE"
	keytool -genkeypair -keystore "$KEY" -storepass "$KSPASS" -keypass "$KSPASS" \
		-alias monomoon -dname "CN=MONOMOON port,O=android-ports" \
		-validity 10000 -keyalg RSA -keysize 2048
else
	if [ -z "${MONOMOON_KS_PASS+set}" ] && [ ! -f "$PASSFILE" ]; then
		echo "no password for $KEY: set MONOMOON_KS_PASS (set it empty if the key" \
			"has none) or write it to $PASSFILE and chmod 600. Neither belongs in" \
			"the repository." >&2
		exit 1
	fi
	KSPASS="${MONOMOON_KS_PASS-$(cat "$PASSFILE")}"
fi
"$BT/zipalign" -f 4 "$B/unsigned.apk" "$B/aligned.apk"
"$BT/apksigner" sign --ks "$KEY" --ks-pass "pass:$KSPASS" \
	--out "$OUT" "$B/aligned.apk"
"$BT/apksigner" verify --print-certs "$OUT" | head -3
ls -la "$OUT"
