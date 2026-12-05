# The two colon-separated lists scripts/with-fhs.sh exports inside the sandbox:
# every package's `/bin` for PATH, every package's `/lib` for LD_LIBRARY_PATH
# (the sonames the prebuilt Android tools link). Both come from
# dev-packages.nix, so the sandbox, the interactive shell and this answer cannot
# disagree about what the port is built with.
#
# Asked of Nix at run time rather than baked into a cached link, because a link
# is exactly the thing that goes stale: the first attempt at this was a symlink
# farm under $MONOMOON_LOCAL, and after the package list changed the sandbox kept
# running against the old store path and reported every tool except the JDK's
# missing.
{ pkgs ? import <nixpkgs> { } }:
let
  paths = (import ./dev-packages.nix) pkgs;
  joined = sub: builtins.concatStringsSep ":" (map (p: "${p}/${sub}") paths);
in
joined "bin" + "\n" + joined "lib"
