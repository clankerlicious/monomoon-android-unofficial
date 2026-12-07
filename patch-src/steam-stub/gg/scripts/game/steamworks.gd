extends Node

## Android port replacement for res://gg/scripts/game/steamworks.gd, the
## autoload that drives godotsteam. The Steam depot ships no Android
## godotsteam binary, so every reference to the `Steam` singleton would fail
## at boot. This keeps the autoload and the members other scripts read
## (`steam_enabled`, `is_on_steam_deck`, `get_detected_locale_code()`) and
## leaves Steam permanently off, which is the game's own run-without-Steam
## path: AchievementsManager then builds its in-game controller instead of
## SteamAchievementsController.
##
## Past those three members this file does one thing: keeps GUIDE's copy of the pad's axes
## in line with the engine, and holds at rest the few the port has not worked out yet. The
## instrumentation that found the trigger faults - the per-frame axis dump, the action probe,
## the raw event trace in Java - is gone from the shipped pack; the probe's useful half lives
## on as `patch-src/guide-tracker/probe.gd`, which scripts/test-guide.sh runs headlessly, and
## the rest is in git history for whoever needs a field report out of a device they cannot
## open. Reporting which scene is showing went with the trigger-calibration button it existed
## to gate.

var steam_enabled: bool = false
var is_on_steam_deck: bool = false

var _state = null
var _axes = null
var _stale := {}
var _shadow_checked := false
var _shadow_ok := false
var _rest := {}
var _rest_written := ""
var _rest_said := {}
var _rest_probed := false

# The port's Java half, `com.monomoon.droid.MMonoPadState`, which carries the two debug
# switches GDScript cannot read (`debug.monomoon.metrics`, `debug.monomoon.trace`) and the
# mouse buttons the touch overlay is holding on purpose. `JavaClassWrapper` is the engine's
# Java binding and exists only in an Android build; a run without it is a host run, which has
# neither switches nor an overlay, and reads the world directly. A run prints which it got,
# once.
const JAVA_STATE := "com.monomoon.droid.MMonoPadState"
var _java_wrapper = null
var _java = null
var _java_tried := false

## The Java half, or null when this run has none: no binding (a host run, where the name is
## not even a class) or a class that cannot be reached. Both mean the same thing to a run,
## which is that the switches read as off and the overlay holds nothing.
##
## The binding is looked up by name through `Engine` rather than written into the source:
## `JavaClassWrapper` is an Android-only singleton, and GDScript resolves a bare identifier
## for it at parse time, which is a compile error on the desktop engine the regression suite
## runs on. Asking for it keeps one source for both.
func _java_state():
	if _java_tried:
		return _java
	_java_tried = true
	if not Engine.has_singleton("JavaClassWrapper"):
		print("MMonoPad channel: no Java binding in this build")
		return null
	_java_wrapper = Engine.get_singleton("JavaClassWrapper")
	var cls = _java_wrapper.call("wrap", JAVA_STATE)
	if cls == null or not cls.call("has_java_method", "metrics"):
		print("MMonoPad channel: ", JAVA_STATE, " unreachable")
		_java_wrapper = null
		return null
	_java = cls
	print("MMonoPad channel: ", JAVA_STATE, " in memory")
	return _java

# Channel accounting, on for the duration of a run when the Java layer finds
# `debug.monomoon.metrics` set. GDScript cannot read an Android system property, so the
# decision is read from MMonoPadState. Worth knowing because this loop moves a block of a
# few dozen bytes across the boundary every quarter second that one of four printed numbers
# moves; on disk that was a rewrite of a whole file, and a player's flash is not ours to
# spend on a guess.
const IO_REPORT_MS := 60000
var _io_metrics := false
var _io_checked_at := 0
var _io_passes := 0
var _io_reported_at := 0


## Whether this run is measuring the channel. The Java layer decides it from a system
## property GDScript cannot see, so the answer is asked for rather than read off the world;
## a run with no Java half has nobody to decide, and nothing is counted.
func _metrics_on() -> bool:
	var js = _java_state()
	return bool(js.call("metrics")) if js != null else false


func _report_io(now: int) -> void:
	if not _io_metrics:
		# Re-look rather than decide once: the Java layer decides this when it first has a
		# pad to talk about, which on a launch that starts without one is well after this
		# autoload's first pass. Counting begins at the pass that finds it.
		if now - _io_checked_at < IO_REPORT_MS:
			return
		_io_checked_at = now
		_io_metrics = _metrics_on()
		return
	if _io_reported_at == 0:
		_io_reported_at = now
		return
	if now - _io_reported_at < IO_REPORT_MS:
		return
	print(("MMonoPad sync: %d axes corrected to the engine, %d input latches released, "
		+ "in %d rest passes over %d s") % [_sync_fixed, _phantoms, _io_passes,
			(now - _io_reported_at) / 1000])
	_sync_fixed = 0
	_report_action_mirror()
	_io_reported_at = now
	_io_passes = 0


# The question the next step of this work turns on, answered on real hardware rather
# than argued: GUIDE can mirror its actions into Godot's own action system
# (`GUIDEAction.emit_as_godot_actions` -> `_emit_godot_action_maybe` ->
# `Input.parse_input_event`), and if the trigger actions do that then
# `Input.get_action_strength` says what the game decided - which is the quantity the
# trigger probe should be judging instead of the Android axis it rewrote. Whether the
# flag is set for *this* game's actions is not readable out of the pack (it is a field
# in a binary .res), so ask the running game. Once, and again if the set of enabled
# contexts changes.
var _mirror_contexts := -1


