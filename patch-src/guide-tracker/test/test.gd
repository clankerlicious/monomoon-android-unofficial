extends Node

## Throwaway harness for the held-trigger fix, headless on the engine the
## phone ships (4.6.3) against real GUIDE code plus the real patch sources.
##
##  A) the injected watchdog releases a phantom entry in GUIDE's shadow axis
##     table after its debounce, not instantly.
##  B) a joypad event that something else claims still reaches GUIDE's table.
##     The release is the case that matters: upstream GUIDE only fills its table
##     from `_unhandled_input`, so a claimed release leaves the axis held, while
##     the port's tracker takes pad events in `_input` and sees it. Checked
##     inside the watchdog's 10-frame window so the watchdog cannot be what
##     clears it.
##
## The phantom lives on device id 99, which is not connected: GUIDE resolves
## bindings through `_joy_index_to_device_id`, so it cannot reach this entry and
## the test cannot move a real binding.

const PHANTOM_DEV := 99
const AXIS := 5

var _st = null
var _axes = null
var _frames := 0
var _phase := "boot"
var _saw_press := false
var _probe_action = null
var _probe_ctx = null
var _c_ok := false


func _ready() -> void:
	await get_tree().process_frame      # GUIDE instruments with call_deferred
	await get_tree().process_frame
	_st = GUIDE.get("_input_state")
	_axes = _st.get("_joy_axes")
	if not (_axes is Dictionary):
		print("FAIL no GUIDE shadow table, got ", _axes)
		print("RESULT FAIL")
		get_tree().quit(1)
		return
	print("axes at boot: ", _axes)
	_axes[PHANTOM_DEV] = {AXIS: 0.7}
	_phase = "watch"


func _held() -> float:
	return float((_axes.get(PHANTOM_DEV) as Dictionary).get(AXIS, -1.0))


func _process(_delta: float) -> void:
	match _phase:
		"watch":
			_frames += 1
			if _held() <= 0.001:
				var ok := _frames >= 10 and _frames <= 30
				print("A watchdog released phantom after ", _frames, " frames: ",
					"PASS" if ok else "FAIL(wanted 10..30)")
				add_child(_Eater.new())
				_push(0.9)
				_phase = "press"
				_frames = 0
			elif _frames > 90:
				print("A watchdog never released the phantom: FAIL")
				print("RESULT FAIL")
				get_tree().quit(1)
		"press":
			_frames += 1
			if _held() > 0.5:
				_saw_press = true
				print("  GUIDE table holds ", _held(), " after a claimed press")
				_push(0.0)
				_phase = "release"
				_frames = 0
			elif _frames > 2:
				print("B GUIDE never took the claimed press: FAIL (no baseline)")
				# The expected end of the upstream run, and still a verdict: the
				# runner treats a run that stops without one as a broken test
				# rather than as this bug.
				print("RESULT FAIL")
				get_tree().quit(3)
		"release":
			_frames += 1
			if _held() <= 0.001:
				print("B claimed pad events reach GUIDE (press ", _saw_press,
					", release cleared in ", _frames, " frame): PASS")
				_build_context()
				_phase = "act-warm"
				_frames = 0
			elif _frames > 2:
				print("B GUIDE still holds ", _held(), " after a claimed release: FAIL")
				print("RESULT FAIL")
				get_tree().quit(2)
		"act-warm":
			# GUIDE only starts listening to an input when the action that uses it
			# begins usage, which the enable queues; a key pressed before that is
			# news the input never hears about.
			_frames += 1
			if _frames >= 10:
				_press_key(true)
				_phase = "act-press"
				_frames = 0
		"act-press":
			_frames += 1
			var line := str(get_node("/root/MMProbe").get("_act_line"))
			if line.contains(ACT_NAME):
				# The point of the probe is that it names the input behind the
				# action: a line saying only "something is pressed" cannot tell a
				# stuck trigger from a stuck button from a stuck key.
				_c_ok = line.contains("key{") and line.contains("trig=pressed")
				print("  ", line)
				print("C action probe reports the actuation and its input: ",
					"PASS" if _c_ok else "FAIL(input not named)")
				_press_key(false)
				_phase = "act-release"
				_frames = 0
			elif _frames > 40:
				print("C action probe never reported the actuation: FAIL (last '", line, "')")
				print("  contexts=", GUIDE.call("get_enabled_mapping_contexts"))
				print("  keys wanted=", int(ACT_KEY), " state=", _st.get("_keys"),
					" input=", _probe_ctx.mappings[0].input_mappings[0].input.get_script()
						.resource_path.get_file(),
					" value=", _probe_ctx.mappings[0].input_mappings[0].input.get("_value"))
				print("  action value_bool=", _probe_action.get("value_bool"),
					" state=", _probe_action.get("_last_state"))
				_c_ok = false
				_check_convention()
		"act-release":
			_frames += 1
			if str(get_node("/root/MMProbe").get("_act_line")) == "-":
				print("C release clears the action probe: PASS" if _c_ok else
					"C release cleared, but the actuation line was wrong")
				_check_convention()
			elif _frames > 40:
				print("C action probe still holds after release: FAIL (last '",
					str(get_node("/root/MMProbe").get("_act_line")), "')")
				_c_ok = false
				_check_convention()


