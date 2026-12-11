# Working notes for the MONOMOON Android port

For whoever edits this next. `README.md` is the player-facing page; this file is
the parts of the port that are easy to get wrong and hard to rediscover. The
per-version narrative is deliberately not here — it is in `git log`, and in
earlier revisions of `README.md` (`git show <rev>:README.md`).

## Conventions this repo keeps

- **No secrets in the tree.** No passphrase, keystore, serial, account name or
  path under a user's home directory. The signing key and its password live in
  `$MONOMOON_LOCAL`: password from `MONOMOON_KS_PASS`, or a `monomoon.pass` file
  beside the keystore (`0600`). A keystore created by the build gets a random
  password written to that file. An empty password is only ever what an
  *explicitly* empty `MONOMOON_KS_PASS` says, never a silent default.
- **No end-user device names.** Write *a LineageOS phone*, *an Android gaming
  handheld*, *a dev-unlock phone*. Generic names that are part of the problem —
  `Xbox Wireless Controller`, `8BitDo Pro 2`, `Default Android Gamepad` — stay,
  because those are entries in Godot's mapping database, not our hardware.
  Numbers measured on a device stay with the measurement; the device's model is
  not part of the evidence.
- Comments say *why*, with the number that decided it. Commit messages are
  imperative, one decision each, with the reasoning and what was measured.
- Verification is the narrowest thing that covers the change; the user's report
  of a failure is ground truth, not a claim to re-test.

## Hard constraints

- The APK contains no game content. The player picks their own pack; nothing
  here is redistributable as a game.
- `arm64-v8a` only; Android 7.0 / API 24 minimum, and `scripts/check-api.sh` is
  what makes that claim true rather than aspirational (see The API floor).
- Pack must be Godot 4.5+ (pack format v3). The engine library is Godot 4.6.3
  built with `disable_path_overrides=no`, or `--main-pack` is ignored and a pack
  that is not baked into the APK cannot be started (`third_party/HOWTO.md`).
- `project.binary` is never touched. The game ships a 640×352 viewport with
  integer scaling; on a phone surface that factor (×3) is what keeps the pixel
  art legible, and forcing a 1920×1080 viewport drops it to 1.
