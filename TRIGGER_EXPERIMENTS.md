# Trigger experiments: the axis-mapping route

Branch `new-trigger-experiments`, cut from `value-route-end-2026-12-04` (`5189f5eab6`, 0.5.36, pack
`18f9517e688894dc45677e5f8ea7ed9fef298e7e5d2764db287efc906a156fe3`, patch set
`41f611dd80097b6b3858f9f0dfb86c6de7d83cd6e4b302f602f6026f3f61` - see the tag message for the exact
pair). `TRIGGER_ISSUES.md` stays as the record of the route this branch abandons; findings for the
new route go here as they happen.

## The decision

Stop mutating trigger values on their way to the engine. Everything measured and rewritten on the
Java side - the convention ladder, its stages, the squeeze probe, the retries, the give-up - and the
engine-side pin that hid an undecided axis from the game, come out. The reason is not that they were
wrong in detail but that they never once produced a *verdict*: three field sessions and two audits
later the ladder still could not tell one convention from the other from a resting reading, the retry
shipped inert, and the only thing the machinery reliably did was change which wrong the player got.
The player's summary of 0.5.36: **sticks fine, triggers twitchy**.

The working hypothesis instead:

> The engine or G.U.I.D.E is reading the triggers from the wrong axis, or from an axis whose identity
> it got wrong, and the exotic values are a *symptom* of that, not a pad measurement problem.

Corroboration from the player: **LT and RT sometimes step on each other's actions.** Two controls
driving each other's actions is not a resting-residual phenomenon; it is what a wrong axis index
looks like.

## What the old route established, and keep as fact

These measurements are solid and are the starting point here, because they came from the kernel and
the input system rather than from anything the port wrote.

| fact | source |
|---|---|
| the pad exposes 8 ABS codes; the only 0..255 pots are `ABS_Z`(22 counts at rest) and `ABS_RZ`(25) | `getevent -pl` |
| the vendor keylayout maps them one-to-one: `0x02→LTRIGGER`, `0x05→RTRIGGER`, `0x03→Z`, `0x04→RZ`; `Z`/`RZ` are the right stick | `dumpsys input`, `Joystick Input Mapper: Axes` |
| `GAS`/`BRAKE` appear in `InputDevice.getMotionRanges()` but not in the mapper's `Axes:` list | same |
| Android's port-side table picked the right axes: `trigger map: gt4=LT[0.00..1.00] gt5=RT[0.00..1.00]` | app log |
| Godot's `Input.get_joy_axis(dev, 4/5)` reports the same rest as `2·v−1` of the Android value (22/255 → −0.827, 25/255 → −0.804) | app log, three sessions |
| G.U.I.D.E's action bool is `abs(value) > 0` (`guide_action.gd:_update_value`) and the mapping stores `_value` from the modifiers **before** the triggers run (`guide_input_mapping.gd:_update_state`), so `actuation_threshold` does not gate the value the action carries | vendored addon |

The last row is why a `+0.11` rest is as bad as a `-0.81` one, and it is a fact about GUIDE, not about
this pad.

## Open questions that the value route could not answer

1. What does Godot think each axis of this pad *is*? (`Input.get_joy_info(device)` is the mapping the
   engine resolved; nothing in this port has ever printed it.)
2. When one finger squeezes LT and nothing else moves, which engine axes change? Which GUIDE actions
   go true? That single experiment distinguishes "wrong axis index" from "right axis, wrong units",
   and it has never been run.
3. What does G.U.I.D.E's `joy_index = -1` aggregate contribute? Its row is *max magnitude across
   devices* per axis; if the aggregate is fed by an axis the pad did not move, a binding on `-1` can
   actuate from a control the player is not touching. `trace rows` has shown `d-1` mirroring `d0`,
   and the port already has one documented bug of this shape (the aggregate holding `-0.835` while the
   device row was floored).
4. Does the game bind these actions through G.U.I.D.E contexts only, or also through Godot's own
   `[input]` actions (the pack carries `joy_axis` entries), and do the two disagree about which axis
   number is which trigger?

