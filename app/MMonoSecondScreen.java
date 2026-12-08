package com.monomoon.droid;

import android.app.Activity;
import android.app.Presentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;

/**
 * The bottom panel of a dual-screen handheld, used as a trackpad for the Moon.
 *
 * <p>These machines (Ayn Thor, Anbernic RG DS, Retroid DS) expose the second panel
 * to Android as a second {@link Display}, and the small one is the one carrying
 * {@code FLAG_PRESENTATION}: {@link Presentation} accepts it and refuses the default
 * display, while the Activity can only live on the default one. So the shape is fixed
 * by the system - Activity up top, Presentation below - and what is ours is what the
 * lower window shows. It shows the Moon over true black - desaturated, very dimmed, a
 * fifth of the panel, ringed by four marks pointing out at the cardinal directions - and
 * it reads drags on that panel as relative mouse motion, which is what MONOMOON maps the
 * Moon action onto (the same thing the on-screen right stick of {@link TouchOverlay}
 * does, through the same {@code sendRelative}).</p>
 *
 * <p>Nothing here is in the engine's way. The Presentation window is
 * {@code FLAG_NOT_FOCUSABLE}, so keys and pads keep going to the game on the upper
 * panel while the lower one takes touches for itself; the engine never learns the
 * second screen exists.</p>
 *
 * <p>The panel can also appear or disappear while the game runs (a dock, a cover), so
 * the whole thing is driven by a {@link DisplayManager.DisplayListener} and every
 * {@link #showAgain()} re-picks the panel; a {@link Presentation} whose display went
 * away mid-{@code show()} is caught and logged rather than allowed to reach the crash
 * dialog, because losing a panel is not a reason to lose a save.</p>
 */
public final class MMonoSecondScreen {

	private static final String TAG = "MMonoPad2";

	/**
	 * The Moon takes a fifth of the panel: {@code min(width, height)} is the side that
	 * bounds a clamshell's lower half, so the graphic is never bigger than a fifth of
	 * the panel in either direction whatever shape the panel turns out to be - 216px
	 * of a 1080x1240 Thor panel. It is a thing you look at, not at: the thumb lives
	 * here and the game is upstairs.
	 */
	private static final float MOON_FILL = 0.20f;

	/**
	 * The four marks that say "drag here", in fractions of the Moon's own side so the
	 * ring of them grows and shrinks with it: the length of a mark, and the black
	 * between the Moon's edge and its *tail*. The tail is the measured end because an
	 * early cut measured to the tip and let a long arrow run straight through the Moon
	 * into the mark opposite it - four arrows and a crescent is a starburst, not a
	 * graphic - and the gap then had to be widened twice, because a mark that nearly
	 * touches the Moon reads as part of it. At the default fill on a 1080-wide panel: a
	 * 216px Moon, a 104px mark standing 173px off it, apexes 385px from the centre,
	 * which is two thirds of the panel and still leaves 155px before the edge.
	 */
	private static final float ARROW_LEN = 0.48f;
	private static final float ARROW_GAP = 0.80f;

	/**
	 * How dim "very dimmed" is: the graphics are drawn over black at this alpha, which
	 * for opaque bitmaps is the same as multiplying their colours - the Moon's white
	 * lands at 64/255 and the marks at 48/255, the numbers a capture of the panel
	 * reports, not a brightened preview of it. A panel you glance at while looking at
	 * the game, not one you read; the Moon is the brightest thing down here.
	 */
	private static final int MOON_ALPHA = 0x40;
	private static final int MARK_ALPHA = 0x30;

	/**
	 * Panel pixels per unit of relative motion. The on-screen stick on the main panel
	 * already reports its own view pixels straight through, and the lower panel of
	 * these machines is the same order of pixel density as the upper one, so the two
	 * surfaces aim at the same rate by construction. This is the knob to turn if a
	 * field report says the Moon drifts too fast under a thumb (see the gesture line
	 * {@code debug.monomoon.metrics} prints, which carries both numbers).
	 */
	private static final float GAIN = 1f;

	/** Relative motion, in panel pixels, from a drag on the lower panel. */
	public interface Aim {
		void sendRelative(float dx, float dy);
	}

	private final Activity host;
	private final Aim aim;
	private final Handler ui = new Handler(Looper.getMainLooper());

