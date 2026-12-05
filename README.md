# MONOMOON for Android

A port of **MONOMOON** (Kyyhkynen) to arm64 Android that runs the copy of the
game you own. The APK ships no game content: you pick your `MONOMOON.pck` (or the
Steam depot `MONOMOON.zip`) with the system file picker, the app patches it on
the device in about twenty seconds, and it launches.

Touch and gamepad both work. Saves, settings and the installed pack appear under
a Files-app sidebar item, so a phone save can be copied off and a desktop-era one
copied in.

```
pick MONOMOON.pck  ->  patch out Steam + wire up the phone fixes  ->  Godot 4.6.3
                                                                --main-pack
```

`AGENTS.md` holds the internals: how the patching works, why the trigger filter
exists, what the log lines mean, and the traps. Read it before editing anything.

## What you need

- arm64 Android 7.0 (API 24) or newer. No other ABI ships.
- A copy of the game you own: `MONOMOON.pck` or the depot `MONOMOON.zip`,
  Godot 4.5+ (pack format v3). Tested against the Steam builds 1.0.24 and
  1.0.33: the patches find what they rewrite by entry name, and both packs
  carry the entries and the GUIDE input contexts in the same shape.
- To build: a Nix-enabled machine and a custom engine library
  ([`third_party/HOWTO.md`](third_party/HOWTO.md)). `nix-shell` installs the
  rest — JDK 17, apktool, Godot 4.6, adb.

## Play

1. Install the APK (from the releases directory beside this tree, or build it
   below) and launch **MONOMOON**.
2. Press **Choose game file…** and pick `MONOMOON.pck`, or the whole
   `MONOMOON.zip`. The launcher copies, extracts, patches, verifies, deletes its
   copy and starts the game. Opening a pack from the Files app with *Open with*
   does the same thing.
3. Picking a newer pack later updates the install in place, and a port update
   refreshes an installed pack's patches on the next launch.

With a pack installed an icon tap draws no launcher at all: the black you get on
the way in is the empty window between the tap and the game's first frame. The
install screen is what you see when there is something to install, when a pack
was deleted while the app was away, or when you come back from the game.

The sidebar item shows three things: `gamedata/` (the patched pack — deleting it
is not destructive, the launcher just asks for one again), `SavedGames/` and
`Prefs/`. Those two are the game's own directories and stay live: edit a save on
the desktop, copy it back, the game picks it up.

## Controls

Everything is expressed in the game's own bindings, so the labels match the
in-world prompts. A real Bluetooth or USB gamepad needs nothing on screen; the
overlay covers what a pad does poorly here.

| Control | Sends | Does |
| --- | --- | --- |
| D-pad, bottom-left | `W A S D` | Move. The whole cross answers, and down is Interact too — the game binds both to `S` |
| Right stick / drag anywhere | relative mouse motion | Moon aim — deltas only, so speed follows deflection |
| Tap anywhere | left click | Menus |
| `A` | `Space` | Jump / accept |
| `RT` (held) | left mouse button held | Moon Interact; it only shines while held, so it cannot be a tap |
| `LT` | right mouse button | Inventory |
| `LB` / `RB` | `Q` / `E` | Previous / next item |
| `☾−` `☾+` | mouse wheel | Moon size (the game refuses to let this be rebound) |
| `❚❚` | `Escape` | Pause |
| `✕` (top-right) | — | Cycle the overlay: full → pinned few → only this button |
| `◎` (bottom-right corner) | — | Put the aim stick away when a drag is enough |
| pointer arrow | — | Ignore bare-screen gestures, for pad play or a thumb face-down |

Where you leave the overlay is where it starts next time. Those choices are
written to disk with the game's own writes rather than on every tap, and also
when you pause or quit; the only way to lose one is a hard kill within seconds of
changing it and before any save.

Quit is on the game's title menu and in Android's recents. The BACK button does
nothing on purpose: several handhelds send Start as BACK, and the engine treated
BACK as quit.

