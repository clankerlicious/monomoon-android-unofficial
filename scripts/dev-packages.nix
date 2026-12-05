# What this port is built with, in one place.
#
# Two consumers take this list: `shell.nix`, which puts it on PATH for an
# interactive shell and adds the things only the host needs (Godot, adb), and
# `scripts/fhs-shell.nix`, which puts it inside the glibc sandbox that
# `scripts/with-fhs.sh` runs the APK build in. Nothing else in the tree names a
# Nix package: a tool added here is available both ways.
ps: [
  # Java. `app/*.java` is compiled with javac against a platform android.jar and
  # the SDK's d8 turns the classes into the dex the template carries; the same
  # JDK runs app/PckPatch.java, which pulls the engine's compiled scripts back
  # out of a pack.
  ps.jdk17

  # The pack. apktool takes the Godot export template apart and reassembles it
  # around our dex, assets and rewritten manifest; zip and unzip do the same for
  # the game's own pack on the host side of a test.
  ps.apktool
  ps.unzip
  ps.zip

  # Engine library, per third_party/HOWTO.md: Godot's Android template is built
  # from source with SCons, which wants a Python and a configure-time pkg-config,
  # and the result is retargeted and checked with patchelf and file. cmake and
  # ninja are there for the dependencies SCons shells out to.
  ps.scons
  ps.cmake
  ps.ninja
  ps.python3
  ps.pkg-config
  ps.patchelf
  ps.file

  # Sonames the prebuilt SDK binaries expect to find. An FHS sandbox has only
  # what it is given, so a generic-glibc `d8` or `aapt2` that links zlib fails
  # here with a missing-library error rather than anything about the APK.
  ps.zlib
  ps.ncurses5
  ps.bzip2
  ps.lz4
  ps.gmp
  ps.mpfr
]