func _report_action_mirror(force := false, only := false) -> void:
	var guide = get_node_or_null("/root/GUIDE")
	if guide == null:
		if _mirror_contexts != 0:
			_mirror_contexts = 0
			print("MMonoPad mirror: no /root/GUIDE")
		return
	if not guide.has_method("get_enabled_mapping_contexts"):
		_mirror_contexts = 0
		print("MMonoPad mirror: GUIDE has no get_enabled_mapping_contexts()")
		return
	var contexts = guide.call("get_enabled_mapping_contexts")
	if typeof(contexts) != TYPE_ARRAY:
		return
	if contexts.size() == _mirror_contexts and not force:
		return
	_mirror_contexts = contexts.size()
	if not force:
		print("MMonoPad mirror: %d enabled contexts" % contexts.size())
	for ctx in contexts:
		if ctx == null:
			continue
		# A context maps actions (`mappings`); each action mapping carries the action and
		# the `input_mappings` under it. Getting the two levels the wrong way round
		# reports nothing and looks like a game that mirrors nothing.
		var maps = ctx.get("mappings")
		if typeof(maps) != TYPE_ARRAY:
			continue
		var mirrored := 0
		for m in maps:
			if m == null:
				continue
			var act = m.get("action")
			if act == null:
				continue
			if bool(act.get("emit_as_godot_actions")):
				mirrored += 1
				var aname = String(act.get("name"))
				var known := InputMap.has_action(aname)
				var strength := Input.get_action_strength(aname) if known else 0.0
				print("MMonoPad mirror: ctx=%s action=%s display=%s godot=%s strength=%.3f" % [
					String(ctx.get("display_name")), aname,
					String(act.get("display_name")), str(known), strength])
			# Nothing in this game mirrors, so the quantity the game decides has to be
			# read where it is decided: GUIDE's own axis value for the binding, against
			# the axis the engine reports and the threshold the binding's trigger applies
			# (`actuation_threshold` lives on the trigger, not the context - asking the
			# context reports null, which is how the first version of this line misled).
			var ims = m.get("input_mappings")
			if typeof(ims) != TYPE_ARRAY:
				continue
			var drivers := 0
			for im in ims:
				if im == null:
					continue
				var inp = im.get("input")
				if inp == null:
					continue
				var ax = inp.get("axis")
				if ax == null:
					if _actuating(inp):
						drivers += 1
					# Attribution, not co-occurrence. An earlier version of this line named every
					# non-axis binding of an actuated action, which read as "the mouse button is
					# holding it" while GUIDE's mouse table was empty and the axis -1 aggregate was
					# the thing actuating. An input drives its action when its own `_value` is off
					# rest; anything else is a bystander and stays out of the line.
					if only and bool(act.get("value_bool")) and _actuating(inp):
						print("MMonoPad trace: ctx=%s action=%s driven by %s" % [
							String(ctx.get("display_name")), String(act.get("name")),
							_describe_input(inp)])
					continue
				var ji = int(inp.get("joy_index"))
				var gv := 0.0
				if _state != null and _state.has_method("get_joy_axis_value"):
					gv = float(_state.call("get_joy_axis_value", ji, int(ax)))
				if absf(gv) > 0.001:
					drivers += 1
				var eng := ""
				var eng_abs := 0.0
				for pad in Input.get_connected_joypads():
					var ev := Input.get_joy_axis(pad, int(ax))
					eng_abs = maxf(eng_abs, absf(ev))
					eng += "%d:%.3f " % [pad, ev]
				# Under `only` (the trace) a binding nobody is touching is noise: one second of
				# a hundred quiet bindings says nothing, while the one line that shows an action
				# actuated with both its values at rest is the whole answer.
				if only and not bool(act.get("value_bool")) and absf(gv) <= 0.001 and eng_abs <= 0.001:
					continue
				var thr = "?"
				var trs = im.get("triggers")
				if typeof(trs) == TYPE_ARRAY and trs.size() > 0 and trs[0] != null:
					thr = str(trs[0].get("actuation_threshold"))
				print("MMonoPad mirror: ctx=%s action=%s axis=%s ji=%s guide=%.3f engine[%s] threshold=%s bool=%s" % [
					String(ctx.get("display_name")), String(act.get("name")), str(ax), str(ji),
					gv, eng.strip_edges(), thr, str(act.get("value_bool"))])
			# An action can read actuated with every input at rest, and when it does the value it
			# aggregated came from a row GUIDE read rather than an event it took - the aggregate
			# axis row is exactly that. Saying so is the difference between a mystery and a fix.
			if only and bool(act.get("value_bool")) and drivers == 0:
				print(("MMonoPad trace: ctx=%s action=%s actuated with no input off rest, so from a "
					+ "row GUIDE read rather than an event it took") % [
					String(ctx.get("display_name")), String(act.get("name"))])
		if not force:
			print("MMonoPad mirror: ctx=%s %d mappings, %d mirrored" % [
				String(ctx.get("display_name")), maps.size(), mirrored])


## Screen fit. The pack ships `display/window/stretch/scale_mode="integer"` on a 640x352 base,
## and that whole-number rule is what keeps the pixel art crisp: a 1080-tall panel takes 3x =
## 1056, and nobody notices the 12px bar. A 960-tall panel can do no better than 2x = 704, so a
## fifth of the screen goes black around a game that now reads as broken - reported on a Pixel 9
## Pro, where the overlay (an Android view at the real surface size) still filled the screen and
## made the band obvious. So: keep integer while the bar stays under STRETCH_BAR of the screen
## height, and hand the engine `content_scale_stretch = Fractional` past it, which draws the same
## content at whatever ratio fills the panel - rows of two device pixels next to three, but no
## frame of black. `debug.monomoon.stretch` forces either answer, because it is the only way to
## see both behaviours on one device without a rebuild.
##
## The height is the axis that decides. `Window::_update_viewport_size()` takes its integer factor
## as `min(floor(screen.x / viewport.x), floor(screen.y / viewport.y))`, and whether the aspect
## setting widens the viewport first or bars it afterwards, both terms come out at
## window_height / 352 - so the height governs on any panel. The stretch property is the knob, not
## `content_scale_factor`: under integer scaling the engine floors that factor and then uses it
## only as a divisor of the render resolution, so a fractional factor written there is rounded back
## to the same bars.
const STRETCH_BAR := 0.10
const FIT_NONE := 0
const FIT_INTEGER := 1
const FIT_FRACTIONAL := 2
var _fit_seen := Vector2(-1, -1)
var _fit_done := Vector2(-1, -1)

## The Java half's `stretchMode()`: 0 leaves this rule in charge, 1 and 2 force the answer.
## An int crosses the boundary the same way `metrics` and the pointer mask already do.
func _stretch_forced() -> int:
	var js = _java_state()
	return int(js.call("stretchMode")) if js != null else FIT_NONE


func _fit_screen() -> void:
	var root = get_tree().root
	var win := Vector2(root.size)
	if win == _fit_seen:
		return
	_fit_seen = win
	var base_y := float(ProjectSettings.get_setting("display/window/size/viewport_height"))
	if base_y <= 0.0 or win.y <= 0.0:
		return
	var forced := _stretch_forced()
	var whole := int(win.y / base_y)
	var bar := (win.y - base_y * whole) / (2.0 * win.y)
	if forced == FIT_FRACTIONAL:
		root.content_scale_stretch = Window.CONTENT_SCALE_STRETCH_FRACTIONAL
		print("MMonoPad stretch: %dx%d fractional forced" % [int(win.x), int(win.y)])
		return
	if forced == FIT_NONE and not (whole >= 1 and bar <= STRETCH_BAR):
		root.content_scale_stretch = Window.CONTENT_SCALE_STRETCH_FRACTIONAL
		print("MMonoPad stretch: %dx%d goes fractional, x%d would leave a %.1f%% bar"
			% [int(win.x), int(win.y), whole, bar * 100.0])
		return
	root.content_scale_stretch = Window.CONTENT_SCALE_STRETCH_INTEGER
	print("MMonoPad stretch: %dx%d keeps integer x%d, %.1f%% bar%s"
		% [int(win.x), int(win.y), whole, bar * 100.0,
			" (forced)" if forced == FIT_INTEGER else ""])


func _process(_delta: float) -> void:
	# The original pumps Steam callbacks here; nothing to pump while
	# steam_enabled is false.
	_fit_screen()
	if not _shadow_checked:
		_shadow_checked = true
		_shadow_ok = _find_state()
	# Order matters: the copy is brought in line with the engine first, and the
	# watchdog below then has nothing left to repair unless something re-diverged
	# inside the same frame.
	_sync_shadow_axes()
	_release_phantom_inputs()
	_release_stale_axes()
	_report_trigger_rest()
	_report_title()
	_trace(Time.get_ticks_msec())


