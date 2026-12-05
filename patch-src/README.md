# Patch sources

Three compiled GDScript files, each built from a small Godot project whose only
job is to compile the script at the right `res://` path. Godot compiles scripts
during an export, so "build" means "export a pack and take the `.gdc` out of
it". (The installer injects two more files, the GUIDE device profiles, which it
edits out of the player's own pack at install time — see the end of this file.)

## steam-stub/

Replaces two scripts in the game's pack:

| Output | Replaces |
| --- | --- |
| `gg/scripts/game/steamworks.gdc` | the godotsteam autoload |
| `gg/scripts/game/achievements/steam_achievements_controller.gdc` | the Steam achievement controller |

`achievement_config.gd` and `platform_achievements_base.gd` sit in the same
project so the controller compiles against the names it expects; they are not
injected. Neither stub references the `Steam` singleton or the game's own
autoloads, because this project has neither and Godot would refuse to compile
it.

```sh
GODOT=Godot_v4.6.3-stable_linux.x86_64 ./patch-src/build.sh
```

That imports and exports `steam-stub`, then writes the two `.gdc` files it holds into
`../../assets/patch/`, which is where `scripts/build-apk.sh` picks them up:

    gg/scripts/game/steamworks.gdc
    gg/scripts/game/achievements/steam_achievements_controller.gdc

`.pck` is not an archive format anything general reads, and `strings` finds nothing
in a `.gdc` either (its constant pool is deflated), so the file has to come out
through the same pack reader the app uses when it patches a pack on the device -
`app/PckPatch.java`'s `readBySuffix`, with a three-line `main` that `build.sh` writes
into a scratch directory. A `.gdc` pulled out the wrong way installs, boots, and then
kills the game in `set_code_buffer`, which looks like an engine fault and is a
truncated file.

The script doubles as a check on itself: rebuilding a source nobody touched has to
produce the committed bytes, and `steam_achievements_controller.gdc` - 424 bytes,
unchanged since it was written - comes out identical every time `build.sh` runs. If
that file ever differs, the export or the extraction is the suspect, not the source.

It also refuses to compile a script the engine will not parse, which is worth knowing
because the failure it prevents is invisible: Godot exports a `.gdc` for a source with
a parse error, the installer takes it, the pack loads, and the autoload simply is not
there - no error line in `adb logcat`, just a patch that does nothing. One build went
out like that with `[x for x in ys]` in it, a comprehension GDScript does not have.
Every `.gd` under `steam-stub/` and `guide-tracker/` now goes through
`--check-only` before the export is spent:

```sh
$GODOT --headless --path patch-src/steam-stub --check-only \
	--script gg/scripts/game/steamworks.gd
```

**Directory offsets are relative to the data blob's start, always.** Godot 4.6
adds `file_base + ofs` in `file_access_pack.cpp` for every entry, so an extractor
that trusts only the per-entry flag reads every file from the wrong place. What that
produces is not a clean error: the payload installs (the pack's md5s describe the
entry, not the slice taken from it) and the game then dies on the autoload with

```
ERROR: Condition "p_buffer.size() < 12 || p_buffer[0] != 'G' || … p_buffer[3] != 'C'" is true.
   at: set_code_buffer (modules/gdscript/gdscript_tokenizer_buffer.cpp:141)
Fatal signal 11 (SIGSEGV)
```

and relaunches into the same crash until the entry is rewritten. Check the first
four bytes of anything extracted are `GDSC` before shipping it.

What the replacement autoload does beyond keeping Steam off is keep GUIDE's shadow copy
of the pad axes in line with what the engine reads, every frame, with the watchdog that
catches a divergence ten frames late left in as the backstop. Nothing else: reporting
the current scene to Java went with the trigger-calibration button that scene gate
existed for. An installed pack
keeps whichever patches installed it, so `MMonoInstaller.refreshPatches` compares
these files against the md5s in the pack's own directory on every launch and rewrites
the stale ones in place. `patch-src/build.sh` needs a JDK on `PATH` and a Godot
4.6 that runs on the machine; the repository root's `nix-shell` carries both
(`nix-shell --run ./patch-src/build.sh`, or `GODOT=` to name a different engine).

## guide-tracker/

Replaces `addons/guide/guide_input_tracker.gdc`, the one script in GUIDE that
forwards input to the game's remappable bindings. `guide_stub.gd` stands in for
the `GUIDE` autoload so the file compiles; it is not injected.

It takes three event types early, in `_input`: keys, because a Control consumes
them and every keyboard binding would otherwise be dead, and joypad motion and
buttons for the same reason in a form that takes longer to notice - GUIDE's axis
table is only ever as current as the last event it was handed, so a trigger
release claimed by a `Control` leaves the game's Moon Interact actuated with the
engine already back at rest. Mouse and touch stay on `_unhandled_input`, which is
what keeps a consumed UI click from also firing the game's interact binding. The
early set and the late set are disjoint: an event is injected exactly once.

