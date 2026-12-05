package com.monomoon.droid;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Notices when the game has written to its own save tree, so that the port's state can
 * be written beside it instead of on its own schedule.
 *
 * There is no callback for this. Godot does not announce a save, and the game's scripts
 * are not ours to edit. But a save is a file, and those files live in this app's own data
 * directory, which this process may stat without asking anyone. So detection is a walk of
 * {@code user://SavedGames} and {@code user://Prefs} once a second that compares a
 * signature of the tree: a few dozen stat calls, nothing read, on a thread of its own -
 * the main thread is where the frame budget lives and a save is something a player does
 * seconds apart, not something that needs to be seen within a frame.
 *
 * It cannot chase its own tail. The notification it raises writes the port's control
 * options through {@code SharedPreferences}, which lands in {@code shared_prefs/},
 * outside both watched roots; the port's other channel files sit at the root of
 * {@code user://}, not inside these two directories; and any entry named {@code mm_*} or
 * hidden is skipped by name, so that a channel added inside a watched root later does not
 * quietly become write → see the write → write again.
 *
 * A save is a burst - the engine writes the file, then its lock or backup sidecars - so
 * the announcement waits for the tree to go quiet instead of firing per file, with a
 * ceiling so a game that keeps its save directory busy still gets the player's state
 * written eventually.
 */
final class MMonoSaveWatch {

	private static final String TAG = "MMonoLaunch";

	/** How often the tree is walked. */
	private static final long SWEEP_MS = 1000L;
	/** How long the tree must be unchanged before the save is announced. */
	private static final long QUIET_MS = 2000L;
	/** However busy the tree is, announce this long after the first change. */
	private static final long MAX_MS = 15000L;
	/** Bounds a symlink loop or an unexpectedly deep or wide tree. */
	private static final int MAX_DEPTH = 3;
	private static final int MAX_ENTRIES = 400;

	private final File[] roots;
	private final Runnable onSave;
	private final Context app;
	private boolean droppedImported;
	private final Handler main = new Handler(Looper.getMainLooper());
	private final boolean verbose;

	private HandlerThread thread;
	private Handler back;
	/** Set on the main thread, read by the one still running a sweep. */
	private volatile boolean watching;

	// What the last walk saw.
	private long signature;
	private boolean seeded;
	private int files;
	private String newest = "";

	// The pending announcement.
	private long changedAt;

	// Window counters, reported under `debug.monomoon.metrics`.
	private long walks;
	private long walkNanos;
	private long saves;
	private long reportedAt;

	// State of the walk in progress; reset at the top of walk().
	private long wSum;
	private int wCount;
	private long wNewestMtime;
	private String wNewest = "";

	MMonoSaveWatch(Context ctx, Runnable onSave) {
		File internal = ctx.getFilesDir();
		this.app = ctx;
		this.roots = new File[] { new File(internal, "SavedGames"),
			new File(internal, "Prefs") };
		this.onSave = onSave;
		this.verbose = isOn(systemProperty("debug.monomoon.metrics"));
	}

	/**
	 * Copy in any save left in the app's own external directory under `SavedGames` -
	 * `/sdcard/Android/data/<pkg>/files/SavedGames`, which a file manager, a USB
	 * mount, `adb push` or a browser's download-to-app can all reach without any
	 * storage permission. It runs on the first `start()` so a save that was waiting
	 * there is on the title screen rather than one restart away, and it is why the
	 * internal tree can be wiped by a test install without losing the saves it is
	 * tested with.
	 *
	 * The drop directory is left exactly as it was, so the same copies go back in
	 * after the next reinstall. Bytes are copied, never rewritten: a save file is the
	 * game's format and the game's business. A file that already exists internally at
	 * the same length is skipped, so a resume costs nothing.
	 */
	private void importDroppedSaves() {
		if (droppedImported) return;
		droppedImported = true;
		File external = app.getExternalFilesDir(null);
		if (external == null) return;
		File from = new File(external, "SavedGames");
		File[] listed = from.listFiles();
		if (listed == null || listed.length == 0) return;
		File to = roots[0];
		if (!to.isDirectory() && !to.mkdirs()) return;
		int copied = 0;
		for (File f : listed) {
			if (!f.isFile()) continue;
			File target = new File(to, f.getName());
			if (target.isFile() && target.length() == f.length()) continue;
			if (copy(f, target)) {
				copied++;
				Log.i(TAG, "save imported: " + f.getName() + " (" + f.length() + " bytes)");
			} else {
				Log.w(TAG, "save import failed: " + f.getName());
			}
		}
		if (copied > 0) Log.i(TAG, "save import: " + copied + " file(s) from " + from.getPath());
	}

	private static boolean copy(File src, File dst) {
		try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
			byte[] buf = new byte[8192];
			int n;
			while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
			return true;
		} catch (IOException e) {
			return false;
		}
	}

	/** Idempotent, because onResume can arrive without a matching onPause. */
	void start() {
		if (watching) return;
		importDroppedSaves();
		watching = true;
		if (thread == null) {
			thread = new HandlerThread("mm-save");
			thread.start();
			back = new Handler(thread.getLooper());
		}
		reportedAt = SystemClock.elapsedRealtime();
		back.postDelayed(sweep, SWEEP_MS);
	}

	/**
	 * Stops walking; the thread stays, because a pause is usually short and Android
	 * forbids killing a thread that has work posted to it in flight. The process goes
	 * away with the task.
	 */
	void stop() {
		watching = false;
		if (back != null) back.removeCallbacks(sweep);
	}

	/**
	 * Releases the thread for good. stop() covers a pause, which is usually short and
	 * worth keeping a thread for; this is for onDestroy, where nothing will start the
	 * watch again and the thread would otherwise idle for the life of the process, one
	 * left behind per recreated activity.
	 */
	void dispose() {
		stop();
		if (thread != null) {
			thread.quitSafely();
			thread = null;
			// `back` stays: a sweep already running dereferences it, and posting to a
			// handler whose looper has quit is a no-op that returns false.
		}
	}

	private final Runnable sweep = new Runnable() {
		@Override public void run() {
			long due = walk();
			boolean fire = due != 0L;
			if (fire) {
				saves++;
				Log.i(TAG, "game wrote " + newest + " (" + files + " file"
					+ (files == 1 ? "" : "s") + "): flushing port state");
				main.post(onSave);
			}
			report();
			if (watching) back.postDelayed(this, SWEEP_MS);
		}
	};

	/**
	 * Walks both roots and returns the moment the pending save became due, or 0 while
	 * the tree has changed too recently. The signature is position-independent - a
	 * directory listing in a different order is not a change - and moves with mtime and
	 * size, which is what a write moves. The first walk only seeds it: a session must
	 * not announce the saves of the one before it.
	 */
	private long walk() {
		long t0 = System.nanoTime();
		wSum = 0L;
		wCount = 0;
		wNewestMtime = -1L;
		wNewest = "";
		for (File root : roots) {
			if (root != null && root.isDirectory()) walkDir(root, 1);
		}
		walks++;
		walkNanos += System.nanoTime() - t0;

		long now = SystemClock.elapsedRealtime();
		if (!seeded) {
			seeded = true;
			signature = wSum;
			files = wCount;
			newest = wNewest;
			// Where the port looked, in the log a field report carries. A save that
			// goes unannounced is otherwise indistinguishable from a watcher that never
			// started, and the difference is whether this game keeps its files in a
			// directory the port has never heard of.
			StringBuilder where = new StringBuilder();
			for (File root : roots) {
				where.append(' ').append(root.getName()).append('(')
					.append(root.isDirectory() ? list(root) : "absent").append(')');
			}
			Log.i(TAG, "save watch: watching" + where);
			return 0L;
		}
		if (wSum != signature) {
			if (changedAt == 0L) changedAt = now;
			signature = wSum;
			files = wCount;
			if (!wNewest.isEmpty()) newest = wNewest;
		}
		if (changedAt == 0L) return 0L;
		long held = now - changedAt;
		if (held < QUIET_MS && held < MAX_MS) return 0L;
		changedAt = 0L;
		return now;
	}

	/**
	 * The entries of a root with how long ago each was last written, for the seed line:
	 * "SavedGames(3)" says the port found a save directory, "save.dat@14s" says a write
	 * just happened, and only the second form tells you whether the port's idea of where
	 * this game keeps its files is right. Whole seconds, because a minute-precision
	 * stamp cannot tell a write from this session from one at boot.
	 */
	private String list(File dir) {
		File[] kids = dir.listFiles();
		if (kids == null || kids.length == 0) return "0";
		long now = System.currentTimeMillis();
		StringBuilder sb = new StringBuilder();
		sb.append(kids.length);
		for (File f : kids) {
			sb.append(' ').append(f.getName()).append('@')
				.append(Math.max(0L, (now - f.lastModified()) / 1000L)).append('s');
		}
		return sb.toString();
	}

	private void walkDir(File dir, int depth) {
		File[] kids = dir.listFiles();
		if (kids == null) return;
		for (File f : kids) {
			if (wCount >= MAX_ENTRIES) return;
			String name = f.getName();
			// The port's own channel files, whichever root they end up in: reacting to
			// them is the feedback loop this class must never become.
			if (name.startsWith("mm_") || name.startsWith(".")) continue;
			if (f.isDirectory()) {
				if (depth < MAX_DEPTH) walkDir(f, depth + 1);
				continue;
			}
			long m = f.lastModified();
			sum(name.hashCode() * 31L + m * 2L + f.length());
			if (m > wNewestMtime) {
				wNewestMtime = m;
				wNewest = name;
			}
		}
	}

	private void sum(long contribution) {
		wSum += contribution;
		wCount++;
	}

	private void report() {
		if (!verbose) return;
		long now = SystemClock.elapsedRealtime();
		if (reportedAt != 0L) {
			if (now - reportedAt < 60_000L) return;
			Log.i(TAG, "save watch: " + walks + " walks " + (walkNanos / 1000L)
				+ "us, " + saves + " saves in " + (now - reportedAt) / 1000L + "s");
		}
		reportedAt = now;
		walks = 0;
		walkNanos = 0;
		saves = 0;
	}

	private static boolean isOn(String v) {
		return "1".equals(v) || "true".equalsIgnoreCase(v);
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
