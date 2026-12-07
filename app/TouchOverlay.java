package com.monomoon.droid;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.util.Log;
import android.util.TypedValue;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

/**
 * On-screen controls for MONOMOON.
 *
 * The game splits its input in two: the character is driven by the keyboard
 * (WASD move, Space accept/jump, S interact, Tab inventory, Q/E item) and the
 * moon by raw mouse *motion* - the Moon action is a GUIDE mouse-axis, so the
 * moon flies by however far the cursor moved, not to where it is (left button =
 * Moon Interact, wheel = Moon size). Raw Android touches reach neither, so
 * everything here injects a synthetic mouse or keyboard event into the engine.
 *
 * This is one surface that draws and hit-tests every control rather than a
 * group of child views: a ViewGroup hands an entire gesture to the first child
 * that claims it, so a child stick would starve a second finger resting on the
 * aim area (and a held child button would starve the stick). MONOMOON is
 * played with one thumb on the stick and the other aiming the moon, so every
 * pointer id is routed here by hand.
 *
 * The clusters keep a gamepad's weights where the thumbs expect them, but not
 * its exact layout: a D-pad of the four movement keys owns the bottom-left
 * corner, the moon's aim stick sits in the bottom-right with Jump beside it and
 * Skip (B) in the narrow gap between the stick and the right edge, and
 * the shoulders and triggers move to the top edges - the glow (RT) and inventory
 * (LT) under each other in the left corner, LB and RB alongside the hide toggle
 * in the right one. Interact needs no button: the game binds it to the same key
 * as movement down. The left thumb has the cross and nothing else: it used to be
 * switchable with a thumb-guided stick (✜/●) that quantised a drag into the same
 * four keys and so added diagonals, but the button for that swap had stopped
 * responding and the cross is what the player kept anyway. The aim stick can be
 * put away (◎) for play that
 * steers by dragging the glass, which hands its corner to Jump. Labels match the
 * game's own controller bindings, which the
 * in-world prompts show once the pack's device-switch patch puts the game in
 * controller mode (see ENGINE-FINDINGS.md).
 *
 * Anywhere that is not a control: drag steers the moon by the finger's own
 * travel, fed as mouse delta exactly like the right stick. Nothing about a
 * touch teleports the engine cursor - an absolute hover would hand the Moon
 * axis the whole jump from wherever the cursor last was, which reads as the
 * moon snapping across the room, so aim only ever sends increments. A tap is a
 * left mouse click at the tapped point (see {@link MMonoApp#sendClick}) for the
 * menus that need one, and RT holds that button at the last point the aim held
 * until the finger lifts - Moon Interact only shines the moon while it is
 * actuated, so a tap would be a flash. ✕ cycles the overlay through three
 * states: the whole cluster, then only the pinned few (☰ brings the rest back,
 * the Knytt Classic port's convention), then nothing but ✕ itself, for a screen
 * with no overlay on it at all. The pinned few are the pointer arrow - which
 * blocks the bare-screen gestures above from reaching the game at all, for play
 * with a controller or a face-down thumb - and RT, which owns the top-left
 * corner because the glow needs a held button that a drag on empty glass cannot
 * be, and one place to reach for it is worth more than gamepad-accurate
 * placement. ✕, the pointer arrow and the two corner toggles each remember where
 * the player left them, and come back that way next launch.
 *
 * A plugged-in mouse is not this view's business and is handed to the engine —
 * see onTouchEvent — because Moon Interact needs a *held* button and the engine
 * learns that only from the pressed event stream, which a covering view would
 * otherwise swallow. Only the three toggles stay clickable by mouse, so the
 * overlay can still be put away without touching the screen.
 */
public class TouchOverlay extends View {

	public interface MouseSink {
		/**
		 * Press and release a mouse button under the cursor. The game binds
		 * Moon Interact to the left button and Inventory to the right one, so
		 * both are reachable without a keyboard.
		 */
		void sendClick(float x, float y, int mouseButton);
		/** Hold (down=true) or release a mouse button at the aim point. */
		void sendButton(float x, float y, int mouseButton, boolean down);
		/** Mouse-wheel notch; +1 scrolls up. */
		void sendWheel(float dy);
		/**
		 * Mouse *delta* in overlay px, leaving the engine's cursor where it is:
		 * what a real right analog stick feeds the game's Moon action.
		 */
		void sendRelative(float dx, float dy);
		/** Inject a hardware key. */
		void sendKey(int keyCode, boolean down);
		/**
		 * Called on every layout: visible game viewport inside the overlay,
		 * as {left, top, right, bottom} in overlay px (the engine's fixed
		 * 1920x1080 logical canvas scaled with keep-aspect).
		 */
		void setViewport(float[] rect);
	}

	private static final int KEY = 0, WHEEL = 1, TOGGLE = 2, RSTICK = 3,
		CLICK = 4, HOLD = 5, TOUCHTOGGLE = 6, STICKTOGGLE = 7, DPAD = 8;

	/**
	 * Right-stick travel at full deflection, in overlay px per second of engine
	 * mouse delta. Chosen so a full push walks the moon across the play field in
	 * about a second-and-a-half; the in-game Controls slider (moon_sensitivity)
	 * scales the same value, so players tune it from there.
	 */
	private static final float AIM_SPEED = 2000f;
	private static final float NO_MARGIN = -1f;
	/** A pointer over empty space: aim (and maybe click on release). */
	private static final int AIM = -2, NONE = -1;