- Anything edited under `patch-src/` must be recompiled before a build:
  `nix-shell --run ./patch-src/build.sh` → `assets/patch/*.gdc`.
  `build-apk.sh` does not do it, and an APK built without it ships the old
  `.gdc` and behaves as though the edit were someone else's. `md5sum
  assets/patch/*.gdc` before and after is the cheap confirmation.

## The API floor

The manifest claims Android 7.0 / API 24 — Godot's own template claims the same, so
the port did not pick that number lightly — and nothing in the build could tell
whether the code honoured it. `build-apk.sh` compiles with
`-bootclasspath platforms/android-35/android.jar`, which contains every API the
machine has, and `d8 --min-api 24` only picks the dex version and the desugaring
set; neither one looks at which framework members the source calls. So 0.6.0 shipped
`Files.readAllBytes(Path.of(dataFile))` in `PckPatch.patch` — `java.nio.file` is API
26, `Path.of` is API 34 — and an Android 13 Poco X3 Pro died on `NoSuchMethodError`
on the install thread before it could draw anything (issue-1). The device that gets
tested here is API 36, so no local run could ever have shown it.

`scripts/check-api.sh` closes that gap with the table the SDK already ships for
lint, `platforms/*/data/api-versions.xml`, and it runs as a build step after javac.
It reads the members out of the compiled `.class` files with `javap` rather than out
of the source, because the source lies in small ways: `Button.setEnabled` is declared
on `View`, `InputStream.close` is inherited by everything, `MotionEvent.getSource`
comes from `InputEvent`, and the database records each at its real declaring class —
so the walk goes up `<extends>` and `<implements>` and takes the level of wherever
the member actually lives. A member newer than the floor fails the build unless
`scripts/api-floor.txt` names it with the version test that keeps it out of reach,
which turns "is this guarded?" into something a reviewer can read in one place. One
entry is reported as unknown and cannot be resolved: `StringBuilder.setLength` lives
on libcore's `AbstractStringBuilder`, which the database does not list at all; the
class is `since 1`, so it is safe, but the script cannot prove it and says so.

The first run found nine members above the floor, and only the two predictive-back
calls had a guard. The six `WindowInsetsController` calls in `goFullscreen()` —
API 30 — were reached from `onGodotMainLoopStarted` through a `postDelayed` on
**every** Android version, which is a second startup crash 300 ms behind the first,
waiting for anything running 7 through 10 as soon as the install path was fixed
underneath it. They are now behind `SDK_INT >= 30`, with the pre-30 path taking the
immersive-sticky `systemUiVisibility` flags and, on 28 and 29, the cutout mode
through `WindowManager.LayoutParams`. That fallback is the one part of this fix no
hardware here can verify: the engine library is arm64-only, so an x86_64 emulator
cannot install the APK at all, and the test device is API 36.

Two things worth remembering when touching this area:

- **A `java.nio.file` import in `app/` is a bug on its own terms**, not just
  `Path.of`. `File.toPath()` is API 26 too, so the `Files.readAllBytes(f.toPath())`
  form that dodges `Path.of` is no safer at the 24 floor. `PckPatch.readAll(File)`
  is the port's answer: `DataInputStream.readFully` over a `FileInputStream`, API 1,
  and it treats a short read as an error, because half a patch asset spliced into a
  pack is worse than no pack. `PckPatch` has no Android dependency, so the two
  readers can be run against the same pack on the host JDK and compared byte for
  byte — which is how this change was verified: `patch` and `replaceInPlace` both
  produced identical bytes from the same `MONOMOON.pck` and the same specs.
- **A newer API behind a `try { … } catch (Throwable)` is not a guard worth
  trusting**, even though it is what keeps `sendWheel` from killing the process: the
  wheel silently stops working and nothing in the log says which Android decided
  that. `Build.VERSION.SDK_INT` at the top of the method is the shape that documents
  itself, and the shape `api-floor.txt` can cite.

## Where things live

`scripts/local.sh` names the machine half of the build (`$MONOMOON_LOCAL`,
default `../monomoon-build`): the engine `.so`, the export template APK,
`monomoon.keystore` and its `.pass`, the `--adb-backup` inputs, the FHS caches
and `build/` output. The repository is source only.

Released APKs go in `../monomoon-android-unofficial-releases/` as
`monomoon-android-unofficial-<version>.apk`, with `SHA256SUMS` regenerated
(`sha256sum *.apk > SHA256SUMS`). Rebuilds are **not** byte-identical —
`apktool b` writes zip timestamps — so compare packaging by entry list and
CRC-32 (`unzip -v … | awk '{print $1,$7,$8}' | sort`), not by digest.

Version comes from `VERSION`; the build stamps `versionName` and a derived
`versionCode` (`0.1.0` → 100, `1.0.0` → 10000) because the template ships none.
**Every change bumps `VERSION`** — behaviour, overlay layout, a patched script, a
doc line a player would notice — in the same commit as the change, because the
installed number is the only thing a reporter and a support thread have to agree
on, and a fix that lands under a version somebody already installed cannot be
told apart from the build it replaced. Patch digit by default; minor when a
release adds a control or a capability. The APK is then rebuilt from the bumped
`VERSION` (a re-tag of an already-published number is not a release) and copied to
the release directory above, replacing nothing that is already there.

## Commands

```sh
nix-shell                                   # JDK 17, apktool, Godot 4.6, adb
nix-shell --run scripts/test-guide.sh       # headless engine against real GUIDE, cases A-E
nix-shell --run ./patch-src/build.sh        # .gd -> assets/patch/*.gdc
./scripts/with-fhs.sh scripts/build-apk.sh [--adb-backup]
./scripts/check-api.sh                      # nothing called past the API floor (runs in the build)
./scripts/build-fakepad.sh                  # NDK-built uinput pad, see below
```

`test-guide.sh` runs its suite twice, and only the first run is a gate: the port's
tracker must pass cases A-E, then the same suite runs against GUIDE's own tracker,
where case B must **fail** — that failure is the bug the patch exists for. A green
second run means the harness stopped loading the upstream addon, not that
something improved.

The APK build runs inside a glibc sandbox because the Android build-tools are
generic-glibc binaries and a Nix-only userland cannot exec them.
`scripts/dev-packages.nix` is the one package list; `fhs-shell.nix` builds the
sandbox from it and `dev-paths.nix` prints the `PATH`/`LD_LIBRARY_PATH` that
`with-fhs.sh` exports inside it. `buildFHSEnv` does **not** put its `extraPkgs`
on the sandbox's PATH — it symlinks its tree into the chroot entry by entry and
keeps what already exists, and `/bin`, `/usr`, `/etc` exist — hence the
injection. Do not cache that answer in a symlink farm or link: it goes stale
against the store path the sandbox is already using.

## Installing a pack

`MMonoInstaller` copies or unzips the pack, then `PckPatch` rewrites its
directory so five entries point at payloads appended to the file. Three are
compiled replacements shipped in the APK; two are GUIDE's device profiles read
back out of the pack and edited in place (`ResDeviceSwitch`), so the APK carries
no game data. The remaining ~280 MB is copied byte-for-byte and never parsed.

| Entry | Why |
| --- | --- |
| `gg/scripts/game/steamworks.gdc` | Steam autoload replaced with a no-op that keeps the members other scripts read — the depot ships no Android `godotsteam`, so the real one fails at boot. Its `_process` also publishes what the engine reads for the two trigger axes to `user://mm_trig`, and refreshes GUIDE's axis table from the engine. |
| `…/steam_achievements_controller.gdc` | Same reason one level up: builds the in-game achievement list instead of asking Steam. |
| `addons/guide/guide_input_tracker.gdc` | GUIDE forwards input from `_unhandled_input`, which only sees what no Control wanted — keys never arrive, so keyboard bindings stay dead. The patch takes keys in `_input`. |
| `global_keyboard_and_mouse.res`, `global_controller.res` | Edited in place: four device flags false in the controller profile, `touch=true` in the keyboard one. Stock GUIDE only ever selects keyboard-and-mouse, because it distinguishes a real gamepad from mouse events and a phone enumerates neither; the edited pair lets the first touch switch the game into its controller profile, so prompts, cursor and rebinding pages are the pad's. |

An installed pack keeps whichever patches were applied to it, so `launchGame`
runs `MMonoInstaller.refreshPatches` first: each shipped `.gdc` is compared with
the md5 the pack stores for that entry and only differing ones are rewritten,
with `PckPatch.replaceInPlace` — payloads appended after the data blob, the new
directory appended after them, one 8-byte edit to the header's directory
pointer. Both directories are valid at every point in that sequence, so a power
cut costs a few kilobytes of dead weight rather than the game, and the pack is
never copied. A current pack costs one directory read.

## Input model

- The overlay is one `View` that hit-tests every pointer itself. A `ViewGroup`
  gives a gesture to the first child that claims it, which would starve the
  second finger resting on the aim area — MONOMOON moves with one thumb and
  aims with the other.