```sh
$GODOT --headless --path guide-tracker --import
$GODOT --headless --path guide-tracker --export-pack MP /tmp/guide.pck
```

Then copy out of `/tmp/guide.pck`:

    addons/guide/guide_input_tracker.gdc
    ->  ../../assets/patch/guide_input_tracker.gdc

A phone needs neither of these two packs pushed by hand: `PckPatch` compares the
shipped entries against `assets/patch/` on launch and rewrites the installed pack
in place, so installing a new APK prints `pack is stale: <entry>` for each changed
file and `refreshed N patched entries`, and the new scripts run on the player's
existing pack.

## Testing the input patch

`scripts/test-guide.sh` runs both files against real GUIDE code, headless, on the
host - no phone and no controller, because the thing under test is GUIDE's shadow
state, not the hardware. It fetches the addon from GitHub into
`patch-src/guide-tracker/test/` (gitignored), then runs the same scenario twice:
once with this directory's tracker, once with GUIDE's.

```sh
cd monomoon-android-unofficial
GODOT=/path/to/godot-4.6.3 scripts/test-guide.sh
```

`GODOT=` is not optional on a machine without a `godot4` on PATH: every engine call
in the script swallows output, so a missing binary used to look like a suite that
printed nothing and passed quietly. It now says so and stops. The importer is also
retried until it leaves `global_script_class_cache.cfg` behind, because without that
cache every `class_name` in GUIDE fails to resolve at runtime and the test script
never loads - the same silent nothing, from the other direction.

```
--- port tracker
A watchdog released phantom after 10 frames: PASS
B claimed pad events reach GUIDE (press true, release cleared in 1 frame): PASS
C action probe reports the actuation and its input: PASS
C release clears the action probe: PASS
E shadow row refreshed from the engine (axis5=0.0 any=0.0, second pass wrote 0): PASS
D Android's trigger rest actuates the game and the authored one does not: PASS
RESULT PASS
--- upstream tracker (the bug)
A watchdog released phantom after 10 frames: PASS
B GUIDE never took the claimed press: FAIL (no baseline)
RESULT FAIL
```

Every variant ends with a `RESULT` line of its own, including the upstream one
failing - that is the expected outcome there, and the runner needs it to tell "the
bug reproduced" from "the test never ran". A variant that stops without a verdict is
reported as a failure after a clock, not waited on forever: with a parse or runtime
error in `test.gd` or the autoload nothing ever calls `quit()`, Godot runs the scene
indefinitely, and the suite just stops printing.

**A** seeds `_joy_axes` with an axis the engine does not have and expects the
watchdog to clear it - after ten frames, not on the spot, since a debounce that
fires immediately would fight a legitimate in-flight event. It seeds a device id
that is not connected, so GUIDE's own binding lookup cannot reach it and the test
cannot move a real action. **B** claims a joypad event from another node before
GUIDE can; the port's tracker takes pad events early and GUIDE's does not, so the
second run failing is the point. **C** enables a real context with one bool action
and checks `guide-tracker/probe.gd`'s action probe both reports it with the input
behind it and clears when the input does; the action is bound to a key, because GUIDE
resolves joy indices through connected devices and a headless run has none - and the
synthesised key must carry a `physical_keycode`, since that is what GUIDE's shadow
state indexes keys by, exactly as the overlay's keys must (§ Controls in the top-level
README). **D** decides the trigger-convention question with the addon's own
`guide_modifier_deadzone` and `guide_trigger_pressed` at the game's 0.2 threshold:
the value Godot's Android path leaves a released 0..1 trigger at must actuate and the
value the game was authored against must not. If a GUIDE update changes that
arithmetic, D is the line that says so. If a game update renames
`_input_state._joy_axes`, A and B are.

**E** is the shadow refresh rather than the repair: it seeds a device row with `0.9` on
the axis the game reads as a trigger and hands `_sync_device` a `Callable` standing in
for the engine - a headless run has no pad, so on the phone that argument is
`Input.get_joy_axis`. The row has to come down to `0.0`, GUIDE's `ANY_JOY_DEVICE_ID`
aggregate has to follow it, and the second pass over the now-correct row has to report
that it wrote nothing, because a refresh that rewrote and re-signalled every frame would
keep GUIDE's bindings busy for no information.

## Version coupling

Godot only accepts `.gdc` from the same engine version that runs it, so these
must be rebuilt whenever the APK's engine changes, and the injected paths and
member names must keep matching whatever the player's pack expects. If a game
update renames `Steamworks.steam_enabled` or moves a script, the boot log shows
`Invalid get index` / `Script is not a Node` for that path and the fix is to
update these sources, re-export, and rebuild the APK.

