# Trigger issues

Everything known about the trigger/Moon-Interact class of faults, in one place, so it
does not have to be rediscovered. Measured facts first; interpretation is labelled.

## The controls in the game

| game action | GUIDE binding (measured) | release point |
|---|---|---|
| Moon Interact | `axis=5` (Godot `JoyAxis.RIGHT_TRIGGER`), `bool=false` | `threshold=0.2` |
| Inventory | `axis=4` (Godot `JoyAxis.LEFT_TRIGGER`), `bool=false` | `threshold=0.2` |

From the shipped hook's own dump (`MMonoPad mirror: ctx=Game Controller action=…`),
Retroid, 2026-12-04 12:15. **GUIDE compares magnitude**: a value of −0.81 actuates an
action whose threshold is 0.2. That single fact is why every instance of this bug shows
up as a control that is *stuck on* rather than dead, and why the sign of the value, not
its size, decides whether the moon glows. [MEASURED]

## The pad that keeps producing it

Xbox Wireless Controller over Bluetooth, on the Retroid. Every `adb` line in this file
uses `$DEV` for the handheld, so no device serial ends up in the tree:

```
$ DEV=$(adb devices | awk 'NR==2{print $1}')          # your device's serial
$ adb -s $DEV shell getevent -pl | grep -A8 'Xbox Wireless'
ABS_Z   : value 24, min 0, max 255, fuzz 0, flat 0     # left trigger
ABS_RZ  : value 27, min 0, max 255, fuzz 0, flat 0     # right trigger
```

- Rest values are **24/255 = 0.094** and **27/255 = 0.106**, not 0. The triggers do not
  return to zero and the kernel advertises `flat 0`, so nothing swamps that as noise.
- The values are absolute, not deltas: they sit still at 24/27 with the trigger
  untouched, and `ABS_*` events only fire on change. A delta theory is ruled out. [MEASURED]
- Godot normalises the axis to 0..1 → 0.094 / 0.106.
- Godot matches the pad's name to a mapping that reads the axis as a **signed** axis, so
  the 0..1 travel is mapped onto −1..1: `v → 2v − 1`.
  Arithmetic pins the transform, and nothing else fits:

  ```
  raw 22..27 → 0.086..0.106 → 2v-1 → -0.828..-0.788   log: -0.82745 / -0.81176 / -0.79 / -0.83
  ```

  So a **released** trigger reaches the game as **≈ −0.81**, whose magnitude clears the
  0.2 release point: the game reads it as held. [MEASURED, transform inferred from the numbers]

## Why the port lets it through

Four separate defects, all live in 0.5.22. All four are needed for the symptom, which is
why fixing one instance of it never ended the class.

1. **The convention can be decided from a value the pad never reported.** Godot seeds
   every axis at 0.0 at connect and the kernel suppresses a repeated absolute value, so
   an axis that has not moved reads exactly 0.0 — no travel, no information.
   `MMonoPadTable.isEngineSeed(min,max)` rejects `min==0 && max==0`, but `step()` decides
   on `rest`, which is the engine's value *settled over 250 ms* (`REST_HOLD_MS` in
   `patch-src/steam-stub/gg/scripts/game/steamworks.gd`). During the half-second in which
   Godot switches the pad from the pass-through fallback to the matched signed mapping,
   travel is already non-empty while `rest` is still the old 0.0, and
   `probeStep()` returns `RESOLVED` for `|rest| <= GAME_RELEASE`. Verdict on device:

   ```
   12:36:59 MMonoPad rest: axis=5 rest=0.00 travel=0.00..0.00    # nothing reported yet
   12:37:02 MMonoPad learning: axis=5 engine=-0.81176            # the signed mapping lands
   12:37:02 trigger convention: gt5=RT reads 0.00 at rest, 0..1 travel, engine passes through
   12:37:03 MMonoPad rest: axis=5 rest=-0.81 travel=-0.81..0.00  # the pad's real rest
   ```
   [MEASURED]

2. **Giving up hands the pad's raw value to the engine.** `Step.UNRESOLVED` sets
   `fix.active = false`, and `MMonoApp.restTriggers()` treats `!active` as "nothing to
   write" — so on the LT of this pad (probe exhausted: `trigger convention unresolved:
   gt4=LT rest=-0.83 … leaving the pad as Android reports it`) the game keeps receiving
   −0.83 forever. The policy in `MMonoApp.restTriggers`' own comment says the opposite:
   a control that does nothing is routable, a control that is held down is not. [MEASURED]

3. **The undecided window leaks.** While a slot is unsettled the port deliberately writes
   nothing, on the theory that the engine keeps the seeded 0.0, which reads released under
   both conventions. The theory fails for a pad that reports: as soon as the axis moves,
   its raw value flows through Godot's signed mapping and lands at −0.8. There is no value
   that reads released under both conventions (`MMonoPadTable.PRESS_SENSE`), so "write
   nothing" is chosen — and writing nothing *is* forwarding the raw value. [MEASURED]

4. **The watchdog cannot undo the latch.** `_release_stale_axes()` in the shipped hook
   repairs GUIDE holding an actuation the engine no longer sees, but only when the engine
   reads ≤ `STALE_MIN = 0.02`. This pad's own rest is 0.09 — the port measures it
   (`trigger noise zeroed: total=49 gt4 null=0.00 gt5 null=0.09`) — so once GUIDE is
   actuated the repair is gated off permanently, and only a process restart clears it.
   Zero `MMonoPad shadow released` lines in the log of either device, ever. [MEASURED]

## Signatures in the field

- Moon Interact stuck lit (moon white/blue instead of yellow) with the stick idle.
- Inventory reading as held on the other slot, same pad.
- Restarting the app clears it; starting a **new game** reproduces it → the save file is
  not involved. Confirmed 2026-12-04 on a fresh install of 0.5.22 with no saves at all.
- Triggers work again if the pad happens to reach the engine through the pass-through
  mapping (0..1), which is why the same pad can be fine on one launch and broken on the
  next: which mapping Godot picks depends on the name it sees first (`Xbox Wireless
  Controller` from Android, renamed to `Xbox Series X Controller` by the matched mapping).

## Invariants the fix must keep

1. Nothing about a trigger's convention is ever written to disk or read back — every
   launch measures the pad in hand (`MMonoPadState`, in memory only). No save file, no
   SharedPreferences, no `user://` file. Saves stay byte-identical for PC.
2. The port must never hand a trigger slot a value below that slot's learned rest: a
   released trigger must not be able to read actuated *by sign*, whatever mapping the
   engine applies. Zero floor in the units the game decides in, applied only to axes a
   trigger action reads with a positive threshold, so a stick placed on axis 4 or 5 keeps
   its negative travel (`fix.triggerLike` is the existing guard for exactly this).
3. An unresolved or undecided slot may read a squeeze or read nothing at all — never the
   pad's raw value. A dead control is acceptable; a held-down one is not.
4. The GUIDE latch repair must fire whenever GUIDE holds a value the engine no longer
   reports beyond a divergence, not only when the engine is within 0.02 of zero, because
   real pads rest at 0.09.
5. Convention determination must not require the player to squeeze. Two numbers that are
   both available without any input — Android's own rest for the axis and the engine's
   rest of it — distinguish pass-through from rescaled. The squeeze stays as confirmation,
   not as the only path.

## Reproducing and reading it

```
adb -s $DEV     shell getevent -pl | grep -A8 'Xbox Wireless'      # raw rest, flat
adb -s $DEV     shell setprop debug.monomoon.metrics 1             # per-minute counts
adb -s $DEV     logcat -s MMonoLaunch godot | grep -aE \
  "trigger map|trigger convention|trigger probe|trigger noise|MMonoPad rest|MMonoPad learning|MMonoPad shadow|MMonoPad mirror"
adb -s $DEV     shell setprop debug.monomoon.triggers off          # pad as Android reports it
adb -s $DEV     shell setprop debug.monomoon.triggers ""           # back to measured ("" fails on some
                                                                   # shells; use "auto")
```