	private DisplayManager displays;
	private DisplayManager.DisplayListener listener;
	private MoonPadPresentation pad;
	private Sim sim;
	private Bitmap moon;
	private boolean moonTried;
	private Bitmap arrow;
	private boolean arrowTried;
	private long lastLoggedAt;
	private float accX, accY;

	public MMonoSecondScreen(Activity host, Aim aim) {
		this.host = host;
		this.aim = aim;
	}

	/** Start watching for a second panel and show the trackpad on it if there is one. */
	public void start() {
		if (!MMonoPadState.secondScreen()) {
			Log.i(TAG, "second panel off (debug.monomoon.dualscreen)");
			return;
		}
		displays = (DisplayManager) host.getSystemService(DisplayManager.class);
		listener = new DisplayManager.DisplayListener() {
			@Override public void onDisplayAdded(int displayId) { showAgain(); }
			@Override public void onDisplayRemoved(int displayId) { hide(); }
			@Override public void onDisplayChanged(int displayId) { showAgain(); }
		};
		if (displays != null) {
			displays.registerDisplayListener(listener, ui);
		}
		sim = MMonoPadState.secondScreenSimulated() ? Sim.attach(host, displays) : null;
		logDisplays();
		showAgain();
	}

	/** Re-evaluate: called on resume and whenever the display list moves. */
	public void showAgain() {
		Display pick = pick();
		if (pick == null) {
			hide();
			return;
		}
		if (pad != null && pad.getDisplay().getDisplayId() == pick.getDisplayId()
				&& pad.getDisplay().isValid()) {
			return;
		}
		hide();
		Bitmap moon = moon();
		if (moon == null) return;
		try {
			pad = new MoonPadPresentation(host, pick, moon, arrow(), new MoonPadView.Drag() {
				@Override public void drag(float dx, float dy) {
					aim.sendRelative(dx * GAIN, dy * GAIN);
					logGesture(dx, dy);
				}
			});
			pad.show();
			Log.i(TAG, "trackpad on " + describe(pick));
		} catch (Throwable refused) {
			// InvalidDisplayException (the panel went away between the pick and the
			// show) or UnsupportedOperationException (it stopped being presentable).
			pad = null;
			Log.w(TAG, "cannot present on " + describe(pick) + ": " + refused);
		}
	}

	/** Put the panel back the way it was. Safe to call at any point in the lifecycle. */
	public void hide() {
		if (pad == null) return;
		try {
			pad.dismiss();
		} catch (Throwable ignored) {
			// A dismissed dialog throws nothing worth acting on; the display is gone.
		}
		pad = null;
	}

	/** Drop the listener too. After this only {@link #start()} can bring the panel back. */
	public void stop() {
		hide();
		if (displays != null && listener != null) {
			displays.unregisterDisplayListener(listener);
		}
		listener = null;
		if (sim != null) {
			sim.release();
			sim = null;
		}
	}