## Which screen the player is looking at, as much as an Android view can be told.
##
## The control-layout editor is entered from a button that belongs on the title screen and
## nowhere else, and this autoload is the only half of the port that can see a scene tree, so
## the answer is settled here and pushed across `MMonoPadState.menu()` for the overlay to hear.
##
## "Title screen" means the game's own main menu is in the tree: `ui/meta/main_menu.gd` is the
## script behind it, present while the menu is up and gone once the player is in the world. The
## scan is depth-capped because the menu is a shallow child of the current scene and a level's
## tile map is not - without the cap, the question would be answered by walking thousands of
## nodes every time anything appeared on screen. It is also the reason the answer is a script
## path rather than a node name: a name is whatever the scene author called a thing, and the
## script is what makes the thing what it is.
const MENU_SCRIPT := "main_menu.gd"
const MENU_SCAN_DEPTH := 4
const MENU_SCAN_MS := 250
var _menu := false
var _menu_stale := true
var _menu_scanned_at := 0
var _menu_said = null           # null until the first answer goes across


func _ready() -> void:
	# Any node appearing or vanishing can change the answer, and the game swaps its menus by
	# adding and removing nodes rather than by changing scenes. Marked rather than scanned:
	# this fires on every particle that spawns, and a bool is all it gets.
	get_tree().tree_changed.connect(_tree_moved)


func _tree_moved() -> void:
	_menu_stale = true


## Whether the main menu is on screen, cached between tree changes and re-examined at most
## MENU_SCAN_MS apart, so a scene that churns cannot make every frame pay for a walk.
func _title_screen() -> bool:
	if not _menu_stale:
		return _menu
	var now := Time.get_ticks_msec()
	if now - _menu_scanned_at < MENU_SCAN_MS:
		return _menu
	_menu_scanned_at = now
	_menu_stale = false
	_menu = _find_scripted(get_tree().current_scene, 0)
	return _menu


## Depth-first to MENU_SCAN_DEPTH for a node carrying the main menu's script.
func _find_scripted(node, depth: int) -> bool:
	if node == null or depth > MENU_SCAN_DEPTH:
		return false
	var s = node.get_script()
	if s != null and String(s.resource_path).contains(MENU_SCRIPT):
		return true
	for child in node.get_children():
		if _find_scripted(child, depth + 1):
			return true
	return false


## Push the answer across when it changes, and say so in the log with the scene the engine
## thinks it is running: the pairing is what turns a wrong guess about the menu into a line in
## a field report rather than a button that never appears.
func _report_title() -> void:
	var showing := _title_screen()
	if _menu_said == null or _menu_said != showing:
		_menu_said = showing
		var cs = get_tree().current_scene
		print("MMonoPad title: %s (scene=%s)" % [str(showing),
			"<none>" if cs == null else String(cs.name)])
	var js = _java_state()
	if js != null:
		js.call("menu", showing)


## `debug.monomoon.trace`: once a second, what the game *decides*, not what the axis reads.
## Every number this port already logs answered the field question wrong - the rest value, the
## convention, the rewrite all looked right while the moon stayed lit - because the actuation
## is decided three layers further along, inside GUIDE's action. This prints GUIDE's value for
## each bound axis, the engine's value, and the action's own bool for every action that is
## currently actuated, so a stuck control names the layer holding it. Quiet unless the property
## is set, and one pass a second when it is, so a two-minute log stays readable.
const TRACE_MS := 1000
var _traced_at := 0

func _trace(now: int) -> void:
	if now - _traced_at < TRACE_MS:
		return
	_traced_at = now
	if not _trace_on():
		return
	var line := ""
	for dev in Input.get_connected_joypads():
		for ax in REST_AXES:
			var gv := 0.0
			if _state != null and _state.has_method("get_joy_axis_value"):
				gv = float(_state.call("get_joy_axis_value", dev, ax))
			line += " d%d a%d guide=%.3f engine=%.3f |" % [dev, ax, gv, Input.get_joy_axis(dev, ax)]
	print("MMonoPad trace:%s latches=%d" % [
		(" " + line.strip_edges() if line != "" else " no pads"), _phantoms])
	_dump_rows()
	_report_action_mirror(true, true)
	_trace_movers(now)


## Experiment 1 of TRIGGER_EXPERIMENTS.md: whose axis is which. Nothing on this branch
## rewrites a value, so the remaining question is identity, and it is answered from three
## tables that have never been printed together - the mapping the engine resolved for the pad
## (`_dump_joy_mapping`), the bindings G.U.I.D.E reads through (`_dump_joy_bindings`), and
## which engine axes a moving finger actually moves (`_trace_movers`).
const MOVER_AXES := 10
const MOVER_BAND := 0.15
const MOVER_HYSTERESIS := 0.05
const MOVER_MS := 100
var _movers := {}
var _mover_at := 0
var _mapping_said := {}

## The mapping Godot resolved for each pad, printed once per pad, and the axis table it
## produced. `Input.get_joy_info()` is documented always-empty on Android (the PR that would
## fill it, #114338, was closed unmerged), so what this prints is the engine's own reading of
## every axis at the moment it is asked: the numbers a binding selects between.
##
## The rank of each axis is decided by the pad, not by its meaning - Godot's Java layer sorts
## the pad's MotionRange list and hands out positions - so `0=leftx 1=lefty 2/3=the other
## stick 4/5=?` here is read against the `pad added: ... godot-axes` line the app prints, which
## names every rank. Where those two disagree about what a trigger is, `_apply_joy_mapping`
## below is the remedy.
func _dump_joy_mapping() -> void:
	for dev in Input.get_connected_joypads():
		var pad_name := Input.get_joy_name(dev)
		var key := "%d:%s" % [dev, pad_name]
		if _mapping_said.has(key):
			continue
		_mapping_said[key] = true
		var info: Dictionary = Input.get_joy_info(dev) if Input.has_method("get_joy_info") else {}
		var axes := ""
		for ax in MOVER_AXES:
			axes += " %d=%.3f" % [ax, Input.get_joy_axis(dev, ax)]
		print("MMonoPad joyaxes: dev=", dev, " name=", pad_name, " guid=", _guid_of(dev),
			" info=", info.keys(), " resting", axes)


