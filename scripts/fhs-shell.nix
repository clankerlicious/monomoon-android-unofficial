# A minimal Linux (glibc) sandbox, so that generic prebuilt binaries run on NixOS:
# the NDK's clang and the Android build-tools (`d8`, `aapt2`, `zipalign`,
# `apksigner`) are built for a ordinary `/lib64` layout, and the JDK and apktool
# that wrap them have to be inside the same mount namespace to be on their PATH.
#
# `scripts/with-fhs.sh` builds this with `nix-build` and runs the APK build in it.
# The package set is scripts/dev-packages.nix, the same list shell.nix installs
# for an interactive shell.
{ pkgs ? import <nixpkgs> { } }:
pkgs.buildFHSEnv {
  name = "godot-android-fhs";
  targetBinary = pkgs.bashInteractive;
  extraPkgs = ps: (import ./dev-packages.nix) ps;
}