## Prior art

The port is not novel and neither is this problem; the accepted answer everywhere is *a mapping
table*, not a runtime guess. Written up in full at `local://prior-art.md` (source-verified
against the Godot 4.6 tag, SDL2, G.U.I.D.E main, AOSP). The parts that decide anything here:

- **Where an Android axis becomes a `JoyAxis`**: `GodotInputHandler.onInputDeviceAdded` keeps the
  pad's `MotionRange`s that come from a joystick/gamepad source, dedupes, sorts by axis constant
  and hands out *positions* - and logs each one (`- Mapping Android axis 17 to Godot axis 4`).
  There is no semantic table in the Java layer at all.
- **The mapping layer is the engine's own fix mechanism**: `Input.add_joy_mapping(row, true)`
  registers an SDL-style row and rebinds a connected pad, matched by the first CSV field == the
  uid Godot derives from the first sixteen characters of the Android device name. PR #106021
  ("Fix Xbox Controller on Android", 4.5) ships exactly such a row for this pad's name, and
  `gamecontrollerdb.txt` carries uid-keyed Retroid rows, one of them with the triggers swapped.
- **Godot's action layer expects triggers in 0..1** and skips the desktop normalisation on Android
  (`input.cpp`: `#ifndef ANDROID_ENABLED // Android trigger values are already between 0.0f and
  1.0f`). 4.6 also carries PR #114363, "Fix Android joypad triggers range". Half-axis bindings
  (`+a4`) are parsed as "positive half of a signed axis" and rescale - that is the mechanism the
  4.5 Xbox row uses and the mechanism that misfires here.
- **`Input.get_joy_info()` is documented always-empty on Android** (PR #114338, which would fill
  it, closed unmerged), so the engine's resolved mapping can only be read from its log.
- **GUIDE is not where this is fixable**: its deadzone is sign-symmetric (`-0.81 → -1.0`), its
  trigger bool is `abs(value) > actuation_threshold`, and its contexts are not device-scoped.
  Feed GUIDE a correct 0..1 trigger from the mapping layer and it needs nothing of its own.
- Upstream still open on exactly this shape: #56181 (L2/R2 swapped on Android), #108982 (trigger
  buttons incorrectly mapped on Android).

## Experiment 1, run: whose axis is what

Printed by 0.5.39 on the Retroid with the built-in pad, hands off. The engine's own connect log:

```
GodotInputHandler: === New Input Device: Xbox Wireless Controller
GodotInputHandler:  - Mapping Android axis 0  to Godot axis 0
GodotInputHandler:  - Mapping Android axis 1  to Godot axis 1
GodotInputHandler:  - Mapping Android axis 11 to Godot axis 2
GodotInputHandler:  - Mapping Android axis 14 to Godot axis 3
GodotInputHandler:  - Mapping Android axis 17 to Godot axis 4
GodotInputHandler:  - Mapping Android axis 18 to Godot axis 5
GodotInputHandler:  - Mapping Android axis 22 to Godot axis 6
GodotInputHandler:  - Mapping Android axis 23 to Godot axis 7
```

`17`/`18` are `AXIS_LTRIGGER`/`AXIS_RTRIGGER`, so **the axis the game reads has never been the
wrong one**: `TRIGGER_LEFT`=4 and `TRIGGER_RIGHT`=5 are the physical triggers, `22`/`23`
(`BRAKE`/`GAS`, which the joystick mapper does not even deliver events for) land at 6/7, and the
right stick at 2/3 - which is what the game's own bindings say too:

```
MMonoPad joybind: ctx=Game Controller action=Move          kind=joy_axis_2d ji=-1 x=0 y=1
MMonoPad joybind: ctx=Game Controller action=Moon          kind=joy_axis_2d ji=-1 x=2 y=3
MMonoPad joybind: ctx=Game Controller action=Moon Interact kind=joy_axis_1d ji=-1 axis=5 trigger=guide_trigger_pressed(0.2)
MMonoPad joybind: ctx=Game Controller action=Inventory     kind=joy_axis_1d ji=-1 axis=4 trigger=guide_trigger_pressed(0.2)
```

