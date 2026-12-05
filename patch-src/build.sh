#!/usr/bin/env bash
# Rebuild the patched scripts the pack carries, from the sources under this
# directory, and drop the compiled results where scripts/build-apk.sh picks them
# up (assets/patch/).
#
#   GODOT=/path/to/godot.4.6 patch-src/build.sh
#
# The engine compiles a script to `.gdc` only as part of an export, and a `.pck`
# is not an archive format anything general reads - `strings` finds nothing in a
# `.gdc` either, because its constant pool is deflated. So the file comes out
# through the same pack reader the app uses when it patches a pack on the device:
# app/PckPatch.java, whose only caller here is the three-line main below.
#
# Anything the compiled output disagrees with in the way of *behaviour* is worth
# checking with the same reader: a `.gdc` pulled out the wrong way installs,
# boots, and then crashes the game on the first autoload with a fatal signal in
# `set_code_buffer`, which reads like an engine problem and is a truncated file.
#
# `assets/patch/guide_input_tracker.gdc` is not built here: it replaces a file
# inside the game's GUIDE addon rather than an autoload, and it has not needed a
# change since it was first written.
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$DIR")"
GODOT="${GODOT:-godot}"

command -v "$GODOT" >/dev/null 2>&1 || {
	echo "GODOT=$GODOT is not runnable: the .gdc files are compiled by the engine," \
		"and nothing here can substitute for it." >&2
	exit 1
}
command -v javac >/dev/null 2>&1 || {
	echo "javac is not on PATH; scripts/with-fhs.sh puts a JDK on it." >&2
	exit 1
}

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
PCK="$WORK/steam.pck"

# A script that does not parse still exports: the `.gdc` is written, installs, and
# then the autoload quietly does nothing on the player's device - no error line in
# any log, just a patch that is not there. `--check-only` is the only place the
# engine says so before the file is on a phone, so nothing ships without it.
for proj in steam-stub guide-tracker; do
	while IFS= read -r src; do
		out="$("$GODOT" --headless --path "$DIR/$proj" --check-only \
			--script "${src#"$DIR/$proj/"}" 2>&1 || true)"
		case "$out" in
			*"Parse Error"*)
				echo "$proj/${src#"$DIR/$proj/"} does not parse:" >&2
				echo "$out" | sed 's/^/  /' >&2
				exit 1 ;;
		esac
	done < <(find "$DIR/$proj" -name '*.gd' -not -path '*/.godot/*' -not -path '*/test/*')
done

"$GODOT" --headless --path "$DIR/steam-stub" --import
"$GODOT" --headless --path "$DIR/steam-stub" --export-pack MP "$PCK"

cat > "$WORK/Extract.java" <<'EOF'
import com.monomoon.droid.PckPatch;
import java.io.File;
import java.nio.file.Files;

/** Write one file out of a .pck, addressed by path suffix. */
public final class Extract {
	public static void main(String[] args) throws Exception {
		byte[] data = PckPatch.readBySuffix(new File(args[0]), args[1]);
		if (data == null) {
			System.err.println("nothing ending in '" + args[1] + "' inside " + args[0]);
			System.exit(1);
		}
		Files.write(new File(args[2]).toPath(), data);
		System.out.println("  " + args[1] + " -> " + data.length + " bytes");
	}
}
EOF
javac -nowarn -d "$WORK/classes" -sourcepath "$ROOT/app" "$ROOT/app/PckPatch.java" "$WORK/Extract.java"

echo "==> extracting"
for src in gg/scripts/game/steamworks.gd \
           gg/scripts/game/achievements/steam_achievements_controller.gd; do
	gdc="${src%.gd}.gdc"
	java -cp "$WORK/classes" Extract "$PCK" "$gdc" "$ROOT/assets/patch/$(basename "$gdc")"
done
