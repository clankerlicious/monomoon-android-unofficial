package com.monomoon.droid;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.method.ScrollingMovementMethod;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Launcher: shows installer status, deploys the pack the player picks in the
 * system file picker (or opened from the Files app with VIEW/SEND), handles
 * install intents forwarded from the Files app, then hands off to the Godot
 * runtime with the patched pack on the command line.
 */
public class MainActivity extends Activity {

	private static final String TAG = "MMonoLaunch";
	/** Request code for the install-file picker. */
	private static final int PICK_FILE = 1;

	private MMonoPaths paths;
	private MMonoInstaller installer;
	private TextView status;
	private Button installBtn;
	private Button playBtn;
	private volatile boolean busy;
	private volatile String lastError;
	/** Set once the game activity has been asked for: the launcher only owes
	 *  the player a screen again after that, not on the way into the game. */
	private volatile boolean gameStarted;

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		// The engine template's theme overlays its action bar, and an app
		// targeting the current SDK is edge-to-edge whether it likes it or
		// not: the status text used to start behind the clock. Plain theme,
		// own title, and pad the content by the system bars.
		setTheme(android.R.style.Theme_DeviceDefault_Light_NoActionBar);
		super.onCreate(savedInstanceState);
		paths = new MMonoPaths(this);
		boolean recreated = savedInstanceState != null;
		long quitAt = paths.quitMarkedAt(), startedAt = paths.launchedAt();
		Log.d(TAG, "flags=0x" + Integer.toHexString(
			getIntent() != null ? getIntent().getFlags() : 0)
			+ " recreated=" + recreated + " quitAt=" + quitAt
			+ " launchedAt=" + startedAt + " taskRoot=" + isTaskRoot());
		if (recreated && quitAt > startedAt) {
			// Godot's terminate kills the process, and Android recreates the
			// task root to "restore" the app. That is not the player asking to
			// play, and reaching the auto-launch below made Quit look like
			// "restart" - visibly, because the teardown of a 280 MB pack takes
			// an arbitrary amount of time and the previous guard was a 5 s
			// window on the quit stamp.
			//
			// Two facts say who started this activity, and neither has a clock
			// in it. A recreation from the system arrives with a saved instance
			// state; an icon tap arrives with none. (The intent flags are
			// identical either way, 0x10200000, so the Intent itself is no
			// help.) And the launch mark is stamped by every start this
			// activity accepts, so a quit is only "the newest thing" until the
			// player really does launch again: a task the system rebuilt after
			// an ordinary background kill still restores, and a Quit followed
			// by a new icon tap starts the game at once instead of being
			// swallowed for the length of a timeout.
			finishAndRemoveTask();
			return;
		}
		paths.markLaunched();
		installer = new MMonoInstaller(this, paths);
		paths.ensureDirs();
		paths.clearIncoming();