## The trigger convention itself, decided by GUIDE's own deadzone and pressed
## trigger at the threshold MONOMOON's Moon Interact uses: a trigger resting
## where Godot's Android path leaves a 0..1 axis reads as actuated, and resting
## where the game was authored to find it does not. Run through the addon's real
## code rather than a simulation of a pad, because it is the arithmetic that is
## wrong and headless Godot has no pad to report to.
const REST_AS_ANDROID := -0.82   # 2v-1 of the pad's own 0.09 at rest
const REST_AS_GAME := 0.09       # what the pad and the desktop agree on
const MOON_THRESHOLD := 0.2

## E) GUIDE's shadow row is refreshed from the engine rather than left for the
## watchdog: a row holding 0.9 for an axis the engine reads as rested comes down, the
## ANY_JOY_DEVICE_ID aggregate follows it, and a row that was already right is left
## alone - no rewrite, no signal. A headless run has no pad, so the engine is passed
## in as a function; on the phone it is `Input.get_joy_axis`.
const SYNC_DEV := 98
const ANY_JOY := -1
var _e_ok := false


func _check_sync() -> void:
	var patch = get_node("/root/MMSteam")
	var row := {AXIS: 0.9, 0: 0.25}
	_axes[SYNC_DEV] = row
	var resting := func(_dev, _axis): return 0.0
	var changed: int = patch._sync_device(SYNC_DEV, row, resting)
	var again: int = patch._sync_device(SYNC_DEV, row, resting)
	var any_row = _axes.get(ANY_JOY, {})
	var anyv := float(any_row.get(AXIS, 0.0)) if any_row is Dictionary else 0.0
	_e_ok = changed == 1 and again == 0 and float(row[AXIS]) == 0.0 and anyv <= 0.001
	print("E shadow row refreshed from the engine (axis5=", row[AXIS], " any=", anyv,
		", second pass wrote ", again, "): ", "PASS" if _e_ok else "FAIL")
	_axes.erase(SYNC_DEV)