- Injected `KeyEvent`s must carry a **Linux evdev scan code**: Android derives
  the *physical* keycode from it and GUIDE reads only `physical_keycode`. Scan
  code 0 reads as "no key" and every keyboard-authored binding stays dead.
  `MMonoApp.scanCode` maps what the overlay uses.
- Aim sends **relative deltas** only. A cursor-positioned hover hands the Moon
  axis the whole jump from wherever the cursor last was, which reads as the moon
  teleporting across the room.
- Touch slop is not uniform: most circles reach 20% past their drawn edge, the
  D-pad arms deliberately opt out (drawn edge, like a physical cross, so they
  can sit 5dp apart), and the aim-stick toggle draws 32dp and hits at 48dp. A
  button cannot be packed closer than a fifth of its own diameter without its
  neighbour's hit area swallowing it.
- The cross is anchored as one piece, measured **up** from the bottom 121dp line
  that the side arms sit on. Measuring the up arm down from the top
  landed one arm-spacing above that line on a 20:9 420dpi panel and stranded it
  380px too high on a 16:9 320dpi one. Drawing and hit area come from the same
  coordinates, so a mis-anchored arm mis-aims the target as well as the ink;
  nothing logs it — read the `Control` entry's margins and size plus a screenshot.
- A real mouse is handed to the engine, not routed through the overlay:
  `onTouchEvent` returns false when the source **is** `SOURCE_MOUSE` (an `&`
  test would also catch a finger, because `SOURCE_TOUCHSCREEN` shares the
  pointer-class bit). This matters because Godot decides "mouse" from source and
  tool type and never reads `getActionButton()`, so `ACTION_BUTTON_PRESS` is
  dropped and only the pressed `ACTION_DOWN/MOVE/UP` stream can say a button is
  *held* — which Moon Interact is. The three toggles stay clickable.
- `MMonoApp.isTelevision` asks about the **touchscreen first**; only a touchless
  device that then reports leanback or a television uiMode loses the overlay. A
  handheld once answered the TV question yes and shipped with no controls at
  all. Nothing in the decision reads input devices, so a connected pad can never
  hide the overlay.
- BACK is inert on purpose. Several handhelds send Start as `KEYCODE_BACK`, and
  the engine treated BACK as quit: the report was "crashes whenever I press
  start in game" with no exception, no signal and no tombstone. Quit lives on the
  game's title menu and in Android's recents.
- Overlay options are written **with the game's writes**, not on tap:
  `MMonoSaveWatch` walks `user://SavedGames` and `user://Prefs` once a second on
  its own thread (~0.7 ms per walk) and announces a save after two quiet seconds
  (15 s ceiling), which flushes `shared_prefs/controls.xml`; pause and the
  in-game Quit flush too. `controls.xml` is outside both watched roots and
  `mm_*`/dot-files are skipped by name, so the flush cannot wake the watcher.
  Cost: a toggle changed since the last save is lost only if the process dies
  without a pause.

## Laying the controls out by hand

The title screen carries the word "edit" in the bottom-left corner, drawn at 9dp inside the same
32dp circle the corner toggles use. Pressing it dims the game behind a scrim, prints one sentence,
and lets a thumb drag any game control anywhere; the word becomes "save" - press to leave with
the arrangement kept, hold it (the platform's own long-press timeout) to put everything back where
this build anchors it. Both faces are typed at 9dp rather than drawn, which is what let the drawn
pencil, the drawn floppy and the stroked `Paint` they needed go away: the hint sentence names the
button anyway, so the icon was only ever costing legibility. What cost measurement:

- **Only the engine can tell that the screen is a title screen.** The overlay is a `View` glued
  over one opaque Godot surface; GDScript is the half with a scene tree. So `steamworks.gd` looks
  for a node carrying the `main_menu.gd` script - a script path rather than a node name, because a
  name is whatever an author called a thing and the script is what makes the thing what it is -
  depth-capped at 4 nodes and re-examined at most every 250 ms, marked stale by `tree_changed`
  because the game swaps menus by adding and removing nodes instead of changing scenes. The answer
  crosses to Java through `MMonoPadState.menu()`, which `MMonoApp` hops onto the view's thread; a
  listener registered late is told the current answer, so the overlay cannot miss a screen it
  boots into. Verified on device: `MMonoPad title: false (scene=Intro)` then `true
  (scene=MainMenu)`, and `false (scene=<none>)` once the slot chooser has replaced the menu - the
  door is absent there and in the world, which is the spec, and Back brings it.
- **The overlay's own buttons stay put**: ✕, the pointer arrow, the aim-stick toggle and the
  "edit" word are how the editor is left and how a cluster that was hidden comes back, so dragging
  them would trap the player. The cross moves as one piece because four arms anchored separately
  drag into a cross with an arm missing; the existing four-control `group` is what `moveBy` shifts,
  so drawing and hit testing stay the single code path they were.
- **A drag has to mark the options dirty.** `flushUi()` writes only when `uiDirty` says something
  changed, and every toggle sets it through `saveUi()`. A drag that moved margins without that call
  looked flawless on the glass, wrote nothing, and the control was back in its corner after a
  relaunch - the failure is invisible until the process dies. `moveBy` calls `saveUi()` and the
  lift flushes, so a moved control survives a force-stop (measured: dragged to (567,449), still
  there after `am force-stop` and a fresh start).
- **A placed control drops the automatic corner** Jump used to slide into, because `pin()` records
  the margin the player left it at and the anchoring code already consults that flag. The hold on
  "save" clears the flag for every control and writes the emptied option back.

## Trigger rest

Moon Interact is a GUIDE binding on `JOY_AXIS_TRIGGER_RIGHT`, a
`GUIDETriggerPressed` at `actuation_threshold = 0.2` (axis 5 is right, 4 left).
`TRIGGER_ISSUES.md` holds the week those two numbers cost and the route this repo has
since abandoned; **`TRIGGER_EXPERIMENTS.md` is the current account** and holds the
measured facts, the prior art and the reasoning. What the port does now, in one paragraph:

Godot takes each pad's axis list positionally (`GodotInputHandler.onInputDeviceAdded`:
MotionRanges with a joystick or gamepad source, hats dropped, deduped, **sorted by Android
axis number**, position *i* forwarded as Godot axis *i*) and then runs the values through the
mapping its built-in database selected - the uid being the hex of the first sixteen characters
of the device *name*, since Android hands over no GUID. This pad ("Xbox Wireless Controller",
uid `58626f7820576972656c65737320436f`) matches the engine's `Xbox Series X Controller` row,
whose `lefttrigger:+a4,righttrigger:+a5` says "signed axis, take the positive half", which the
engine applies as `2v - 1`. The pad's `LTRIGGER`/`RTRIGGER` are unsigned `min=0.000 max=1.000`
and rest at 22 and 25 counts, so its released trigger arrives at **-0.83 / -0.80**, GUIDE's
`abs()` clears 0.2 with it, and MONOMOON latches that edge. The axis was always the right one -
the engine's own connect log says `Mapping Android axis 17 to Godot axis 4` - the *mapping* was
wrong about its units.

