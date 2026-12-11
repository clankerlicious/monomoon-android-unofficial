package com.monomoon.droid;

/**
 * The gesture rules for the lower panel of a dual-screen handheld, with no Android in
 * them: pointer events go in, aim deltas and Moon Interact presses come out.
 *
 * <p>They are libinput's rules - the ones every Linux trackpad has run for a decade, in
 * <a href="https://wayland.freedesktop.org/libinput/doc/latest/tapping.html">tapping</a>
 * and
 * <a href="https://wayland.freedesktop.org/libinput/doc/latest/clickpad-softbuttons.html">clickpad
 * software buttons</a>, and taken from the state machine in
 * {@code evdev-mt-touchpad-tap.c} rather than from a description of it - because a thumb
 * that has used a trackpad already knows when it clicked, and a panel that invented its own
 * rules is a panel that mis-clicks.</p>
 *
 * <p>The rule worth having before reading the rest: <b>a finger that arrives and stays does
 * not click</b>. In libinput a touch that outlasts the tap window becomes HOLD, and HOLD
 * posts no button however long it stays or how far it goes. Only a tap posts a press, and
 * only a finger coming back onto the panel inside the window that press is held for turns
 * it into a drag. That is what lets a thumb rest, or sweep the Moon across a room, without
 * grabbing whatever is under the cursor.</p>
 *
 * <p>Keeping the machine free of {@code MotionEvent} and {@code View} is what makes it
 * testable at all: it runs on a host with {@code javac} and a list of timestamps, which a
 * View that only ever sees real fingers on a second display nobody in this repository owns
 * does not.</p>
 */
final class MMonoPadGestures {

	/** What the rules decided. Every one of these is a call the caller has to honour. */
	interface Out {
		/** Motion of the finger that aims, in panel pixels, as it arrives. */
		void aim(float dx, float dy);

		/**
		 * The Moon Interact pressed or released. Either source can hold it - the strip at the
		 * bottom under a finger, or a tap's press inside its window - and this says nothing
		 * until both have let go, so a thumb leaving the strip cannot cancel a drag a tap
		 * started.
		 */
		void interact(boolean down);

		/**
		 * Ask for {@link #lapse()} in {@code ms}, replacing any request still outstanding:
		 * the end of the window a tapped press is held with no finger holding it.
		 */
		void lapseIn(long ms);
	}

	/**
	 * libinput's {@code DEFAULT_TAP_TIMEOUT_PERIOD} for the touch that counts as a tap, and
	 * {@code DEFAULT_DRAG_TIMEOUT_PERIOD_BASE} for the window the press it posts stays down
	 * with nobody holding it.
	 *
	 * <p>The second number is not cosmetic here. A press and its release inside one frame
	 * lights the Moon for a single sample and nothing more - {@link MMonoApp#sendButton}
	 * explains at length why the overlay's RT cannot be a tap - so a tap that let go of its
	 * button the instant the finger lifted would be a click the engine never samples. 160ms
	 * is about ten frames, and it is also exactly the window in which putting a finger back
	 * on the panel drags with the button held, which is the other thing a tap has to be able
	 * to do.</p>
	 */
	static final long TAP_WINDOW_MS = 180, DRAG_WINDOW_MS = 160;

	/**
	 * Where the surface finger is, named for the libinput states it mirrors. TOUCH is a tap
	 * candidate; HELD is a finger that moved, or outlasted the window, or arrived with the
	 * strip already pressed, and can aim but never click; TAPPED is a finished tap whose
	 * press is still held; DRAG is a finger that came back inside that window and is now
	 * dragging with the button down.
	 */
	private enum Tap { IDLE, TOUCH, HELD, TAPPED, DRAG }

	private final Out out;

	/**
	 * How far a finger may wander and still be a tap, in panel pixels. The caller passes the
	 * platform's {@code getScaledTouchSlop()}, the distance every Android touch UI already
	 * reads as wobble rather than intent; libinput's own threshold is 1.3mm and the slop is
	 * 8dp, about 1.7mm, so the two agree as closely as a thumb does.
	 */
	private final int slop;

	private boolean tapClick = true;
	private Tap tap = Tap.IDLE;
	private int aimId = -1, zoneId = -1;
	private float aimX, aimY, touchX, touchY;
	private long touchDownAt;
	private boolean dragMoved;
	private boolean zoneHeld, tapHeld;

	MMonoPadGestures(Out out, int slop) {
		this.out = out;
		this.slop = slop;
	}

	/** The checkbox's answer: whether a tap means anything, applied mid-gesture too. */
	void setTapClick(boolean on) {
		tapClick = on;
		if (on) return;
		if (tap == Tap.TOUCH) tap = Tap.HELD;
		else if (tap != Tap.IDLE) {
			tap = Tap.IDLE;
			hold(false, false);
		}
	}

	/** Whether the strip at the bottom is what is holding the Interact, for the drawing. */
	boolean zoneHeld() {
		return zoneHeld;
	}