A diagnosis is only complete when it says which of the four defects above it observed.

## The layer that actually held it (measured 2026-12-04, 0.5.25 → 0.5.27)

The zero floor (defect 2) shipped in 0.5.23 and the moon still stuck. The log says why: the floor
ran, and the actuation did not come from the value it floors. With `debug.monomoon.trace 1` the
stuck state reads:

```
MMonoPad trace:  d0 a4 guide=0.000 engine=-0.820 | d0 a5 guide=0.106 engine=0.106 | latches=0
MMonoPad trace rows: d0: 0=-0.002 1=-0.020 2=0.004 3=-0.010 5=0.106 |
                     d-1: 0=-0.002 1=-0.020 2=0.004 3=-0.010 4=-0.820 5=0.106 |
MMonoPad trace buttons: none down engine=0 java=0
MMonoPad trace: ctx=Game Keyboard     action=Moon Interact actuated through guide_input_mouse_button.gd button=1
MMonoPad trace: ctx=Game Keyboard     action=Inventory     actuated through guide_input_mouse_button.gd button=2
MMonoPad trace: ctx=Game Keyboard Alt action=Inventory     actuated through guide_input_key.gd key=4194306 engine_key=false
```

Two faults, neither of them a sign:

1. **GUIDE's pointer and key tables are latched, and a release can be lost.** `Moon Interact` is
   bound to mouse button 1, `Inventory` to mouse button 2 and to a key; all three read actuated
   with the engine holding nothing (`engine_key=false`). GUIDE builds `_keys` and `_mouse_buttons`
   out of *events* (`guide_input_state._input`, applied in `_update`) and clears an entry only when
   the matching release arrives, so a release that does not arrive holds the action for the rest of
   the session. On Android the events are synthesized: the overlay's `HOLD` control injects a mouse
   press through `MMonoApp.press` and its release on lift, and the movement keys come from
   `sendKey`. A release whose window is gone - pause, focus loss, a claimed event - is never
   delivered. The action's `value_bool` is shared across contexts, so once a *keyboard* binding
   holds it, the *controller* binding reports actuated whatever the axis does: 0.094 on axis 5 with
   `bool=true`, and the moon white.
2. **GUIDE's `ANY_JOY_DEVICE_ID` row keeps the pre-correction value.** A binding whose `joy_index`
   is -1 reads the aggregate row, and GUIDE recomputes it only when it takes an event. The port
   floors the device row silently, so `d0` read 0.000 while `d-1` still carried -0.820 - a book
   that opens itself. `_sync_shadow_axes` returned before recalculating anything whenever no device
   row needed changing (`if not touched: return 0`), which is exactly the case where only the
   aggregate is wrong.