The fix is therefore in the mapping layer, which is the engine's own mechanism for exactly this.
The engine's row for that uid, read out of the shipped `libgodot` with `strings`, ends its two
triggers in `+a4`/`+a5`; `_apply_joy_mapping` drops that row and registers it again with the `+`
off and nothing else changed - name included, because `_set_joypad_mapping` renames the pad to
the row's name and the port's own tables are keyed by name:

```gdscript
Input.remove_joy_mapping(uid)
Input.add_joy_mapping("58626f7820576972656c65737320436f,Xbox Series X Controller,a:b0,…,"
	+ "lefttrigger:a4,righttrigger:a5,platform:Android,", true)
```

`remove` first is not decoration: `Input::add_joy_mapping` **appends** to `map_db` and a pad
resolves to the *first* row carrying its uid, so adding alone leaves the built-in row in front and
changes nothing - measured, with the registration line in the log and the pad still reading -0.80
at rest. On by default, with `debug.monomoon.joymap 0` putting a pad back on the engine's own row
for a field report. Measured both ways: on a uinput pad with the same name
(`scripts/fakepad.c --layout xbox --trigs LT:22,RT:25 --press RT:255`) rest passes through at
0.086/0.098, a squeeze reaches `1.000` and GUIDE's value with it, and the release comes back to
`0.098` with GUIDE at `0.000`; on the pad in daily use the same two launches give
`rest: … axis=5 rest=0.10 travel=0.00..0.98`, `mover: dev=0 axis=5 … returns to 0.0` and
`latches=0` across every one of 392 trace samples, with `MMonoPad floor:` never printed - no
negative trigger value exists any more. Nothing else rewrites a pad value on the way to the
engine any more:
`MMonoPadTable`, `MMonoPadMap`, the convention ladder, the squeeze probe, the per-slot
null tuner and the axis pin are all deleted, and `dispatchGenericMotionEvent` passes pad events
through untouched.

**Read `TRIGGER_ISSUES.md` before changing anything in this section.** It holds the
measured facts behind it — the raw `getevent` rest values, the arithmetic that pins the
rescale, GUIDE's `abs()` comparison, the four defects that turned one pad's resting
offset into a week of repeat reports, and the log lines that identify each one — so a
diagnosis starts from numbers instead of from a fresh guess.

**A stuck control is not automatically this fault.** The floor that fixes the sign shipped first and
the moon stayed lit: GUIDE also latches its key and mouse-button tables out of *events*, so a
synthesized press whose release is lost - pause, focus loss, a claimed event - holds an action for
the session, and a binding's `value_bool` is shared across contexts, so a *keyboard* binding holding
it makes the *controller* one read actuated with its axis at rest. `debug.monomoon.trace 1` prints
GUIDE's tables, the engine's and the port's own hold book next to each other and names the input
resource holding each actuated action; the same ledger carries the numbers and the invariants
(`_release_phantom_inputs`, `_sync_any_row`, `MMonoPadState.pointerButtons`).

What is left of the port's arithmetic on the trigger axes is two gates in the autoload, each of
which logs once: `_allowed_axis_value` raises a negative trigger reading to 0.0
(`MMonoPad floor:`) because GUIDE decides with `abs()`, and reads an axis sitting at its own
learned resting value as released (`MMonoPad null:`) because this pad's `flat` is 0 and its pots
rest at 0.09 rather than at 0. They change what GUIDE makes of a value, not what the engine reads
from the pad, and since the mapping fix they have been measured apart. `floor:` has not printed
once: with the row corrected no negative trigger value exists on this pad, so its only remaining
customer is a pad whose trigger slot really does hold a signed stick parked at -1. `null:` prints
once per axis per launch, at the learned rest, and here it has nothing to do - 0.086 against the
game's own 0.2 - but a pad that rests *past* 0.2 (0.21 and 0.24 have both been traced on one
handheld) actuates at rest through any correct mapping, and there the gate is the only thing
between the player and a held control. So neither goes on this pad's evidence alone.

