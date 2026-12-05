extends Node

## Headless action probe for `scripts/test-guide.sh`. It reads every enabled
## GUIDE mapping context once a frame and keeps the newest actuation line in
## `_act_line`, which case C asserts against.
##
## This is the diagnostic half of what used to live in the shipped steamworks
## stub, kept here because the question it answers is the one no other reading
## can: GUIDE decides with its own copy of the input state, its own modifiers,
## thresholds and priority blocking, so an action can hold while the engine's
## `Input` and the Java event filter both look clean. Which input is behind an
## actuation is what separates a stuck trigger from a stuck button from a stuck
## key, and it took three field reports to find that out without it.
##
## Every member access is guarded and by name, because these are addon internals:
## a rename in a GUIDE or game update has to cost a test failure with a message,
## not a crash in a headless run that then looks like a passing suite.

var _act_line: String = ""
var _guide = null


func _process(_delta: float) -> void:
	if _guide == null:
		_guide = get_node_or_null("/root/GUIDE")
		if _guide == null:
			_act_line = "no /root/GUIDE"   # case C reports this rather than waiting blind
			return
		if not _guide.has_method("get_enabled_mapping_contexts"):
			_act_line = "GUIDE has no get_enabled_mapping_contexts"
			return
	var out: Array[String] = []
	for ctx in _guide.get_enabled_mapping_contexts():
		var cname := str(ctx.resource_path).get_file()
		for am in ctx.get("mappings"):
			var action = am.get("action")
			if action == null:
				continue
			var v := _action_value(action)
			if v <= 0.001:
				continue
			var driven: Array[String] = []
			for im in am.get("input_mappings"):
				# The mapping whose *input* is moving, not the one whose trigger
				# state is set: `guide_trigger_pressed` only holds TRIGGERED for the
				# frame of the edge, so a trigger held down for minutes would
				# otherwise be reported as actuating with nothing behind it.
				var input = im.get("input")
				if not _actuating(input):
					continue
				driven.append(_describe(input) + _triggers_of(im))
			out.append("%s %s=%.2f%s" % [cname, str(action.get("name")), v,
				" via " + " + ".join(driven) if not driven.is_empty() else " via nothing"])
	_act_line = " | ".join(out) if not out.is_empty() else "-"


## The action's own value, whichever of GUIDE's value types it uses.
func _action_value(action) -> float:
	var type = action.get("action_value_type")
	if type == null:
		return 0.0
	if int(type) == 0: # GUIDEActionValueType.BOOL
		return 1.0 if bool(action.get("value_bool")) else 0.0
	var one = action.get("value_axis_1d")
	if one is float:
		return absf(one)
	var two = action.get("value_axis_2d")
	if two is Vector2:
		return (two as Vector2).length()
	return 0.0


## Whether GUIDE currently reads anything on this input at all. `_value` is the
## addon's own read of the device, before modifiers, which is the number a
## threshold is compared with: MONOMOON's Moon Interact was actuated by the pad
## at rest because GUIDE's deadzone takes `abs()` of it and this axis arrives
## from Android with the rest at -1.
func _actuating(input) -> bool:
	if input == null:
		return false
	var v = input.get("_value")
	if not (v is Vector3):
		return false
	var vec := v as Vector3
	return maxf(absf(vec.x), vec.length()) > 0.001


## An input named by its addon class with whatever identifying numbers it has,
## plus the value GUIDE reads off it: `joy_axis_1d{axis=5 val=0.98}` is the whole
## story of one mapping's decision, without knowing the addon's class layout.
## `physical_keycode` is in the list because a synthesised key that carries only
## `keycode` is a key GUIDE has never heard of, which is how the harness's own
## baseline failed the first time it was written.
func _describe(input) -> String:
	if input == null:
		return "?"
	var kind := str(input.get_script().resource_path).get_file()
	kind = kind.trim_prefix("guide_input_").trim_suffix(".gd")
	var fields: Array[String] = []
	for key in ["joy_index", "axis", "button", "key", "keycode", "physical_keycode", "factor"]:
		var x = input.get(key)
		if x is int or x is float:
			fields.append("%s=%s" % [key, str(x)])
	var v = input.get("_value")
	if v is Vector3:
		fields.append("val=%.2f" % (v as Vector3).x)
	return kind + ("{" + " ".join(fields) + "}" if not fields.is_empty() else "")


## The trigger that decides the mapping, with its threshold, since a threshold
## the pad cannot clear is a different fault from a pad that cannot be released.
func _triggers_of(im) -> String:
	var out := ""
	for tr in im.get("triggers"):
		var name := str(tr.get_script().resource_path).get_file()
		name = name.trim_prefix("guide_trigger_").trim_suffix(".gd")
		var th = tr.get("actuation_threshold")
		out += " trig=" + name + ("(%.2f)" % float(th) if th is float else "")
	for m in im.get("modifiers"):
		var mname := str(m.get_script().resource_path).get_file()
		out += " mod=" + mname.trim_prefix("guide_modifier_").trim_suffix(".gd")
	return out