Fixed in 0.5.30 by `_release_phantom_inputs()` (engine authoritative over GUIDE's key and mouse
tables), `_sync_any_row()` (the aggregate follows the corrected device rows every frame, through
GUIDE's own recalculation, emitting only when it moves), `TouchOverlay.releaseHeld()` called from
`MMonoApp.onPause`, and `MMonoPadState.pointerButtons` - the port's own book of which synthetic
mouse buttons it is holding, so a deliberate hold is never mistaken for a phantom.

## Invariants the pointer fix must keep

1. A latch is only ever *released*, never set, by the port; the engine's state (`is_key_pressed`)
   and the port's own `pointerButtons` book decide. `Input.get_mouse_button_mask()` is printed by
   the trace, not trusted by the fix, because whether Godot tracks button state for an event
   injected through `dispatchTouchEvent` is Godot's business and a wrong guess cuts a hold the
   player is making.
2. A hold the port injected is booked in `MMonoApp.press` after a successful dispatch and retired
   by the matching `ACTION_UP`. Nothing may clear GUIDE's mouse table for a button that bit says is
   down - MONOMOON's moon light is a *held* action and dropping the latch mid-hold goes the light
   out under a thumb that is still pressing.
3. GUIDE's own touch table (`_finger_positions`) and the 250 ms settle window after any pointer or
   key event stay: a gesture in progress belongs to the finger, not to the reconcile.
4. `onPause` releases everything the overlay holds. A phone session ends at a pause and it may be
   the last code that runs.

## Reproducing and reading the pointer fault

```
adb -s $DEV     shell setprop debug.monomoon.trace 1        # one pass a second, off for players
adb -s $DEV     logcat -s godot | grep -aE \
  "MMonoPad trace|MMonoPad input|actuated through|bool=true"
```

`MMonoPad input: GUIDE holds button 1 the engine does not; released` names each latch released,
once per distinct entry; `latches=` on the trace line is the running count, and
`MMonoPad trace buttons:` shows GUIDE's tables next to `engine=` and `java=` so a genuine hold is
distinguishable from a phantom. The headless suite's case G asserts the release half; the keep-half
side cannot be modelled without a window (`Input` does not track a button pressed through
`parse_input_event` headless), so it is asserted on the pad by holding the moon button and watching
`java=1` hold the latch. Read the device's ring buffer (`logcat -d`) after the test rather than
trusting a fixed-length capture: a window opened before the player sat down records nothing.

## Correction, same day: the pointer latch was not this session's fault, and my own trace misled me

0.5.30 went out with the pointer release, the aggregate sync and the pause sweep. Field result on the
pad: **the moon was lit from the first frame of the game and nothing - squeeze, hold, background,
idle - changed it.** The same trace says the pointer fault was not involved at all in that session:

```
MMonoPad trace:  d0 a4 guide=0.000 engine=-0.835 | d0 a5 guide=0.000 engine=-0.812 | latches=0
MMonoPad trace rows: d0: 0=-0.002 1=0.021 2=0.004 3=-0.010 |
                     d-1: 0=-0.002 1=0.021 2=0.004 3=-0.010 4=-0.835 5=-0.812 |
MMonoPad trace buttons: none down engine=0 java=0
MMonoPad mirror: ctx=Game Controller action=Moon Interact axis=5 ji=-1 guide=-0.812 engine[0:-0.812] threshold=0.2 bool=true
```

`latches=0`, `buttons: none down`, and not one `MMonoPad input:` line all session: GUIDE's mouse and
key tables were empty. The line that had read `action=Moon Interact actuated through
guide_input_mouse_button.gd button=1` was **co-occurrence, not attribution** - it printed every
non-axis binding of any actuated action, and the action was actuated by its *axis* binding through
`ji=-1`. Both of the game's trigger actions bind `joy_index = -1`, so what they read is the aggregate
row, and the aggregate row still held the raw −0.835/−0.812 while the pad's own row was floored to
0.000. |−0.812| > 0.2 → lit, forever, from the first frame, because the value was there before the
player touched anything.

Two lessons, both now enforced in code:

1. A trace line must name the driver or say that it cannot. `_actuating(inp)` (the input's own
   `_value` off rest) gates the "driven by" line, and an action actuated with *every* input at rest
   now prints `actuated with no input off rest, so from a row GUIDE read rather than an event it
   took` - which is the sentence that would have ended this chase two builds ago.
2. `_sync_any_row` had guarded on `_state.has_method("_recalculate_any_joy_axis")` and returned
   otherwise. The addon the game vendors is compiled into the pack - the shipped patch carries
   `guide_input_tracker.gdc`, the older GUIDE naming, while the harness clones a newer upstream copy
   that *does* have that method - so the guard can fail silently on the device and pass in the
   harness. It now writes GUIDE's rule itself (largest magnitude among device rows, sign kept) when
   the method is absent, and prints `MMonoPad trace any: axis=N recalc=<bool> before -> after` the
   first time it moves a row per path, so the log states which way the fix ran.

## How this is tested on the device now

A doubtful patch is not debugged around: `adb uninstall`, `adb install`, first launch re-patches the
pack from scratch. Saves come back without the Files app because `MMonoSaveWatch.importDroppedSaves()`
copies anything in `/sdcard/Android/data/<pkg>/files/SavedGames` into the game's own `SavedGames` on
the first start, leaving the drop directory untouched - so the same `.cfg` files from
`Download/SavedGames` go in before every test and the session can start with the book:

```
adb -s $DEV     shell cp /storage/emulated/0/Download/SavedGames/* \
  /storage/emulated/0/Android/data/unofficial.android.monomoon/files/SavedGames/   # before first launch
adb -s $DEV     shell setprop debug.monomoon.trace 1
```

Look for `save imported: save_1.cfg` (and `save import: N file(s) from …`), then
`MMonoPad trace any:` and the `bool=` field of each `MMonoPad mirror:` line.

## Field result on 0.5.32, and the pack identity that should have preceded it

On the Retroid with the Xbox Wireless Controller, after a clean `adb uninstall` /
`adb install` and one picker pass on `Download/MONOMOON.pck` (a fresh install has no pack:
`MMonoInstaller` takes it from the picker and nothing else, so the uninstall is what made the
app sit on "Not installed. Press Choose game file…" at 14:33 and 14:35):

- **Right trigger: correct.** The book opens on the squeeze and closes on the release; the
  0.5.30/0.5.32 aggregate sync holds the `ji=-1` row at rest.
- **Left trigger: still wrong, differently.** False actuations *on release* - the book hides and
  shows several times in one press/release cycle. Not a light stuck on, not a light that will not
  come on: a toggle storm on the way back.
- The saved games came back through `Android/data/<pkg>/files/SavedGames` as intended, so the
  session started with the book available.

The rest of the picture is in the ring buffer for that session, and it says the rest state is no
longer the problem:

```
14:43 trigger convention: Xbox Wireless Controller gt4=LT reads -0.83 at rest, trying 0..1 travel, engine 2v-1
14:44 trigger convention unresolved: gt4=LT rest=-0.83 travel=-0.83..0.00 after; leaving the pad as Android reports it
14:44 trigger convention unresolved: gt5=RT rest=-0.81 travel=-0.81..0.00 after; leaving the pad as Android reports it
14:50 MMonoPad trace: d0 a4 guide=0.000 engine=-0.804 | d0 a5 guide=0.000 engine=-0.812 | latches=0
14:50 MMonoPad trace rows: d0: 1=0.023 2=-0.017 3=-0.003 | d-1: 1=0.023 2=-0.017 3=-0.003 |
14:50 MMonoPad mirror: ctx=Game Controller action=Inventory axis=4 ji=-1 guide=0.000 engine[0:-0.804] threshold=0.2 bool=false
14:50 MMonoPad mirror: ctx=Game Controller action=Moon Interact axis=5 ji=-1 guide=0.000 engine[0:-0.812] threshold=0.2 bool=false
```

Three facts worth separating:

1. At rest, with the book closed, **both** trigger actions read `guide=0.000 bool=false`. The
   aggregate row no longer carries the −0.81 that lit the moon from frame one, and `latches=0`
   with `buttons: none down`. The defect that produced "lit from the first frame" stays fixed.
2. Neither trigger's convention resolved: the probe squeezed and saw engine travel
   `−0.83..0.00`, which fails `triggerLike` (`>= -0.05`), so the Java half left both axes exactly
   as Android reports them. Whatever is correcting the triggers right now is the GD floor and the
   aggregate sync, not a Java-side remap - and since RT is good and LT is not, with both
   unresolved by the same code on the same pad, the asymmetry is not in the Java mapping either.
3. `trace rows:` shows GUIDE's device row for `d0` holding axes 1, 2, 3 only: nothing has ever put
   4 or 5 in it at rest, and the aggregate agrees. So the release storm is a *transient*, and a
   ring buffer read while the player is idle cannot see it.

The two candidates for a transient that only crosses the threshold while releasing, in the order
the fields will tell them apart:

- **The aggregate follows another row.** `_max_device_row_value` (and GUIDE's own
  `_recalculate_any_joy_axis`) take the largest magnitude across *device* rows and skip only
  `ANY_JOY_ROW`. If a release writes a positive value into some device row the port never floors -
  a virtual id the game's own input joining maintains, or the touch path - the aggregate goes
  positive and `bool` flips, while `d0` stays floored. Deciding field: `trace rows:` during a
  cycle, where `d-1: 4=+…` beside a floored `d0` is exactly this.
- **GUIDE wins the frame.** The port corrects once per `_process`, GUIDE also writes rows from the
  event path. A release arrives as a burst of axis events; each one can move a binding before the
  floor lands, and a value that crosses 0.2 between two frames is one more toggle of an action
  the game treats as a press. Deciding field: `MMonoPad trace any: axis=4 …` lines during a cycle -
  one per crossing means the port is chasing, and the `mirror:` line's `guide=` history is the
  crossing itself.

Capture for it (needs the pad in hand; a window opened before the player touches anything records
nothing):

```
adb -s $DEV     shell setprop debug.monomoon.trace 1
adb -s $DEV     logcat -c
# cycle the left trigger slowly, three times, watching the book
adb -s $DEV     logcat -d | grep -aE "MMonoPad (trace|mirror|any|floor|input)"
```

## Pack identity: which pack, which patches, which build

Reporting a trigger fault is only useful if the pack under test is known. The patched pack is the
player's own file rewritten in place, so "current?" was not answerable from the phone at all: a
complaint against a pack that an older build patched reads exactly like a complaint about the
current patch set, and everything learned from it is about the wrong bytes.

As of 0.5.33 `MMonoInstaller` writes `files/pack-manifest.txt` (inside `user://`, off the sidebar)
every time it writes the pack - install and any patch refresh:

```
pck=<sha256 of the patched pack>  bytes=…  mtime=…
patchset=<sha256 over the bundled patch bytes>
port=<versionName>  source=<the file the picker returned>
```

`patchset` is a digest of the three `.gdc` files the build carries (`PATCHES`, now the one table
the staleness check, the refresh and the identity all read), so it moves if and only if the patch
bytes move; the two device-context edits are excluded because they are derived from the player's
own pack and the pack digest covers them. `syncManifest()` runs on every launch off the main
thread and re-hashes only when `bytes`/`mtime` say the pack moved - hashing 292 MB is a second or
two of a launch that would otherwise be free.

Reference digests for the pack in this workspace, so a phone's line can be compared with something:

| what | sha256 |
|---|---|
| `steam-artifacts/MONOMOON.pck` (292 128 700 B, unpatched) | `ace8053f4d0670f31cc18a512bd82ae4e2406808cfde8269685f19a9050940a7` |
| patched pack on the Retroid, 292 272 372 B (recorded by 0.5.33) | `0ba344de2a94915a3a912b5374ed7976341a346a409848217412e028a911b345` |
| `patchset=` of 0.5.32/0.5.33, all three `.gdc` above | `140e5fba7c75c6644ced808aceab517edb2016ebc9edd5e3335e827527bdfda8` |
| `assets/patch/steamworks.gdc` | `f5aec3e3d2a5c648f3a6219f51d60286485af2598a97e3bcc38ed1e4a6d7dd35` |
| `assets/patch/steam_achievements_controller.gdc` | `527d347b22ae18595c47f1659675c2a05cdb0cf6482ca84ef6714cbbdfb5d7a8` |
| `assets/patch/guide_input_tracker.gdc` | `04d734ccdb7e435966a6b9c8f6a58801414761ad9f181cf3f7c753c884ad9fd5` |

The first launch of 0.5.33 hashed the pack the picker had installed under 0.5.32 and the second
launch reported `pck unchanged`, with no `pack is stale:` line in either:

```
14:53 MMono: pck recorded for the first time: sha256=0ba344de2a94… bytes=292272372 patchset=140e5fba7c75… port=0.5.33
14:55 MMono: pck unchanged: sha256=0ba344de2a94… patchset=140e5fba7c75… port=0.5.33
```

So the left-trigger report above is against a pack carrying exactly the current patch bytes. It is
not a stale-pack artifact, and re-patching is not a candidate fix.

On the phone the line is in the log rather than in a file shell can reach (the APK is not
debuggable and `run-as` says so):

```
adb -s $DEV     logcat -d | grep -aE "MMono: (pck|pack is stale|refreshed)"
```

`pck unchanged: sha256=…` says the pack on disk is the one recorded; `pck changed since it was
recorded` / `pack is stale: <path>` + `refreshed N entries` says the launch just rewrote it, and
the `pck … sha256=` line that follows is the new identity.

## The session where the left trigger worked - and what it still showed

Same Retroid, same pad, 0.5.33, `debug.monomoon.trace 1`. The player cycled the left trigger about
ten times and counted about ten inputs, with the right trigger equally clean: **the release storm
did not reproduce.** The capture says why, and also shows something the storm sessions did not.

The pad's convention resolved on this connection. The left trigger's engine channel went positive,
with a rest well under the binding's threshold:

```
15:03:42.948 MMonoPad learning: dev=0 axis=4 engine=-0.678431391716 held at rest for GUIDE until the convention is known
15:03:42.948 MMonoPad trace any: axis=4 recalc=false -0.678 -> 0.000
15:03:43.316 MMonoPad mirror: ctx=Game Controller action=Inventory axis=4 ji=-1 guide=0.000 engine[0:0.463] threshold=0.2 bool=true
15:03:43.624 MMonoPad rest: Xbox Series X Controller axis=4 rest=0.09 travel=0.00..0.50
15:03:44.325 MMonoPad mirror: ... action=Inventory axis=4 ji=-1 guide=0.976 engine[0:0.976] threshold=0.2 bool=true
15:03:44.890 MMonoPad rest: Xbox Series X Controller axis=4 rest=0.08 travel=0.00..0.98
15:03:45.325 MMonoPad mirror: ... guide=0.082 engine[0:0.082] threshold=0.2 bool=true
15:03:47.341 MMonoPad mirror: ... guide=0.941 engine[0:0.941] threshold=0.2 bool=true
15:03:50.359 MMonoPad mirror: ... guide=0.082 engine[0:0.082] threshold=0.2 bool=true   (and on, unchanged, at rest)
```

Whole-window census (about 7 minutes, 408 trace passes): 394 passes with `every row quiet`, 13
passes carrying a real row dump, 5 `MMonoPad rest:` learnings, 3 Java `trigger convention:` lines
and **no** `trigger convention unresolved`, 2 `MMonoPad trace any:` lines and **no**
`MMonoPad floor:` line, **no** `MMonoPad input:` line.

Two findings, in order of importance.

1. **The storm and the unresolved convention are the same neighbourhood.** The storm session
   (14:42–14:50) is the session where both axes ended up `unresolved … travel=-0.83..0.00`, so the
   axis stayed negative and the GD floor was zeroing it; the clean session is the one where the
   convention resolved and the axis travels `0.00..0.98` with `rest=0.08`. That is correlation, not
   proof, but it points at the port's own correction as the thing that moves the value across the
   threshold while the player is *releasing*: on the unresolved path the row is being rewritten
   between −0.83 and 0.000 by two mechanisms (the `learning` hold and `_allowed_axis_value`), and
   every such move is a 0.83 excursion across a 0.2 threshold - which is a press, then a release,
   then a press, from one motion of the thumb.
   **Decidable experiment:** force the unresolved path with the override that already exists
   (`adb shell setprop debug.monomoon.triggers <value>`) and cycle the left trigger. If the storm
   returns on demand and vanishes when the override is cleared, the fault is the correction
   oscillating, not the pad and not GUIDE.
2. **GUIDE's boolean on this action is true at rest and stays true: `guide=0.082 … bool=true`.**
   `_value_bool` is `abs(value) > 0`, not `abs(value) > threshold`, and a resolved trigger rests at
   +0.08 rather than at 0, so the port's floor (negatives only) leaves the boolean set forever.
   Nothing visible follows today, because the game acts on the thresholded analog value; but the
   moon-from-frame-one fault was this same boolean one threshold away, with the sign inverted and
   the magnitude 0.81. Anything else in the game - or a future patch of mine - that reads a
   trigger as a boolean has a left trigger that is always held. The port does not currently make
   GUIDE's bool agree with the engine's rest; it only keeps the *aggregate row* and the negative
   travel honest.

Also settled by this session, in the port's favour: `trace any: axis=4 recalc=false` proves the
device's vendored addon really has no `_recalculate_any_joy_axis`, so the 0.5.32 fallback rule
(largest magnitude among device rows) is the path executing in the field - not the harness copy -
and no `MMonoPad floor:` line printed at all, which is what a resolved positive-rest pad should
produce.

## The two names of one pad are the trigger convention

Same pad, two names in the same second, and that is not cosmetics:

```
15:03:41.367 godot       : Used controller Xbox Series X Controller
15:03:43.290 MMonoLaunch : trigger convention: Xbox Wireless Controller gt4=LT answered a squeeze of 0.75 with 0.50, 0..1 travel, engine 2v-1
15:03:43.291 MMonoLaunch : trigger convention: Xbox Wireless Controller gt5=RT reads 0.00 at rest, 0..1 travel, engine passes through
15:03:43.374 godot       : MMonoPad floor: axis=5 engine=-0.81176471710205 raised to 0.00 …
15:03:43.374 godot       : MMonoPad rest: Xbox Series X Controller axis=5 rest=-0.81 travel=-0.81..0.00
15:03:44.145 MMonoLaunch : trigger convention: Xbox Wireless Controller gt5=RT reads -0.81 at rest, trying 0..1 travel, engine 2v-1
15:03:44.484 MMonoLaunch : trigger convention unresolved: gt5=RT rest=-0.81 travel=-0.81..0.00 after; leaving the pad as Android reports it
15:03:55.941 MMonoLaunch : trigger noise zeroed: Xbox Wireless Controller total=66 gt4 null=0.08 gt5 null=0.00
15:03:56.374 godot       : MMonoPad rest: Xbox Series X Controller axis=5 rest=0.97 travel=-0.81..0.97
15:03:58.439 godot       : MMonoPad rest: Xbox Series X Controller axis=5 rest=-0.80 travel=-0.81..0.97
```

The mechanism is already in `MMonoPadTable`'s header, and this session is it running in the field:
Godot hashes **the first sixteen characters of the device name** into the mapping uid, because
Android offers no GUID, and the mapping entry it lands on carries the trigger convention -
`"Xbox Wireless Controller"` selects the entry with `righttrigger:+a5`, which rescales a 0..1 input
onto -1..1 (`2v-1`), while the `Default Android Gamepad` fallback says `righttrigger:a5` and passes
the number through. The engine then renames the pad to the *mapping's* name, which is why the GD
side logs `Xbox Series X Controller` while the Java side logs the Android name for the identical
device. Three consequences, all visible above:

1. **One pad, two identities.** The GD half keys its rest/learning state on the Godot guid (derived
   from the Android name before renaming, so it is stable); the Java half keys on
   `device.getName()` plus the authored axis positions. Nothing shares a decision between them, so
   the same axis can be "resolved, 2v-1" in Java and "floored, rest −0.81" in GD in the same
   100 ms, as gt4/gt5 do at 15:03:43.
2. **A name change is worth a whole trigger travel.** `rest 0.00` and `rest -0.81` are the same
   potentiometer under the two mapping entries. Any flip of the entry - a reconnect, a rename, a
   different transport - moves the value the bindings read by 0.81 across a 0.2 threshold with the
   player's thumb not moving at all. That is a press and a release, manufactured.
3. **The probe can read its own output.** At 43.291 Java reported the right trigger resting at
   `0.00` and chose pass-through; 854 ms later the same trigger "read −0.81 at rest" and the
   convention went unresolved. There is no device-add line between them, so the pad did not
   reconnect: what changed is what the pipeline was feeding the probe - `shiftOutput` is a
   per-axis choice the probe itself sets, and `MMonoPadTable.isEngineSeed` exists precisely because
   a seeded reading was being mistaken for a measurement. A convention that flips inside one session
   is a value that crosses the threshold several times per squeeze-and-release, which is the release
   storm the player reported, and it explains why the storm comes and goes between sessions with the
   same APK and the same pack digest (`0ba344de…`).

One more sample from the same window, same family: `axis=5 rest=0.97` at 56.374, then `-0.80` two
seconds later. `rest` only updates after the value has been stable for `REST_HOLD_MS`, so the right
trigger sat fully pressed in the engine's eyes for that whole window, during a session in which the
player had already stopped touching it. `pinnedHigh`/`HELD_WAIT_MS` in `MMonoPadMap` holds a trigger
value when a squeeze cannot be resolved; that hold is what 0.97 is. A held-high axis followed by a
−0.80 rest is 1.77 of travel across a 0.2 threshold, once per resolution attempt.

What to look for next time this is on a pad: the Java `trigger convention:` / `unresolved` lines and
the GD `MMonoPad rest:` lines for the *same* axis, in time order. A rest value that flips between
`0.0x` and `-0.8x` with no `Used controller` line between them is the port changing the convention,
not the pad changing its mind - and the fix belongs in making the two halves agree on one identity
(the Android name hashed the way Godot hashes it, or a GUID both sides can see) instead of measuring
the convention twice.

## Checkpoint, and the one-measurement change that followed

The field-verified good state is tagged **`good-triggers-2026-12-04`** at `0206dedefa`, annotated
with everything needed to rebuild it: APK `MONOMOON-0.5.33.apk`
(sha256 `d9dc6fd287e9e6fdf0fdbfbb1c24870f594e4855e91b8890d0974f95488a8917`), installed pack
`0ba344de2a94915a3a912b5374ed7976341a346a409848217412e028a911b345`, patch set
`140e5fba7c75c6644ced808aceab517edb2016ebc9edd5e3335e827527bdfda8`. Anything tried after the tag
that does not beat that state goes back to it.

**What the identity fix turned out to be.** The uid half of it already existed:
`MMonoPadTable.uidOf` is Godot's derivation (first sixteen characters of the Android name, two hex
digits per character), the marker is published under both the uid and the name, and the engine half
looks the pin up by guid first - which is why the pin fires at all when the engine has renamed the
pad to `Xbox Series X Controller`. What did not exist was the *verdict*: the Java side said only
"this axis is undecided", so every other state an axis could be in arrived at the engine half as
silence, and the floor there could not tell a measurement in flight from a measurement given up on
from an axis nobody had ever measured. Those three look identical on a pad and are three different
defects, which is exactly how the last few reports ended up arguing about the hardware.