**An export that succeeds proves nothing about the shipped engine's parser.**
`--export-pack` compiles against the *editor's* symbol tables, and a name the
runtime does not have still exports cleanly: `JoyButton.LEFT_TRIGGER` and
`JoyAxis.TRIGGER_LEFT` both compiled here and both failed on device with
`Parse Error: Cannot find member`, which - because the failing file is an
autoload - took the whole game down with `Failed to instantiate an autoload`.
Enum members also differ between the two: 4.6's `JoyButton` has no trigger
buttons at all, and GDScript on the shipped engine resolves `JoyAxis` by
neither name, so the watchdog and the harness probe pass axis numbers
(0-3 sticks, 4 TRIGGER_LEFT, 5 TRIGGER_RIGHT, from `core/input/input_enums.h`).

So a rebuilt `.gdc` is only verified once it has run on the device. Install it,
launch, and grep for the failure signature before anything ships:

```sh
adb logcat -d | grep -E "Parse Error|Compile Error|does not inherit from"
```

The pack refresh makes this recoverable rather than fatal for a player: the next
launch after a fixed APK rewrites the stale entry in place. It does not make it
harmless - between the two launches the game does not start.

## What ships, and what only the harness runs

The shipped `steamworks.gd` keeps Steam off and runs the GUIDE axis watchdog, which
is also its only line during play - the release the watchdog performs:

```
godot : MMonoPad shadow released dev=-1 axis=5 guide=0.90 engine=0.00 after 10 frames
```

The probe that found the trigger faults is not in it. Several hundred lines a session
is not something to ship, and every reflection read into GUIDE's internals is one
member rename away from taking the title down on its first frame - a risk worth
running while a report is open and not afterwards. It is still where to look when four
log lines are not enough: an earlier revision of this tree (`git log -S "pad trace"`)
builds with `pad trace`
(what Android handed the filter, what the filter decided, what the event was written
with), `MMonoPad joy:` (what the engine believes) and `MMonoPad act:` (which GUIDE
action is actuated, and which input GUIDE reads as driving it). From the diagnostic
build, on the device that reported the glow:

```
MMonoPad joy: 5[2=0.99 4=-0.82 5=-0.82] ctx=game_controller.tres
MMonoPad act: game_controller.tres moon_interact_action=1.00 via joy_axis_1d{joy_index=-1 axis=5 val=-0.82} trig=pressed(0.20)
```

`act:` is the layer the other two cannot see. GUIDE decides with its own copy of the
input state and its own modifiers and thresholds, so a stuck axis, a stuck button and
a game state with no input behind it look identical from the engine's side - which is
what the first two reports of this bug did, and why the third build added that line
instead of another filter.

The useful half of it survived as `guide-tracker/probe.gd`: the same walk over the
enabled mapping contexts, exposed as the `MMProbe` autoload that
`scripts/test-guide.sh` adds to its scratch project, with case C asserting on its
`_act_line`. That keeps the assertion without shipping the reflection, running against
a real GUIDE in a headless engine - and the shipped file no longer has to know that
GUIDE has an `_input_state` any further than the watchdog does.

## The two device profiles are not built here

`MMonoInstaller.deployPatches` also injects GUIDE's two device-mode contexts,
but their payload comes from the player's own pack: `PckPatch.readBySuffix`
pulls each entry out, `ResDeviceSwitch` edits the serialised resource in place,
and the result is spliced back in. Nothing derived from the game is shipped, and
no third-party resource tool is needed to reproduce the edit.

The two files differ in one respect that decides the whole port: each context
holds one `GuideInputAny` node listing which device classes count as "input of
this kind", and the game swaps profiles whenever one of them fires.

| Context | Flags after the edit |
| --- | --- |
| `…-global_controller.res` | `mouse_buttons`, `mouse_movement`, `keyboard`, `mouse` → `false` |
| `…-global_keyboard_and_mouse.res` | `touch` → `true` (appended; absent means `false`) |

Because the overlay feeds the game keyboard events and mouse motion, the
keyboard context still wins on the first touch — but it now also counts as touch
input, so the *controller* profile is the one selected, and prompts, the drawn
cursor and the rebinding pages are the gamepad ones.

`ResDeviceSwitch` implements the Godot 4 text-resource format well enough to do
that: it walks the header, the string and external-resource tables, and the
internal-resource table, then either rewrites a `BOOL` payload in place or
appends a 12-byte property record at the end of the owning resource. Appending
moves every stored offset from there on, so the offset table is rewritten in the
same pass, and the result is re-parsed before it is accepted.

If a future game update changes those flag names, `setBooleans` throws with the
resource and property named rather than writing a silent no-op, and the install
screen shows the failure.