func _check_convention() -> void:
	_check_sync()
	var dead := GUIDEModifierDeadzone.new()
	var trig := GUIDETriggerPressed.new()
	trig.actuation_threshold = MOON_THRESHOLD
	var type := GUIDEAction.GUIDEActionValueType.BOOL
	var android := dead._modify_input(Vector3(REST_AS_ANDROID, 0, 0), 0.0, type)
	var authored := dead._modify_input(Vector3(REST_AS_GAME, 0, 0), 0.0, type)
	var fires := trig._is_actuated(android, type)
	var quiet := not trig._is_actuated(authored, type)
	print("  GUIDE sees ", android.x, " for the Android rest and ", authored.x,
		" for the authored one; actuation_threshold=", MOON_THRESHOLD)
	var d_ok := fires and quiet
	print("D Android's trigger rest actuates the game and the authored one does not: "
		+ ("PASS" if d_ok else "FAIL(fires=%s quiet=%s)" % [str(fires), str(quiet)]))
	var f_ok := _check_floor(trig, dead, type)
	var i_ok := _check_residual()
	var g_ok := _check_phantoms()
	var h_ok := _check_any_row()
	print("RESULT PASS" if d_ok and f_ok and g_ok and h_ok and i_ok and _c_ok and _e_ok else
		"RESULT FAIL(D=%s F=%s G=%s H=%s I=%s C=%s E=%s)" % [str(d_ok), str(f_ok), str(g_ok),
			str(h_ok), str(i_ok), str(_c_ok), str(_e_ok)])
	get_tree().quit(0 if d_ok and f_ok and g_ok and h_ok and i_ok and _c_ok and _e_ok else 5)


## F) The floor. GUIDE decides with `abs()` - D above proves that with the addon's own
## deadzone and pressed trigger - so the answer is not to argue about the sign but to refuse
## to show the game one: on a trigger axis the value handed to GUIDE is never negative, and
## on any other axis the negative half is somebody's stick and stays. A pad resting at
## `REST_AS_ANDROID` must therefore quiet the very trigger D shows actuating. `_input` is
## checked too, because that is where GUIDE picks the value up, before any per-frame repair.
func _check_floor(trig, dead, type) -> bool:
	var patch = get_node("/root/MMSteam")
	var signed_rest := func(_d, a): return REST_AS_ANDROID if a == AXIS else -0.5
	var row := {AXIS: 0.9, 0: 0.9}
	patch._sync_device(SYNC_DEV, row, signed_rest)
	var sync_ok := absf(float(row[AXIS])) < 0.001 and absf(float(row[0]) + 0.5) < 0.001
	var actuates: bool = trig._is_actuated(
		dead._modify_input(Vector3(float(row[AXIS]), 0, 0), 0.0, type), type)
	var ev := InputEventJoypadMotion.new()
	ev.device = SYNC_DEV
	ev.axis = AXIS
	ev.axis_value = REST_AS_ANDROID
	patch._input(ev)
	var ev_ok := absf(ev.axis_value) < 0.001
	ev.axis = 0
	ev.axis_value = -0.5
	patch._input(ev)
	var stick_ok := absf(ev.axis_value + 0.5) < 0.001
	_axes.erase(SYNC_DEV)
	print("F floor: trigger axis reads ", row[AXIS], " (actuates=", actuates,
		"), stick axis keeps ", row[0], ", _input raised the event=", ev_ok,
		" and left the stick=", stick_ok, ": ",
		"PASS" if sync_ok and not actuates and ev_ok and stick_ok else "FAIL")
	return sync_ok and not actuates and ev_ok and stick_ok


## I) the other spelling of the same fault. `guide_input_mapping.gd:_update_state` assigns `_value`
## from the *modifiers* and only then runs the triggers, so `actuation_threshold` never gates the
## value, and `guide_action.gd:_update_value` sets `_value_bool = abs(value.x) > 0`. F proves the
## game is quiet when the axis reaches it as exactly zero; this case is what happens when the pad
## hands the engine its 0..1 residual instead of a signed rest: `+0.09` is not negative, so the
## floor leaves it, and GUIDE calls an untouched trigger actuated. So the axis's own resting reading
## has to read as released as well - while a squeeze past the band still arrives at the game, and a
## stick parked at a nonzero value on another axis is nobody's trigger and keeps its value.
const NULL_DEV := 97