0.5.34 therefore carries the state, not just the gap (`MMonoPadMap.stateOf`):

```
<uid>|4=held        <name>|4=held          not measured yet: pinned at rest in the game's copy
<uid>|5=give-up     <name>|5=give-up       every correction tried, handed over as Android reports it
<uid>|6=resolved    <name>|6=resolved      this side rewrote it into the authored units
```

The engine half pins **only** `held` (an answered axis pinned at rest would freeze a trigger a
player is pressing, which is the fault the list exists to prevent) and the floor says what it is
covering for: `MMonoPad floor: axis=5 … (port: give-up)`, `(port: resolved)`, or
`(port: never measured)`. The old bare `<axis>` spelling still parses as `held`, so the headless
markers and any marker from a reader that has not caught up keep meaning what they meant; case **E4**
asserts the parse of all four forms and that only `held` pins. `scripts/test-guide.sh` is
`RESULT PASS` with it (its upstream unpatched variant still `RESULT FAIL`, as designed) and
`scripts/test-padmap.sh` is `RESULT PASS`.

On the device the new build exercised the identity machinery end to end, which is the first real
test of the manifest written two sections above:

```
15:32:23 MMono: pack is stale: gg/scripts/game/steamworks.gdc
15:32:24 MMono: refreshed 1 patched entry in MONOMOON.pck
15:32:24 MMono: pck refreshed 1 entries: sha256=69d47222c2e16b84… bytes=293514743 patchset=a17e5fbb9fad6521… port=0.5.34
15:32:24 MMono: pck unchanged: sha256=69d47222c2e16b84… patchset=a17e5fbb9fad6521… port=0.5.34
```