## Experiment 2: fix the mapping, not the value.
##
## The engine says what it did with this pad's axes, in its own words, at connect:
##
##     GodotInputHandler: === New Input Device: Xbox Wireless Controller
##     GodotInputHandler:  - Mapping Android axis 17 to Godot axis 4
##     GodotInputHandler:  - Mapping Android axis 18 to Godot axis 5
##
## 17 and 18 are `AXIS_LTRIGGER` and `AXIS_RTRIGGER`, so the slot the game's TRIGGER_LEFT reads
## *is* the physical left trigger: the axis has never been the wrong one. What is wrong is its
## units. The pad's name matches the engine's built-in `Xbox Series X Controller` row, which
## ends `lefttrigger:+a4,righttrigger:+a5`, and `+a4` means "this raw axis carries the positive
## half of a signed travel" - the value is put through `2v - 1`. Android documents
## `AXIS_LTRIGGER` as 0.0 to 1.0, and this pad's own range says `min=0.000, max=1.000`, so the
## transform is being applied to an axis that has no negative half: the resting 0.086 becomes
## -0.828, a half-press straddles zero, and GUIDE's `abs()` decision actuates the whole way. That
## is the -0.81 every report has carried, and it is a mapping defect, not a pad defect and not a
## value to be corrected downstream.
##
## So the port registers the row it should have got: same uid, same buttons, same sticks, the
## trigger bindings without the half-axis transform. `Input.add_joy_mapping` is the engine's own
## mechanism for exactly this (the row above is itself such a mapping, added by PR #106021 for
## Xbox pads on Android), `update_existing=true` rebinds the connected pad, and nothing after it
## rewrites a number: the engine's canonical trigger value simply becomes the 0..1 the pad sent.
##
## Applied when the pad's uid is one of the rows named below - the row is keyed on the uid, so
## only a pad that got the wrong row from the engine's own database is touched. There is
## deliberately no measurement gate here: `Input.get_joy_axis()` reports 0.0 for every axis until
## the pad has sent an event, so "wait until the triggers read below zero" is a test that cannot
## be true at the moment the fix is wanted, which is exactly how the first version of this
## function behaved. On unless `debug.monomoon.joymap` says `0`, which puts the pad back on the
## engine's own row for a field report, and the resting values around the registration go to the
## log either way.
const JOYMAP_ROWS := {
	# "Xbox Wireless Co" - the name Android gives this pad, as the uid Godot hashes from it.
	# The value is the engine's own row for that uid, taken verbatim out of the shipped
	# libgodot (`strings libgodot.android.arm64-v8a.release.so | grep ^58626f78`), with the
	# `+` off the two triggers and nothing else touched - the row's name included, because
	# `_set_joypad_mapping` renames the pad to it and the port's own tables are keyed by
	# name. The engine's row says `lefttrigger:+a4`, which is what turns this pad's unsigned
	# 0..1 trigger into a signed axis and rests it at -0.83.
	"58626f7820576972656c65737320436f": "58626f7820576972656c65737320436f,Xbox Series X"
	+ " Controller,a:b0,b:b1,back:b4,misc1:b15,dpdown:b12,dpleft:b13,dpright:b14,dpup:b11,"
	+ "guide:b5,leftshoulder:b9,leftstick:b7,leftx:a0,lefty:a1,rightshoulder:b10,"
	+ "rightstick:b8,rightx:a2,righty:a3,start:b6,x:b2,y:b3,lefttrigger:a4,righttrigger:a5,"
	+ "platform:Android,",
}
var _joymap_said := {}

func _apply_joy_mapping() -> void:
	var js = _java_state()
	if js == null or not bool(js.call("joymap")):
		return
	for dev in Input.get_connected_joypads():
		var uid := _guid_of(dev)
		if not JOYMAP_ROWS.has(uid) or _joymap_said.has(uid):
			continue
		_joymap_said[uid] = true
		var readings := ""
		for ax in REST_AXES:
			readings += " %d=%.3f" % [ax, Input.get_joy_axis(dev, ax)]
		var row := String(JOYMAP_ROWS[uid])
		print("MMonoPad joymap: dev=", dev, " name=", Input.get_joy_name(dev),
			" triggers read", readings, " before the fix - registering ", row)
		# `remove` before `add`: `Input::add_joy_mapping` appends to `map_db` and a pad
		# resolves to the *first* row that carries its uid, which is the engine's own - so
		# adding alone changes nothing, measured on the device (the pad went on reading
		# -0.83 at rest with the line above in the log). Dropping the built-in row first is
		# the recipe the engine's own header gives for `remove_joy_mapping`.
		Input.remove_joy_mapping(uid)
		Input.add_joy_mapping(row, true)


## Every G.U.I.D.E binding that reads a joystick axis or button, printed once. The mirror
## prints the bindings that are *doing* something; this prints the table, including the 2D
## axis and button bindings the mirror's `axis` probe skips, because "the game thinks LT is
## axis 5" has to be read off the bindings and not inferred from which ones light.
var _bindings_said := false

func _dump_joy_bindings() -> void:
	if _bindings_said:
		return
	var guide = get_node_or_null("/root/GUIDE")
	if guide == null or not guide.has_method("get_enabled_mapping_contexts"):
		return
	var contexts = guide.call("get_enabled_mapping_contexts")
	if typeof(contexts) != TYPE_ARRAY or contexts.is_empty():
		return
	_bindings_said = true
	for ctx in contexts:
		if ctx == null:
			continue
		var maps = ctx.get("mappings")
		if typeof(maps) != TYPE_ARRAY:
			continue
		for m in maps:
			if m == null:
				continue
			var act = m.get("action")
			if act == null:
				continue
			var ims = m.get("input_mappings")
			if typeof(ims) != TYPE_ARRAY:
				continue
			for im in ims:
				if im == null:
					continue
				var inp = im.get("input")
				if inp == null:
					continue
				var kind := _input_kind(inp)
				if kind == "":
					continue
				var ji = inp.get("joy_index")
				var what := ""
				var ax = inp.get("axis")
				if ax != null:
					what = "axis=" + str(ax)
				var axx = inp.get("x")
				var axy = inp.get("y")
				if axx != null and axy != null:
					what = "x=%s y=%s" % [str(axx), str(axy)]
				var btn = inp.get("button")
				if btn != null and ax == null:
					what = "button=" + str(btn)
				var thr := ""
				var trs = im.get("triggers")
				if typeof(trs) == TYPE_ARRAY and trs.size() > 0 and trs[0] != null:
					thr = " trigger=%s(%s)" % [String(trs[0].get_script().resource_path
						.get_file().get_basename()), str(trs[0].get("actuation_threshold"))]
				print("MMonoPad joybind: ctx=%s action=%s kind=%s ji=%s %s%s" % [
					String(ctx.get("display_name")), String(act.get("name")), kind, str(ji),
					what, thr])


## `JoyAxis1D`, `JoyButton`, ... for an input resource, or "" when it reads no joystick at
## all. Asked of the script's file name because the addon's classes are not necessarily in
## scope for a patched autoload.
func _input_kind(inp) -> String:
	var s = inp.get_script()
	if s == null:
		return ""
	var base := String(s.resource_path.get_file().get_basename())
	return base.substr("guide_input_".length()) if base.begins_with("guide_input_") else base


## Which engine axes a finger moves. The baseline is the reading an axis had when this pass
## first saw the device - hands off, right after the app's rest pulse - and a line goes out
## when an axis leaves that baseline and when it comes back, so "one finger on LT" becomes a
## set of axes that moved rather than a value nobody can read off a hundred frames.
##
## Read it with the question in mind: a trigger that moves an axis *other* than the one its
## binding names, or two actions lighting for one axis, is the mapping fault this branch is
## chasing. An axis that never moves is a control the engine is not seeing at all, which is
## the other way the same mistake shows up.
func _trace_movers(now: int) -> void:
	if not _trace_on():
		return
	if now - _mover_at < MOVER_MS:
		return
	_mover_at = now
	for dev in Input.get_connected_joypads():
		for ax in MOVER_AXES:
			var v := Input.get_joy_axis(dev, ax)
			var k := "%d:%d" % [dev, ax]
			if not _movers.has(k):
				_movers[k] = { "base": v, "moved": false }
				continue
			var e: Dictionary = _movers[k]
			var off := absf(v - float(e["base"]))
			if bool(e["moved"]):
				if off <= MOVER_BAND - MOVER_HYSTERESIS:
					e["moved"] = false
					print("MMonoPad mover: dev=", dev, " axis=", ax, " returns to ",
						String.num(e["base"], 3))
			elif off > MOVER_BAND:
				e["moved"] = true
				print("MMonoPad mover: dev=", dev, " axis=", ax, " base=",
					String.num(e["base"], 3), " now=", String.num(v, 3))