`app/MMonoPadState.java` is the one object the two halves talk to, and it now holds only what a
run decides, never what a pad is: the `debug.monomoon.metrics`, `.trace` and `.joymap` switches
(an Android system property is invisible to GDScript, so GDScript asks) and the mouse buttons the
touch overlay is holding on purpose. `JavaClassWrapper` is how the engine reaches it: an
Android-only singleton whose bare name GDScript would resolve at parse time, so the autoload asks
`Engine` for it rather than naming it in source — one script for the device and for the desktop
engine the regression suite runs on. A run prints which channel it got, once
(`MMonoPad channel: …`).

GUIDE keeps its own copy of the axis table and learns only from events it is
handed, so a pad event claimed upstream — or a focus loss, since GUIDE's
`focus_lost()` clears keys but not axes — leaves an action actuated forever. The
patched tracker takes joypad motion and buttons in `_input` (mouse and touch stay
late on purpose: a click a UI button consumed must not also fire interact), the
autoload refreshes `_joy_axes` from `Input.get_joy_axis` every frame, and a
watchdog releases anything GUIDE still held ten frames after the engine let go.
The refresh runs first, so `MMonoPad shadow released` now means the divergence
came back *after* the refresh. The refresh can release a phantom; it can never
create an actuation.

## Diagnostics

Shipped logging is milestone-only: 0 lines per minute of play, one per event.

| Line | Meaning |
| --- | --- |
| `pad connected/added/changed: <pad> … godot-axes 0=X[…] 1=Y[…] …` | the pad's own axis list in the order Godot numbers it, from `InputDevice.getMotionRanges()`; the ranks are what a mapping row binds |
| `pad …: triggers at godot axis 6/7 …` | where `AXIS_LTRIGGER`/`AXIS_RTRIGGER` land in the app's enumeration of that list, said next to where the engine's row for the name points |
| `pad rest pulsed: …` | what the engine was told before its own `0.0` seed |
| `GodotInputHandler: - Mapping Android axis 17 to Godot axis 4` | the engine's own verdict on the same question, printed by the engine; compare it with the line above rather than reasoning about it |
| `MMonoPad joyaxes: dev=… guid=… resting 0=… 5=…` | every axis as the engine reads it, once per pad name; `guid` is the uid a mapping row must carry |
| `MMonoPad joybind: ctx=… action=… kind=joy_axis_1d ji=-1 axis=5 trigger=guide_trigger_pressed(0.2)` | what the game actually binds, read off G.U.I.D.E once per run |
| `MMonoPad joymap: … registering <row>` | the mapping fix applied, and the row that replaced the engine's |
| `MMonoPad rest: … axis=… rest=… travel=…` | the same answer from inside the game. Read `travel` before believing `rest`: the kernel drops a repeated absolute value, so a trigger nobody has touched yet reports a travel of `0.00..0.00` |
| `MMonoPad mover: dev=… axis=… base=… now=…` | an engine axis left its first-seen value, and came back: which control a finger actually moves |
| `MMonoPad floor:` / `MMonoPad null:` | one of the two GUIDE gates fired, logging once per axis. Since the mapping fix `floor:` has not printed on the pad in daily use; `null:` prints once per axis per launch at its learned rest |
| `MMonoPad shadow released …` | the only pad line that fires during play |
| `game wrote <file> (N files)` / `control options written` | the save watch and the overlay flush |
| `save watch: watching SavedGames(…) Prefs(…)` | at startup, with each file's age — the only way to tell from a log whether the port's idea of this game's save locations matches the game's |

```sh
adb logcat -d | grep -aE "MMono|MMonoPad|GodotInputHandler" > pad-report.txt
adb shell getprop | grep monomoon >> pad-report.txt
```

Four switches, all read once per process by `MMonoPadState` (a property set after launch
does not affect the running game, and an app update does not clear one — only a reboot does,
so a report has to show the `getprop` lines above):

- `debug.monomoon.joymap` controls the corrected mapping row for the pads named in `JOYMAP_ROWS`.
  It ships **on**: only `0` or `false`, set before launch, leaves a pad on the engine's own row,
  which is how a report is read against the unpatched behaviour. `MMonoPad joymap: … registering …`
  in the log is the row being in force.
- `debug.monomoon.trace 1` prints once a second what the game *decides* — GUIDE's value, the
  engine's value, the actions' own bools, GUIDE's tables and the port's hold book next to each
  other.
- `debug.monomoon.metrics 1` adds one line a minute per side: the engine's `sync:` / `mirror:`
  counts. The engine learns both decisions from `MMonoPadState`, because GDScript cannot read a
  system property and the marker files that used to carry those answers are gone. `mirror:`
  answers whether GUIDE mirrors its actions into Godot's own action system — on the shipped pack
  it mirrors none of the 40 mappings across six contexts, so the same lines print GUIDE's value
  beside the engine's with the threshold and the settled bool.
