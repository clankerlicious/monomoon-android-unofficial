# nix-shell
#
# The whole dev environment, so that no script and no line of the README has to
# say which packages it wants: enter this shell and everything under "Build and
# install" runs as written.
#
#   nix-shell                                    # interactive
#   nix-shell --run scripts/test-padmap.sh       # one command
#   nix-shell --run ./patch-src/build.sh         # engine compiles the .gdc files
#
# The build-tool half of the list is scripts/dev-packages.nix, shared with
# scripts/fhs-shell.nix - the glibc sandbox `scripts/with-fhs.sh` builds the APK
# inside - so the interactive shell and the sandbox cannot drift apart. Added
# here, on top of that list, are the things that only the host wants: Godot,
# which compiles the patched scripts (`GODOT=godot` is the default in
# patch-src/build.sh), and adb for installs.
#
# Two inputs are deliberately absent because Nix is not allowed to have them: the
# game itself, and the Android SDK the build reads build-tools and android.jar
# from. Both are described in third_party/HOWTO.md.
{ pkgs ? import <nixpkgs> { } }:
let
  # scripts/test-guide.sh names `godot4`, which is what the download page and the
  # Debian package call the 4.x line. nixpkgs ships it as plain `godot`.
  godot4 = pkgs.writeShellScriptBin "godot4" ''exec ${pkgs.godot}/bin/godot "$@"'';
in
pkgs.mkShell {
  packages = (import ./scripts/dev-packages.nix) pkgs ++ [
    pkgs.godot
    pkgs.android-tools
    godot4
  ];

  # scripts/local.sh decides where the signing key, the engine library and the
  # output APK live ($MONOMOON_LOCAL, `../monomoon-build` by default), and the
  # README refers to it by name - sourced here so those paths mean the same
  # thing in a shell someone has only just opened.
  shellHook = ''
    # local.sh works out the build directory from where the script itself lives,
    # and a shell hook has no $0 to ask - without this it takes the current
    # directory's parent, which is wrong the moment the shell is opened anywhere
    # but in the tree. local.sh honours a ROOT that is already set.
    ROOT="${toString ./.}"
    . "${toString ./scripts/local.sh}"
    echo "MONOMOON dev shell: JDK 17, Godot ${pkgs.godot.version}, adb."
    echo "  build inputs and output: $LOCAL"
    if [ ! -f "$LOCAL/libgodot.android.arm64-v8a.release.so" ]; then
      echo "  engine library not there yet; third_party/HOWTO.md says where it comes from"
    fi
  '';
}