A rebuilt `.gdc` was detected, written back into the player's own pack, re-hashed, and the next
launch confirmed it without re-hashing. The current reference digests are therefore pack
`69d47222c2e16b849bea77d5a8ccfbfae10d31e874ee121c01c779f9be69183a` and patch set
`a17e5fbb9fad652187a1ecc01773acd1a01699ed9c9c817427959b36ed69f4a9` (0.5.34); the good-state values
under the tag stay as listed above.

**One thing the manifest caught that was already there.** That refresh grew the pack from
292 272 372 to 293 514 743 bytes, 1 242 371 for a 19 091-byte script. `PckPatch.replaceInPlace`
appends the replacement payloads at end of file and writes the *whole directory* again after them,
editing only the directory offset in the header - so the previous directory copy is orphaned between
the old data and the new payload, and it cannot be reclaimed by truncation because the appended
payload now sits behind it. Every future refresh that changes at least one entry pays about another
1.2 MB. Not corrupt, not new, and not in the trigger path: fixing it means a compaction pass
(payloads moved, directory written once, file truncated), which is a bigger and riskier change to a
player's only copy of the game than anything in this file, so it is written down here instead of
done quietly.

## 0.5.35: clean on the pad, and what the retry did not do

Field pass on the Retroid, 0.5.35, player verdict: **"the behavior in this build is very clean"**
- both triggers, after a couple of squeezes on the main menu before entering the game. Pack still
`69d47222c2e16b84…`, patch set still `a17e5fbb9fad6521…`: nothing about the game files changed
between the clean and the jittery pass, which is the point of having the digest.

The left trigger is what clean looks like, and it is the same shape as the 15:03 pass:

```
15:42:55.824 MMonoPad rest: axis=4 rest=0.08 travel=0.00..0.50
15:43:09.682 MMonoPad rest: axis=4 rest=0.09 travel=0.00..0.98
15:43:11.147 mirror: action=Inventory axis=4 ji=-1 guide=0.082 engine[0:0.082] threshold=0.2 bool=true
15:43:16.149 mirror: action=Inventory axis=4 ji=-1 guide=0.925 engine[0:0.925] threshold=0.2 bool=true
15:43:19.167 mirror: action=Inventory axis=4 ji=-1 guide=0.239 engine[0:0.239] threshold=0.2 bool=true
```

Positive rest, full travel, no `MMonoPad floor:` line for axis 4 anywhere in the session: the axis
arrives in the units the game was authored for, so nothing has to be corrected on the way to GUIDE,
and there is no zero crossing left for a slow release to toggle.

The right trigger is the other half of the story, and it says my retry is not doing what its log
line claims:

```
15:42:55.403 trigger convention: gt5=RT reads 0.00 at rest, 0..1 travel, engine passes through
15:42:56.041 trigger convention: gt5=RT reads -0.81 at rest, trying 0..1 travel, engine 2v-1
15:43:08.317 trigger convention: gt5=RT cannot be settled from rest …: held at rest and asking again on the next squeeze (1 of 2)
15:43:09.031 trigger convention: gt5=RT cannot be settled from rest …: held at rest and asking again on the next squeeze (2 of 2)
15:43:09.985 trigger convention unresolved: gt5=RT rest=-0.81 … and 2 held retries; leaving the pad as Android reports it
15:43:13.246 MMonoPad rest: axis=5 rest=-0.79 travel=-0.81..0.97      ← the first RT squeeze, after the give-up
```

Resetting the fix to identity does not make the port *wait* for a squeeze: the axis goes back to
stage 0, the next rest sample arrives 120 ms later (`LEARNING_READ_MS`, the learning cadence), the
ladder walks itself out again on the unchanged resting reading, and both retries are spent in
1.4 seconds. The squeeze that would have answered the question came four seconds after the axis had
already been handed over. The retry is therefore nearly inert - its only real effect is that the
give-up now says so honestly - and the clean behaviour of this session belongs to the left trigger's
squeeze being answered *before* the ladder ran out, exactly as in the two earlier good passes.

**What the three passes have in common, then, is not luck but ordering.** An axis whose first squeeze
is answered by the probe ends up positive-rested and needs no correcting; an axis whose rest ladder
runs out first ends up handed over, resting at -0.8 with the engine-side floor doing the only work,
and a slow release through that zero is where a `bool` can edge several times per motion. Every
clean axis in the log was squeeze-first; every jittery axis was ladder-first.

## What the recurring -0.81 is, and how much of this build is really stuck

The number appears in every session and never moves much: `-0.82`, `-0.81`, `-0.80`, `-0.79`. That
is suspicious enough to stop and measure instead of tune, so I took the pad's declaration off the
device (`dumpsys input`, Xbox Wireless Controller, `Vendor_045e_Product_028e_Version_1234.kl`):

```
Motion Ranges:
  LTRIGGER:  source=JOYSTICK, min=0.000, max=1.000, flat=0.000     rawAxis=2 rawMin=0 rawMax=255
  RTRIGGER:  source=JOYSTICK, min=0.000, max=1.000, flat=0.000     rawAxis=5 rawMin=0 rawMax=255
  Z:         source=JOYSTICK, min=-1.000, max=1.000, flat=0.015    rawAxis=3 rawMin=-32767 rawMax=32767
  RZ:        source=JOYSTICK, min=-1.000, max=1.000, flat=0.015    rawAxis=4 rawMin=-32767 rawMax=32767
```

Three things follow, and they are worth writing down in order because two of them are answers to
"are we still mapping pads correctly".

**1. The triggers are unsigned, at rest 0.00, and the port has them.** `ABS_Z`/`ABS_RZ` are the two
0..255 trigger pots, mapped to `AXIS_LTRIGGER`/`AXIS_RTRIGGER` with `min=0`, `max=1`, `flat=0`;
`Z`/`RZ` are the *right stick* (`ABS_RX`, `ABS_RY`). `trigger map:` agrees with the kernel:

```
trigger map: Xbox Wireless Controller gt4=LT[0.00..1.00] gt5=RT[0.00..1.00]
```

which is `positions()` doing its job: the pad's joystick ranges are
`[X=0, Y=1, Z=11, RZ=14, HAT_X=15, HAT_Y=16, LT=17, RT=18, GAS=22, BRAKE=23]`, the hat is dropped,
what is left sorts to `[0,1,11,14,17,18,22,23]`, and Godot's positions 4 and 5 land on 17 and 18.
The engine side confirms it from the other end: `axis=4 travel=0.00..0.98` and `axis=5
travel=-0.81..0.97` while the player squeezed the left and right trigger respectively. Nothing is
reading the right stick, the hat, or each other.

**2. -0.81 is not a pad value; it is Godot's own conversion of one.** Android rests this pad's
triggers at 0.00 (with a residual of about 0.09 - `MMonoPad rest: axis=4 rest=0.08`, `0.09`, `0.10`
in the clean session). Godot applies the game's mapping for a pad named as an Xbox pad -
`righttrigger:+a5` and its signed form, named in `mm_steamworks.gd` - and that mapping is affine
`engine = 2 * sent - 1`. Two independent points say so:

| what the axis carries | Android 0..1 | engine reads | `2*sent-1` |
|---|---|---|---|
| trigger at rest, port writes nothing | `+0.09` | `-0.82` | `-0.82` |
| trigger at rest, port writes `(a+1)/2 = 0.545` | `+0.09` | `+0.09` | `+0.09` |
| trigger fully squeezed after give-up | `+0.985` | `+0.97` | `+0.97` |
| probe squeeze `0.75` | `0.75` | `0.50` | `0.50` |