- `debug.monomoon.stretch integer|fractional` forces the screen fit and is the only way to see
  both behaviours on one device without a rebuild. The pack ships `scale_mode="integer"` on a
  640×352 base; that is what keeps the art crisp where the panel height is a near multiple of 352
  (1080 → 3× = 1056, a 12px bar) and what wastes a fifth of a 960-tall panel (2× = 704). The
  default rule lives GDScript-side in `steamworks.gd`: keep integer while the bar is under
  `STRETCH_BAR` (10%) of the panel height, otherwise set the root window's
  `content_scale_stretch` to `FRACTIONAL`. That property is the knob, not `content_scale_factor` —
  under integer scaling the engine floors the factor and uses it only as a divisor of the render
  resolution, so a fractional factor written there is rounded back to the same bars. The pack
  carries no `display/window/stretch/aspect`, so the engine's default `keep` governs: fractional
  fills the height and leaves the aspect's own pillarbox (198px each side at 2142×960), which no
  scale mode removes. Both answers print as `MMonoPad stretch:` at first frame and on any resize
  — a launch normally prints it twice, because the window's first measure on Android predates the
  cutout and inset settle (2282×943 on the Saga, 137px short of the panel) and the fit follows the
  size it is given; the correction lands tens of milliseconds later, while the game is still
  fading in, so the last line is the one that describes the panel. Waiting a frame for the size to
  repeat does not help: the pre-settle measure survives several frames.
  Both were measured twice: on the 4.6.3 engine in a harness project (`y 12..1067` against
  `y 0..959`), and on the Saga, where a screenshot shows 12px of black above and below the game at
  the panel's own 1080 and none at all once the fit goes fractional. `adb shell wm size 960x2142`,
  reset afterwards with `wm size reset`, reproduces the short panel on any 1080-tall device
  without borrowing a Pixel. The forced answer reaches GDScript through
  `MMonoPadState.stretchMode()` (1 integer, 2 fractional, 0 unset) because a system property is
  invisible to the engine.
- `debug.monomoon.dualscreen` decides what the lower panel of a dual-screen handheld does:
  unset or `1` makes it a Moon trackpad (`1` also lets it land on a second display bigger
  than the game panel), `0` takes the feature away entirely, and `sim` builds a panel out of
  a virtual display on a machine that has only one, writing what it drew to
  `Android/data/unofficial.android.monomoon/files/second-panel.png` twice a second. The
  trackpad prints `MMonoPad2 trackpad on #<id> …` when the window goes up and, with
  `debug.monomoon.metrics` set, one `drag x,y` line a quarter second carrying the panel
  pixels the thumb moved since the last one.

Deeper instrumentation is a checkout away, not a rewrite: an earlier revision of this
tree (`git log -S "pad trace"`) still has `pad trace`, `MMonoPad joy:` and
`MMonoPad act:`.
`patch-src/guide-tracker/probe.gd` runs the action probe headlessly against a real
GUIDE, which is what `scripts/test-guide.sh` does, so most questions settle
without a phone. A pad layout nobody owns can be conjured instead:
`scripts/build-fakepad.sh` compiles `scripts/fakepad.c` with the NDK and pushes it;
run as the adb shell user (in `uhid` on a dev unlock, no root) it creates a uinput
pad with either `--layout standard` (signed `RZ` landing in the sorted slot the
game reads) or `--layout xbox` (named so Godot rescales it, resting at 0.09).
Start the pad before launching and keep the game focused — a paused activity does
not tick, which from the log looks exactly like a patch that was never installed.

A wired pad occupying the only USB port makes its own report impossible: Bluetooth
frees the port, and the same capture then works during play.

## The second panel

Dual-screen handhelds (Ayn Thor, Anbernic RG DS, Retroid DS) show their lower screen to
Android as a second `Display`, and the lower one is the panel that carries
`FLAG_PRESENTATION`. That settles the architecture before any choice is made: the Activity
lives on the default display and `Presentation` refuses it there
(`InvalidDisplayException`), while the second panel takes a `Presentation` — and touch
reaches a Presentation window on it (measured on the Thor by another project's swap button,
and here by `adb shell input -d <display> swipe`). The code is `MMonoSecondScreen`.

The lower window is a **trackpad for the Moon**: the game's own Moon art, desaturated and
dimmed, a fifth of the panel, ringed by four arrow marks pointing out at the cardinal
directions — with drags on it going out through `sendRelative`, the same call the overlay's
right stick makes, so the Moon answers at the same rate from either surface and the engine
never learns a second screen exists. The window is `FLAG_NOT_FOCUSABLE`: keys, pads and back
stay with the game above it. There is deliberately no frame around the panel — a drawn edge
was tried, and the black of a dead panel says the same thing for free.

- **Which display** — `getDisplays(DISPLAY_CATEGORY_PRESENTATION)`, dropping the default
  display and anything `STATE_OFF`, and taking the smallest of what is left. A display
  *bigger* than the game panel is refused, because that reads as a docked monitor, which has
  no touchscreen to drag on: a second panel is the smaller screen bolted to the same body.
  `debug.monomoon.dualscreen 1` drops that rule for a report that says otherwise.
- **The art** — `assets/moon/trackpad-moon.png`: the game's Moon graphic with its dark teal
  field keyed to true black (red channel under 40; the field sits at r=7 and the Moon's two
  colours at r=68 and 255, so the cut cannot take a chip out of the shape), cropped to the
  crescent's own box because the art ships inside a margin. `assets/moon/arrow.png` is a
  supplied mark that points **west** with its apex in the first column at mid-height; the pad
  wants it pointing away from the Moon, so it is mirrored once at load and the repository
  keeps the art exactly as it came. Both go into the APK at `assets/moon/` and are read
  through `AssetManager` — not resources, which would mean patching the template's resource
  table for two bitmaps.
- **Sizing** — `MOON_FILL` of `min(width, height)`, so the moon is never more than a fifth of
  the panel either way whatever shape the panel turns out to be. The marks are sized in
  fractions of the *moon* (`ARROW_LEN`, `ARROW_GAP`), because a ring that scales with the
  graphic keeps its relationship to it; the gap is measured to the mark's **tail**, not its
  tip — measured to the tip, a long arrow runs through the Moon into the mark opposite and
  the whole thing reads as a starburst — and it is wide (0.80 of the moon, 173px at the
  default fill on a 1080-wide panel) because a mark standing close enough to touch the
  crescent reads as part of its outline. Everything is drawn with bitmap filtering off, seven
  flat colours of pixel art turn to mush otherwise, and `ColorMatrix.setSaturation(0)` does
  the greyscale at draw time rather than in the shipped art, so the APK keeps the graphic the
  game uses and the colour is one line away.