func _check_residual() -> bool:
	var patch = get_node("/root/MMSteam")
	var rest := func(_d, a): return REST_AS_GAME if a == AXIS else 0.35
	var row := {AXIS: 0.9, 0: 0.0}
	var quieted := true
	var rested := 0.0
	for i in 4:
		patch._sync_device(NULL_DEV, row, rest)
		quieted = quieted and absf(float(row[AXIS])) < 0.001
		rested = float(row[AXIS])
	var bool_at_rest := absf(float(row[AXIS])) > 0
	var squeeze := func(_d, a): return 0.61 if a == AXIS else 0.35
	patch._sync_device(NULL_DEV, row, squeeze)
	var press_ok := float(row[AXIS]) > 0.5
	var squeezed := float(row[AXIS])
	var stick_row := {0: 0.0}
	patch._sync_device(NULL_DEV, stick_row, func(_d, _a): return 0.35)
	var stick_ok := absf(float(stick_row[0]) - 0.35) < 0.001
	_axes.erase(NULL_DEV)
	print("I residual: trigger resting at +", REST_AS_GAME, " reads ", rested,
		" (GUIDE bool ", bool_at_rest, "), squeeze reads ", squeezed,
		", stick keeps ", stick_row[0], ": ",
		"PASS" if quieted and not bool_at_rest and press_ok and stick_ok else "FAIL")
	return quieted and not bool_at_rest and press_ok and stick_ok


## Case C's mapping: a real GUIDE context with one bool action behind GUIDE's own
## pressed trigger, on the device class the harness can actually drive headless.
## A pad button is no use here - GUIDE resolves joy indices through connected
## devices, of which a headless run has none - while keys arrive exactly as they
## do on the phone, and the game's own menu bindings lit this same probe up that
## way in the device log.
const ACT_NAME := &"mm_probe_action"
const ACT_KEY := KEY_F9

func _build_context() -> void:
	var act := GUIDEAction.new()
	act.name = ACT_NAME
	var key := GUIDEInputKey.new()
	key.key = ACT_KEY
	var trig := GUIDETriggerPressed.new()
	var im := GUIDEInputMapping.new()
	im.input = key
	im.triggers = [trig]
	var am := GUIDEActionMapping.new()
	am.action = act
	am.input_mappings = [im]
	var ctx := GUIDEMappingContext.new()
	ctx.display_name = "mm probe"
	ctx.mappings = [am]
	_probe_action = act
	_probe_ctx = ctx
	GUIDE.enable_mapping_context(ctx)


func _press_key(down: bool) -> void:
	var ev := InputEventKey.new()
	ev.keycode = ACT_KEY
	# GUIDE's shadow state indexes keys by their physical code, so an event that
	# only carries the logical one is a key GUIDE has never heard of. Real key
	# events from Android carry both, which is why this only bites a synthesised
	# event.
	ev.physical_keycode = ACT_KEY
	ev.pressed = down
	get_viewport().push_input(ev)


func _push(value: float) -> void:
	var ev := InputEventJoypadMotion.new()
	ev.device = PHANTOM_DEV
	ev.axis = AXIS
	ev.axis_value = value
	get_viewport().push_input(ev)


## Stands in for anything upstream that takes a pad event for itself.
class _Eater extends Node:
	func _input(event: InputEvent) -> void:
		if event is InputEventJoypadMotion:
			print("  eater claimed axis=", event.axis, " value=", event.axis_value)
			get_viewport().set_input_as_handled()