	/** The three overlay states ✕ cycles through. */
	private static final int UI_FULL = 0, UI_MINIMAL = 1, UI_X_ONLY = 2;
	/** Which of those states a control appears in. */
	private static final int IN_FULL = 1 << UI_FULL, IN_MINIMAL = 1 << UI_MINIMAL,
		IN_X_ONLY = 1 << UI_X_ONLY;
	private static final int PINNED = IN_FULL | IN_MINIMAL;
	private static final int EVERYWHERE = PINNED | IN_X_ONLY;

	private static final class Control {
		final String label;
		final int kind, keyCode, mouseButton;
		final float wheelDy, sizeDp, textDp;
		final float mL, mT, mR, mB;      // dp from the anchored edges
		int showIn = IN_FULL;            // overlay states this control is up in
		float hitScale = 1.2f;           // touch radius past the drawn edge
		float altMR = NO_MARGIN;         // mR used once the aim stick is put away
		float cx, cy, r;                 // px, filled in layout()
		boolean active;                  // held: draw brighter, key down
		int pointer = -1;                // aim stick owner
		float knobX, knobY;              // aim stick: knob offset from centre
		float vecX, vecY;                // aim stick: unit dir * response
		Runnable repeat;                 // wheel auto-repeat
		Runnable stream;                 // aim stick: per-frame delta emitter

		Control(String label, int kind, int keyCode, float wheelDy,
				float sizeDp, float textDp, float mL, float mT, float mR, float mB) {
			this(label, kind, keyCode, 0, wheelDy, sizeDp, textDp, mL, mT, mR, mB);
		}

		/** CLICK and HOLD controls also carry the mouse button they press. */
		Control(String label, int kind, int keyCode, int mouseButton, float wheelDy,
				float sizeDp, float textDp, float mL, float mT, float mR, float mB) {
			this.label = label;
			this.kind = kind;
			this.keyCode = keyCode;
			this.mouseButton = mouseButton;
			this.wheelDy = wheelDy;
			this.sizeDp = sizeDp;
			this.textDp = textDp;
			this.mL = mL; this.mT = mT; this.mR = mR; this.mB = mB;
		}
	}

	/** Edge clearance: clear of rounded corners, cutouts and the bezel. */
	private static final float MARGIN = 26f;

	/**
	 * How opaque the whole control layer is. Every ink below passes through
	 * ink(), so fading the overlay against the game is this one number rather
	 * than seven alphas retuned by hand and quietly drifting apart.
	 */
	private static final float DIM = 0.57f;

	/** A colour's alpha scaled by DIM; the hue is left alone. */
	private static int ink(int argb) {
		int a = Math.round(((argb >>> 24) & 0xFF) * DIM);
		return (a << 24) | (argb & 0x00FFFFFF);
	}

	private final MouseSink sink;
	private final Control[] controls;
	private Control toggle;
	private Control touchToggle;
	/** The aim stick and the control that puts it away. */
	private Control aimStick, aimStickToggle;
	/**
	 * The D-pad's invisible hub. Four separate circles leave the middle of the
	 * cross nobody's, so a thumb landing there would fall through to a
	 * bare-screen aim; hubAt hands any press inside the cross's own silhouette
	 * to the arm it leans toward. Geometry derived from the arms, never copied.
	 */
	private final Control[] dpad = new Control[4];
	private int dpadCount;
	private float dpadCx, dpadCy, dpadReach;
	/** One of UI_FULL, UI_MINIMAL, UI_X_ONLY; ✕ cycles it and it outlives the app. */
	private int uiMode;
	/** false: bare-screen touches steer nothing; the buttons still work. */
	private boolean touchAim = true;
	/** true: the aim stick is out of the way and A has taken its corner. */
	private boolean aimStickHidden;
	/** Control options changed and not yet on disk; see {@link #flushUi()}. */
	private boolean uiDirty;

	// Active pointers: id -> control index or AIM, with per-pointer aim state.
	private final int[] ids = new int[10];
	private final int[] slots = new int[10];
	private final float[] lastX = new float[10];
	private final float[] lastY = new float[10];
	private final float[] travel = new float[10];
	private static final float SLOP = 18f;

	private final Paint face = new Paint();
	private final Paint faceOn = new Paint();
	private final Paint edge = new Paint();
	private final Paint text = new Paint();
	private final Paint base = new Paint();
	private final Paint knob = new Paint();
	private final Paint stickLabel = new Paint();
	private float aimX, aimY;             // where the pointer aim last was, for RT
	private float vw, vh;

