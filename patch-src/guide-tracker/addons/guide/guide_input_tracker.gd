extends Node

## Android port replacement for addons/guide/guide_input_tracker.gd (GUIDE,
## MIT, <https://github.com/godotneers/G.U.I.D.E>). GUIDE forwards input to its
## mappings from
## _unhandled_input, which only ever receives events no Control wanted: mouse
## motion and mouse buttons arrive, keys do not, so every keyboard binding
## stays dead no matter how the key event is synthesised. Taking keys in the
## earlier _input callback fixes that while all other event types keep
## GUIDE's original path, so drag-to-aim and click still behave.
##
## Pad events now take the earlier callback too, for the same reason and with the
## same asymmetry: GUIDE keeps a shadow copy of every axis it has seen
## (GUIDEInputState._joy_axes) and updates it only from what it is handed, so a
## trigger release that a Control claimed is not merely late, it is lost, and the
## axis reads as held from then on - the moon glow staying lit after R2 was
## pressed, with the engine's own `Input` already back at rest. Nothing on this
## port needs pad events to stay on the unhandled path: the reason mouse and
## touch do is that a click a UI button already took must not also fire the
## game's own interact binding, and a joypad event never belongs to a Control.

static func _instrument(viewport: Viewport) -> void:
	if viewport.has_meta("x-guide-instrumented"):
		return

	var tracker = preload("guide_input_tracker.gd").new()
	tracker.process_mode = Node.PROCESS_MODE_ALWAYS
	viewport.add_child(tracker, false, Node.INTERNAL_MODE_BACK)
	viewport.gui_focus_changed.connect(tracker._control_focused)


## True for the event types this port takes early.
static func _early(event: InputEvent) -> bool:
	return event is InputEventKey or event is InputEventJoypadButton \
		or event is InputEventJoypadMotion


func _input(event: InputEvent) -> void:
	if _early(event):
		GUIDE.inject_input(event)


func _unhandled_input(event: InputEvent) -> void:
	if not _early(event):
		GUIDE.inject_input(event)


func _control_focused(control: Control) -> void:
	if control is OptionButton or control is ColorPickerButton \
			or control is MenuButton or control is TabContainer:
		_instrument(control.get_popup())