	/**
	 * A finger arrives. {@code inZone} is the caller's answer for "is this inside the strip",
	 * because only the caller knows how tall the strip is on this panel.
	 */
	void down(int id, float x, float y, boolean inZone, long now) {
		if (inZone) {
			// A finger that starts in the strip is a press of the button and stays one for its
			// whole life, the way a clickpad's bottom edge treats it: it never aims, and only
			// its own lift lets the button go. A second finger in the strip adds nothing,
			// because it is one button however many fingers find it. libinput's rules that a
			// finger sliding *into* the area is not a press and one that left cannot come back
			// fall out of this on their own: the role is decided once, at the arrival.
			if (zoneId >= 0) return;
			zoneId = id;
			hold(true, true);
			// And a press of a button suspends tapping, so a surface finger already down
			// cannot finish a tap underneath it and press a second time.
			if (tap == Tap.TOUCH) tap = Tap.HELD;
			return;
		}
		if (aimId >= 0) {
			// A second finger on the surface. libinput calls a two-finger tap a right click;
			// there is no second button here, so the pair stops being a tap candidate rather
			// than inventing a gesture of its own. The first finger keeps aiming.
			if (tap == Tap.TOUCH) tap = Tap.HELD;
			return;
		}
		aimId = id;
		aimX = x;
		aimY = y;
		touchX = x;
		touchY = y;
		touchDownAt = now;
		dragMoved = false;
		// A finger coming back onto the panel while a tap's press is still held carries that
		// press on as a drag - tap-and-drag, and the reason a tap can pick something up.
		// Otherwise a fresh touch: a candidate if tapping is on and the strip is not already
		// held, and merely-a-finger in every other case.
		tap = (tap == Tap.TAPPED) ? Tap.DRAG
			: (tapClick && zoneId < 0) ? Tap.TOUCH : Tap.HELD;
	}

	/** A finger moved. Only the one that aims produces anything. */
	void move(int id, float x, float y) {
		if (id != aimId) return;
		float dx = x - aimX, dy = y - aimY;
		aimX = x;
		aimY = y;
		if (dx != 0f || dy != 0f) out.aim(dx, dy);
		if (tap == Tap.TOUCH && Math.hypot(x - touchX, y - touchY) > slop) {
			// Past the wobble distance this touch is an aim whatever it does next and can no
			// longer become a click. Same place libinput puts it (TOUCH + motion is dead for
			// tapping), and the reason dragging the Moon around does not click everything it
			// sweeps past.
			tap = Tap.HELD;
		}
		if (tap == Tap.DRAG) dragMoved = true;
	}

	/** A finger lifted, {@code now} being the same clock the arrivals used. */
	void up(int id, long now) {
		if (id == zoneId) {
			zoneId = -1;
			hold(true, false);
			return;
		}
		if (id != aimId) return;
		aimId = -1;
		long age = now - touchDownAt;
		if (tap == Tap.TOUCH) {
			// Down and up inside the window without leaving the slop: a tap. The press goes
			// down now and stays down for the drag window, so a finger coming back inside it
			// drags with the button held, and so the click is long enough to be seen.
			tap = Tap.IDLE;
			if (age <= TAP_WINDOW_MS) {
				hold(false, true);
				tap = Tap.TAPPED;
				out.lapseIn(DRAG_WINDOW_MS);
			}
		} else if (tap == Tap.DRAG) {
			if (!dragMoved && age <= TAP_WINDOW_MS) {
				// The second tap of a double tap. libinput lets the button go and presses it
				// again here rather than holding through, so two taps are two clicks to the
				// game - two interacts - and not one press of inconvenient length.
				hold(false, false);
				hold(false, true);
				tap = Tap.TAPPED;
				out.lapseIn(DRAG_WINDOW_MS);
			} else {
				// The end of a drag, and with no drag lock the button goes with the finger.
				tap = Tap.IDLE;
				hold(false, false);
			}
		} else {
			// HELD, or nothing: the thumb arrived, maybe aimed, maybe rested, and never
			// tapped. Nothing to release, because nothing was ever pressed.
			tap = Tap.IDLE;
		}
	}

	/** The window a tapped press was held for ran out with nobody coming back. */
	void lapse() {
		if (tap != Tap.TAPPED) return;   // a drag holds its own press, and its lift ends it
		tap = Tap.IDLE;
		hold(false, false);
	}

	/** Nobody is touching anything any more: nothing may stay pressed. */
	void cancel() {
		tap = Tap.IDLE;
		aimId = zoneId = -1;
		hold(true, false);
		hold(false, false);
	}

	/**
	 * One of the two sources letting go or not, and the Interact moving only when both agree
	 * it should. The Moon's brightness and the engine's press are the same edge, emitted
	 * here and nowhere else.
	 */
	private void hold(boolean fromZone, boolean down) {
		boolean before = zoneHeld || tapHeld;
		if (fromZone) zoneHeld = down; else tapHeld = down;
		boolean after = zoneHeld || tapHeld;
		if (before == after) return;
		out.interact(after);
	}
}