- **Marks are dimmer than the Moon** — `MARK_ALPHA` against `MOON_ALPHA`, so the Moon stays
  the brightest thing on the panel. Both are alpha over black, so a capture of the panel
  reports the real thing: 64/255 and 48/255.
- **Lifecycle** — a `DisplayListener` re-picks on add/remove/change, `onPause` dismisses and
  `onResume` re-shows (a `show()` attempted while paused is a `BadTokenException` in someone's
  log), and a panel that vanished between the pick and the `show()` is caught and logged:
  losing a screen is not a reason to lose a save.

### Clicking from the panel

Aiming is only half of what a thumb does, so the panel also presses the game's **Moon
Interact** — the mouse click / R2 that lights the Moon and grabs. The rules are
[libinput's](https://wayland.freedesktop.org/libinput/doc/latest/tapping.html), taken from
`evdev-mt-touchpad-tap.c` and not from a summary of it, because a thumb that has used a
trackpad already knows when it clicked and a panel with invented gestures is a panel that
mis-clicks. `MMonoPadGestures` holds all of it.

- **The machine is Android-free on purpose** — `MMonoPadGestures` imports nothing and takes
  `(pointer id, x, y, now)`. That is what makes it testable: `adb shell input` is
  single-pointer and cannot express the one gesture this feature is mostly about (a thumb in
  the strip and a finger aiming), so the rules are proven on a host with `javac` and a list
  of timestamps, and only their Android wrapper is proven on a device.
- **A finger that arrives and stays never clicks** — libinput's `HOLD` state posts no button
  however long it lasts or how far it goes, and that single rule is what lets a thumb rest or
  sweep the Moon across a room without grabbing whatever is under the cursor. Only a *tap*
  posts a press; a finger coming back onto the panel inside the window that press is held for
  carries it on as a drag (tap-and-drag), and its lift ends it — no drag lock.
- **The numbers** — 180ms for the touch to count (`DEFAULT_TAP_TIMEOUT_PERIOD`), the
  platform's `getScaledTouchSlop()` for the distance it may wander (libinput's own threshold
  is 1.3mm and the slop is 8dp ≈ 1.7mm), 160ms for the window the press is held with nobody
  holding it (`DEFAULT_DRAG_TIMEOUT_PERIOD_BASE`). The last one is load-bearing twice over: it
  is the tap-and-drag window *and* the reason a tap is a click the engine can sample at all —
  a press and release inside one frame lights the Moon for a single sample, which is exactly
  why the overlay's RT is a hold rather than a tap. Two taps in that window are two clicks.
- **The strip** — the bottom `ZONE_MM` (10mm, the height of a clickpad's software button area)
  clamped between a tenth and a quarter of the panel: pressing it holds the Interact for as
  long as that finger stays, it never aims, and only its own lift lets go. A finger that
  starts outside and slides in is not a press and one that left cannot come back to trigger
  one — both fall out of deciding the role once, at the arrival. A second finger can aim while
  it is held (`Out.aim` keeps flowing; `zoneHeld` and `tapHeld` are separate sources and both
  must let go), and a press of the strip suspends tapping, so nothing fires twice.
- **Lit is the press** — `LIT_ALPHA` (0xC0) against `MOON_ALPHA` (0x40), emitted from the one
  place the state changes, so the Moon brightens for exactly as long as the engine holds the
  interact and the panel's own capture is the truth about it: a lit Moon reads 162 where a
  resting one reads 54. The strip's pill brightens with the strip.
- **It goes in through the overlay** — `TouchOverlay.holdInteract` presses at the point that
  overlay's aim last held, the same point RT presses at, and is booked so `releaseHeld()` lets
  go of it; `MMonoSecondScreen.hide()` releases before dismissing, because a dismiss delivers
  no `ACTION_UP` and GUIDE builds its input state out of events, so a press without its
  release would last the session.
- **Tap-to-click is default on, unlike libinput** — there, tapping is off unless the touchpad
  has no buttons, because a user who does not know about tapping only sees phantom clicks. This
  panel has no hardware button and the strip is the deliberate one, so the tap is the gesture a
  thumb reaches for first. It is switched off by a checkbox drawn over the panel, which — like
  the overlay's layout door — exists on the title screen only and disappears in-game, driven by
  the same `steamworks.gd` report (`MMonoPadState.menu`). Saved as `tap_click` in the
  overlay's own `controls` preferences, written on the tap rather than deferred: that deferral
  exists for options cycled through while watching a preview, and this panel is dismissed the
  moment the game starts.

- **Proven on a device** — taps press and let go, a 900ms press-and-hold never presses, a
  strip press holds and lights its pill, ten taps with the checkbox off do nothing while the
  strip still works, the checkbox is on the panel at the title and gone in-game, and the
  option survives a restart — all on the Saga's simulated panel (`input -d <id>`,
  `screencap -d <stable id>`, sampled about ten times a second while the gestures ran). What
  no adb session can do is give that panel two fingers: that case rested on the host run of
  the machine until an Ayn Thor ran the panel under real thumbs and reported the gestures
  working.