	public TouchOverlay(Context ctx, MouseSink sink) {
		super(ctx);
		this.sink = sink;
		for (int i = 0; i < ids.length; i++) ids[i] = -1;
		loadUi();                      // before layout(): the aim stick's state
		                               // decides where Jump sits

		// Two thumb clusters, mirroring a gamepad, because the game's own
		// controller bindings are what the in-world prompts now advertise:
		// Move = left stick, Moon = right stick, Jump = A, Interact = d-pad
		// down, Moon Interact = RT, Inventory = LT, Previous/Next Item = LB/RB.
		// Hit circles are kept clear of each other so a thumb near one control
		// does not steal its neighbour. The default reaches 20% past the drawn
		// edge; a control can trade that for a tighter look or a smaller face
		// with hit(...).
		controls = new Control[] {
			// Corner toggle: cycles the overlay down a step at a time. Same face
			// as the aim-stick toggle, so it gets the same generous touch area.
			hit(1.5f, show(EVERYWHERE, new Control("✕", TOGGLE, 0, 0, 32, 13,
				NO_MARGIN, MARGIN, MARGIN, NO_MARGIN))),
			// Shoulders along the same top edge, innermost first, so the pair
			// reads LB RB left to right next to the toggle.
			new Control("RB", KEY, KeyEvent.KEYCODE_E, 0,
				54, 14, NO_MARGIN, MARGIN, 98, NO_MARGIN),
			new Control("LB", KEY, KeyEvent.KEYCODE_Q, 0,
				54, 14, NO_MARGIN, MARGIN, 170, NO_MARGIN),
			// Quit-to-title pause, on the game's own Escape binding.
			new Control("❚❚", KEY, KeyEvent.KEYCODE_ESCAPE, 0,
				52, 13, NO_MARGIN, 102, MARGIN, NO_MARGIN),
			// Bare-screen aim on/off, pinned with ✕ so it is reachable in both
			// control states. No label: it draws a pointer arrow (drawCursor),
			// because no device font carries a monochrome mouse and the colour
			// emoji is a dark blob beside the white ✕ and ❚❚.
			show(PINNED, new Control("", TOUCHTOGGLE, 0, 0, 52, 12,
				NO_MARGIN, 168, MARGIN, NO_MARGIN)),
			// Moon size: the wheel action the game refuses to let you rebind.
			// Shifted clear of the glow button, which owns the corner.
			new Control("☾−", WHEEL, 0, -1f, 56, 15, 102, MARGIN, NO_MARGIN, NO_MARGIN),
			new Control("☾+", WHEEL, 0, 1f, 56, 15, 170, MARGIN, NO_MARGIN, NO_MARGIN),
			// D-pad: cardinals only, on the engine's W A S D. Down is Interact
			// as much as it is movement, so it needs no button of its own.
			// Arms sit 61dp apart - a 5dp gap - because their touch area stops
			// at the drawn edge rather than carrying the usual slop, exactly
			// like the segments of a physical cross. The middle of the cross is
			// invisible but live: hubAt gives it the dominant axis.
			// All four arms are anchored to the BOTTOM and measured from the
			// same 121dp line (93 + 28) that the left and right arms sit on. The up
			// arm used to be anchored to the top at 201dp, which happened to
			// land one arm-spacing above that line on a 20:9 420dpi panel and
			// stranded it 380px high on a 16:9 320dpi handheld -
			// a cross with its top arm missing, and a hub centre pulled upward
			// by a quarter of the error, because layout() averages the arms to
			// find it.
			hit(1.0f, new Control("▲", DPAD, KeyEvent.KEYCODE_W, 0, 56, 22,
				104, NO_MARGIN, NO_MARGIN, 154)),
			hit(1.0f, new Control("◀", DPAD, KeyEvent.KEYCODE_A, 0, 56, 22,
				43, NO_MARGIN, NO_MARGIN, 93)),
			hit(1.0f, new Control("▶", DPAD, KeyEvent.KEYCODE_D, 0, 56, 22,
				165, NO_MARGIN, NO_MARGIN, 93)),
			hit(1.0f, new Control("▼", DPAD, KeyEvent.KEYCODE_S, 0, 56, 22,
				104, NO_MARGIN, NO_MARGIN, 32)),
			// Right stick: pushes the mouse delta the Moon action reads. Held
			// inboard of the corner so the toggle under it stays pressable.
			new Control("R", RSTICK, 0, 0, 152, 15,
				NO_MARGIN, NO_MARGIN, 100, MARGIN),
			// Aim stick out of the way when a bare-screen drag is enough, and
			// back again. Part of the cluster rather than pinned: with the
			// cluster down the stick is already gone, so a toggle there would
			// only be able to claim a stick nothing shows. Small on purpose -
			// it is a corner nuisance otherwise - so its touch area is half
			// again as wide as it looks.
			hit(1.5f, new Control("◎", STICKTOGGLE, 0, 0, 32, 13,
				NO_MARGIN, NO_MARGIN, MARGIN, 26)),
			// Face button: Jump, clear of the stick while it is up.
			new Control("A", KEY, KeyEvent.KEYCODE_SPACE, 0,
				76, 19, NO_MARGIN, NO_MARGIN, 275, 34),
			// Skip/Cancel, on the game's Escape binding: the keyboard's Skip sits in
			// the global context with a binding the player cannot remap, so the
			// in-world Controls screen never lists it - but it is what cancels. Hold
			// it through a cutscene and the cutscene ends; press it with the inventory
			// open and the inventory shuts. Same key as ❚❚ in the top corner, which
			// stays there because the pause menu wants a corner of its own; this is
			// the thumb's copy, in the gap between the aim stick's right edge and the
			// screen, above the stick's toggle, and it keeps its place when the stick
			// is put away. Its touch area stops at the drawn edge like the cross arms,
			// because the stick's own generous circle reaches to it.
			hit(1.0f, new Control("B", KEY, KeyEvent.KEYCODE_ESCAPE, 0,
				54, 14, NO_MARGIN, NO_MARGIN, MARGIN, 96)),
			// Inventory is the game's right mouse button (its keyboard binding
			// is a secondary one in an alt context the game does not enable),
			// stacked under the glow so both live on the left thumb.
			new Control("LT", CLICK, 0, MotionEvent.BUTTON_SECONDARY,
				0, 58, 14, 28, 106, NO_MARGIN, NO_MARGIN),
			// The glow: Moon Interact only shines while the button is held, so
			// it cannot be a drag on empty glass, and it keeps the top-left
			// corner whether or not the rest of the cluster is up.
			show(PINNED, new Control("RT", HOLD, 0, 0, 62, 14,
				MARGIN, MARGIN, NO_MARGIN, NO_MARGIN)),
		};
		toggle = controls[0];
		for (Control c : controls) {
			if (c.kind == TOUCHTOGGLE) touchToggle = c;
			else if (c.kind == RSTICK) aimStick = c;
			else if (c.kind == STICKTOGGLE) aimStickToggle = c;
			else if (c.kind == DPAD) dpad[dpadCount++] = c;
			// Jump slides into the aim stick's corner once the stick is away.
			else if (c.kind == KEY && c.keyCode == KeyEvent.KEYCODE_SPACE) c.altMR = 96;
		}

		face.setAntiAlias(true);
		face.setColor(ink(Color.parseColor("#22FFFFFF")));
		faceOn.setAntiAlias(true);
		faceOn.setColor(ink(Color.parseColor("#59FFFFFF")));
		edge.setAntiAlias(true);
		edge.setStyle(Paint.Style.STROKE);
		edge.setStrokeWidth(dp(1.5f));
		edge.setColor(ink(Color.parseColor("#88FFFFFF")));
		base.setAntiAlias(true);
		base.setColor(ink(Color.parseColor("#1AFFFFFF")));
		knob.setAntiAlias(true);
		knob.setColor(ink(Color.parseColor("#59FFFFFF")));
		stickLabel.setAntiAlias(true);
		stickLabel.setColor(ink(Color.parseColor("#88FFFFFF")));
		stickLabel.setTypeface(Typeface.DEFAULT_BOLD);
		stickLabel.setTextAlign(Paint.Align.CENTER);
		text.setAntiAlias(true);
		text.setColor(ink(Color.WHITE));
		text.setTypeface(Typeface.DEFAULT_BOLD);
		text.setTextAlign(Paint.Align.CENTER);
	}

