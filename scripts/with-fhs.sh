#!/usr/bin/env bash
# Run a command inside the glibc FHS sandbox, with the toolchain named by
# scripts/dev-packages.nix on PATH. Needed because the NDK and the Android
# build-tools ship generic-glibc binaries, which NixOS cannot exec directly -
# and because `buildFHSEnv` does not put the packages it is given on the sandbox's
# PATH: it symlinks its tree into the chroot root entry by entry and keeps what is
# already there, and `/bin`, `/usr` and `/etc` are.
#
# The sandbox is built once and cached at $MONOMOON_LOCAL/.fhs-link; delete that
# link or set FHS_BIN to rebuild it. The toolchain PATH is asked of Nix every time
# instead (scripts/dev-paths.nix), which is one eval and cannot go stale.
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/local.sh"
FHS="${FHS_BIN:-$LOCAL/.fhs-link/bin/godot-android-fhs}"
[ -x "$FHS" ] || nix-build "$DIR/fhs-shell.nix" -o "${FHS_BIN:-$LOCAL/.fhs-link}" >/dev/null
LISTS="$(nix-instantiate --eval --strict --raw -E "(import \"$DIR/dev-paths.nix\") {}")"
BINS="${LISTS%$'\n'*}"
LIBS="${LISTS#*$'\n'}"
exec "$FHS" -lc "export PATH='$BINS':\$PATH LD_LIBRARY_PATH='$LIBS':\$LD_LIBRARY_PATH; $*"