## Every row GUIDE holds for the pads - nonzero axes only - and the buttons it thinks are down.
## A binding reads one row, chosen by its own `joy_index`, and this is the table those rows live
## in: the field evidence was the per-pad row floored to 0.000 while the value an action read was
## still -0.835, which can only mean a different row, and nothing short of the whole table says
## which. Rows are printed by the key GUIDE itself keys them by, so a stale device, a virtual
## stick, and the ANY aggregate are distinguishable instead of inferred.
func _dump_rows() -> void:
	if _state == null:
		return
	var axes = _state.get("_joy_axes")
	if typeof(axes) != TYPE_DICTIONARY:
		return
	var out := ""
	for dev in axes.keys():
		var row = axes[dev]
		if not (row is Dictionary):
			continue
		var parts := ""
		for ax in row.keys():
			var v := float(row[ax])
			if absf(v) > 0.001:
				parts += " %s=%.3f" % [str(ax), v]
		if parts != "":
			out += " d%s:%s |" % [str(dev), parts]
	print("MMonoPad trace rows:%s" % (" " + out.strip_edges() if out != "" else " every row quiet"))
	var btns = _state.get("_joy_buttons")
	if typeof(btns) != TYPE_DICTIONARY:
		return
	var down := ""
	for dev in btns.keys():
		var row = btns[dev]
		if not (row is Dictionary):
			continue
		for b in row.keys():
			if bool(row[b]):
				down += " d%s:b%s" % [str(dev), str(b)]
	print("MMonoPad trace buttons:%s engine=%d java=%d" % [
		(" " + down.strip_edges() if down != "" else " none down"),
		Input.get_mouse_button_mask(), _java_pointer_mask()])


## Whether one GUIDE input is driving its action right now. An input's `_value` is what the action
## aggregates, so an input at rest is a bystander no matter how its binding is configured - the
## distinction this port needed after a report named a button as the cause of an actuation that a
## stale axis row was supplying.
func _actuating(inp) -> bool:
	if inp == null:
		return false
	var v = inp.get("_value")
	if not (v is Vector3):
		return false
	var vec := v as Vector3
	return maxf(absf(vec.x), vec.length()) > 0.001


## Which input is holding an action actuated. GUIDE's inputs are script Resources, so
## `get_class()` reports the meaningless "Resource"; the exported fields are the answer - a key
## code, a button number, a joy index - and the engine's own opinion of that key, so a GUIDE
## state that has latched can be told apart from a key the engine really is holding.
func _describe_input(inp) -> String:
	var script = inp.get_script()
	var label := String(script.resource_path.get_file()) if script != null else str(inp.get_class())
	var props := ""
	for p in inp.get_property_list():
		if int(p.get("usage", 0)) & PROPERTY_USAGE_STORAGE == 0:
			continue
		var cn := String(p.get("name", ""))
		if cn == "" or cn == "script":
			continue
		var v = inp.get(cn)
		if typeof(v) not in [TYPE_INT, TYPE_BOOL, TYPE_STRING, TYPE_FLOAT]:
			continue
		props += " %s=%s" % [cn, str(v)]
		if props.length() > 200:
			break
	if "key" in inp:
		props += " engine_key=%s" % str(Input.is_key_pressed(int(inp.get("key"))))
	return label + props


## Whether the trace is on, read the way `debug.monomoon.metrics` is: the property is not
## reachable from GDScript, so the Java half passes the decision across.
func _trace_on() -> bool:
	var js = _java_state()
	return bool(js.call("trace")) if js != null else false


## The same floor applied where a value enters the game rather than where it is repaired.
## `_input` runs before `_unhandled_input`, and `_unhandled_input` is where GUIDE's tracker
## records an axis, so a released trigger that reaches the engine negative through a signed
## mapping is raised before GUIDE stores it: no actuation edge, and nothing for the watchdog
## ten frames later. The engine keeps its raw reading (Godot has already parsed the event by
## the time this runs), which is what the Java half measures the convention against - the
## floor is for the game's decision, not for the measurement.
func _input(event: InputEvent) -> void:
	if event is InputEventMouseButton or event is InputEventScreenTouch or event is InputEventKey:
		_pointer_seen_at = Time.get_ticks_msec()
	var m := event as InputEventJoypadMotion
	if m == null or not REST_AXES.has(m.axis) or m.axis_value == 0.0:
		return
	# The same gate, on the way in: GUIDE records the axis from this event and the per-frame
	# refresh can only repair the copy afterwards. A released trigger has to reach it as zero
	# whatever sign its residual arrived in, and the learner is fed the event because that is the
	# reading the engine actually had.
	if m.axis_value < 0.0 or _trigger_rest(m.device, m.axis, m.axis_value):
		m.axis_value = 0.0


# GUIDE keeps its own copy of every pad's axes (`_joy_axes`, fed in
# `guide_input_state._on_input`) and its bindings read *that*, not the engine. The
# copy is therefore only ever as current as the last event GUIDE was handed, which
# is the fault this port has been chasing from several directions: a release eaten
# by a Control, a focus loss, an axis the engine moved while GUIDE's tracker was
# downstream of something that marked the event handled. The repair so far was the
# watchdog below, which notices a divergence ten frames later and writes the engine's
# value in after the fact - correct, but it means the game spent ten frames acting on
# a number the engine had already given up on.
#
# The engine is authoritative about a real pad and asking it costs a C++ call, so the
# copy is refreshed from it every frame instead. Only device ids the engine reports as
# connected are touched, which leaves GUIDE's virtual devices (`-2` and below, written
# by the game's own input joining) and the ANY_JOY_DEVICE_ID aggregate alone; the
# aggregate is recomputed by GUIDE's own `_recalculate_any_joy_axis` afterwards, and
# `joy_axis_state_changed` goes out so the bindings re-read, exactly as an event would
# have done.
const SYNC_EPSILON := 0.001
var _sync_fixed := 0
var _floored := {}
var _nulled := {}

## How far from its own resting reading a trigger still counts as released, how long a reading
## has to hold still to become that rest, how far it has to move to count as moving again, and the
## ceiling above which a rest is a control parked in a pressed position rather than a rest.
const NULL_BAND := 0.12
const NULL_HOLD_MS := 300
const NULL_JITTER := 0.02
const NULL_PRESS_SENSE := 0.3
var _null := {}