	/** Which overlay states a control is up in; the full cluster by default. */
	private static Control show(int mask, Control c) {
		c.showIn = mask;
		return c;
	}

	/**
	 * Is this control on screen right now? Two things take one away: the overlay
	 * state ✕ cycles and the aim stick being put away. Everything that draws,
	 * hit-tests or releases a control asks this one question, so a control cannot
	 * come back to life in a state that stopped showing it.
	 */
	private boolean up(Control c) {
		if ((c.showIn & (1 << uiMode)) == 0) return false;
		if (c.kind == RSTICK) return !aimStickHidden;
		return true;
	}

	// ---- saved control options ----------------------------------------

	/** Overlay state file: layout mode and the aim stick's state. */
	public static final String PREFS = "controls";
	private static final String TAG = "MMonoLaunch";
	private static final String K_MODE = "ui_mode", K_TOUCH_AIM = "touch_aim",
		K_AIM_STICK = "aim_stick";

	private android.content.SharedPreferences prefs() {
		return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
	}

	/**
	 * How the player left the overlay is the overlay they want next launch:
	 * someone who hides the aim stick or the bare-screen gestures once should not
	 * have to find the toggle again every time the game starts.
	 */
	private void loadUi() {
		android.content.SharedPreferences p = prefs();
		int mode = p.getInt(K_MODE, UI_FULL);
		uiMode = mode >= UI_FULL && mode <= UI_X_ONLY ? mode : UI_FULL;
		touchAim = p.getBoolean(K_TOUCH_AIM, true);
		aimStickHidden = p.getBoolean(K_AIM_STICK, false);
	}

	private void saveUi() {
		// Deferred on purpose. These fields are the state for as long as the session
		// lives; the file is only what the *next* launch reads, and a
		// SharedPreferences `apply()` rewrites the whole file rather than the one key.
		// Someone who cycles the overlay mode three times to see which one they like
		// would otherwise pay three file writes for a choice they may undo, and the
		// value of writing each one is only "a crash loses less" - which is what the
		// game's own save points are for (MMonoSaveWatch), plus a flush on pause and on
		// quit for everything else.
		uiDirty = true;
	}

	/**
	 * The pending control options, if any, to disk. Called when the game saves, when the
	 * player leaves the game and when the activity pauses - never from the toggles
	 * themselves. Cheap to call, and silent when there is nothing to say.
	 */
	void flushUi() {
		if (!uiDirty) return;
		uiDirty = false;
		prefs().edit().putInt(K_MODE, uiMode).putBoolean(K_TOUCH_AIM, touchAim)
			.putBoolean(K_AIM_STICK, aimStickHidden).apply();
		Log.d(TAG, "control options written");
	}