What has been run, and what has not: the Presentation, its black field, the moon at a fifth of
the panel and centred, touch arriving on the second display, and the hide/re-show across a
pause have all been run on the Saga through `debug.monomoon.dualscreen sim` — a virtual
display, `input -d <id>` injected onto it, and the panel captured with
`screencap -d <stable id>` (the 64-bit id, from `dumpsys SurfaceFlinger`; the logical id
`screencap` wants is not the one `input -d` wants). The sim's own `second-panel.png` is
colour-exchanged on the Saga — its plane arrives B,G,R,A while `copyPixelsFromBuffer` wants
R,G,B,A — so size and position read true off it and the hues do not; screencap is the
colour-true capture. What no machine here can show is a real clamshell's panel under a thumb,
and whether the Moon visibly answers: in the scene reached on the Saga a pushed aim stick
changes the frame about as much as no input at all, so a frame difference is not evidence
either way about that. An Ayn Thor has since carried that part of the proof, thumbs on glass
and both fingers at once, reported good. Three numbers a report should still name before the
sizing is called settled: whether the panel is the smaller display (the rule above assumes
it), whether the Moon tracks the thumb, and whether `GAIN` (1 panel pixel per unit of
relative motion, the same units the aim stick reports in) suits the hand at the wheel — the
`drag` line carries both numbers if it needs turning.

## Storage

The Files sidebar (`MMonoProvider`) projects `gamedata/` (the installed patched
pack, replaceable), `SavedGames/` and `Prefs/` — the game's own `user://`
directories, live in both directions. `assets/backup/` names the player state
rather than subtracting from it: `SavedGames/` and `Prefs/` travel, pack, shader
cache, engine logs and install markers do not, so a restore ends with the launcher
asking for a pack again.

`--adb-backup` marks the build `android:debuggable`, which recent Android requires
before `BackupManagerService` will let `adb backup` touch a sideloaded app targeting
SDK 31+. The same flag is what makes the saves reachable without root, which is how
they move between installs — a debuggable build and a release one, say:

```sh
adb exec-out "run-as <package> sh -c 'cd files && tar -c SavedGames Prefs'" > saves.tar
base64 -w0 saves.tar | adb shell "run-as <new package> sh -c \
  'base64 -d > files/s.tar && cd files && tar -xf s.tar && rm s.tar'"
```

Application id `unofficial.android.monomoon`. The game writes
`SavedGames/save_<slot>.cfg` with `.bak` and `.bak2` rotating behind it, and
`Prefs/settings.cfg` — usually on leaving its settings screen and at checkpoints,
not continuously.

## Known traps

- Rebuild the `.gdc` files after touching `patch-src/` (see Hard constraints).
- Compare packaging by CRC, not digest.
- `logcat --pid=` works on a modern device; `logcat -c` before you need a
  window, and never pipe a whole `adb shell` command to `/dev/null` — that eats
  the output you were collecting.
- Screenshots prove layout, not input: the overlay draws only in the modes the
  stored option allows.
- A `screencap -d` given the *logical* id of a virtual display prints
  `Display Id 'N' is not valid` and leaves the **previous** file on `/sdcard`
  where the next `pull` finds it, so a flat, plausible trace can come off a
  capture that never happened. Use the 64-bit id from `dumpsys SurfaceFlinger`,
  and never send screencap's stderr to `/dev/null` while sampling a gesture:
  the sample series that "shows" nothing changing is usually this.
- Position-derived axis numbers: never assume `TRIGGER_RIGHT` is a trigger.
- `adb shell input tap` speaks **screen** pixels, but the game window is inset
  by the display cutout (118px on the Saga's 2400x1080), so a left-anchored
  control sits at `inset + dp*density`: the 28dp RT circle reads as x=268 there,
  not the 150 a zero origin implies. Right-anchored controls measure from the
  true right edge, so a forgotten inset makes the left half of the overlay look
  dead while the right half presses fine.
- Drive the title and settings screens with taps: they take the mouse, and an
  injected `input keyevent` never reaches them. The overlay's own presses do
  reach the game, which is the reliable way in — the D-pad arms move the pause
  menu's focus because they send W/A/S/D.
- A drag from adb is `input motionevent DOWN x y`, then `MOVE`, then `UP`: a
  control follows the last MOVE live, so the screenshot says exactly where the
  lift left it. `input keyevent` and `input tap` cannot express the hold that
  either half of this feature needs — the overlay's long press on "save", or
  a held Moon Interact.
- What one press of B (Escape) does, each seen on the 1.0.33 intro: opens the
  pause menu, closes it again, and cancels a confirmation dialog over it.
  Holding it through the opening narration ends the narration, and the game
  draws its own "Hold [B] to skip" prompt there, so the overlay's label is the
  game's wording and not an invention. Inventory (LT, right mouse) has no panel
  to show at the bench beat the intro leaves the player on, because nothing has
  been collected yet; test it further into the story or the press will look lost.
- Walking in a clean install, so a device test starts in the game and not in
  the settings pages. Push the depot `MONOMOON_<ver>.zip` to
  `/sdcard/Download/`, press "Choose game file…", and clear the Downloads
  filter chips — this picker opens filtered to Audio and reports "No matches"
  over a 285 MB pack that is right there. Then on the title: `Play` is the top
  line (y=407 on 2400x1080), `Settings` sits dead centre below it (y=528) and
  `Quit` below that, so a tap aimed at the middle of the menu is a tap on
  Settings, and a session of settings screenshots is the symptom. Three save
  slots follow, file 1 on the left: an occupied slot carries a play-time clock
  and its last collected item, empty ones read `NEW GAME`. Only a new slot
  plays the intro cutscene; it ends with the character bottom-left on a bench
  and the Moon up and to their right. An occupied slot fades straight to its
  checkpoint.
