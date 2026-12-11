package com.monomoon.droid;

import android.app.ActivityManager;
import android.content.Context;
import android.hardware.input.InputManager;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.FrameLayout;

import java.util.List;

/**
 * Game activity: true edge-to-edge fullscreen (black everywhere, no grey
 * system-bar bands) plus the touch key overlay, which a television does not
 * get (see isTelevision).
 */
public class MMonoApp extends com.godot.game.GodotApp {

	private static final String TAG = "MMonoLaunch";

	private TouchOverlay overlay;
	private View godotView;
	private MMonoSaveWatch saveWatch;
	private MMonoSecondScreen secondScreen;

	@Override
	public void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		Log.d(TAG, "game start, packs="
			+ java.util.Arrays.toString(getIntent() == null ? null
				: getIntent().getStringArrayExtra("command_line_params")));
		blockBack();
		reportRetiredCalibration();
		getWindow().getDecorView().setBackgroundColor(Color.BLACK);
		getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
		if (isTelevision(this)) {
			// Nothing for the overlay to answer to; see isTelevision.
			Log.i(TAG, "television session: touch overlay not installed");
		} else {
			overlay = new TouchOverlay(this, new TouchOverlay.MouseSink() {
				@Override public void sendClick(float x, float y, int mouseButton) {
					MMonoApp.this.sendClick(x, y, mouseButton);
				}
				@Override public void sendButton(float x, float y, int mouseButton,
						boolean down) {
					MMonoApp.this.sendButton(x, y, mouseButton, down);
				}
				@Override public void sendWheel(float dy) { MMonoApp.this.sendWheel(dy); }
				@Override public void sendRelative(float dx, float dy) { MMonoApp.this.sendRelative(dx, dy); }
				@Override public void sendKey(int keyCode, boolean down) { MMonoApp.this.sendKey(keyCode, down); }
				@Override public void setViewport(float[] rect) {
					setViewportSize(rect[2] - rect[0], rect[3] - rect[1]);
				}
			});
			addContentView(overlay, new FrameLayout.LayoutParams(
				FrameLayout.LayoutParams.MATCH_PARENT,
				FrameLayout.LayoutParams.MATCH_PARENT));
			// The engine half is the only one that can see a scene tree, so it reports the
			// screen it is showing (steamworks.gd -> MMonoPadState.menu) and the overlay keeps
			// its layout editor behind a button that belongs on the title screen alone. The
			// lower panel's tap-to-click checkbox is a title-screen control on exactly the
			// same grounds, so it rides the same report. The call arrives on the engine's
			// thread; a view is only touched from its own.
			MMonoPadState.setTitleListener(new MMonoPadState.TitleListener() {
				@Override public void titleScreen(final boolean showing) {
					if (overlay == null) return;
					overlay.post(new Runnable() {
						@Override public void run() {
							overlay.setMenuShowing(showing);
							if (secondScreen != null) secondScreen.setTitleShowing(showing);
						}
					});
				}
			});
		}
		watchPadDevices();
		pulsePadRestAll();
		goFullscreen();
		// The overlay writes its control options when the game does, not on every
		// toggle (TouchOverlay.saveUi), so something has to notice a save. Nothing
		// announces one: Godot saves through its own VFS and the game's scripts are not
		// ours, so the notice is a walk of the save directory (MMonoSaveWatch).
		saveWatch = new MMonoSaveWatch(this, new Runnable() {
			@Override public void run() {
				if (overlay != null) overlay.flushUi();
			}
		});
		saveWatch.start();
		// A dual-screen handheld gets its lower panel as a trackpad for the Moon: a
		// second window on a second display, which is a different piece of work from
		// the overlay and does not touch it (see MMonoSecondScreen). On a phone the
		// display list has one entry and nothing here does anything at all.
		secondScreen = new MMonoSecondScreen(this, new MMonoSecondScreen.Aim() {
			@Override public void sendRelative(float dx, float dy) {
				MMonoApp.this.sendRelative(dx, dy);
			}
			@Override public void sendInteract(boolean down) {
				// Through the overlay rather than straight to `sendButton`: the press lands
				// where that aim last held, and `releaseHeld` on a pause lets go of it, which
				// a panel that pressed a button on its own could not do.
				if (overlay != null) overlay.holdInteract(down);
			}
		});
		secondScreen.start();
	}

	@Override
	protected void onResume() {
		super.onResume();
		if (saveWatch != null) saveWatch.start();
		// The window on the lower panel belongs to this window token, so it goes with a
		// pause and comes back with the resume; a show() attempted while paused is a
		// BadTokenException waiting in someone's crash log.
		if (secondScreen != null) secondScreen.showAgain();
	}

	/**
	 * A pause is how a phone session usually ends - home button, another app, the
	 * screen timed out - and on recent Android it may be the last code that runs before
	 * the process is gone, so anything still unwritten is written here.
	 */
	@Override
	protected void onPause() {
		if (saveWatch != null) saveWatch.stop();
		if (secondScreen != null) secondScreen.hide();
		if (overlay != null) {
			overlay.releaseHeld();
			overlay.flushUi();
		}
		super.onPause();
	}

	/**
	 * Tell the engine where a pad's axes actually sit before it hears from it.
	 * Godot starts every axis of a pad that was already connected when the app
	 * launched at 0.0, which is right for an axis that runs -1..1 and wrong for
	 * one that runs 0..1 - and the shoulder triggers are exactly that, so a
	 * trigger reads as half depressed with a hand nowhere near it. MONOMOON acts
	 * on TRIGGER_RIGHT above 0.2, so that phantom reads as a real press and its
	 * `triggered` edge can fire whatever the game latches on, which is how a
	 * session starts with the moon glow already lit and no way to put it out.
	 *
	 * The pulse is an ordinary motion event carrying each axis at its resting
	 * value, dispatched the way the pad's own events are, so the engine learns
	 * rest through the same path it learns everything else. The value is the
	 * neutral point of the axis's own range - 0 clamped into it - which for a
	 * -1..1 stick is its centre and for a 0..1 trigger is its released end. What
	 * the pad then really reports takes over from the first event; nothing here
	 * claims to know where a trigger's rest is, which is what the old version of
	 * this file got wrong.
	 */
	private void pulsePadRest(final int deviceId) {
		InputDevice device = InputDevice.getDevice(deviceId);
		if (device == null || !isPad(device.getSources())) return;
		java.util.List<InputDevice.MotionRange> ranges = device.getMotionRanges();
		if (ranges.isEmpty()) return;
		MotionEvent.PointerProperties p = new MotionEvent.PointerProperties();
		p.id = 0;
		p.toolType = MotionEvent.TOOL_TYPE_UNKNOWN;
		MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
		StringBuilder named = new StringBuilder();
		for (InputDevice.MotionRange r : ranges) {
			float rest = Math.max(r.getMin(), Math.min(0f, r.getMax()));
			c.setAxisValue(r.getAxis(), rest);
			named.append(axisName(r.getAxis())).append("=").append(fmt(rest)).append(" ");
		}
		long at = SystemClock.uptimeMillis();
		MotionEvent pulse = MotionEvent.obtain(at, at, MotionEvent.ACTION_MOVE, 1,
			new MotionEvent.PointerProperties[] { p }, new MotionEvent.PointerCoords[] { c },
			0, 0, 1f, 1f, deviceId, 0, device.getSources(), 0);
		try {
			super.dispatchGenericMotionEvent(pulse);
			Log.i(TAG, "pad rest pulsed: " + deviceName(deviceId) + " " + named.toString().trim());
		} finally {
			pulse.recycle();
		}
	}

	private void pulsePadRestAll() {
		final InputManager input = (InputManager) getSystemService(Context.INPUT_SERVICE);
		if (input == null) return;
		// Godot's own device listener is registered while its IO layer comes up,
		// and an event handed over before that is dropped with the pad unknown,
		// so this waits for the engine rather than for a fixed moment: it retries
		// until the app has been up long enough to have taken the pad seriously.
		ui.postDelayed(new Runnable() {
			@Override public void run() {
				// A listener registered now is not told about the pads that were already
				// connected, so the startup pass both describes them (the axis ranks are the
				// fact a field report needs and the engine's log is not in the app's log
				// namespace) and seeds their rest.
				for (int id : InputDevice.getDeviceIds()) {
					describe("connected", id);
					pulsePadRest(id);
				}
			}
		}, 700);
		try {
			input.registerInputDeviceListener(new InputManager.InputDeviceListener() {
				@Override public void onInputDeviceAdded(int deviceId) {
					ui.postDelayed(new Runnable() {
						@Override public void run() {
							describe("added", deviceId);
							pulsePadRest(deviceId);
						}
					}, 300);
				}
				@Override public void onInputDeviceRemoved(int deviceId) {}
				@Override public void onInputDeviceChanged(int deviceId) {}
			}, ui);
		} catch (Throwable failure) {
			// A pad that stays at its boot-time reading is the old behaviour, not
			// a reason to lose the game over a listener the platform refused.
			Log.w(TAG, "pad listener refused: " + failure);
		}
	}

	private static String axisName(int axis) {
		switch (axis) {
			case MotionEvent.AXIS_X: return "X";
			case MotionEvent.AXIS_Y: return "Y";
			case MotionEvent.AXIS_Z: return "Z";
			case MotionEvent.AXIS_RZ: return "RZ";
			case MotionEvent.AXIS_LTRIGGER: return "LT";
			case MotionEvent.AXIS_RTRIGGER: return "RT";
			case MotionEvent.AXIS_BRAKE: return "BRAKE";
			case MotionEvent.AXIS_GAS: return "GAS";
			case MotionEvent.AXIS_RX: return "RX";
			case MotionEvent.AXIS_RY: return "RY";
			case MotionEvent.AXIS_HAT_X: return "HAT_X";
			case MotionEvent.AXIS_HAT_Y: return "HAT_Y";
			case MotionEvent.AXIS_THROTTLE: return "THROTTLE";
			case MotionEvent.AXIS_RUDDER: return "RUDDER";
			case MotionEvent.AXIS_WHEEL: return "WHEEL";
			case MotionEvent.AXIS_VSCROLL: return "VSCROLL";
			case MotionEvent.AXIS_HSCROLL: return "HSCROLL";
			// A pad's D-pad and thumbstick-derived axes reach Android as GENERIC_n on
			// some drivers, and an unnamed axis in a field report is a round trip.
			case 32: return "GENERIC_1";
			case 33: return "GENERIC_2";
			case 34: return "GENERIC_3";
			default: return "axis" + axis;
		}
	}

	private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());

	/**
	 * Whether this session is a television's, in which case the touch overlay
	 * is not installed at all. A TV has no touchscreen for the cluster to
	 * answer to, and a big translucent pad over a 10-foot view is a worse
	 * obstacle than an absent one: players there use a gamepad, or a keyboard
	 * and mouse, both of which reach Godot without the overlay in between.
	 *
	 * Having a touchscreen settles the question on its own, so it is asked
	 * first and vetoes the rest: the overlay is a finger's control surface, and
	 * a device that has one is a device the overlay is for. Leanback or a
	 * television uiMode then decide the touchless cases. An earlier build asked only
	 * those two and got a yes on a LineageOS gaming handheld with
	 * an `fts_ts` touchscreen, whose `dumpsys uimode` reports NORMAL and whose
	 * feature list does not name leanback at all, so the answer came from
	 * somewhere other than the system-wide dump — and the device booted into a
	 * game with no controls whatsoever. A gamepad is not part of this decision
	 * either way: the phone plays with one attached and shows the overlay,
	 * because the thumb sticks fill gaps the pad cannot (see README).
	 *
	 * The three answers are logged because guessing them from a bug report is
	 * what made the above a week of work instead of one line of it.
	 */
	private static boolean isTelevision(Context c) {
		PackageManager pm = c.getPackageManager();
		boolean touch = pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN);
		boolean leanback = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK);
		int type = c.getResources().getConfiguration().uiMode
			& Configuration.UI_MODE_TYPE_MASK;
		boolean tvMode = type == Configuration.UI_MODE_TYPE_TELEVISION;
		Log.i(TAG, "platform: touchscreen=" + touch + " leanback=" + leanback
			+ " uiModeType=0x" + Integer.toHexString(type)
			+ " -> overlay=" + (touch || !(leanback || tvMode)));
		return !touch && (leanback || tvMode);
	}

	@Override
	public void onWindowFocusChanged(boolean hasFocus) {
		super.onWindowFocusChanged(hasFocus);
		if (hasFocus) goFullscreen();
	}

	/**
	 * BACK does not end the game. Godot's back handling runs the engine's quit,
	 * which lands in {@link #onGodotForceQuit} and tears the task down - right
	 * for a phone's system bar, and indistinguishable from a crash on a gaming
	 * handheld whose Start button arrives as BACK: the first field report's
	 * "crashes whenever I press start in game" was `OnGodotTerminating` then
	 * `quit stamped` with no exception, no fatal signal and no tombstone anywhere
	 * in the device's bug report.
	 *
	 * The game has a Quit entry on its own title menu and Android's recents can
	 * end the task, so back is dropped rather than rerouted - and it has to be
	 * dropped in two places, because it arrives by two routes. Swallowing
	 * `KEYCODE_BACK` in `dispatchKeyEvent` was tried first and the log says it
	 * worked (`dispatchKeyEvent code=4` for both the down and the up) while the
	 * quit still followed 150ms later on the render thread, as
	 * `GodotLib.step` → `Godot.forceQuit` → `GodotFragment.onGodotForceQuit`: the
	 * engine was never asked through the Activity at all. The reason shows up
	 * earlier in the same logcat -
	 * `Setting back callback OnBackInvokedCallbackInfo{..., mPriority=0}` for the
	 * `MMonoApp` window - a predictive-back callback Godot registers at the
	 * default priority, and that route consults no key handling whatsoever. So it
	 * is outranked rather than intercepted: `PRIORITY_OVERLAY` is dispatched
	 * before the default priority, and the engine is simply not asked.
	 */
	private OnBackInvokedCallback backBlock;

	/**
	 * The three keys an earlier build wrote for the trigger-calibration panel: the
	 * device the player measured, and the `rest,travel` pair for each trigger. The
	 * panel and every reader of those numbers went when the probe replaced it, so on
	 * any device that ran one of those builds the control options file still carries
	 * three strings nothing looks at. Counted and reported, not deleted: a build still in a
	 * player's hands may write or read a key this checkout stopped looking for, and inert
	 * bytes are not worth that risk. The line prints only where they are found.
	 */
	private void reportRetiredCalibration() {
		android.content.SharedPreferences p =
			getSharedPreferences(TouchOverlay.PREFS, MODE_PRIVATE);
		int n = 0;
		for (String key : new String[] { "cal_dev", "cal_lt", "cal_rt" }) {
			if (p.contains(key)) n++;
		}
		if (n == 0) return;
		Log.i(TAG, "carrying " + n + " trigger-calibration preference" + (n == 1 ? "" : "s")
			+ " from a build that no longer reads them");
	}

	/** Outrank Godot's default-priority back callback. API 33 and later. */
	private void blockBack() {
		if (Build.VERSION.SDK_INT < 33) return;
		backBlock = new OnBackInvokedCallback() {
			@Override public void onBackInvoked() { }
		};
		getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
			OnBackInvokedDispatcher.PRIORITY_OVERLAY, backBlock);
	}

	/** The other route: where predictive back is off or the OS predates it,
	 *  back really is a key event, and this is what stops it. */
	@Override
	public boolean dispatchKeyEvent(KeyEvent event) {
		int code = event.getKeyCode();
		if (code == KeyEvent.KEYCODE_BACK) return true;
		return super.dispatchKeyEvent(event);
	}

	@Override
	protected void onDestroy() {
		if (saveWatch != null) saveWatch.dispose();
		if (secondScreen != null) secondScreen.stop();
		ui.removeCallbacksAndMessages(null);
		if (deviceListener != null) {
			InputManager im = (InputManager) getSystemService(Context.INPUT_SERVICE);
			if (im != null) im.unregisterInputDeviceListener(deviceListener);
			deviceListener = null;
		}
		if (backBlock != null) {
			getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backBlock);
			backBlock = null;
		}
		super.onDestroy();
	}

	/**
	 * Analog triggers reach the engine with no dead zone at all. Android gives
	 * the Xbox-mode pad's LTRIGGER/RTRIGGER - and the GAS/BRAKE that mirror them -
	 * `flat=0.000` where the thumbsticks get `flat=0.015`, and this pad emits no
	 * KEYCODE_BUTTON_R2 either (the handheld's dump shows
	 * `Key to Axis Remappings: <empty>`), so a trigger that fails to return to
	 * rest is a held axis and nothing else. MONOMOON's moon interact is a hold,
	 * which is how the first report's glow lit from the first frame of the level
	 * with `KeyDowns: 0 keys currently down` and `no displays touched` in the same
	 * dump: an axis, not a key, not a finger.
	 *
	 * This class used to correct that here: it learned a rest per slot, decided
	 * which pad axis each trigger slot read and what units the engine would put it
	 * in, and rewrote the MotionEvent before the engine saw it. That route is
	 * abandoned - TRIGGER_EXPERIMENTS.md says why - and with it the whole Java-side
	 * pad model. Pad events now go to the engine exactly as Android delivered them,
	 * so anything the game sees is the pad and the engine's own mapping, which is
	 * the thing this branch is trying to find out.
	 */
	private InputManager.InputDeviceListener deviceListener;

	private int lastDevId = -1;
	private String lastDevName = "";

	/** Pad name, for the boot log: resolved once per device. */
	private String deviceName(int id) {
		if (id != lastDevId) {
			lastDevId = id;
			android.view.InputDevice d = android.view.InputDevice.getDevice(id);
			lastDevName = d == null ? "" : String.valueOf(d.getName());
		}
		return lastDevName;
	}

	private static String fmt(float v) {
		return String.format(java.util.Locale.US, "%.2f", v);
	}

	/** A pointer-less joystick/gamepad stream; a mouse shares the class bits. */
	private static boolean isPad(int source) {
		return (source & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
			|| (source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
	}

	/**
	 * A pad that changes - unplugged, or one that renegotiates its axis descriptors
	 * when it switches between wired and Bluetooth modes - is the one event that says
	 * anything about the pad from this side without the engine's help, and on this
	 * branch it is worth a log line: whether the axis set moves when a controller
	 * re-enumerates is part of the mapping question. Godot answers the same event by
	 * dropping and re-adding the device.
	 */
	private void watchPadDevices() {
		InputManager im = (InputManager) getSystemService(Context.INPUT_SERVICE);
		if (im == null) return;
		deviceListener = new InputManager.InputDeviceListener() {
			// Adds are described where they are also pulsed (`pulsePadRestAll`); doing it
			// twice would put two identical tables in every log.
			@Override public void onInputDeviceAdded(int deviceId) {}
			@Override public void onInputDeviceRemoved(int deviceId) {
				describe("removed", deviceId);
			}
			@Override public void onInputDeviceChanged(int deviceId) {
				describe("changed", deviceId);
			}
		};
		im.registerInputDeviceListener(deviceListener, ui);
	}

	/**
	 * One line per pad event, carrying the one derived fact the engine numbers its axes by.
	 *
	 * Godot's `GodotInputHandler.onInputDeviceAdded` takes the pad's MotionRange list, keeps
	 * the ranges that come from a joystick or gamepad source, drops a repeat of an axis it has
	 * already taken, sorts what is left by the axis constant, and hands out *positions*: Godot
	 * axis 4 is "the fifth axis on this pad", not "a trigger". Nothing about meaning enters, so
	 * a pad that reports GAS and BRAKE alongside LTRIGGER and RTRIGGER - which an Xbox-mode pad
	 * does - has its real triggers at ranks 8 and 9 and its GAS/BRAKE at 4 and 5, while the
	 * mapping the engine matched to the pad's *name* says `lefttrigger:+a4`. Print the list with
	 * the ranks and that stops being an inference; publish the two trigger ranks and the engine
	 * half can fix the mapping rather than the value.
	 */
	private void describe(String what, int deviceId) {
		android.view.InputDevice d = android.view.InputDevice.getDevice(deviceId);
		if (d == null || !isPad(d.getSources())) return;
		List<Integer> ranks = godotAxisOrder(d);
		StringBuilder axes = new StringBuilder();
		for (int i = 0; i < ranks.size(); i++) {
			int axis = ranks.get(i);
			InputDevice.MotionRange r = rangeFor(d, axis);
			axes.append(' ').append(i).append('=').append(axisName(axis));
			if (axis == MotionEvent.AXIS_LTRIGGER) axes.append("(L)");
			if (axis == MotionEvent.AXIS_RTRIGGER) axes.append("(R)");
			axes.append('[').append(fmt(r == null ? 0f : r.getMin())).append("..")
				.append(fmt(r == null ? 0f : r.getMax()))
				.append(" flat ").append(fmt(r == null ? 0f : r.getFlat())).append(']');
		}
		Log.i(TAG, "pad " + what + ": id=" + deviceId + " " + d.getName()
			+ " sources=" + Integer.toHexString(d.getSources()) + " godot-axes"
			+ axes.toString().trim());
		if (!"removed".equals(what)) {
			int left = ranks.indexOf(MotionEvent.AXIS_LTRIGGER);
			int right = ranks.indexOf(MotionEvent.AXIS_RTRIGGER);
			Log.i(TAG, "pad " + what + ": triggers at godot axis " + left + "/" + right
				+ (left == 4 && right == 5 ? " (where the engine's own row points)"
					: " - the engine's row for this name points at 4/5"));
		}
	}

	/** The pad's axes in the order Godot numbers them: the joystick/gamepad ranges, deduped,
	 * sorted by axis constant. */
	private static List<Integer> godotAxisOrder(android.view.InputDevice d) {
		List<Integer> out = new java.util.ArrayList<>();
		for (InputDevice.MotionRange r : d.getMotionRanges()) {
			if (!r.isFromSource(InputDevice.SOURCE_JOYSTICK)
					&& !r.isFromSource(InputDevice.SOURCE_GAMEPAD)) continue;
			if (!out.contains(r.getAxis())) out.add(r.getAxis());
		}
		java.util.Collections.sort(out);
		return out;
	}

	private static InputDevice.MotionRange rangeFor(android.view.InputDevice d, int axis) {
		for (InputDevice.MotionRange r : d.getMotionRanges()) {
			if (r.getAxis() == axis) return r;
		}
		return null;
	}

	/**
	 * Engine quit (in-game Quit menu only, since back no longer quits). The
	 * template's handler ends
	 * in ProcessPhoenix.forceQuit: finish() + killProcess, which leaves the
	 * task alive with a dead process, and Android then resurrects the task
	 * root (the launcher) whose cold start auto-launches the game again.
	 * Drop every task of this app first, so there is nothing to resurrect.
	 */
	@Override
	public void onGodotForceQuit(org.godotengine.godot.Godot godot) {
		MMonoPaths paths = new MMonoPaths(this);
		// The in-game Quit is the other end of a session, and the one the player
		// chose: whatever the control toggles did since the last save goes now.
		if (saveWatch != null) saveWatch.stop();
		if (overlay != null) overlay.flushUi();
		paths.markQuitRequested();
		try {
			ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
			List<ActivityManager.AppTask> tasks = am != null ? am.getAppTasks() : null;
			if (tasks != null) {
				for (ActivityManager.AppTask t : tasks) {
					t.finishAndRemoveTask();
				}
			}
		} catch (Throwable hardening) {
			Log.w(TAG, "task teardown failed", hardening);
		}
		try {
			super.onGodotForceQuit(godot);
		} catch (Throwable absent) {
			// Template without the hook: nothing else will stop the process.
			Process.killProcess(Process.myPid());
		}
	}

	@Override
	public void onGodotMainLoopStarted() {
		super.onGodotMainLoopStarted();
		// GodotApp re-applies the project's (non-)immersive flags after the
		// main loop starts; re-assert fullscreen once that has settled.
		getWindow().getDecorView().postDelayed(new Runnable() {
			@Override public void run() { goFullscreen(); }
		}, 300);
	}

	private void goFullscreen() {
		Window w = getWindow();
		if (Build.VERSION.SDK_INT >= 30) {
			w.setDecorFitsSystemWindows(false);
			WindowInsetsController c = w.getInsetsController();
			if (c != null) {
				c.hide(WindowInsets.Type.systemBars()
					| WindowInsets.Type.displayCutout());
				c.setSystemBarsBehavior(
					WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
			}
		} else {
			fullscreenTheOldWay(w);
		}
		if (overlay != null) overlay.setBackgroundColor(Color.TRANSPARENT);
		w.getDecorView().setBackgroundColor(Color.BLACK);
	}

	/**
	 * The same fullscreen, told the only way an API 24-29 device understands.
	 * `WindowInsetsController` is API 30 and this method used to call it
	 * unconditionally, which is a NoSuchMethodError 300 ms after the main loop
	 * starts on anything older - the same shape as the install crash the API 13
	 * report sent in, one method further down the launch. The flags below are the
	 * immersive-sticky combination those versions were built for, and they still
	 * work there; what they cannot do is name a cutout, so on 28 and 29 the
	 * cutout mode is set through the layout parameters instead, and on 24-27 there
	 * is no cutout to clear anyway.
	 */
	@SuppressWarnings("deprecation")
	private void fullscreenTheOldWay(Window w) {
		w.getDecorView().setSystemUiVisibility(
			View.SYSTEM_UI_FLAG_LAYOUT_STABLE
				| View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
				| View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
				| View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
				| View.SYSTEM_UI_FLAG_FULLSCREEN
				| View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
		if (Build.VERSION.SDK_INT >= 28) {
			WindowManager.LayoutParams a = w.getAttributes();
			a.layoutInDisplayCutoutMode =
				WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
			w.setAttributes(a);
		}
	}

	/** Godot's GL render view (found lazily; may lag surface creation). */
	private View godotView() {
		// Not the same object for the life of the activity: the window comes
		// back new (immersive-mode changes, the pause menu, waking the screen),
		// and dispatching to a detached view is silently legal - every key and
		// mouse event would then go nowhere, with nothing logged, which is how
		// the controls "die" mid-play. Only an attached view is worth trusting.
		if (godotView != null && godotView.isAttachedToWindow()) return godotView;
		godotView = findRenderView(getWindow().getDecorView());
		return godotView;
	}

	/**
	 * A click at the point: press and release the primary (or given) mouse button
	 * there, as a mouse tool event in the engine's own coordinate space. (A
	 * touchscreen-shaped click does not work: the engine derives a synthesised
	 * mouse-button event from the touch through its own stretch transform, which
	 * is not the space the drawn cursor lives in. Nothing here sends an absolute
	 * hover first - the Moon action is mouse *delta*, so repositioning the cursor
	 * would fling the moon by the distance jumped.)
	 */
	public void sendClick(float x, float y, int mouseButton) {
		if (press(x, y, MotionEvent.ACTION_DOWN, mouseButton)) {
			press(x, y, MotionEvent.ACTION_UP, mouseButton);
		}
	}

	/**
	 * Hold or release a mouse button without completing a click. MONOMOON's
	 * Moon Interact is a *held* action: `moon.is_interact_held()` reads the
	 * action's `value_bool`, and the bright light is dropped the moment that
	 * goes false. A click pair delivered inside one frame therefore lights the
	 * moon for a single sample and nothing more, which is why RT cannot be a
	 * tap - it presses here on touch-down and releases on lift, the way the
	 * trigger it stands in for would.
	 */
	public void sendButton(float x, float y, int mouseButton, boolean down) {
		press(x, y, down ? MotionEvent.ACTION_DOWN : MotionEvent.ACTION_UP,
			mouseButton);
	}

	/** One synthesised mouse press or release; false when the view is gone. */
	private boolean press(float x, float y, int action, int mouseButton) {
		try {
			View view = godotView();
			if (view == null) return false;
			long t = SystemClock.uptimeMillis();
			MotionEvent ev = pointer(t, t, action, x, y, mouseButton);
			view.dispatchTouchEvent(ev);
			ev.recycle();
			// The engine's half needs to know a hold is in flight: GUIDE latches its input
			// state from events, so between this press and its release a button reads down in
			// GUIDE's tables because the port pressed it. Recorded here, at the one place a
			// synthetic press leaves this class, so nothing that forgets to say so can be
			// mistaken for the port's own hold - and a failed dispatch above has already
			// returned, so a press that never happened is never booked.
			if (mouseButton != 0) {
				MMonoPadState.holdPointer(mouseButton, action == MotionEvent.ACTION_DOWN);
			}
			return true;
		} catch (Throwable e) {
			Log.w(TAG, "mouse inject failed", e);
			return false;
		}
	}

	/**
	 * Move the engine's mouse cursor to an absolute point without pressing.
	 * Only the pre-API-26 delta fallback below uses it: the Moon action reads
	 * mouse *delta*, so an absolute hop is a fling, not an aim.
	 * Godot classifies an event as mouse input by its *tool type*
	 * (TOOL_TYPE_MOUSE + SOURCE_MOUSE); a press cannot be sent this way —
	 * `ACTION_BUTTON_PRESS` carries its button in the `actionButton` field,
	 * which Java gives no setter for, so `GodotInputHandler` silently drops
	 * it. Presses go through {@link #sendClick} instead.
	 */
	private void sendHover(float x, float y) {
		try {
			View view = godotView();
			if (view == null) return;
			long t = SystemClock.uptimeMillis();
			MotionEvent ev = pointer(t, t, MotionEvent.ACTION_HOVER_MOVE, x, y, 0);
			view.dispatchGenericMotionEvent(ev);
			ev.recycle();
		} catch (Throwable e) {
			Log.w(TAG, "hover failed", e);
		}
	}

	/**
	 * Push the engine's mouse *delta* without moving its cursor: MONOMOON maps
	 * the Moon action onto relative mouse motion, so this is what a real right
	 * analog stick does and the aim speed follows how far the stick is pushed.
	 * `SOURCE_MOUSE_RELATIVE` is the one source Android lets an app describe a
	 * delta with; Godot's native handler only treats coordinates as a delta for
	 * that source (and only for ACTION_MOVE), in `process_mouse_event`. A
	 * cursor-positioned hover would instead anchor the aim to a point that runs
	 * off the screen.
	 */
	public void sendRelative(float dx, float dy) {
		if (Build.VERSION.SDK_INT < 26) { sendRelativeFallback(dx, dy); return; }
		try {
			View view = godotView();
			if (view == null) return;
			long t = SystemClock.uptimeMillis();
			MotionEvent ev = pointer(t, t, MotionEvent.ACTION_MOVE, dx, dy, 0);
			ev.setSource(InputDevice.SOURCE_MOUSE_RELATIVE);
			view.dispatchGenericMotionEvent(ev);
			ev.recycle();
		} catch (Throwable e) {
			Log.w(TAG, "relative motion failed", e);
		}
	}

	/**
	 * Pre-API-26 stand-in: walk a virtual cursor and let Godot difference it.
	 * The cursor has to be re-based at the centre when it drifts out of the
	 * surface, and that re-base teleports the aim, so this is a last resort.
	 */
	private float rbX = -1f, rbY = -1f;
	private void sendRelativeFallback(float dx, float dy) {
		float nx = (rbX < 0 ? viewportW / 2f : rbX) + dx;
		float ny = (rbY < 0 ? viewportH / 2f : rbY) + dy;
		if (nx < 8 || ny < 8 || nx > viewportW - 8 || ny > viewportH - 8) {
			nx = viewportW / 2f;
			ny = viewportH / 2f;
		}
		rbX = nx;
		rbY = ny;
		sendHover(nx, ny);
	}
	private float viewportW = 1080f, viewportH = 1080f;

	/** Surface size, so the fallback rebasing stays inside the render view. */
	public void setViewportSize(float w, float h) {
		viewportW = w > 1 ? w : 1;
		viewportH = h > 1 ? h : 1;
	}

	/**
	 * Mouse-wheel notch: the game's unremappable Moon action (moon size).
	 * The scroll amount lives in AXIS_VSCROLL of the event's PointerCoords, and
	 * has to be in the array handed to `obtain`: MotionEvent has no
	 * setAxisValue at any API level, so an event built by the shared helper and
	 * patched afterwards carries no wheel (and silently no moon resize).
	 */
	public void sendWheel(float dy) {
		try {
			View view = godotView();
			if (view == null) return;
			long t = SystemClock.uptimeMillis();
			MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
			pp.id = 0;
			pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
			MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
			pc.setAxisValue(MotionEvent.AXIS_VSCROLL, dy);
			MotionEvent ev = MotionEvent.obtain(t, t, MotionEvent.ACTION_SCROLL, 1,
				new MotionEvent.PointerProperties[] { pp },
				new MotionEvent.PointerCoords[] { pc },
				0, 0, 1f, 1f, deviceId(), 0, InputDevice.SOURCE_MOUSE, 0);
			view.dispatchGenericMotionEvent(ev);
			ev.recycle();
		} catch (Throwable e) {
			Log.w(TAG, "wheel failed", e);
		}
	}

	private MotionEvent pointer(long down, long now, int action,
			float x, float y, int button) {
		MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
		pp.id = 0;
		pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
		MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
		pc.x = x;
		pc.y = y;
		pc.pressure = button != 0 ? 1f : 0f;
		pc.size = 1f;
		MotionEvent ev = MotionEvent.obtain(down, now, action, 1,
			new MotionEvent.PointerProperties[] { pp },
			new MotionEvent.PointerCoords[] { pc },
			0, button, 1f, 1f, 0, 0, deviceId(), 0);
		ev.setSource(InputDevice.SOURCE_MOUSE);
		return ev;
	}

	private int cachedDeviceId = -1;

	/** A real touchscreen id, so the engine reads the events as its own window's. */
	private int deviceId() {
		if (cachedDeviceId >= 0) return cachedDeviceId;
		cachedDeviceId = 0;
		for (int id : InputDevice.getDeviceIds()) {
			InputDevice d = InputDevice.getDevice(id);
			if (d != null && (d.getSources() & InputDevice.SOURCE_TOUCHSCREEN) != 0) {
				cachedDeviceId = id;
				break;
			}
		}
		return cachedDeviceId;
	}

	/** Keys should look like they came from a keyboard, not the touchscreen. */
	private int keyDeviceId() {
		if (cachedKeyDeviceId == -2) {
			cachedKeyDeviceId = -1;
			for (int id : InputDevice.getDeviceIds()) {
				InputDevice d = InputDevice.getDevice(id);
				if (d != null && (d.getSources() & InputDevice.SOURCE_KEYBOARD) != 0
						&& !d.isVirtual()) {
					cachedKeyDeviceId = id;
					break;
				}
			}
		}
		return cachedKeyDeviceId;
	}

	private int cachedKeyDeviceId = -2;

	/**
	 * Linux evdev code for an Android key code. Android derives a KeyEvent's
	 * *physical* keycode from the scan code, and the game's input mapper
	 * (GUIDE) only looks at {@code InputEventKey.physical_keycode}, so events
	 * injected with scan code 0 register as "no key" and every binding the
	 * game authors on the keyboard stays dead.
	 */
	private static int scanCode(int keyCode) {
		switch (keyCode) {
			case KeyEvent.KEYCODE_A: return 30;   // KEY_A
			case KeyEvent.KEYCODE_B: return 48;
			case KeyEvent.KEYCODE_D: return 32;
			case KeyEvent.KEYCODE_E: return 18;
			case KeyEvent.KEYCODE_I: return 23;
			case KeyEvent.KEYCODE_L: return 38;
			case KeyEvent.KEYCODE_Q: return 16;
			case KeyEvent.KEYCODE_R: return 37;
			case KeyEvent.KEYCODE_S: return 31;
			case KeyEvent.KEYCODE_W: return 17;
			case KeyEvent.KEYCODE_SPACE: return 57;
			case KeyEvent.KEYCODE_TAB: return 15;
			case KeyEvent.KEYCODE_ESCAPE: return 1;
			case KeyEvent.KEYCODE_ENTER: return 28;
			case KeyEvent.KEYCODE_DPAD_LEFT: return 105;
			case KeyEvent.KEYCODE_DPAD_RIGHT: return 106;
			case KeyEvent.KEYCODE_DPAD_UP: return 103;
			case KeyEvent.KEYCODE_DPAD_DOWN: return 108;
			default: return 0;
		}
	}

	/** Inject a hardware-style key event so the game's own bindings apply. */
	public void sendKey(int keyCode, boolean down) {
		try {
			View view = godotView();
			if (view == null) throw new IllegalStateException("no render view");
			long t = SystemClock.uptimeMillis();
			KeyEvent ev = new KeyEvent(t, t,
				down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, keyCode, 0, 0,
				keyDeviceId(), scanCode(keyCode), 0, InputDevice.SOURCE_KEYBOARD);
			view.dispatchKeyEvent(ev);
		} catch (Exception e) {
			Log.w(TAG, "key inject failed", e);
		}
	}

	private static View findRenderView(View v) {
		String n = v.getClass().getName();
		if (n.contains("Godot") && (n.endsWith("RenderView") || n.endsWith("SurfaceView"))) return v;
		if (v instanceof ViewGroup) {
			ViewGroup g = (ViewGroup) v;
			for (int i = 0; i < g.getChildCount(); i++) {
				View c = findRenderView(g.getChildAt(i));
				if (c != null) return c;
			}
		}
		return null;
	}
}
