package com.monomoon.droid;

/**
 * The debug switches and the port's own injected mouse buttons, kept where the engine half can
 * reach them.
 *
 * <p>A Godot game cannot call into the Java around it - except that it can, one way: the
 * engine's {@code JavaClassWrapper} lets GDScript reach a static method here, and the engine
 * asks rather than being told. That is what this class is for, and it is a short list:
 *
 * <ul>
 *   <li>{@link #metrics()}, {@link #trace()} and {@link #joymap()} answer
 *       {@code debug.monomoon.metrics}, {@code debug.monomoon.trace} and
 *       {@code debug.monomoon.joymap}. None can be read from GDScript - an Android system
 *       property is not visible to the engine - and all three decide what this run does with
 *       the pad rather than what it draws: how much goes to the log (both off unless set),
 *       and whether the port registers a controller mapping of its own (on unless
 *       {@code debug.monomoon.joymap} says {@code 0});</li>
 *   <li>{@link #stretchMode()} answers {@code debug.monomoon.stretch}, which forces the screen
 *       fit that {@code steamworks.gd} otherwise decides from the panel's size. It is here for
 *       the same reason as the pad switches - GDScript cannot see a system property - although
 *       what it settles is the picture, not the pad;</li>
	 *   <li>{@link #menu(boolean)} and {@link #onTitleScreen()} say whether the game is sitting
	 *       on its title screen, which the engine half works out and the overlay needs: the
	 *       control-layout editor is entered from a button that belongs on that screen and
	 *       nowhere else, and GDScript is the only side that can see a scene tree;</li>
	 *   <li>{@link #holdPointer(int, boolean)} and {@link #pointerButtons()} are the port's book
 *       of the mouse buttons it injects for the touch overlay. MONOMOON's Moon Interact is a
 *       <em>held</em> button, so a press and a release are two events with a gap in between,
 *       and during that gap GUIDE's latch is the port's own doing and must not be mistaken
 *       for a phantom. Whether Godot tracks mouse state for an injected event is Godot's
 *       business; guessing wrong would cut a hold the player is making.</li>
 * </ul>
 *
 * <p>It used to carry more: the engine's measured trigger rows going one way and the list of
 * axes whose convention the Java side had not settled coming back the other, which is how the
 * rewrite route kept its two halves in step. That machinery is gone (TRIGGER_EXPERIMENTS.md),
 * and with it the last thing this class held that described a pad rather than a run.
 */
public final class MMonoPadState {

	private MMonoPadState() { }

	private static final Object lock = new Object();

	private static Boolean metrics;
	private static Boolean trace;
	private static Boolean joymap;
	private static String secondScreen;
	private static Integer stretch;
	private static int pointerButtons;
	private static boolean menu;
	private static TitleListener titleListener;

	/** Hears about a title-screen arrival or departure, on the engine's thread. */
	public interface TitleListener {
		void titleScreen(boolean showing);
	}

	/**
	 * Whether this run was started with {@code debug.monomoon.metrics} set. Read once, on
	 * first asking: a property set after launch is not a thing a player can do to a running
	 * game anyway, and the answer gates a per-pass decision that would otherwise pay for a
	 * reflection call four times a second.
	 */
	public static boolean metrics() {
		synchronized (lock) {
			if (metrics == null) metrics = isOn(systemProperty("debug.monomoon.metrics"));
			return metrics;
		}
	}

	/**
	 * {@code debug.monomoon.trace}, read the same way. The field question it answers is not
	 * what an axis reads but what the game decided from it - the guide value, the engine
	 * value, the action's own bool, once a second while somebody is watching - so a player's
	 * log stays quiet unless the property is set before launch.
	 */
	public static boolean trace() {
		synchronized (lock) {
			if (trace == null) trace = isOn(systemProperty("debug.monomoon.trace"));
			return trace;
		}
	}

	/**
	 * Whether this run registers the port's own controller mapping, {@code true} unless
	 * {@code debug.monomoon.joymap} says otherwise. It stays a switch rather than unconditional
	 * because what it changes is how the *engine* reads the pad, so a field report has to be
	 * able to put the player back on the engine's own row and ask what changed
	 * ({@code adb shell setprop debug.monomoon.joymap 0}, before launch). The row it registers
	 * is the engine's with one character off each trigger, measured against a synthetic pad and
	 * the pad in daily use; the port has no other route to a pad whose built-in row lies about
	 * its units.
	 */
	public static boolean joymap() {
		synchronized (lock) {
			if (joymap == null) joymap = !isOff(systemProperty("debug.monomoon.joymap"));
			return joymap;
		}
	}