## Watch one axis for where it rests, and say whether this reading is that rest.
##
## GUIDE's action bool is `abs(value) > 0` (`guide_action.gd:_update_value`) and it is not gated by
## the binding's `actuation_threshold`, because `guide_input_mapping.gd:_update_state` stores its
## `_value` from the modifiers and only then runs the triggers. So the value a released trigger
## hands the game is only quiet when it is *exactly* zero. This pad's pots rest at 22 and 25 counts
## of 0..255 with `flat 0`, so a trigger the port has already handed over in the units the game was
## authored for still arrives at `+0.09`, `+0.10`, `+0.11` - and the field log shows the action
## beside it reading `guide=0.110 … threshold=0.2 bool=true` with nobody near the pad. The negative
## floor alone was never enough: it fixed the signed spelling of that residual and left the
## unsigned one, which GUIDE reads just as loudly.
##
## The rest is learned the way the Java half learns its null, with the same rule that a lower
## reading is always believed: a residual that grows is followed, a squeeze is not mistaken for it,
## and a control parked above `NULL_PRESS_SENSE` is never silenced at all - a stick on one of these
## axes keeps its travel, and a trigger held down at startup stops being treated as rest the moment
## it is released below the learned value.
func _trigger_rest(dev: int, axis: int, raw: float) -> bool:
	if not REST_AXES.has(axis):
		return false
	var now := Time.get_ticks_msec()
	var k := "%d:%d" % [dev, axis]
	var e = _null.get(k)
	if e == null:
		e = {"rest": raw, "seen": raw, "settled_at": now + NULL_HOLD_MS}
		_null[k] = e
	if raw < float(e["rest"]):
		e["rest"] = raw
	elif absf(raw - float(e["seen"])) > NULL_JITTER:
		e["seen"] = raw
		e["settled_at"] = now + NULL_HOLD_MS
	elif now >= float(e["settled_at"]):
		e["rest"] = raw
	var rest := float(e["rest"])
	return rest < NULL_PRESS_SENSE and absf(raw - rest) <= NULL_BAND


## What the game is allowed to read on one axis: the engine's value, floored at rest on the
## two axes the game binds its triggers to, and zeroed where it only holds this axis's own
## resting residual.
##
## GUIDE decides on magnitude - `_recalculate_any_joy_axis` takes `abs()` across devices and
## `guide_action.gd` sets `_value_bool = abs(value.x) > 0` - so the sign of a trigger reading
## is not decoration: a pad whose name matches a signed mapping (`righttrigger:+a5`, which
## maps the pad's 0..1 travel onto -1..1) rests at -0.81 when the trigger is released, because
## its potentiometers rest at 24 and 27 counts of 0..255 with `flat 0`, and 2(0.094)-1 = -0.81.
## Magnitude 0.81 against a release point of 0.2 is a control held down, which is the whole
## Moon Interact fault, and the pad itself is fine.
##
## The gate is per axis, not per pad, and only on `REST_AXES`: a stick that some pad puts on
## axis 4 or 5 keeps its negative travel and, being parked somewhere other than where it rests,
## keeps its resting value too. What this replaced was the assumption that a pad reaching the
## engine as 0..1 needed nothing, because its readings are never negative - which the pad in hand
## disproves at `+0.11`: GUIDE's bool is `> 0`, so a released trigger arriving as anything but
## exactly zero is a control held down, in either sign. The engine keeps the raw value either way,
## so the Java half still measures what the mapping really does (TRIGGER_ISSUES.md).
func _allowed_axis_value(axis: int, real: float, at_rest := false) -> float:
	if not REST_AXES.has(axis):
		return real
	var said := str(axis)
	if real < 0.0:
		if not _floored.has(said):
			_floored[said] = true
			print("MMonoPad floor: axis=", axis, " engine=", real,
				" raised to 0.00: GUIDE decides with abs(), and a trigger that reaches the engine"
				+ " through a signed mapping rests below zero")
		return 0.0
	if real > 0.0 and at_rest:
		if not _nulled.has(said):
			_nulled[said] = true
			print("MMonoPad null: axis=", axis, " engine=", real,
				" read as released: it is this axis's own resting reading, and GUIDE actuates on"
				+ " any nonzero value")
		return 0.0
	return real


func _sync_shadow_axes() -> void:
	if not _shadow_ok:
		return
	var joys: Array = Input.get_connected_joypads()
	if joys.is_empty():
		return
	var seen: Array = []
	for dev in _axes.keys():
		if not (dev is int) or dev < 0 or not joys.has(dev):
			continue
		var inner = _axes[dev]
		if not (inner is Dictionary):
			continue
		for axis in inner.keys():
			if axis is int and not seen.has(axis):
				seen.append(axis)
		_sync_device(dev, inner, Input.get_joy_axis)
	for a in REST_AXES:
		if not seen.has(a):
			seen.append(a)
	_sync_any_row(seen)


## GUIDE's `ANY_JOY_DEVICE_ID` row - the one a binding with `joy_index = -1` reads - is a copy of
## the largest-magnitude device value, and GUIDE only recomputes it when it takes an event. The
## port corrects a device row without an event ever arriving, so the aggregate is left holding the
## value from before the correction: the field evidence was the pad's own row floored to 0.000
## while the aggregate still read -0.820, which is a book that opens itself and will not close.
## Recalculating through GUIDE's own function keeps its choice of winner intact (a second pad that
## genuinely dominates still wins); the signal goes out only when the row actually moved, so a
## quiet frame costs no binding refresh.
const ANY_JOY_ROW := -1

func _sync_any_row(axes: Array) -> void:
	if _state == null:
		return
	var rows = _state.get("_joy_axes")
	if typeof(rows) != TYPE_DICTIONARY:
		return
	var any_row = rows.get(ANY_JOY_ROW)
	if not (any_row is Dictionary):
		return
	# GUIDE's own recalculation where the shipped addon has it, and its rule written here where it
	# does not. The game's copy of the addon is compiled into the pack and its API is whatever
	# version the developer vendored, so guarding on a private method name is a silent no-op waiting
	# to happen - and it did: the aggregate held -0.835 with the pad's own row floored to 0.000
	# while this function turned back at exactly that guard, with nothing to show for it.
	var recalc: bool = _state.has_method("_recalculate_any_joy_axis")
	var moved := false
	for axis in axes:
		if not (axis is int):
			continue
		var before: float = float(any_row.get(axis, 0.0))
		if recalc:
			_state.call("_recalculate_any_joy_axis", axis)
		else:
			any_row[axis] = _max_device_row_value(rows, int(axis))
		var after: float = float(any_row.get(axis, 0.0))
		if absf(after - before) >= SYNC_EPSILON:
			moved = true
			_note_any_row(int(axis), before, after, recalc)
	if moved and _state.has_signal("joy_axis_state_changed"):
		_state.emit_signal("joy_axis_state_changed")


## GUIDE's rule for the aggregate row: the device reading with the largest magnitude wins, sign and
## all. Only device rows are considered; the aggregate is not one of them.
func _max_device_row_value(rows: Dictionary, axis: int) -> float:
	var best := 0.0
	var best_abs := 0.0
	for dev in rows.keys():
		if dev == ANY_JOY_ROW or not (rows[dev] is Dictionary):
			continue
		var row: Dictionary = rows[dev]
		if not row.has(axis):
			continue
		var v := float(row[axis])
		if absf(v) > best_abs:
			best_abs = absf(v)
			best = v
	return best


## One line per axis and per path, the first time the aggregate is dragged back in line: whether
## GUIDE recalculated or the port wrote the rule itself is the fact a field log has to state, because
## it decides whether this fix is running at all.
var _any_said := {}

func _note_any_row(axis: int, before: float, after: float, recalc: bool) -> void:
	var said := "%d:%s" % [axis, str(recalc)]
	if _any_said.has(said):
		return
	if not _trace_on():
		return
	_any_said[said] = true
	print("MMonoPad trace any: axis=%d recalc=%s %.3f -> %.3f" % [axis, str(recalc), before, after])


