#!/usr/bin/env bash
# Regression test for the held-trigger fix. Runs headless on the host
# against real GUIDE code and the two patch sources, in two variants: with this
# directory's replacement guide_input_tracker.gd, and with GUIDE's own.
#
#   A) the watchdog in steamworks.gd releases a phantom entry in GUIDE's shadow
#      axis table once the engine disagrees with it, after its debounce.
#   B) a pad event that another node claims still reaches GUIDE's table - the
#      variant with GUIDE's tracker must fail this, which is the bug.
#   C) GUIDE's own action probe reports a key press and its release, so the cases
#      below judge the arithmetic the game sees rather than a simulation of a pad.
#   D) the trigger convention itself: a trigger resting where Android leaves a
#      0..1 axis actuates the game, one resting where the game was authored does not.
#   E) the shadow row refreshed from the engine; E2 an axis whose convention is not
#      settled yet held at rest while a settled one is handed through; E3 the
#      learning marker parsed under both spellings of a pad, and empty meaning pinned
#      nothing; E4 the marker's per-axis states, where `held` (or the bare old
#      spelling) pins and `resolved`/`give-up` are answers that must not pin anything.
#      The pin is what keeps the reporter's own squeeze probe out of the game.
#   F) the floor on the trigger axes: GUIDE decides with abs(), so a value handed to it
#      for a trigger is never negative, a stick's negative travel survives, and the same
#      holds for the event the port raises in _input before GUIDE records it.
#   I) the positive spelling of that rest. `actuation_threshold` does not gate the value a
#      mapping hands its action (`_update_state` stores it before the triggers run) and the
#      action's bool is `abs(value) > 0`, so a pad whose trigger reaches the engine as its own
#      0..1 residual has to be read as released too: the axis's resting reading goes to zero, a
#      squeeze past the band survives, and a stick parked at a nonzero value keeps it.
#
# Needs the same Godot the exports use (see patch-src/README.md). The repository
# root's shell.nix carries it, as `godot` and as the `godot4` this defaults to:
#   nix-shell --run scripts/test-guide.sh
set -uo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$DIR/../patch-src"
T="$SRC/guide-tracker/test"
GODOT="${GODOT:-godot4}"
GUIDE_URL="https://github.com/godotneers/G.U.I.D.E"

# Every failure below swallows the engine's output, so a missing binary would
# look like a suite that printed nothing. Say so up front instead.
command -v "$GODOT" >/dev/null 2>&1 || {
	echo "GODOT=$GODOT is not runnable; point GODOT= at the engine the exports use" \
		"(see patch-src/README.md)"
	exit 1
}

# Otherwise Godot starts with no main scene and the run prints nothing at all,
# which is easy to mistake for a test that passed quietly.
[ -f "$T/test.gd" ] && [ -f "$T/test.tscn" ] || {
	echo "missing $T/test.gd or test.tscn - these live in git, restore them"
	exit 1
}

[ -d "$T/addons/guide" ] || {
	mkdir -p "$T"
	git clone --depth 1 -q "$GUIDE_URL" "$T/.clone" || exit 1
	cp -r "$T/.clone/addons" "$T/"
	rm -rf "$T/.clone"
}
# GUIDE's own tracker, kept aside so the same test can show the bug it replaces.
[ -f "$T/upstream/guide_input_tracker.gd" ] || {
	mkdir -p "$T/upstream"
	cp "$T/addons/guide/guide_input_tracker.gd" "$T/upstream/guide_input_tracker.gd"
}

cat > "$T/project.godot" <<'EOF'
config_version=5

[application]

config/name="guide-tracker-test"
run/main_scene="res://test.tscn"

[autoload]

GUIDE="*res://addons/guide/guide.gd"
MMSteam="*res://mm_steamworks.gd"
MMProbe="*res://mm_probe.gd"
EOF

run_one() { # $1: patched|upstream, $2: label
	cp "$1/guide_input_tracker.gd" "$T/addons/guide/guide_input_tracker.gd"
	cp "$SRC/steam-stub/gg/scripts/game/steamworks.gd" "$T/mm_steamworks.gd"
	cp "$SRC/guide-tracker/probe.gd" "$T/mm_probe.gd"
	rm -rf "$T/.godot"
	# Swapping the tracker file between variants makes Godot's importer abort
	# once in a while on the stale class cache; the run below is what matters,
	# and bash's "Aborted (core dumped)" job report is only noise here.
	#
	# Without that cache every `class_name` in GUIDE fails to resolve at runtime
	# and the test script never loads, which looks exactly like a suite that
	# printed nothing and passed quietly. So it is retried until it is there.
	for attempt in 1 2 3; do
		{ "$GODOT" --headless --path "$T" --import >/dev/null 2>&1; } 2>/dev/null
		[ -f "$T/.godot/global_script_class_cache.cfg" ] && break
		echo "  import attempt $attempt left no class cache" >&2
	done
	[ -f "$T/.godot/global_script_class_cache.cfg" ] || {
		echo "--- $2"
		echo "RESULT FAIL (no class cache after 3 imports; nothing was tested)"
		return 1
	}
	echo "--- $2"
	# A script error in test.gd or in the autoload means nothing ever calls
	# quit(), and Godot then runs the scene forever: the suite stops printing and
	# simply never comes back, which a 30-minute wait teaches nobody. Every
	# variant has to hand over a verdict line or it counts as failed.
	out="$({ timeout 180 "$GODOT" --headless --path "$T" 2>&1; } \
		| grep -E "^(A |B |C |D |E|F |G |H |I |RESULT|  )")"
	[ -n "$out" ] && printf '%s\n' "$out"
	if ! printf '%s\n' "$out" | grep -q "^RESULT"; then
		echo "RESULT FAIL (no verdict: Godot ran out its clock without the scene" \
			"finishing, which is what a parse or runtime error in test.gd or in" \
			"mm_steamworks.gd looks like - run the engine without the grep to see it)"
		return 1
	fi
}

run_one "$SRC/guide-tracker/addons/guide" "port tracker"
run_one "$T/upstream" "upstream tracker (the bug)"