## Save data and backup

`SavedGames/` and `Prefs/` are what a backup carries — the installed pack, shader
cache and logs are re-installable, not yours. After a restore the launcher asks
for the pack again.

For `adb backup`, build with `./scripts/with-fhs.sh scripts/build-apk.sh
--adb-backup`; recent Android refuses `adb backup` on a sideloaded app targeting
SDK 31+ unless it is debuggable. Use that variant for save round-trips, not for
distributing.

That same variant answers `run-as`, which is the faster way to carry the two
directories by hand:

```sh
adb exec-out "run-as unofficial.android.monomoon tar -c -C \
  /data/data/unofficial.android.monomoon/files SavedGames Prefs" > saves.tar
adb push saves.tar /data/local/tmp/
adb shell "run-as unofficial.android.monomoon tar -x \
  -f /data/local/tmp/saves.tar -C /data/data/unofficial.android.monomoon/files"
```

A 1.0.24 save opened under a 1.0.33 pack, played and closed came back
byte-identical, `[meta] version="1.0.24"` included: the game did not migrate it,
so a save written by either build stays readable by the other as far as this port
has tested.

Achievements are the game's in-game list: nothing talks to Steam, and your Steam
cloud save is not consulted.

## Build

```sh
# once: the two build inputs live outside the source tree, in $MONOMOON_LOCAL
# (default ../monomoon-build). third_party/HOWTO.md builds the .so and says
# where the 4.6.3 export template comes from.
mkdir -p ../monomoon-build
cp <your-godot-build>/bin/libgodot.android.arm64-v8a.release.so ../monomoon-build/
cp <template-dir>/android_release.apk ../monomoon-build/

./scripts/with-fhs.sh scripts/build-apk.sh     # -> $MONOMOON_LOCAL/build/MONOMOON-<version>.apk
adb install -r ../monomoon-build/build/MONOMOON-*.apk
```

If you changed anything under `patch-src/`, rebuild the compiled scripts the pack
carries first — the engine compiles them, so this needs Godot 4.6 and a JDK:

```sh
nix-shell --run ./patch-src/build.sh           # -> assets/patch/*.gdc
```

`build-apk.sh` does not do this step. An APK built after editing a `.gd` without
it ships the old `.gdc`, boots, and behaves as though the edit were someone
else's; `md5sum assets/patch/*.gdc` before and after is the cheap check.

Signing uses `monomoon.keystore` in that same directory, creating one with a
throwaway key if it is absent. **Keep it**: a rebuild signed with a different key
cannot be installed over an existing install, which means uninstalling and losing
nothing but the installed pack — saves survive in the sidebar either way. Its
password is never in the repository: set `MONOMOON_KS_PASS`, or put it in
`monomoon.pass` beside the keystore (`chmod 600`). A keystore created by the
build gets a random password written there.

Tests, runnable without a device:

```sh
nix-shell --run scripts/test-guide.sh     # GUIDE input, headless engine
```

The suite runs twice on purpose: against this port's GUIDE patch, where all
five cases must pass, and against GUIDE's own tracker, where one case must fail —
that failure is the bug the patch exists for.

## Known issues

- The corrected mapping row is registered for the pads named in `JOYMAP_ROWS` in
  `patch-src/steam-stub/gg/scripts/game/steamworks.gd`, on by default; `adb shell setprop
  debug.monomoon.joymap 0` before launch leaves a pad on the engine's own row. Confirmed on
  the pad in daily use and on a synthetic one with the same device name: rest 0.086/0.098,
  squeeze 1.000, released again after, nothing latched. Any pad not named there gets whatever
  Godot's own database says about its name, which is how the phantom press arrived. What the
  engine decided is printed
  at connect twice over — `pad connected: … godot-axes …` from the port and
  `Mapping Android axis 17 to Godot axis 4` from Godot itself — so a new pad is a new
  row in that table, not new arithmetic.