	/**
	 * {@code debug.monomoon.dualscreen}, read once for the run: it decides whether a
	 * window gets put onto a second display, which is not something to change under a
	 * game that is already drawing. One property carries the whole answer rather than a
	 * switch each - see {@link #secondScreen()}, {@link #secondScreenForced()} and
	 * {@link #secondScreenSimulated()}.
	 */
	private static String secondScreenMode() {
		synchronized (lock) {
			if (secondScreen == null) {
				secondScreen = systemProperty("debug.monomoon.dualscreen")
					.trim().toLowerCase(java.util.Locale.ROOT);
			}
			return secondScreen;
		}
	}

	/**
	 * Whether the lower panel of a dual-screen handheld is a trackpad for the Moon,
	 * {@code true} unless {@code debug.monomoon.dualscreen} says {@code 0}. It is a
	 * switch because the feature is new hardware the port cannot test at home: a report
	 * from a machine where the second panel does something strange has to be able to
	 * put the game back the way it was on every other device
	 * ({@code adb shell setprop debug.monomoon.dualscreen 0}, before launch).
	 */
	public static boolean secondScreen() {
		return !isOff(secondScreenMode());
	}

	/**
	 * {@code debug.monomoon.dualscreen 1}: take any second display that will have us,
	 * including one bigger than the panel the game is on. The default refuses those
	 * because they read as a docked monitor, which has no touchscreen to drag on; the
	 * escape hatch is for the report that says a handheld presents its panel that way.
	 */
	public static boolean secondScreenForced() {
		return isOn(secondScreenMode());
	}

	/**
	 * {@code debug.monomoon.dualscreen sim}: build a second panel out of a virtual
	 * display on a machine that has only the one, so this code path can be run and
	 * looked at where no dual-screen handheld exists. Not a player setting; nobody can
	 * set a system property without a cable.
	 */
	public static boolean secondScreenSimulated() {
		return "sim".equals(secondScreenMode());
	}

	/**
	 * The forced screen fit, {@code debug.monomoon.stretch}: {@code integer} keeps the pack's
	 * own whole-number scaling of its 640x352 base, {@code fractional} fills the panel with a
	 * ratio that is not a whole number, and anything else - an unset property included - leaves
	 * 0 so the engine half makes the call from the panel's size. Read once for the run, like the
	 * switches above. The numbers are the contract with {@code steamworks.gd}: 1 integer,
	 * 2 fractional.
	 */
	public static int stretchMode() {
		synchronized (lock) {
			if (stretch == null) {
				String v = systemProperty("debug.monomoon.stretch")
					.trim().toLowerCase(java.util.Locale.ROOT);
				stretch = "integer".equals(v) ? 1 : "fractional".equals(v) ? 2 : 0;
			}
			return stretch;
		}
	}

	/**
	 * What the engine half decided about the screen it is showing: {@code true} while the
	 * game's title screen is up. Called from the engine's thread, on change only, by
	 * {@code steamworks.gd}; {@link #setTitleListener} is how the overlay hears about it, and
	 * a listener registered after the fact is told the current answer rather than left to
	 * wonder until the next title screen.
	 */
	public static void menu(boolean showing) {
		TitleListener l;
		synchronized (lock) {
			if (menu == showing) return;
			menu = showing;
			l = titleListener;
		}
		if (l != null) l.titleScreen(showing);
	}

	/** Whether the game says it is on its title screen right now. */
	public static boolean onTitleScreen() {
		synchronized (lock) { return menu; }
	}

	/** Who to tell when the title screen arrives or goes, or {@code null} for nobody. */
	public static void setTitleListener(TitleListener l) {
		boolean now;
		synchronized (lock) {
			titleListener = l;
			now = menu;
		}
		if (l != null) l.titleScreen(now);
	}

	/**
	 * The mouse buttons the port itself is holding down, one bit per button index. The bit is
	 * the injected Android button index - primary, secondary, tertiary are 1, 2, 3, and Godot's
	 * left, right, middle are the same three numbers, which is what lets the engine side read
	 * it back.
	 */
	public static void holdPointer(int button, boolean down) {
		synchronized (lock) {
			pointerButtons = down ? (pointerButtons | (1 << button))
				: (pointerButtons & ~(1 << button));
		}
	}

	public static int pointerButtons() {
		synchronized (lock) { return pointerButtons; }
	}

	private static boolean isOn(String v) {
		return "1".equals(v) || "true".equalsIgnoreCase(v);
	}

	/**
	 * The other way round, for a switch that ships on: {@code 0} and {@code false} ask for the
	 * old behaviour. An unset property reads as the empty string, which is neither, so the
	 * default is what an untouched device gets.
	 */
	private static boolean isOff(String v) {
		return "0".equals(v) || "false".equalsIgnoreCase(v);
	}

	private static String systemProperty(String key) {
		try {
			Class<?> sp = Class.forName("android.os.SystemProperties");
			Object v = sp.getMethod("get", String.class, String.class).invoke(null, key, "");
			return v == null ? "" : v.toString();
		} catch (Throwable unavailable) {
			return "";
		}
	}
}