The app's own enumeration of the same device (`pad connected: ... godot-axes`) reports ten ranges
- `X Y Z RZ HAT_X HAT_Y LT RT GAS BRAKE`, triggers at rank 6/7 - so the engine's filtered list is
not the raw list (the two hat ranges drop out and the numbering shifts), and the engine's log, not
the app's rank guess, is what a mapping has to be written against. Both agree on the thing that
matters, and so does the arithmetic: `Android dumpsys` gives the pad `LTRIGGER: min=0.000,
max=1.000, flat=0.000` with `rawAxis=2 (ABS_Z), rawMin=0, rawMax=255`, the pad rests at 22 counts
= 0.086, and the engine reports axis 4 resting at **-0.827 = 2·0.086 − 1**.

That is the answer to the branch's question, and it is neither of the two the value route was
arguing about:

> The engine matched the pad's name to its built-in row
> `58626f7820576972656c65737320436f,"Xbox Series X Controller",…,lefttrigger:+a4,righttrigger:+a5`
> (row extracted from the export template's compiled-in `godotcontrollerdb`). The `+` tells the
> engine to read a *signed* axis's positive half, so the pad's unsigned 0..1 travel is put through
> `2v − 1`: released 0.086 arrives as -0.828, a half-press straddles zero, and GUIDE's
> `abs(value) > threshold` decision is actuated by the control at rest.

The axis was right. The **units in the mapping** are wrong, in the middleware layer, exactly where
prior art says this class of defect lives.

## Experiment 2: register the row the pad should have got

`_apply_joy_mapping` registers the same row for the same uid with the half-axis transform removed -
`lefttrigger:a4,righttrigger:a5`, every button and stick binding copied from the engine's own row -
through `Input.add_joy_mapping(row, true)`, which rebinds the connected pad. Nothing rewrites a
value on the way: the engine's canonical trigger simply becomes the 0..1 the pad sends, GUIDE's
0.2 threshold now sits above the 0.086 rest instead of below a -0.828 phantom, and the two GUIDE
gates in `steamworks.gd` become provable dead weight rather than load-bearing.

It is keyed on the uid, so only pads that got this row from the engine's database are touched, and
it is gated on `debug.monomoon.joymap` so one install can be read with and without it:
`adb shell setprop debug.monomoon.joymap 1`.


## The removal

Removed on this branch (the route, not the telemetry):

- `app/MMonoPadTable.java`, `app/MMonoPadMap.java`: the axis table, the convention ladder and its
  stages, the squeeze probe, `PROBE_ASKS` retries, the give-up, and the parsed engine rows.
- `app/MMonoPadState.java` and the engine→app row channel that fed the ladder.
- In `app/MMonoApp.java`: `restTriggers` and the `MotionEvent` axis rewrite in
  `dispatchGenericMotionEvent`, the per-slot fix/axis/learning arrays, the learned-null tuner, the
  pin (`learning` publish) and the `debug.monomoon.triggers` property. Pad events now go to the engine
  exactly as Android delivered them.
- In `steamworks.gd`: `_read_learning`, `_held_axes` and the undecided-axis pin, the `(port: …)`
  suffix that described the port's own verdict, and the row publication aimed at the Java half.
- `scripts/test-padmap.sh`, and the harness cases that pinned or unpinned an axis (E2, E4).

Kept, deliberately:

- The mirror repair (GUIDE's shadow axis/keys/mouse rows refreshed from the engine) and the phantom
  latch release. These fix *stale state in GUIDE*, which is a different fault from trigger units, and
  they are the part that has never been suspected of causing twitchiness.
- `_allowed_axis_value`'s negative floor and resting-null (`MMonoPad floor:` / `MMonoPad null:`).
  These are a band-aid on the symptom GUIDE's `abs(value) > 0` creates, they stay **only** so the game
  is playable while the mapping question is answered, and each one logs once so a field report can see
  whether they are the thing still holding a trigger up. When the mapping is right they should be
  provably unnecessary, and they go.
- All telemetry: `MMonoPad rest:`, `MMonoPad trace:`, `MMonoPad mirror:`, `trace rows`, `trace
  buttons`, and the io channel counters.

## Experiment 1: what is on which axis

Nothing is rewritten, so the only remaining question is identity. One build that prints, once per pad,

- `Input.get_joy_info(dev)` (the axis/button mapping the engine resolved for this pad) and
  `Input.get_joy_name(dev)`;
- every G.U.I.D.E binding that names a joy axis or joy button, with its `axis`, `joy_index` and
  `actuation_threshold`, per enabled context - the question being which *number* the game thinks LT
  and RT are;
- a mover trace: for engine axes `0..N`, every value that ever differs from the value at rest, with
  the timestamp, so that "one finger on LT" becomes a set of axes that moved and a set of actions that
  went true.

Then, by hand: squeeze LT alone, release; squeeze RT alone, release; press LB, RB; nudge each stick.
The expected shape of a confirmed mapping fault is an axis other than 4/5 moving under a trigger
finger, or one trigger's squeeze lighting an action bound to the other axis.

## Result: the mapping route, measured on a synthetic pad (12-04, 0.5.42)

The engine's own row for this pad, taken verbatim out of the shipped binary
(`strings libgodot.android.arm64-v8a.release.so | grep ^58626f78`):

```
58626f7820576972656c65737320436f,Xbox Series X Controller,a:b0,b:b1,back:b4,misc1:b15,
dpdown:b12,dpleft:b13,dpright:b14,dpup:b11,guide:b5,leftshoulder:b9,leftstick:b7,
lefttrigger:+a4,leftx:a0,lefty:a1,rightshoulder:b10,rightstick:b8,righttrigger:+a5,
rightx:a2,righty:a3,start:b6,x:b2,y:b3,platform:Android,
```

The two `+` are the whole fault: they tell the engine the axis carries a signed
half-range, so it rescales `2v-1`, and this pad's unsigned trigger resting at 22/255
arrives at -0.83. `Input.add_joy_mapping` takes one SDL-style row whose **first field is
the uid** (`input.cpp`: `const String uid = p_mapping.get_slicec(',', 0)`) and **appends**
it to `map_db`; a pad resolves to the first row that carries its uid, which is the
built-in one. So the fix is `Input.remove_joy_mapping(uid)` and then `add_joy_mapping(row,
true)` with the engine's own row minus the `+`. Adding without removing was tried first
and is a silent no-op: the log said `MMonoPad joymap: … registering …` and the pad went on
reading `-0.796`/`-0.820` at rest, the same numbers as with the fix switched off.

Measured with `scripts/fakepad.c --layout xbox --trigs LT:22,RT:25 --press RT:255
--press-after 6 --release-after 6` - a uinput pad carrying the same device name, so the
same uid and the same mapping lookup, because the real pad cannot be driven from a shell:

| moment | `MMonoPad trace` (engine) | GUIDE | `latches` |
| --- | --- | --- | --- |
| at rest | `a4=0.102 a5=0.086` | `guide=0.000`, `bool=false` | 0 |
| held down | `a4=1.000` | `guide=1.000` | 0 |
| released | `a4=0.098`, `MMonoPad mover: … returns to 0.102` | `guide=0.000`, `bool=false` | 0 |

The port's own gates printed nothing in that window: with the mapping right, the pad's
resting 0.086 is under the game's 0.2 threshold and `_allowed_axis_value` has nothing to
correct. Two bugs in the harness hid this for a run each: `--trigs` advanced the argument
index twice, so the flag after it was skipped and the scripted press never fired, and the
argument loop stopped one short of the last argument, so a trailing `--hold` was ignored.
Both are fixed; a run that "shows the fix does nothing" should check them first.

The pad in daily use is confirmed the same way only by a player, since the shell cannot
write its event node (`sendevent: /dev/input/event5: Permission denied`, SELinux `shell`
domain, no root).