- An update that changes the patch can fail its **first** launch with Godot's
  `Couldn't load project data at path "/". Is the .pck file missing?`: the launcher starts
  the game while the ~300 MB pack is still being re-derived and hands it no pack at all
  (`game start, packs=null`). Launching again works and nothing on disk is damaged — the
  pack is complete by then — but a player who sees it once will assume the install failed.
  Seen twice with `adb install -r` on 12-04. Unfixed.
- The screen stays on while the game runs, and the game does not pause itself on
  focus loss.
- A tap on empty screen can flash the Moon glow for a frame or two. The overlay
  sends mouse events to a game that reads a left click as Moon Interact in its
  mouse context; suppressing that would take menu taps and pointer aiming with
  it.
- Pushing the left stick down does not interact — only the dpad's down does. That
  is the game, not the port: the shipped `game_controller` mapping context binds
  `Interact` to JoyButton 12 (dpad down) and gives the left stick's axes to `Move`
  alone. The keyboard makes the opposite expectation feel obvious, because there
  `S` is bound to `Move` *and* to `Interact` and so down and interact are the same
  key. The port rewrites nothing about a pad at all, so a pad behaves on a handheld
  exactly as it does on a desktop; menus work with the stick because
  Godot's own `ui_down` is a separate mapping the game never consults.
- A trigger that does not return to zero is a mapping problem, not a filtering
  problem. Godot numbers a pad's axes by position in its own sorted list, then runs
  each value through the mapping row it chose for that pad — and the row it ships for
  this one describes a signed half-axis (`lefttrigger:+a4`) that its unsigned trigger
  is not, so a released trigger reaches the game at -0.83 and the game, which decides
  with `abs()`, reads a press. The port removes that row and registers the same row
  again with the `+` off (`Input.remove_joy_mapping` then `Input.add_joy_mapping`;
  adding without removing changes nothing, because a pad resolves to the first row
  that carries its uid). The pad's own resting 0.086 is then under the game's 0.2
  threshold and reads released, as it should — measured on a synthetic pad carrying
  the same device name, squeeze included: 0.086 at rest, 1.000 held, 0.098 and
  released again after. Two GUIDE-side guards are still in the tracker — a negative
  trigger reads released, an axis parked at its own resting value reads released — each
  logging once. The first has not fired since the mapping fix on this pad; the second
  still fires once an axis per launch and stays for the sake of a pad that rests *past*
  the game's 0.2 threshold, which no mapping can rescue.
- The television path has never seen a television; it has seen a handheld that
  answered the TV question wrongly, so the touchscreen now wins that argument and
  all three inputs are logged.

## Diagnosing

```sh
adb logcat -d | grep -aE "MMono|MMonoPad|GodotInputHandler" > pad-report.txt
adb shell getprop | grep monomoon >> pad-report.txt
```

`debug.monomoon.joymap 0` puts a pad back on the engine's own mapping row, which separates
the port from the hardware; it is on otherwise.
`debug.monomoon.trace 1` prints what the game decides once a second and
`debug.monomoon.metrics 1` what the pad machinery costs. Include the second line above
with any report: these properties survive an app update, so a device walked through one
during an earlier investigation is still running that behaviour. `AGENTS.md`
explains every line you will find there.

## How this was made

This port was done with **Qwen 3.8 Flash Next** running on a local server: the
Java, the patch sources, the build scripts and this write-up all came from it. No
cloud AI service was used to create it.

## Licensing

You must own MONOMOON to use this. The APK ships no game content, and the two
edited GUIDE mapping resources are read out of your own pack at install time —
which is also why they cannot be pre-built here: their exported paths embed a
hash from the developer's machine. Everything written for the port — the Java,
the patch sources, the scripts — is yours to do with as you like.

Godot (MIT) and the Android NDK runtime it links are redistributable with
attribution preserved; `third_party/HOWTO.md` covers building the engine binary.
GUIDE (<https://github.com/godotneers/G.U.I.D.E>, MIT) ships in the game, and the
one patched file keeps its authorship noted.