## GUIDE latches keys and mouse buttons the same way it latches axes - out of *events*, applied in
## its own `_update` - and on Android both arrive synthesized: a tap is an `InputEventMouseButton`,
## an on-screen or pad press can be an `InputEventKey`. A press that reaches GUIDE without its
## matching release therefore holds the control forever, and this game binds `Moon Interact` to
## mouse button 1 and `Inventory` to mouse button 2 and to keypad enter, which is exactly what the
## field log showed actuated while the engine held nothing (`engine_key=false`): a moon that lights
## on the first squeeze and never goes out, whatever the triggers do.
##
## The engine's own state is authoritative, as it is for the axes. Two guards keep a genuine hold
## alive: an entry with a pending change is GUIDE's transition in flight, and a finger down in
## GUIDE's touch table means the mouse button belongs to a touch the engine reports its own way.
## The third guard is time - no pointer event for a quarter of a second - so a hold that the engine
## models as press-then-motion rather than press-then-release is never cut off mid-gesture.
var _phantoms := 0
var _phantom_said := {}
var _pointer_seen_at := 0
const POINTER_SETTLE_MS := 250

func _release_phantom_inputs() -> void:
	if _state == null:
		return
	_release_phantom_table("_keys", "_pending_keys", "keyboard_state_changed",
		Callable(Input, "is_key_pressed"), "key", 0)
	_release_phantom_table("_mouse_buttons", "_pending_mouse_buttons", "mouse_button_state_changed",
		Callable(Input, "is_mouse_button_pressed"), "button", _java_pointer_mask())


func _release_phantom_table(table: String, pending: String, signal_name: String,
		held: Callable, label: String, mask: int) -> void:
	if _touch_down():
		return
	var live = _state.get(table)
	var in_flight = _state.get(pending)
	if typeof(live) != TYPE_DICTIONARY or typeof(in_flight) != TYPE_DICTIONARY:
		return
	if Time.get_ticks_msec() - _pointer_seen_at < POINTER_SETTLE_MS:
		return
	for entry in live.keys():
		if in_flight.has(entry) or (mask & (1 << int(entry))) != 0:
			continue
		if bool(held.call(int(entry))):
			continue
		live.erase(entry)
		_phantoms += 1
		var said := "%s%s" % [label, str(entry)]
		if not _phantom_said.has(said):
			_phantoms_said_note(said, label, entry)
		if _state.has_signal(signal_name):
			_state.emit_signal(signal_name)


## One line per distinct latch, not one per frame: a phantom that a device keeps re-creating is
## worth reading about once, and the running total is in the metrics report.
func _phantoms_said_note(said: String, label: String, entry) -> void:
	_phantom_said[said] = true
	print("MMonoPad input: GUIDE holds %s %s the engine does not; released" % [label, str(entry)])


## Whether a finger is down in GUIDE's own touch table. A held touch is the case where GUIDE's
## mouse-button state is the only truth about the gesture, so nothing here may clear it.
func _touch_down() -> bool:
	var fingers = _state.get("_finger_positions")
	return typeof(fingers) == TYPE_DICTIONARY and not fingers.is_empty()


## The mouse buttons the Java half is holding down on purpose, as bits. `Moon Interact` is a held
## mouse button that the port itself injects, so while that hold is in flight GUIDE's latch is
## correct and must be left alone; the port's own book is consulted rather than trusting whether
## Godot tracks button state for an event delivered through a view.
func _java_pointer_mask() -> int:
	var js = _java_state()
	return int(js.call("pointerButtons")) if js != null else 0


## The key the Java half keys a pad by, which is the uid Godot derives for a pad Android
## gives no GUID to. Older engines have no `get_joy_guid`, and then the name is the only
## thing to match on - the same fallback `rowFor` uses on the Java side.
func _guid_of(dev: int) -> String:
	if Input.has_method("get_joy_guid"):
		var g = Input.call("get_joy_guid", dev)
		if typeof(g) == TYPE_STRING and g != "":
			return g
	return String(Input.get_joy_name(dev))


## One device's shadow row, refreshed from `engine_axis`. Split out because a
## headless run has no pad to ask: `scripts/test-guide.sh` passes its own function
## here and asserts the row and the aggregate come out right.
func _sync_device(dev: int, inner: Dictionary, engine_axis: Callable) -> int:
	# Every axis GUIDE has recorded for this pad, plus the two the game binds its
	# triggers to: an axis GUIDE has never seen needs no correcting because nothing
	# reads it, while a trigger axis at rest may never have produced an event and is
	# exactly the one the game acts on.
	var axes: Array = inner.keys()
	for a in REST_AXES:
		if not axes.has(a):
			axes.append(a)
	var touched := false
	for axis in axes:
		if not (axis is int):
			continue
		var real: float = float(engine_axis.call(dev, axis))
		# Learned from the raw reading, ahead of the gate, so the rest this side follows is
		# the pad's own and not a number the port wrote for it.
		var at_rest := _trigger_rest(dev, axis, real)
		real = _allowed_axis_value(axis, real, at_rest)
		if absf(float(inner.get(axis, 0.0)) - real) < SYNC_EPSILON:
			continue
		inner[axis] = real
		_sync_fixed += 1
		touched = true
	if not touched:
		return 0
	if _state.has_method("_recalculate_any_joy_axis"):
		for axis in axes:
			if axis is int:
				_state.call("_recalculate_any_joy_axis", axis)
	if _state.has_signal("joy_axis_state_changed"):
		_state.emit_signal("joy_axis_state_changed")
	return 1


## What the engine reads the shoulder triggers at, and how far each one has travelled since
## the pad was connected - logged as `MMonoPad rest:` and the basis of `_trigger_rest`, which
## the two GUIDE gates below ask about.
##
## Why the engine's number rather than Android's: Godot's Android layer hands each pad's axes
## out by *position* in the pad's own MotionRange list (`GodotInputHandler.onInputDeviceAdded`
## sorts that list and forwards index i as Godot axis i), and then runs the values through the
## controller mapping the pad's name selected - `Xbox Wireless Controller` picks the built-in
## entry whose `righttrigger:+a5` turns a 0..1 travel into 2v-1, while the Android fallback
## entry (`righttrigger:a5`) passes the same value through untouched. Two pads, two
## conventions, and nothing in Android's own description of either one says which. The engine's
## reading is the only number that says what the game is getting, which is why the branch's
## axis-mapping question has to be asked of it.
##
## Cost is two axes read four times a second. `rest` is the value that has held still for
## REST_HOLD_MS; `min`/`max` are the travel seen so far, which tell a reader whether the axis
## is a trigger at all or somebody's right stick.
const REST_AXES := [4, 5] # JoyAxis.LEFT_TRIGGER, JoyAxis.RIGHT_TRIGGER
const REST_HOLD_MS := 250
const REST_JITTER := 0.02
const REST_PERIOD_MS := 250

var _rest_seen_at := 0