	/**
	 * The lower panel: a display that is on, presentable, not the one the Activity is
	 * on, and no bigger than that one. The size test is what keeps a docked television
	 * from being handed a trackpad it has no touchscreen for - a second *panel* is a
	 * smaller screen bolted to the same body, which is the only reading of these
	 * devices that has held up, and {@code debug.monomoon.dualscreen 1} ignores it for
	 * a report that says otherwise. Of the candidates the smallest wins, since that is
	 * the thumb panel.
	 */
	private Display pick() {
		if (displays == null) return null;
		Display def = displays.getDisplay(Display.DEFAULT_DISPLAY);
		long defArea = area(def);
		Display best = null;
		for (Display d : displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)) {
			if (d == null || !d.isValid() || d.getState() == Display.STATE_OFF) continue;
			if (def != null && d.getDisplayId() == def.getDisplayId()) continue;
			long a = area(d);
			if (a <= 0) continue;
			if (!MMonoPadState.secondScreenForced() && defArea > 0 && a > defArea) {
				Log.i(TAG, "skipping " + describe(d) + ": bigger than the game panel");
				continue;
			}
			if (best == null || a < area(best)) best = d;
		}
		return best;
	}

	private static long area(Display d) {
		if (d == null) return 0;
		DisplayMetrics m = new DisplayMetrics();
		try {
			d.getRealMetrics(m);
		} catch (Throwable gone) {
			return 0;
		}
		return (long) m.widthPixels * m.heightPixels;
	}

	@SuppressWarnings("deprecation")
	private static String describe(Display d) {
		if (d == null) return "no display";
		DisplayMetrics m = new DisplayMetrics();
		try {
			d.getRealMetrics(m);
		} catch (Throwable gone) {
			return "#" + d.getDisplayId() + " (gone)";
		}
		return "#" + d.getDisplayId() + " " + d.getName() + " " + m.widthPixels + "x" + m.heightPixels
			+ " state=" + d.getState();
	}

	/** One line per display, so a field report says what the panel actually looks like. */
	private void logDisplays() {
		if (displays == null) return;
		for (Display d : displays.getDisplays()) {
			Log.i(TAG, "display " + describe(d));
		}
	}

	/**
	 * What the thumb has done, printed at most four times a second with
	 * {@code debug.monomoon.metrics} set: the panel pixels since the last line and the
	 * relative motion they became. The gain is the one number a report can be asked
	 * about, and "how far did your thumb move" is not answered by one motion event out
	 * of the hundred a swipe delivers, so the line carries the sum.
	 */
	private void logGesture(float dx, float dy) {
		if (!MMonoPadState.metrics()) return;
		accX += dx;
		accY += dy;
		long t = SystemClock.uptimeMillis();
		if (t - lastLoggedAt < 250) return;
		int x = (int) accX, y = (int) accY;
		accX = accY = 0f;
		lastLoggedAt = t;
		Log.i(TAG, "drag " + x + "," + y + " -> relative "
			+ (int) (x * GAIN) + "," + (int) (y * GAIN));
	}

	/**
	 * The Moon, from the APK. {@code assets/moon/trackpad-moon.png} is the game's own
	 * Moon art with its dark teal field keyed to true black (every pixel whose red
	 * channel is under 40: the field sits at r=7 and the Moon's two colours at r=68
	 * and 255, so the cut cannot take a chip out of the graphic) and cropped to the
	 * crescent's own box, because the art ships it inside a margin. Decoded once per
	 * game, not per frame.
	 */
	private Bitmap moon() {
		if (moonTried) return moon;
		moonTried = true;
		moon = asset("moon/trackpad-moon.png");
		return moon;
	}

	/**
	 * The direction mark, {@code assets/moon/arrow.png}. As supplied it points **west**,
	 * its apex in the first column at mid-height and its barbs opening to the right, and
	 * the pad wants the apex pointing away from the Moon - so it is mirrored once here
	 * rather than shipped turned, and the file in the repository stays the art as it came.
	 * With the apex on the vertical middle line of a bitmap trimmed to its own pixels, one
	 * rotation per side is all the placement needs. Missing art costs the marks, not the
	 * panel.
	 */
	private Bitmap arrow() {
		if (arrowTried) return arrow;
		arrowTried = true;
		Bitmap west = asset("moon/arrow.png");
		if (west != null) {
			Matrix mirror = new Matrix();
			mirror.preScale(-1f, 1f);
			arrow = Bitmap.createBitmap(west, 0, 0, west.getWidth(), west.getHeight(),
				mirror, false);
		}
		return arrow;
	}

	private Bitmap asset(String name) {
		try {
			return BitmapFactory.decodeStream(host.getAssets().open(name));
		} catch (Throwable missing) {
			Log.w(TAG, "no " + name + " in the APK", missing);
			return null;
		}
	}

	/** The window on the lower panel. Everything it does is in {@link MoonPadView}. */
	private static final class MoonPadPresentation extends Presentation {
		MoonPadPresentation(Activity outer, Display display, Bitmap moon, Bitmap arrow,
				MoonPadView.Drag drag) {
			super(outer, display);
			setContentView(new MoonPadView(outer, moon, arrow, drag));
			setCanceledOnTouchOutside(false);
			// Not focusable: the game on the other panel keeps the keys, the pads and
			// the back button, and this window only ever hears about its own touches.
			getWindow().setFlags(
				WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
					| WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
					| WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
				WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
					| WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
					| WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
		}
	}

	/**
	 * Black panel with the dim grey Moon in the middle and a mark pointing out at each
	 * cardinal; drags go out to {@link Drag}.
	 *
	 * <p>Everything is drawn with bitmap filtering off: the Moon is seven flat colours
	 * and the marks are 44x38 of the same hard-edged pixel art, and a smooth upscale -
	 * or a smooth rotation - of either is a blur where the game's own art is a shape.
	 * The Moon is desaturated as it is drawn rather than in the shipped art, so the
	 * panel can be put back in colour by deleting one line and the APK keeps the
	 * graphic the game uses.</p>
	 */
	private static final class MoonPadView extends View {

		interface Drag {
			void drag(float dx, float dy);
		}

		private final Bitmap moon;
		private final Bitmap arrow;
		private final Drag drag;
		private final Paint paint = new Paint();
		private final Paint mark = new Paint();
		private final Rect dst = new Rect();
		private int pointerId = -1;
		private float lastX, lastY;

		MoonPadView(Context context, Bitmap moon, Bitmap arrow, Drag drag) {
			super(context);
			this.moon = moon;
			this.arrow = arrow;
			this.drag = drag;
			ColorMatrix grey = new ColorMatrix();
			grey.setSaturation(0f);
			paint.setColorFilter(new ColorMatrixColorFilter(grey));
			paint.setFilterBitmap(false);
			paint.setDither(false);
			paint.setAlpha(MOON_ALPHA);
			mark.setFilterBitmap(false);
			mark.setDither(false);
			mark.setAlpha(MARK_ALPHA);
			setBackgroundColor(Color.BLACK);
		}

		@Override protected void onDraw(Canvas canvas) {
			canvas.drawColor(Color.BLACK);
			int w = getWidth(), h = getHeight();

			int side = (int) (Math.min(w, h) * MOON_FILL);
			if (side < 8) return;
			float cx = w / 2f, cy = h / 2f;
			// The field is already black, so a reduced alpha dims the art and leaves the
			// background exactly black.
			int mw = side * moon.getWidth() / moon.getHeight();
			dst.set((int) (cx - mw / 2f), (int) (cy - side / 2f),
				(int) (cx + mw / 2f), (int) (cy + side / 2f));
			canvas.drawBitmap(moon, null, dst, paint);
			drawMarks(canvas, cx, cy, side);
		}

		/**
		 * Four copies of one east-pointing arrow, each rotated about the centre of the
		 * panel so its tail stands just outside the Moon and its tip points at the edge:
		 * rotating about the centre rather than about the bitmap is what keeps all four
		 * at the same radius and all four pointing away from the Moon, with no per-side
		 * arithmetic.
		 */
		private void drawMarks(Canvas canvas, float cx, float cy, int side) {
			if (arrow == null) return;
			int len = Math.max(8, (int) (side * ARROW_LEN));
			int tall = len * arrow.getHeight() / arrow.getWidth();
			float tail = side / 2f + side * ARROW_GAP;
			for (int i = 0; i < 4; i++) {
				canvas.save();
				canvas.rotate(i * 90f, cx, cy);
				dst.set((int) (cx + tail), (int) (cy - tall / 2f),
					(int) (cx + tail + len), (int) (cy + tall / 2f));
				canvas.drawBitmap(arrow, null, dst, mark);
				canvas.restore();
			}
		}

		@Override public boolean onTouchEvent(MotionEvent ev) {
			int action = ev.getActionMasked();
			int index = ev.getActionIndex();
			switch (action) {
				case MotionEvent.ACTION_DOWN:
					pointerId = ev.getPointerId(0);
					lastX = ev.getX(0);
					lastY = ev.getY(0);
					return true;
				case MotionEvent.ACTION_POINTER_UP:
					if (ev.getPointerId(index) == pointerId) pointerId = -1;
					return true;
				case MotionEvent.ACTION_MOVE: {
					if (pointerId < 0) return true;
					int i = ev.findPointerIndex(pointerId);
					if (i < 0) return true;
					float x = ev.getX(i), y = ev.getY(i);
					float dx = x - lastX, dy = y - lastY;
					lastX = x;
					lastY = y;
					if (dx != 0f || dy != 0f) drag.drag(dx, dy);
					return true;
				}
				case MotionEvent.ACTION_UP:
				case MotionEvent.ACTION_CANCEL:
					pointerId = -1;
					return true;
				default:
					return true;
			}
		}
	}

	/**
	 * A second panel for a machine that does not have one, so this class can be run
	 * on an ordinary phone. {@code debug.monomoon.dualscreen=sim} builds a private
	 * virtual display, renders the trackpad onto it like any other, and writes what it
	 * drew to the app's external files directory as {@code second-panel.png} - the
	 * PixelsCopy a real panel would be looked at with. Not a feature: no player can set
	 * a system property, and it costs nothing at rest.
	 */
	private static final class Sim {

		private static final int WIDTH = 1080, HEIGHT = 1240, DENSITY = 440;

		private final File where;
		private final ImageReader reader;
		private final VirtualDisplay display;
		private final Handler ui = new Handler(Looper.getMainLooper());
		private boolean live = true;
		private boolean formatLogged;

		private final Runnable grab = new Runnable() {
			@Override public void run() {
				if (!live) return;
				dump();
				ui.postDelayed(this, 500);
			}
		};

		static Sim attach(Activity host, DisplayManager dm) {
			if (dm == null) return null;
			ImageReader reader = null;
			try {
				reader = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 2);
				Surface surface = reader.getSurface();
				VirtualDisplay vd = dm.createVirtualDisplay("monomoon-sim", WIDTH, HEIGHT,
					DENSITY, surface,
					DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
						| DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
				Log.i(MMonoSecondScreen.TAG, "simulated panel " + (vd == null ? "refused"
					: describe(vd.getDisplay())) + "; frames go to " + where(host));
				Sim s = new Sim(where(host), reader, vd);
				if (vd != null) s.ui.postDelayed(s.grab, 700);
				return s;
			} catch (Throwable refused) {
				Log.w(MMonoSecondScreen.TAG, "no simulated panel", refused);
				if (reader != null) reader.close();
				return null;
			}
		}

		private static File where(Activity host) {
			File dir = host.getExternalFilesDir(null);
			return new File(dir == null ? host.getFilesDir() : dir, "second-panel.png");
		}

		private Sim(File where, ImageReader reader, VirtualDisplay display) {
			this.where = where;
			this.reader = reader;
			this.display = display;
		}

		/** The newest frame the panel produced, as the file a real panel is checked with. */
		private void dump() {
			Image frame = null;
			try {
				frame = reader.acquireLatestImage();
				if (frame == null) return;
				Image.Plane plane = frame.getPlanes()[0];
				if (!formatLogged) {
					formatLogged = true;
					// The written frame is a diagnostic, and the byte order of a plane is
					// the one thing about it two devices have been known to disagree on:
					// on the Saga the RGBA_8888 plane arrives R and B exchanged against
					// what Bitmap.copyPixelsFromBuffer expects, so a cyan Moon comes out of
					// second-panel.png orange. screencap of the panel is the colour-true
					// check (`screencap -d <stable id>`, the 64-bit id from
					// `dumpsys SurfaceFlinger`), and the panel itself is unaffected.
					Log.i(MMonoSecondScreen.TAG, "sim frame " + frame.getWidth() + "x"
						+ frame.getHeight() + " stride=" + plane.getRowStride()
						+ " bpp=" + plane.getPixelStride());
				}
				ByteBuffer buf = plane.getBuffer().slice();
				Bitmap bmp = Bitmap.createBitmap(frame.getWidth(), frame.getHeight(),
					Bitmap.Config.ARGB_8888);
				int stride = plane.getRowStride();
				if (stride == frame.getWidth() * 4) {
					bmp.copyPixelsFromBuffer(buf);
				} else {
					byte[] row = new byte[stride];
					int bpp = plane.getPixelStride();
					for (int y = 0; y < frame.getHeight(); y++) {
						buf.position(y * stride);
						buf.get(row, 0, Math.min(stride, buf.remaining()));
						for (int x = 0; x < frame.getWidth(); x++) {
							int o = x * bpp;
							bmp.setPixel(x, y, (row[o] & 0xff) | ((row[o + 1] & 0xff) << 8)
								| ((row[o + 2] & 0xff) << 16) | 0xff000000);
						}
					}
				}
				try {
					FileOutputStream out = new FileOutputStream(where);
					bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
					out.close();
				} catch (Throwable cannotWrite) {
					Log.w(MMonoSecondScreen.TAG, "frame not written", cannotWrite);
				}
			} catch (Throwable gone) {
				Log.w(MMonoSecondScreen.TAG, "no frame", gone);
			} finally {
				if (frame != null) {
					try { frame.close(); } catch (Throwable ignored) { }
				}
			}
		}

		void release() {
			live = false;
			ui.removeCallbacksAndMessages(null);
			try { if (display != null) display.release(); } catch (Throwable ignored) { }
			try { reader.close(); } catch (Throwable ignored) { }
		}
	}
}