## G) GUIDE's pointer and key latch. On Android a tap arrives as an `InputEventMouseButton` and a
## pad or on-screen press can arrive as an `InputEventKey`; GUIDE records both out of the *event*
## and clears them only when the matching release arrives, so a release lost upstream holds the
## control for the rest of the session. The field log showed exactly that on this game, whose
## Moon Interact is bound to mouse button 1 and Inventory to button 2 and to a key: all actuated,
## with the engine holding nothing. The engine's own state is the authority, so a latch the engine
## denies has to go and one the engine is genuinely holding must not.
func _check_phantoms() -> bool:
	var patch = get_node("/root/MMSteam")
	var st = patch._state
	if st == null:
		print("G GUIDE state missing: FAIL")
		return false
	var buttons = st.get("_mouse_buttons")
	var keys = st.get("_keys")
	if typeof(buttons) != TYPE_DICTIONARY or typeof(keys) != TYPE_DICTIONARY:
		print("G GUIDE's pointer and key tables unreadable: FAIL")
		return false
	# Two latches with nothing behind them, past the settle window the port gives a live gesture.
	buttons[MOUSE_BUTTON_LEFT] = true
	keys[KEY_E] = true
	patch._pointer_seen_at = 0
	patch._release_phantom_inputs()
	var cleared: bool = not buttons.has(MOUSE_BUTTON_LEFT) and not keys.has(KEY_E)
	# A button the engine really is holding: press it through the engine so `Input` knows, then put
	# GUIDE's copy back and take the settle window away, so what is being tested is the engine
	# predicate and not the clock.
	Input.parse_input_event(_mouse(true))
	if not Input.is_mouse_button_pressed(MOUSE_BUTTON_LEFT):
		# No way to hold a button with no window: report the half that could be tested rather than
		# let the missing half read as a pass.
		buttons.erase(MOUSE_BUTTON_LEFT)
		print("G a pointer latch the engine denies is released (kept-half not testable headless): "
			+ ("PASS" if cleared else "FAIL"))
		return cleared
	buttons[MOUSE_BUTTON_LEFT] = true
	patch._pointer_seen_at = 0
	patch._release_phantom_inputs()
	var kept: bool = buttons.has(MOUSE_BUTTON_LEFT)
	Input.parse_input_event(_mouse(false))
	buttons.erase(MOUSE_BUTTON_LEFT)
	print("G a latch the engine denies is released, one it holds is kept (cleared=", str(cleared),
		" kept=", str(kept), "): ", "PASS" if cleared and kept else "FAIL")
	return cleared and kept


func _mouse(down: bool) -> InputEventMouseButton:
	var ev := InputEventMouseButton.new()
	ev.button_index = MOUSE_BUTTON_LEFT
	ev.pressed = down
	return ev


## H) The aggregate row. A binding whose `joy_index` is -1 reads GUIDE's `ANY_JOY_DEVICE_ID` row,
## which GUIDE recomputes only when it takes an event - and the port corrects a device row without
## an event, so the aggregate is left holding the value from before the correction. The field log
## had the pad's own row floored to 0.000 with the aggregate still at -0.820, which is a book that
## opens by itself and will not shut. The row has to follow the corrected device rows, and the pad
## that genuinely dominates still has to win it.
func _check_any_row() -> bool:
	var patch = get_node("/root/MMSteam")
	if patch._state == null:
		print("H GUIDE state missing: FAIL")
		return false
	var rows = patch._state.get("_joy_axes")
	if typeof(rows) != TYPE_DICTIONARY:
		print("H GUIDE's axis table unreadable: FAIL")
		return false
	var any_row: Dictionary = {}
	rows[patch.ANY_JOY_ROW] = any_row
	any_row[AXIS] = -0.82
	_axes[SYNC_DEV] = {AXIS: 0.0}
	patch._sync_any_row([AXIS])
	var quieted: bool = absf(float(any_row.get(AXIS, -9.0))) < 0.001
	# The loudest device still wins: a second pad with a real 0.7 must not be quieted by the
	# correction applied to the first.
	_axes[97] = {AXIS: 0.7}
	_axes[SYNC_DEV] = {AXIS: -0.4}
	any_row[AXIS] = -9.0
	patch._sync_any_row([AXIS])
	var winner: bool = absf(float(any_row.get(AXIS, 0.0)) - 0.7) < 0.001
	_axes.erase(97)
	_axes.erase(SYNC_DEV)
	rows[patch.ANY_JOY_ROW] = {}
	print("H the aggregate row follows the corrected row and the loudest pad wins (quieted=",
		str(quieted), " winner=", str(winner), "): ", "PASS" if quieted and winner else "FAIL")
	return quieted and winner