So `-0.81` is the pad's honest `+0.09` residual seen through a signed mapping, and `answered a
squeeze of 0.75 with 0.50` is the same mapping's slope. The recurring number is not noise, not a
stale row, and not the port losing track of the pad: it is one physical reading, reported twice in
two unit systems, and the two are related exactly.

**3. Which is what the ladder cannot see, and the reason it hands axes over.** The ladder decides
from a resting reading and tries the two candidate conventions in order, but the reading it judges
comes from the engine side while the range it trusts (`Entry.min`/`max`, `triggerLike`,
`signed()`) comes from Android. For a pad like this one the two disagree by construction, and the
deciding observation is the one the port refuses to make: while a slot is undecided it writes
nothing at rest, so *no* stage's effect can be seen from rest, and `-0.81` stays `-0.81` however
many times the ladder looks. A squeeze breaks it because it sends a known value into the same affine
map, and one known pair `(0.75 → 0.50)` already determines the slope. Two sent values would pin
offset as well and settle the convention with no luck involved at all; that is the shape the next
change should take, and it is *not* shipped in this build.

### What can actually be stuck in 0.5.35

Nothing in this path is persisted: the only stored preference in `MMonoApp` is the touch overlay's,
the learned fixes live in `MMonoPadMap.pads` for the process, and `onDeviceChanged` drops the pad's
table and clears `measured` outright. So every state below ends at a replug or a restart, and none of
them can survive an update.

| state | how to get in | what the player feels | how to get out |
|---|---|---|---|
| resolved, shift applied | a squeeze answered while undecided (LT in every clean session) | correct | - |
| resolved identity | engine rest already reads released (RT's first pass read `0.00`) | correct on a pad whose mapping is unsigned; on *this* pad it re-opens at the next renegotiation | a squeeze, or the ladder |
| held, `1 of 2` / `2 of 2` | rest ladder ran out | axis pinned: reads nothing | ~1.4 s in practice, because the retry re-runs the ladder on the next rest sample rather than waiting for a squeeze |
| give-up | both retries spent and still no squeeze answer | raw axis reaches the signed mapping, rests at `-0.82`, the engine-side floor raises it to `0.00`: usable, but a slow release passes through the dead zone edge more than once | replug, restart, or the next renegotiation |
| always-pressed, dead, wrong-axis | would need a *resolved* wrong convention | unusable | - |

That last row is the one worth an argument rather than a shrug, and the arithmetic closes it: a fix
can only become `resolved` through `conventionOf(sent, max)`, and for this pad every observed answer
`(0.75 → 0.50, → 0.97)` classifies as rescaled, which is the convention that produces the clean LT
state. The classifier is a slope, and a slope cannot be read wrong from one point in a way that
lands on the other convention. The floor in `mm_steamworks.gd` independently caps the always-pressed
failure mode, since it raises a negative resting trigger to zero whatever the port decided.

So, as a rate rather than a feeling: on this pad the observed cost is one axis in about two ending
the session floor-covered when the player does not squeeze it in the first ~8 s - jittery on a slow
release, still playable, invisible after a squeeze - and the probability of a trigger that is dead or
stuck pressed for a whole session is not measured but bounded by the classifier argument above and by
the fact that no field session in this ledger has produced one since the floor landed.

One caveat that is not about the pad: `debug.monomoon.triggers` is read once at startup and a
`setprop` value survives an update, so a device walked through `off`/`legacy` during an earlier
investigation will still report those states. `adb shell setprop debug.monomoon.triggers ""` before
reading a device as unmodified.

## Is one trigger feeding two axes? The `LTRIGGER`/`Z` and `RTRIGGER`/`RZ` question

Fair reading of the block above: the pad seems to report each trigger twice, once as a trigger and
once as a `Z`-ish axis, plus `GAS`/`BRAKE` on top. The kernel says otherwise - the names are the
coincidence, and the numbers below are the proof. `getevent -pl` for this pad, taken while it was
idle:

```
ABS_X  : value    -98, min -32767, max 32767, fuzz 250, flat 500   left stick
ABS_Y  : value    524, min -32767, max 32767, fuzz 250, flat 500   left stick
ABS_Z  : value     22, min     0,  max   255, fuzz   0, flat   0   LEFT TRIGGER POT
ABS_RX : value  -1277, min -32767, max 32767, fuzz 250, flat 500   right stick
ABS_RY : value   -983, min -32767, max 32767, fuzz 250, flat 500   right stick
ABS_RZ : value     25, min     0,  max   255, fuzz   0, flat   0   RIGHT TRIGGER POT
ABS_HAT0X/HAT0Y                                               d-pad
```

Eight axes, and exactly two of them are 0..255 pots. The vendor kl assigns each raw code to exactly
one logical axis and the joystick mapper reports the pairing directly (`rawAxis=` in the earlier
block): `0x02→LTRIGGER`, `0x05→RTRIGGER`, `0x03→Z`, `0x04→RZ`, `0x10/0x11→HAT_X/HAT_Y`. One code,
one axis, no fan-out. `Z`/`RZ` are the right stick because *this* kl puts the right stick on
`ABS_RX`/`ABS_RY`; under the fallback `Generic.kl` (`axis 0x02 Z`, `axis 0x05 RZ`) the same two pots
would have been called `Z`/`RZ` instead and the confusion would have been identical in the other
direction. The mapper merge keeps the vendor's assignment, which is why `Z` shows `rawAxis=3` and not
`2`.

The resting pot values also put the last digit of the mystery to rest. `22/255 = 0.086` and
`25/255 = 0.098`; through the engine's signed mapping `2v-1` those are `-0.827` and `-0.804`, and the
log for the right trigger reads, to three decimals:

```
16:08:59.486 MMonoPad mirror: action=Moon Interact axis=5 ji=-1 guide=0.000 engine[0:-0.804] bool=false
```

So the whole failure this ledger has been fighting is 25 counts out of 255 on one pot: `0.098`
authored is comfortably under GUIDE's `0.2` actuation threshold, but its signed image `-0.804` has
magnitude four times that threshold. That is the phantom press, in one number, and it is why the fix
had to be a mapping rather than a dead zone.

**What about `GAS` and `BRAKE`?** They are the one genuinely odd pair: they appear in
`InputDevice.getMotionRanges()` (the list an app enumerates) with `source=JOYSTICK`, but not in the
mapper's own `Axes:` list - the list it uses to write values into delivered events - and they have no
raw code of their own to be written from, since the only 0..255 codes are already the two triggers.
So they are compatibility ranges, declared and never driven; nothing in any session moves there.
*[INFERENCE]* - it rests on the two dumpsys lists rather than on an app-side read of
`AXIS_GAS`/`AXIS_BRAKE` in a live event, which no current build logs.

Either way they cannot mis-slot a trigger, which is the failure mode worth ruling out: they sort to
the end (`AXIS_GAS=22`, `AXIS_BRAKE=23` after `RTRIGGER=18`), so `positions()` puts LT at 4 and RT at
5 whether they are enumerated or not - with them `[0,1,11,14,17,18,22,23]`, without
`[0,1,11,14,17,18]`, index 4 and 5 identical in both.

And in the field the two triggers behave as two signals, not as one signal read twice: 15:43:11 axis 4
carries `guide=0.082` while axis 5 is resting at `-0.81`; 15:43:13 axis 5 runs to `0.97` while axis 4
sits at `0.09`. The only real duplication anywhere in this pipeline is GUIDE's own copy of an axis
against the engine's live value - `guide=0.000` vs `engine=-0.804` in the line above - and that is the
divergence the mirror repair exists for, which writes only downward and so can release a phantom but
never create one.

## The restart that broke the triggers: a rest the floor let through

Restarted 16:15, the triggers went from clean to unusable, and the log says why in one line that had
been scrolling past for sessions:

```
16:16:22 MMonoPad learning: dev=0 axis=4 engine=-0.55294 held at rest for GUIDE until the convention is known
16:16:24 trigger convention: gt5=RT cannot be settled from rest (rest=-0.80 …): held at rest and asking again …
16:17:50 MMonoPad mirror: action=Moon Interact axis=5 ji=-1 guide=0.110 engine[0:0.110] threshold=0.2 bool=true
16:18:11 MMonoPad trace: d0 a4 guide=0.000 engine=0.000 | d0 a5 guide=0.110 engine=0.110 | latches=0
16:18:11 MMonoPad trace rows: d0: 2=-0.004 5=0.110 | d-1: 5=0.110 2=-0.004 |
```

`guide=0.110 … bool=true` with nobody near the pad, for minutes, on a value that never moved. The
axis is at `+0.11`, which is the **unsigned** spelling of the same pot residual: the trigger has
already been handed to the engine in the units the game was authored for, so nothing is negative and
the floor in `_allowed_axis_value` steps aside. And GUIDE's action bool does not care about the
threshold printed beside it:

```gdscript
# guide_input_mapping.gd:_update_state
	for modifier:GUIDEModifier in modifiers:
		input_value = modifier._modify_input(input_value, delta, value_type)
	_value = input_value          # stored before the triggers run
# guide_action.gd:_update_value
			_value_bool = abs(value.x) > 0
