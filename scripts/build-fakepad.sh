#!/usr/bin/env bash
# Compile scripts/fakepad.c for the connected device and push it.
#
# The NDK's clang is the toolchain here that targets bionic; the build is static so
# the binary needs nothing from the phone. A Nix aarch64-musl cross-compiler would
# also work, but it is not in the dev shell - on a machine with no cache for it that
# toolchain is an hour of building - and the NDK ships the uinput headers this file
# wants.
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/local.sh"

# Newest NDK wins, and the environment is only a hint: the r26 static libc puts its
# TLS segment at alignment 8, which Android 16's linker refuses to load
# ("executable's TLS segment is underaligned: ... needs to be at least 64"), so
# honouring ANDROID_NDK_HOME over a newer SDK next to it builds a binary that dies
# before main().
CANDIDATES=()
[ -n "${ANDROID_NDK_HOME:-}" ] && CANDIDATES+=("$ANDROID_NDK_HOME")
[ -n "${ANDROID_NDK:-}" ] && CANDIDATES+=("$ANDROID_NDK")
for root in "${ANDROID_HOME:-$HOME/Android/Sdk}" "$HOME/Android/Sdk"; do
	[ -d "$root/ndk" ] && CANDIDATES+=("$root"/ndk/*)
done
NDK=""
for c in "${CANDIDATES[@]}"; do
	[ -x "$c/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android21-clang" ] || continue
	if [ -z "$NDK" ] || [ "$(printf '%s\n%s\n' "${NDK##*/}" "${c##*/}" | sort -V | head -1)" != "${c##*/}" ]; then
		NDK="$c"
	fi
done
[ -n "$NDK" ] || { echo "no NDK with an aarch64 clang found among: ${CANDIDATES[*]:-none}" >&2; exit 1; }
CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android21-clang"
echo "using $CC"

# The NDK's driver is a dynamically linked glibc binary, so on a Nix-only userland
# it only runs inside the same sandbox scripts/build-apk.sh uses.
"$DIR/with-fhs.sh" "$CC" -static -O1 -Wall -o "$LOCAL/fakepad" "$DIR/fakepad.c"

adb push "$LOCAL/fakepad" /data/local/tmp/ >/dev/null
cat <<'-'
pushed to /data/local/tmp/fakepad. Start the pad before launching the game:
  adb shell 'nohup /data/local/tmp/fakepad --layout standard --hold 90 >/dev/null 2>&1 &'
  adb logcat -c && adb shell am start -n unofficial.android.monomoon/com.monomoon.droid.MainActivity
  adb logcat -d | grep -a MMonoPad
--layout standard reproduces a signed right stick parked on the axis the game reads
as its right trigger; --layout xbox reproduces a pad named so that Godot picks a
mapping that rescales it, resting away from zero.
-