	/**
	 * A control whose touch area is not 20% past its drawn edge. D-pad arms use
	 * the edge itself, which is what lets them sit tight together the way a
	 * physical cross does; a small glyph like the aim-stick toggle takes extra
	 * slop so a 32dp dot is still a comfortable thumb target.
	 */
	private static Control hit(float scale, Control c) {
		c.hitScale = scale;
		return c;
	}

	private float dp(float v) {
		return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
			getResources().getDisplayMetrics());
	}

	@Override
	protected void onSizeChanged(int w, int h, int oldw, int oldh) {
		super.onSizeChanged(w, h, oldw, oldh);
		vw = w; vh = h;
		if (aimX == 0f && aimY == 0f) { aimX = w / 2f; aimY = h / 2f; }
		sink.setViewport(new float[] { 0, 0, w, h });
		layout();
	}

	/**
	 * Place every control from its edge margins. Separate from onSizeChanged
	 * because the aim-stick toggle re-places Jump without a resize.
	 */
	private void layout() {
		for (Control c : controls) {
			float mR = aimStickHidden && c.altMR != NO_MARGIN ? c.altMR : c.mR;
			c.r = dp(c.sizeDp) / 2f;
			c.cx = mR == NO_MARGIN ? dp(c.mL) + c.r : vw - dp(mR) - c.r;
			c.cy = c.mB == NO_MARGIN ? dp(c.mT) + c.r : vh - dp(c.mB) - c.r;
		}
		if (dpadCount == 0) return;
		dpadCx = dpadCy = 0f;
		for (int i = 0; i < dpadCount; i++) { dpadCx += dpad[i].cx; dpadCy += dpad[i].cy; }
		dpadCx /= dpadCount; dpadCy /= dpadCount;
		dpadReach = 0f;
		for (int i = 0; i < dpadCount; i++) {
			float reach = (float) Math.hypot(dpad[i].cx - dpadCx, dpad[i].cy - dpadCy)
				+ dpad[i].r;
			if (reach > dpadReach) dpadReach = reach;
		}
	}

	@Override
	protected void onDraw(Canvas cv) {
		for (Control c : controls) {
			if (c.kind == TOGGLE || c.kind == TOUCHTOGGLE || c.kind == STICKTOGGLE)
				continue;
			if (!up(c)) continue;
			if (c.kind == RSTICK) {
				float r = c.r - dp(2);
				cv.drawCircle(c.cx, c.cy, r, base);
				cv.drawCircle(c.cx, c.cy, r, edge);
				cv.drawCircle(c.cx + c.knobX, c.cy + c.knobY, r * 0.34f, knob);
				cv.drawCircle(c.cx + c.knobX, c.cy + c.knobY, r * 0.34f, edge);
				text.setTextSize(dp(c.textDp));
				Paint.FontMetrics sfm = text.getFontMetrics();
				cv.drawText(c.label, c.cx, c.cy - (sfm.ascent + sfm.descent) / 2f, stickLabel);
			} else {
				cv.drawCircle(c.cx, c.cy, c.r, c.active ? faceOn : face);
				cv.drawCircle(c.cx, c.cy, c.r, edge);
				text.setTextSize(dp(c.textDp));
				Paint.FontMetrics fm = text.getFontMetrics();
				cv.drawText(c.label, c.cx, c.cy - (fm.ascent + fm.descent) / 2f, text);
			}
		}
		// The toggles that outlive the cluster draw on top: ✕ in every state, the
		// pointer arrow until the overlay is down to nothing but ✕.
		drawControl(cv, toggle, uiMode == UI_FULL ? "✕" : "☰");
		if (up(touchToggle)) {
			drawControl(cv, touchToggle, "");
			drawCursor(cv, touchToggle);
			if (!touchAim) {            // slashed: bare touches do nothing
				float r = touchToggle.r * 0.62f;
				cv.drawLine(touchToggle.cx - r, touchToggle.cy + r,
					touchToggle.cx + r, touchToggle.cy - r, edge);
			}
		}
		if (up(aimStickToggle)) {       // with the cluster down the stick is gone
			drawControl(cv, aimStickToggle, aimStickHidden ? "◌" : "◎");
		}
	}

	private void drawControl(Canvas cv, Control c, String label) {
		cv.drawCircle(c.cx, c.cy, c.r, c.active ? faceOn : face);
		cv.drawCircle(c.cx, c.cy, c.r, edge);
		if (label.isEmpty()) return;
		text.setTextSize(dp(c.textDp));
		Paint.FontMetrics fm = text.getFontMetrics();
		cv.drawText(label, c.cx, c.cy - (fm.ascent + fm.descent) / 2f, text);
	}

	/**
	 * The mouse pointer, drawn rather than typed: the only mouse glyph on the
	 * device is the colour bitmap in NotoColorEmoji, which comes out dark and
	 * small next to the white ✕ and ❚❚ it sits with. Normalised arrow outline,
	 * tip at the top left, scaled to the button.
	 */
	private void drawCursor(Canvas cv, Control c) {
		float s = c.r * 1.05f;
		float x = c.cx - s * 0.31f, y = c.cy - s * 0.47f;
		Path p = new Path();
		p.moveTo(x, y);                              // tip
		p.lineTo(x, y + s * 0.72f);                  // left edge
		p.lineTo(x + s * 0.17f, y + s * 0.58f);      // notch
		p.lineTo(x + s * 0.29f, y + s * 0.86f);      // tail, down
		p.lineTo(x + s * 0.42f, y + s * 0.81f);      // tail, back up
		p.lineTo(x + s * 0.29f, y + s * 0.53f);
		p.lineTo(x + s * 0.50f, y + s * 0.52f);      // right edge
		p.close();
		cv.drawPath(p, text);
	}

	// ---- touch routing ------------------------------------------------

	@Override
	public boolean onTouchEvent(MotionEvent e) {
		// A real mouse is the engine's, not ours. Its hover already reaches the
		// render view because nothing here overrides onHoverEvent, but the moment
		// a button goes down Android switches to the ACTION_DOWN / ACTION_MOVE /
		// ACTION_UP stream, and that stream lands on this view because the view
		// covers the screen. Godot never reads getActionButton, so it ignores
		// ACTION_BUTTON_PRESS outright, which leaves this stream as the only way
		// the engine can learn a button is *held* - and Moon Interact is a held
		// action. Claiming it is what turned a mouse click into the tap we
		// synthesise on release: one frame of glow, and holding did nothing at
		// all. The corner toggles stay ours, or someone playing with only a mouse
		// and keyboard could never put the overlay away.
		//
		// The test must be exact, not "any mouse bit". SOURCE_MOUSE (0x2002) and
		// SOURCE_TOUCHSCREEN (0x1002) both carry SOURCE_CLASS_POINTER (0x2), and
		// this phone's touchscreen reports KEYBOARD|TOUCHSCREEN (0x1103): masking
		// against SOURCE_MOUSE leaves that 0x2 set, so a loose test claims every
		// finger press as a mouse and the overlay eats all touch. Requiring the
		// whole source keeps the mouse (0x2002) on the engine side and a finger,
		// stylus (0x4002) or touchpad (0x100008) on ours.
		if ((e.getSource() & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
				&& toggleAt(e.getX(), e.getY()) == null) return false;
		switch (e.getActionMasked()) {
			case MotionEvent.ACTION_DOWN:
			case MotionEvent.ACTION_POINTER_DOWN: {
				int i = e.getActionIndex();
				grab(e.getPointerId(i), e.getX(i), e.getY(i));
				return true;
			}
			case MotionEvent.ACTION_MOVE:
				for (int i = 0; i < e.getPointerCount(); i++) {
					float x = e.getX(i), y = e.getY(i);
					int s = find(e.getPointerId(i));
					if (s < 0) continue;
					if (slots[s] == AIM) { aim(s, x, y); continue; }
					Control held = controls[slots[s]];
					if (held.pointer != e.getPointerId(i)) continue;
					if (held.kind == RSTICK) trackAimStick(held, x, y);
				}
				return true;
			case MotionEvent.ACTION_POINTER_UP: {
				int i = e.getActionIndex();
				drop(find(e.getPointerId(i)));
				return true;
			}
			case MotionEvent.ACTION_UP:
			case MotionEvent.ACTION_CANCEL:
				for (int s = 0; s < ids.length; s++) {
					if (ids[s] >= 0) drop(s);
				}
				return true;
		}
		return true;
	}

	private void grab(int id, float x, float y) {
		int s = reserve(id);
		if (s < 0) return;
		// An injected or stolen gesture can hand back a pointer id whose release
		// we never saw; the control it still holds would keep streaming forever
		// (the moon drifting off on its own). Release it before rebinding.
		int prev = slots[s];
		if (prev >= 0 && prev != NONE) release(controls[prev], id);
		Control hit = hitAt(x, y);
		if (hit == null) {
			slots[s] = AIM;
			lastX[s] = clampX(x);
			lastY[s] = clampY(y);
			travel[s] = 0f;
			aimX = lastX[s];
			aimY = lastY[s];
			return;                       // no hover: that would fling the moon
		}
		slots[s] = indexOf(hit);
		switch (hit.kind) {
			case TOGGLE:
				hit.active = true;
				uiMode = (uiMode + 1) % 3;
				saveUi();
				// Anything held under controls that just went away must let go:
				// a key left down walks the character into a wall forever.
				if (uiMode != UI_FULL) resetTransient();
				break;
			case TOUCHTOGGLE:
				hit.active = true;
				touchAim = !touchAim;
				saveUi();
				break;
			case KEY:
			case DPAD:
				hit.active = true;
				sink.sendKey(hit.keyCode, true);
				break;
			case WHEEL:
				hit.active = true;
				sink.sendWheel(hit.wheelDy);
				repeatWheel(hit);
				break;
			case STICKTOGGLE:
				hit.active = true;
				hideAimStick(!aimStickHidden);
				saveUi();
				break;
			case RSTICK:
				hit.pointer = id;
				trackAimStick(hit, x, y);
				startAimStream(hit);
				return;                 // knob redraws inside trackAimStick
			case CLICK:
				hit.active = true;
				sink.sendClick(aimX, aimY, mouseButton(hit));
				break;
			case HOLD:
				hit.active = true;
				sink.sendButton(aimX, aimY, mouseButton(hit), true);
				break;
			default:
				break;
		}
		invalidate();
	}

	private void drop(int s) {
		if (s < 0 || ids[s] < 0) return;
		int id = ids[s];
		int slot = slots[s];
		ids[s] = -1;
		slots[s] = NONE;
		if (slot == AIM) {
			if (touchAim && travel[s] <= SLOP) {   // a tap is Moon Interact
				sink.sendClick(lastX[s], lastY[s],
					MotionEvent.BUTTON_PRIMARY);
			}
			return;
		}
		if (slot == NONE) return;
		release(controls[slot], id);
		invalidate();
	}

	/** Let go of one control: keys up, streams stop, knob recentred. */
	private void release(Control c, int id) {
		switch (c.kind) {
			case TOGGLE:
			case STICKTOGGLE:
				c.active = false;
				break;
			case KEY:
			case DPAD:
				c.active = false;
				sink.sendKey(c.keyCode, false);
				break;
			case WHEEL:
				c.active = false;
				if (c.repeat != null) { removeCallbacks(c.repeat); c.repeat = null; }
				break;
			case RSTICK:
				if (c.pointer == id) {
					c.pointer = -1;
					stopAimStream(c);
					c.vecX = c.vecY = 0f;
					c.knobX = c.knobY = 0;
				}
				break;
			case CLICK:
				c.active = false;
				break;
			case HOLD:
				if (!c.active) break;
				c.active = false;
				// Released wherever the aim went to, as a real mouse would.
				sink.sendButton(aimX, aimY, mouseButton(c), false);
				break;
			default:
				break;
		}
	}

	/** Controls press the primary button unless they name another one. */
	private static int mouseButton(Control c) {
		return c.mouseButton == 0 ? MotionEvent.BUTTON_PRIMARY
			: c.mouseButton;
	}

	private int indexOf(Control c) {
		for (int i = 0; i < controls.length; i++) if (controls[i] == c) return i;
		return NONE;
	}

	/**
	 * Which control a press belongs to. ✕ is first and up in every state, so it
	 * always wins its corner; the other two toggles are only reachable in the
	 * states that draw them.
	 */
	private Control hitAt(float x, float y) {
		Control t = toggleAt(x, y);
		if (t != null) return t;
		for (Control c : controls) {
			if (c.kind == TOGGLE || c.kind == TOUCHTOGGLE || c.kind == STICKTOGGLE)
				continue;
			if (!up(c)) continue;
			if (inside(c, x, y)) return c;
		}
		return hubAt(x, y);
	}

	/**
	 * The three controls that operate the overlay rather than the game. Also what
	 * a mouse is still allowed to press, so the overlay can be hidden without
	 * touching the screen.
	 */
	private Control toggleAt(float x, float y) {
		if (inside(toggle, x, y)) return toggle;          // up in every state
		if (up(touchToggle) && inside(touchToggle, x, y)) return touchToggle;
		if (up(aimStickToggle) && inside(aimStickToggle, x, y)) return aimStickToggle;
		return null;
	}

	/**
	 * Last chance before a press becomes a bare-screen aim: a point inside the
	 * cross's silhouette goes to the arm it points most at, which for four
	 * cardinals is the dominant axis, and a diagonal to whichever arm it leans
	 * toward. Exactly at the middle every arm scores zero and nothing is
	 * pressed, which is the honest answer to a thumb that aimed at nothing.
	 */
	private Control hubAt(float x, float y) {
		if (dpadCount == 0 || !up(dpad[0])) return null;
		float dx = x - dpadCx, dy = y - dpadCy;
		if (dx * dx + dy * dy > dpadReach * dpadReach) return null;
		Control best = null;
		float bestDot = 0f;
		for (int i = 0; i < dpadCount; i++) {
			float dot = dx * (dpad[i].cx - dpadCx) + dy * (dpad[i].cy - dpadCy);
			if (dot > bestDot) { bestDot = dot; best = dpad[i]; }
		}
		return best;
	}

	/**
	 * Put the aim stick away, or bring it back: A takes the freed corner and
	 * the stick stops swallowing taps in the right half. A stick still being
	 * dragged is let go first so its keys and delta stream do not outlive it.
	 */
	private void hideAimStick(boolean hidden) {
		if (aimStickHidden == hidden) return;
		aimStickHidden = hidden;
		if (hidden && aimStick.pointer >= 0) release(aimStick, aimStick.pointer);
		layout();
		invalidate();
	}

	/** Past the drawn edge by the control's own slop, so thumbs are forgiven. */
	private boolean inside(Control c, float x, float y) {
		float dx = x - c.cx, dy = y - c.cy, r = c.r * c.hitScale;
		return dx * dx + dy * dy <= r * r;
	}

	private int find(int id) {
		for (int s = 0; s < ids.length; s++) if (ids[s] == id) return s;
		return -1;
	}

	private int reserve(int id) {
		int s = find(id);
		if (s >= 0) return s;
		for (s = 0; s < ids.length; s++) if (ids[s] < 0) { ids[s] = id; return s; }
		return -1;
	}

	private void aim(int s, float x, float y) {
		float cx = clampX(x), cy = clampY(y);
		float dx = cx - lastX[s], dy = cy - lastY[s];
		lastX[s] = cx;
		lastY[s] = cy;
		aimX = cx;
		aimY = cy;
		travel[s] += Math.abs(dx) + Math.abs(dy);
		if (!touchAim) return;
		if (dx != 0f || dy != 0f) sink.sendRelative(dx, dy);
	}

	/** Release keys and repeats for controls that just disappeared. */
	private void resetTransient() {
		for (int s = 0; s < ids.length; s++) {
			if (ids[s] >= 0 && slots[s] >= 0 && controls[slots[s]].kind != TOGGLE) {
				Control under = controls[slots[s]];
				slots[s] = AIM;         // the finger keeps aiming from here
				lastX[s] = clampX(under.cx);
				lastY[s] = clampY(under.cy);
				travel[s] = SLOP + 1f;  // no phantom click on lift
			}
		}
		for (Control c : controls) {
			if (c.kind == KEY || c.kind == DPAD || c.kind == WHEEL
					|| c.kind == CLICK || c.kind == HOLD) {
				if (c.active && (c.kind == KEY || c.kind == DPAD)) {
					sink.sendKey(c.keyCode, false);
				}
				if (c.active && c.kind == HOLD) {
					sink.sendButton(aimX, aimY, mouseButton(c), false);
				}
				c.active = false;
				if (c.repeat != null) { removeCallbacks(c.repeat); c.repeat = null; }
			} else if (c.kind == RSTICK) {
				c.pointer = -1;
				stopAimStream(c);
				c.vecX = c.vecY = 0f;
				c.knobX = c.knobY = 0;
			}
		}
	}

	private float clampX(float x) { return Math.max(0f, Math.min(vw - 1, x)); }
	private float clampY(float y) { return Math.max(0f, Math.min(vh - 1, y)); }

	/**
	 * Let go of everything the overlay is holding, the way a finger lets go when the
	 * screen goes away. A pause is how a phone session ends - home button, another app,
	 * the screen timing out - and a held mouse button or movement key that outlives it is
	 * a control the game keeps acting on with no finger near the screen: the release has
	 * no window left to arrive in, and GUIDE builds its input state out of events, so a
	 * press without its release is held for the rest of the session. Cheap enough to call
	 * when nothing is held, which is the usual case.
	 */
	void releaseHeld() {
		for (int s = 0; s < ids.length; s++) {
			if (ids[s] < 0 || slots[s] < 0) continue;
			release(controls[slots[s]], ids[s]);
		}
		// `release` only lets go of a live gesture, so anything still claimed after the
		// pointers are cleared is released by hand: the button goes up where the aim was,
		// and no control keeps a pointer it cannot see.
		for (Control c : controls) {
			if (c.kind == HOLD && c.active) {
				c.active = false;
				sink.sendButton(aimX, aimY, mouseButton(c), false);
			}
			c.pointer = -1;
		}
	}

	// ---- right stick ---------------------------------------------------

	/**
	 * Deflection becomes aim velocity: past the dead zone the response is
	 * squared, so a feather touch still nudges the moon and a full push is a
	 * sweep. The stick emits while it is held rather than following the finger
	 * to a fixed point, which is what makes it usable outside the screen.
	 */
	private void trackAimStick(Control c, float x, float y) {
		float dx = x - c.cx, dy = y - c.cy;
		float len = (float) Math.hypot(dx, dy);
		float reach = c.r * 0.66f;
		float scale = len > reach ? reach / len : 1f;
		c.knobX = dx * scale;
		c.knobY = dy * scale;
		float mag = Math.min(1f, len / reach);
		float dead = 0.16f;
		if (mag <= dead || len < 0.0001f) {
			c.vecX = c.vecY = 0f;
		} else {
			float shaped = (mag - dead) / (1f - dead);
			shaped *= shaped;
			c.vecX = dx / len * shaped;
			c.vecY = dy / len * shaped;
		}
		invalidate();
	}

	/** Per-frame delta stream; runs until the stick is released. */
	private void startAimStream(final Control c) {
		stopAimStream(c);
		streamClock = System.nanoTime();
		c.stream = new Runnable() {
			@Override public void run() {
				if (c.pointer < 0) { c.stream = null; return; }
				long now = System.nanoTime();
				float dt = (now - streamClock) / 1e9f;
				streamClock = now;
				if (dt > 0.05f) dt = 0.05f;   // a stalled frame must not fling
				if (c.vecX != 0f || c.vecY != 0f) {
					sink.sendRelative(c.vecX * AIM_SPEED * dt, c.vecY * AIM_SPEED * dt);
				}
				postOnAnimation(this);
			}
		};
		postOnAnimation(c.stream);
	}

	private long streamClock;

	private void stopAimStream(Control c) {
		if (c.stream != null) { removeCallbacks(c.stream); c.stream = null; }
	}

	// ---- wheel --------------------------------------------------------

	/** A held wheel button keeps notching, like a stuck mouse wheel. */
	private void repeatWheel(final Control c) {
		if (c.repeat != null) removeCallbacks(c.repeat);
		c.repeat = new Runnable() {
			@Override public void run() {
				if (!c.active) return;
				sink.sendWheel(c.wheelDy);
				postDelayed(this, 220);
			}
		};
		postDelayed(c.repeat, 350);
	}
}