```

**`actuation_threshold` gates the trigger *state*, not the value the action carries, and the bool is
`abs(value) > 0`.** So the released-but-positive `+0.11` is, to the game, a control held down -
`Moon Interact` lit and never going out, which is what "totally broken" was. The same rule explains
the earlier clean session's `axis=4 guide=0.082 … bool=true`: even the good passes carried an
actuated action at rest, and it looked clean because that action happened not to do anything
catastrophic at that moment.

**The answer to "does observing it change it?" is: not by reading, yes by what reading comes with.**
Nothing in the port takes a different arithmetic path because a log is open - `_trace_on()` gates
printing only (`_note_any_row` and friends return early on it, nothing else consults it). What does
change is traffic and squeeze. A settled axis is quiet: when the convention is resolved the Java half
learns its own null and writes an authored rest that reaches GUIDE as exactly `0.000`, and bool is
false - `guide=0.000 engine=-0.804 bool=false` is that state. An axis that never gets a squeeze
stays undecided, is pinned while undecided, and then handed over with its residual intact once the
ladder gives up. The traced passes are the passes where somebody is *playing* and squeezing during
the first seconds, and where `am start`/wakeup and screen-on events put extra motion through the
queue; the untraced restart is a quiet device, no squeeze inside the ladder's ~8 s, and a positive
rest left standing. Correlation with observation, cause in the ordering - and both halves of that are
now wrong in a way that can be fixed rather than worked around.

**0.5.36 makes the released state exact in the one place the game reads.** `_allowed_axis_value`
gained a learner and a second verdict: an axis's own resting reading, followed with the Java side's
rule that a lower reading is always believed, reads as *released* and is written to GUIDE as exactly
zero, in either sign. A squeeze past the band (`NULL_BAND = 0.12`, well inside the game's own `0.2`)
still arrives whole; a stick parked at a nonzero value on axis 4 or 5 is not a trigger and keeps its
value; a rest learned above `NULL_PRESS_SENSE = 0.3` is a control parked in a pressed position and
silences nothing; and the learner is fed the raw engine reading and the incoming event, never a value
the port itself wrote. New field line, once per axis, in the same voice as the floor:

```
MMonoPad null: axis=5 engine=0.11 read as released: it is this axis's own resting reading,
and GUIDE actuates on any nonzero value (port: …)
```

Case I in the guide suite covers it against the real addon (`I residual: trigger resting at +0.09
reads 0.0 (GUIDE bool false), squeeze reads 0.61, stick keeps 0.35: PASS`), and the runner's line
filter gained the `I ` prefix, which is why the case ran silently before it was added.

**And the process lesson, since it cost a build:** the GD scripts ship as compiled `.gdc` in
`assets/patch/`, produced by `patch-src/build.sh`, and the pack's `patchset=` digest is a digest of
*those bytes*. Editing `patch-src/steam-stub/gg/scripts/game/steamworks.gd` and rebuilding the APK
ships the old behaviour and reports `pck unchanged: … patchset=a17e5fbb…` - which is the log line
that caught it. A GD change needs `GODOT=godot4 patch-src/build.sh` before `scripts/build-apk.sh`,
and the `patchset=` must move for the change to be on the device.

## The launch after a pack refresh

Worth its own short note because a player would meet it as a broken game: installing 0.5.36 over
0.5.35 and starting it once showed `Error! Unable to set up the godot engine, aborting` on screen.
The log of that run (`pid 8344`) ends where an engine never got going -

```
16:37:57.800 MMono   : refreshed 1 patched entry in MONOMOON.pck
16:37:58.002 MMono   : pck refreshed 1 entries: sha256=18f9517e… patchset=41f611dd…
16:37:58.009 VRI[MMonoApp]: visibilityChanged oldVisibility=false newVisibility=true
```

- pack refreshed, activity raised, and no `godot` line at all, no `trigger map:`, no crash, no
`FATAL`, no `SCRIPT ERROR`. Force-stopping and starting again (`pid 8443`) came up normally on the
same pack: `pck unchanged: sha256=18f9517e…`, `trigger map: gt4=LT[0.00..1.00] gt5=RT[0.00..1.00]`,
and `MMonoPad trace rows: every row quiet` from the first second.

So the failure is in the *refresh path meeting a live install*, not in the pack: the patched entry is
written, the manifest rewritten, and the engine that starts in the same process cannot set up - which
is what the pack reader's own warning anticipated for a badly extracted `.gdc` (`set_code_buffer`),
except that here there is no signal and the same bytes boot one process later. Two candidate
differences between the two launches are worth knowing before this is called a heisenbug: the first
launch reads the pack while it has just been rewritten by *that* process (`deployPatches` →
`renameTo` into `files/game/MONOMOON.pck`), and the second reads a pack some other process wrote. The
second thing worth knowing is that the game is recoverable by relaunching, which is why it did not
look fatal from the couch.

Reproduce it deliberately before drawing a conclusion: update the APK with a changed patch set and
start it once, rather than concluding from a single launch that the refresh is safe or broken.

## Status

Defects 1–4 above are the trigger-convention family; defect 2 (the floor) is in 0.5.23 and the
symptom survived it, because the reports of the last week were two different faults wearing the same
shirt: the trigger rest *and* the latched pointer described here. Both are fixed as of 0.5.30
(trace on in the field build); 1, 3, 4 and 5 of the trigger list remain open, and the pad in daily
use still rests at 24 and 27 counts of 0..255.

As of the 0.5.32 field pass on the Retroid, the right trigger behaves - squeeze opens, release
closes - and neither trigger action rests actuated (`bool=false`, `guide=0.000`, `latches=0`). One
fault is open: **the left trigger toggles the book several times while it is being released.** It is
open against the current patch bytes, which the pack manifest now proves rather than assumes, and it
has two candidate causes above, separated by one capture that needs a thumb on the left trigger
while the log runs. The pack identity check is in 0.5.33; nothing about the trigger behaviour
changed between 0.5.32 and 0.5.33.

The 15:03 session in the two sections above changes the shape of that. **The left trigger and the
right trigger both worked for the player** (about ten actuations, about ten inputs), the release
storm did not reproduce, and the trace says the trigger conventions resolved instead of going
`unresolved` as they did in the storm session. So the storm is intermittent and tracks the
convention resolution, not the pack and not the binding. Two things are open:

- **Root lead (open): the pad's identity is decided twice, in two name spaces.** Godot picks the
  trigger convention by hashing the pad's *name*; the port measures the convention per *Android*
  name and the engine renames the pad to the mapping's name. One flip of that choice moves the
  value every trigger binding reads by 0.81 across a 0.2 threshold with nobody touching the pad, and
  it happened inside a single session (`0.00` at 15:03:43.291, `-0.81` at 15:03:44.145, no reconnect
  between). Fixing this means one identity shared by both halves, not a better guess.
- **Latent defect (open): GUIDE's boolean on the left trigger is true at rest forever**
  (`guide=0.082 … bool=true`, because `_value_bool = abs(value) > 0` and a resolved trigger rests at
  +0.08, which the negative-only floor leaves alone). Harmless while the game reads the thresholded
  analog value; it is one consumer away from being the moon-lit-from-frame-one fault again.

The storm itself stays open as intermittent: reproduce it by catching the session where
`trigger convention unresolved` appears, since that is the state it has lived in so far.

0.5.34 does not change any trigger arithmetic. It gives the two halves one vocabulary for what the
measurement did (`held` / `resolved` / `give-up`, section above), so the next storm report says
which of the three the axis was in instead of leaving it to inference, and it puts the
`resignInput`-gate question in a form that can be answered from a log: an axis whose floor line
reads `(port: resolved)` is being corrected twice over, and one that reads `(port: give-up)` with a
rest near `+0.08` once the pad is measured is the pad's own residual, not the mapping's.

0.5.35 is clean on the Retroid per the player, with the left trigger squeeze-answered and the right
trigger floor-covered, and the retry it shipped proved inert (section above): the ladder is re-run on
the next resting sample rather than on a squeeze, so both retries are spent before the player's next
press reaches the axis.

The suspicion behind this build's audit came out right, and it is not a mapping fault. The pad is
mapped correctly on both ends, and the `-0.81` that kept showing up is the pad's `+0.09` resting
residual seen through Godot's own signed trigger mapping, `engine = 2 * sent - 1`, fitted exactly on
four measurements. What is missing is that the ladder judges an engine-side reading against an
Android-side range and refuses to send anything while it decides: for a pad whose two halves disagree
by construction it has no observation that can separate the conventions, so it can only lose. The
change that follows from that is a probe with *two* sent values, which measures the slope and the
offset instead of guessing between two guesses - not probe ordering, which was the previous framing
and is only the symptom. Both halves' states, their exits and the bound on the failure that matters
are in the table above; nothing in the path persists, so no bad state outlives a replug.

The shortest true statement of the original bug, from the same measurement: this pad's right trigger
pot rests at `25/255 = 0.098`, which GUIDE would not actuate, and Godot reports that same value as
`-0.804`, which GUIDE reads with `abs()`. Nothing else was involved - no axis duplication, no stale
row, no second reader of the pot, the sticks and the hat stay on their own codes, and `GAS`/`BRAKE`
are compat ranges with nothing driving them.