func _report_trigger_rest() -> void:
	var now := Time.get_ticks_msec()
	if now - _rest_seen_at < REST_PERIOD_MS:
		return
	_rest_seen_at = now
	_io_passes += 1
	_report_io(now)
	_dump_joy_mapping()
	_dump_joy_bindings()
	_apply_joy_mapping()
	var joys: Array = Input.get_connected_joypads()
	if not _rest_probed:
		_rest_probed = true
		var names := []
		for d in joys:
			names.append(Input.get_joy_name(d))
		print("MMonoPad probe: pads=", joys, " names=", names, " guid=",
			"get_joy_guid" if Input.has_method("get_joy_guid") else "absent")
	if joys.is_empty():
		return
	var out := ""
	for dev in joys:
		var name := Input.get_joy_name(dev)
		if name == "":
			continue
		# The engine's name for a pad is not necessarily the name Android gave it:
		# `_set_joypad_mapping` overwrites it with the mapping's own name, so a pad
		# Android reported as "Xbox Wireless Controller" can be in here as
		# "Xbox Series X Controller".
		# The guid is the stable key - Godot derives it from the first sixteen
		# characters of the name Android reported, before any renaming. Older engines
		# do not expose it, and the name is the next best thing to key on.
		var guid := _guid_of(dev)
		for axis in REST_AXES:
			var v := Input.get_joy_axis(dev, axis)
			var k := guid + "|" + str(axis)
			var e = _rest.get(k)
			if e == null:
				e = { "rest": v, "seen": v, "settled_at": now + REST_HOLD_MS,
					"min": v, "max": v }
				_rest[k] = e
			e["min"] = minf(float(e["min"]), v)
			e["max"] = maxf(float(e["max"]), v)
			if absf(v - float(e["seen"])) > REST_JITTER:
				e["seen"] = v
				e["settled_at"] = now + REST_HOLD_MS
			elif now >= float(e["settled_at"]):
				e["rest"] = v
			out += "%s\t%s\t%d\t%.2f\t%.2f\t%.2f\n" % [guid, name, axis, e["rest"], e["min"], e["max"]]
	if out == _rest_written:
		return
	_rest_written = out
	for line in out.split("\n"):
		if line == "":
			continue
		var p := line.split("\t")
		# Once per change of *rest*, which is what a field report is about; the
		# travel bounds move every time the player presses something and would
		# otherwise put a line in the log per squeeze.
		var said := p[0] + "|" + p[2] + "|" + p[3]
		if _rest_said.has(said):
			continue
		_rest_said[said] = true
		print("MMonoPad rest: ", p[1], " axis=", p[2], " rest=", p[3],
			" travel=", p[4], "..", p[5])


## GUIDE keeps its own copy of the axis state and only learns of changes through
## `_unhandled_input` (addons/guide/guide_input_tracker.gd) - the last stage of
## input propagation, so anything that marks an event handled upstream, a Control
## under the pointer or the game's own UI, leaves GUIDE holding the last value
## while the engine's `Input` has moved on. A focus loss does it too: GUIDE's
## `focus_lost()` clears keys and, only when
## `input_devices/joypads/ignore_joypad_on_unfocused_application` is set, pad
## state, and never the axes. The result is an action that stays actuated with
## nothing on the pad behind it, which no amount of engine-side filtering fixes.
##
## The repair is one-directional: it writes only a value the engine itself reports
## (floored, as everywhere else, on the trigger axes), only where GUIDE holds more
## actuation than the engine reports by `STALE_DIVERGE`, and only after the divergence has
## held for STALE_FRAMES frames - far longer than the ordering difference between this
## `_process` and GUIDE's. It can release a phantom actuation and can never create one.
## Both sides of the comparison are magnitudes: GUIDE decides with `abs()`, and a signed
## test here reads a -0.81 actuation as no actuation, which is how this repair sat unused
## on exactly the pad it was written for (TRIGGER_ISSUES.md).
const STALE_HELD := 0.05
const STALE_DIVERGE := 0.05
const STALE_FRAMES := 10


func _release_stale_axes() -> void:
	if not _shadow_checked:
		_shadow_checked = true
		_shadow_ok = _find_state()
	if not _shadow_ok:
		return
	var joys: Array = Input.get_connected_joypads()
	for dev in _axes.keys():
		var inner = _axes[dev]
		if not (inner is Dictionary):
			continue
		for axis in inner.keys():
			if not (axis is int):
				continue
			var held = inner[axis]
			if not (held is float):
				continue
			# The engine's truth for that entry: the axis on its own pad, or the strongest
			# pad for GUIDE's -1 aggregate (ANY_JOY_DEVICE_ID), and zero for a pad that is
			# no longer connected. Kept signed, because the divergence is written back.
			var real := 0.0
			if dev == -1:
				var strongest := 0.0
				for joy in joys:
					var v := Input.get_joy_axis(joy, axis)
					if absf(v) > absf(strongest):
						strongest = v
				real = strongest
			elif joys.has(dev):
				real = Input.get_joy_axis(dev, axis)
			# Compared in magnitudes, which is the way GUIDE decides (see
			# `_allowed_axis_value`): comparing the signed value here is what kept this
			# repair from ever firing on a pad whose trigger rests at -0.81, because such a
			# held value passes a `held <= STALE_HELD` test as if nothing were held at all.
			var held_mag := absf(float(held))
			var k := "%d:%d" % [dev, axis]
			if held_mag - absf(real) < STALE_DIVERGE or held_mag <= STALE_HELD:
				_stale.erase(k)
				continue
			var frames := int(_stale.get(k, 0)) + 1
			_stale[k] = frames
			if frames < STALE_FRAMES:
				continue
			_stale.erase(k)
			# The aggregate row is not a pad and gets no learner of its own: it is recomputed
			# from the device rows just below, so a device row read as released takes it too.
			inner[axis] = _allowed_axis_value(axis, real,
				dev != -1 and _trigger_rest(dev, axis, real))
			if _state.has_method("_recalculate_any_joy_axis"):
				_state.call("_recalculate_any_joy_axis", axis)
			if _state.has_signal("joy_axis_state_changed"):
				_state.emit_signal("joy_axis_state_changed")
			# Rare by construction: it needs a divergence that held for ten frames.
			# This is the one pad line worth keeping in a shipped build, because a
			# report cannot otherwise tell "the watchdog let go of something" from
			# "there was never anything held".
			print("MMonoPad shadow released dev=", dev, " axis=", axis,
				" guide=%.2f engine=%.2f after %d frames" % [float(held), real, frames])


## GUIDE's shadow state, resolved once. Every step is guarded: these are the
## addon's private members, and a rename in a game update should cost one log
## line, not the game - this file is an autoload, and an autoload that throws on
## its first frame takes the whole title with it.
func _find_state() -> bool:
	var guide = get_node_or_null("/root/GUIDE")
	if guide == null:
		print("MMonoPad shadow: no /root/GUIDE, watchdog off")
		return false
	_state = guide.get("_input_state")
	if _state == null:
		print("MMonoPad shadow: GUIDE has no _input_state, watchdog off")
		return false
	_axes = _state.get("_joy_axes")
	if not (_axes is Dictionary):
		print("MMonoPad shadow: _joy_axes is not a Dictionary, watchdog off")
		return false
	print("MMonoPad shadow: watching devices ", _axes.keys())
	return true


func get_detected_locale_code() -> StringName:
	# Without Steam the game keeps whatever locale the system gave it.
	return &""