		// The install screen is a thing to do, not a splash. A file handed to
		// us needs installing; anything else needs the player's decision. An
		// installed pack with nothing to install needs neither, and drawing the
		// buttons first showed them for as long as the patch refresh took on the
		// way to a game nobody meant to look at a launcher for.
		Uri data = getIntent() != null ? getIntent().getData() : null;
		if (data == null && installer.isInstalled()) {
			// Nothing drawn: an empty window, in the game's own black, is what
			// is left of the launcher between the icon and the first frame.
			getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
			launchGame();
			return;
		}
		buildUi();
		if (data != null) importUri(data);
	}

	private void buildUi() {
		if (status != null) return;
		LinearLayout col = new LinearLayout(this);
		col.setOrientation(LinearLayout.VERTICAL);
		int pad = (int) (20 * getResources().getDisplayMetrics().density);
		col.setPadding(pad, pad, pad, pad);

		TextView title = new TextView(this);
		title.setText("MONOMOON");
		title.setTextSize(28);
		col.addView(title);

		status = new TextView(this);
		status.setTextSize(14);
		status.setMovementMethod(new ScrollingMovementMethod());
		col.addView(status);

		installBtn = new Button(this);
		installBtn.setText("Choose game file\u2026");
		installBtn.setOnClickListener(new View.OnClickListener() {
			@Override public void onClick(View v) { pickAndInstall(); }
		});
		col.addView(installBtn);

		playBtn = new Button(this);
		playBtn.setText("Play");
		playBtn.setOnClickListener(new View.OnClickListener() {
			@Override public void onClick(View v) {
				// The launcher is only on screen because this start was real,
				// so the launch mark already post-dates any quit.
				launchGame();
			}
		});
		col.addView(playBtn);

		ScrollView sc = new ScrollView(this);
		sc.addView(col);
		setContentView(sc);
		sc.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
			@Override
			public WindowInsets onApplyWindowInsets(View v, WindowInsets ins) {
				v.setPadding(ins.getSystemWindowInsetLeft(),
					ins.getSystemWindowInsetTop(),
					ins.getSystemWindowInsetRight(),
					ins.getSystemWindowInsetBottom());
				return ins;
			}
		});
	}

	@Override
	protected void onResume() {
		super.onResume();
		if (status == null) {
			// This start went straight through to the game and drew nothing.
			// Coming back with the game already started, or finding the pack
			// deleted while we were away, is when the player needs the screen
			// after all.
			if (gameStarted || !installer.isInstalled()) buildUi();
			else return;
		}
		refresh();
	}

	private void refresh() {
		StringBuilder sb = new StringBuilder();
		if (installer.isInstalled()) {
			sb.append("Installed: MONOMOON.pck (")
				.append(paths.installedPack().length() / 1024 / 1024).append(" MB, Steam-free)\n");
			playBtn.setEnabled(true);
		} else {
			sb.append("Not installed.\n");
			playBtn.setEnabled(false);
		}
		if (!busy) {
			sb.append("\nPress \u201cChoose game file\u2026\u201d and pick MONOMOON.pck, or\n")
				.append("the Steam MONOMOON.zip, in the picker that opens.\n")
				.append("The installed pack shows afterwards as MONOMOON\n")
				.append("\u2192 gamedata/ in the Files app; saves are SavedGames/.\n");
		}
		installBtn.setEnabled(!busy);
		if (lastError != null) sb.append("\nInstall failed:\n").append(lastError).append('\n');
		status.setText(sb);
	}

	/**
	 * The one way in. A file picker, not a folder the player has to find in the
	 * Files app: `ACTION_OPEN_DOCUMENT` reaches any document the user can see -
	 * internal storage, an SD card, a cloud provider, another app's downloads -
	 * and the copy it grants is read once here, so nothing needs a storage
	 * permission in the manifest.
	 */
	private void pickAndInstall() {
		if (busy) return;
		Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT);
		open.addCategory(Intent.CATEGORY_OPENABLE);
		// Not filtered to .pck/.zip: a pack copied out of Steam or downloaded by
		// a browser is often typed application/octet-stream, and some file
		// providers report it as */*, which a mime filter would hide. The
		// installer checks the GDPC header and says so if the pick was wrong.
		open.setType("*/*");
		startActivityForResult(open, PICK_FILE);
	}

	@Override
	protected void onActivityResult(int rc, int res, Intent data) {
		Uri uri = data != null ? data.getData() : null;
		Log.i(TAG, "picker returned code=" + res + " data=" + (data != null)
			+ " uri=" + uri + (data != null && data.getClipData() != null
				? " clip=" + data.getClipData().getItemCount() : ""));
		if (uri == null && data != null && data.getClipData() != null) {
			uri = data.getClipData().getItemAt(0).getUri();   // multi-select shape
		}
		// `rc` here is the request code we passed to startActivityForResult, not
		// the outcome: comparing it to RESULT_OK is always false, which is what
		// made this path do nothing while the drop folder carried every install.
		if (rc == PICK_FILE && res == RESULT_OK && uri != null) {
			importUri(uri);
		}
	}

	private void importUri(Uri uri) {
		if (busy) return;   // a second VIEW intent while one is copying
		String name = queryName(uri);
		if (name == null) name = "MONOMOON.pck";
		// A document name is whatever the providing app chose; only its last
		// path element belongs on disk.
		name = new File(name).getName();
		if (name.isEmpty() || ".".equals(name) || "..".equals(name)) name = "MONOMOON.pck";
		startInstall(uri, new File(paths.incoming, name));
	}

	private String queryName(Uri uri) {
		try (Cursor c = getContentResolver().query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
			if (c != null && c.moveToFirst()) return c.getString(0);
		} catch (Exception ignored) { }
		return null;
	}

	/**
	 * Copy the picked document in, then install it - both off the main thread.
	 * A pack is 280 MB, so the copy alone is long enough to look like a hung
	 * launcher, and it is the first thing a new install does.
	 */
	private void startInstall(final Uri src, final File dst) {
		if (busy) return;
		busy = true;
		lastError = null;
		installBtn.setEnabled(false);
		playBtn.setEnabled(false);
		MMonoInstaller.Progress cb = new MMonoInstaller.Progress() {
			@Override public void on(final String msg) {
				runOnUiThread(new Runnable() {
					@Override public void run() { status.setText(msg); }
				});
			}
		};
		new Thread(new Runnable() {
			@Override public void run() {
				String err = null;
				try {
					cb.on("Copying " + dst.getName() + "...");
					copyIn(src, dst, cb);
					installer.install(dst, cb);
				} catch (Throwable t) {
					// Throwable, not Exception: an Error - the Android 13
					// NoSuchMethodError out of PckPatch, an OOM over a 280 MB
					// copy - is as fatal to the install as anything checked,
					// and it took the process down from here instead of
					// becoming the "Install failed:" line it owed.
					err = String.valueOf(t);
				}
				final String ferr = err;
				runOnUiThread(new Runnable() {
					@Override public void run() {
						busy = false;
						if (ferr != null) {
							// refresh() repaints the status, so the reason has
							// to travel through it, not just onto it.
							lastError = ferr;
							Log.e(TAG, "install failed: " + ferr);
							dst.delete();
						} else {
							// The picked copy has served its purpose; the pack
							// it became is in gamedata/.
							dst.delete();
							launchGame();
						}
						refresh();
					}
				});
			}
		}, "install").start();
	}

	private void copyIn(Uri src, File dst, MMonoInstaller.Progress cb) throws Exception {
		InputStream is = getContentResolver().openInputStream(src);
		if (is == null) throw new IOException("the picker gave back nothing readable");
		try {
			OutputStream os = new FileOutputStream(dst);
			try {
				byte[] b = new byte[1 << 20];
				long done = 0;
				int shown = -1, n;
				while ((n = is.read(b)) > 0) {
					os.write(b, 0, n);
					done += n;
					int mb = (int) (done / 1024 / 1024);
					if (mb != shown) {   // one line per megabyte, not per buffer
						shown = mb;
						cb.on("Copying " + dst.getName() + "... " + mb + " MB");
					}
				}
			} finally {
				os.close();
			}
		} finally {
			is.close();
		}
	}

	private void launchGame() {
		final File pack = paths.installedPack();
		if (!installer.isInstalled()) return;
		// An installed pack carries whichever build's patches were applied when it
		// was installed, so this is where an updated APK hands the game its new
		// behaviour instead of leaving the player on last install's patches
		// forever. Off the main thread: a stale pack means writing to a
		// multi-gigabyte file, and a phone should not look frozen while its game
		// updates. A current pack costs one read of the pack's directory.
		new Thread(new Runnable() {
			@Override public void run() {
				try {
					installer.refreshPatches();
				} catch (Throwable t) {
					Log.w(TAG, "patch refresh skipped", t);   // the old pack still runs
				}
				try {
					installer.syncManifest();
				} catch (Throwable t) {
					Log.w(TAG, "pack manifest skipped", t);   // bookkeeping, never a reason not to play
				}
				runOnUiThread(new Runnable() {
					@Override public void run() { startGame(pack); }
				});
			}
		}, "patch-refresh").start();
	}

	private void startGame(File pack) {
		gameStarted = true;
		Intent i = new Intent();
		i.setClassName(getPackageName(), "com.monomoon.droid.MMonoApp");
		i.putExtra("command_line_params", new String[] { "--main-pack", pack.getAbsolutePath() });
		i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
		startActivity(i);
	}
}
