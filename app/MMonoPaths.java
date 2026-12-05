package com.monomoon.droid;

import android.content.Context;
import android.util.Log;

import java.io.File;

/**
 * Storage layout:
 *   external files/            — DocumentsUI sidebar root ("MONOMOON")
 *   external cache/            — the picked installer file, briefly
 *   internal files/            — Godot Android data dir (getFilesDir), which
 *                                *is* Godot's `user://` for this project:
 *                                `use_custom_user_dir` is off in the shipped
 *                                project.godot
 *     game/                    — patched game pack (sidebar: gamedata/)
 *     SavedGames/              — the game's save files (sidebar)
 *     Prefs/                   — the game's settings (sidebar)
 *     work/                    — install scratch, so a half-finished install's
 *                                intermediates never show up as game data
 *   pack-manifest.txt          — what the installed pack is: its digest, the
 *                                patch set inside it, the build that wrote them
 *   shader_cache/, logs/, ...  — engine scratch, not exposed
 */
public final class MMonoPaths {

	public final File root;      // external files dir (sidebar root)
	public final File incoming;  // where a picked installer file is copied
	public final File internal;  // getFilesDir() == Godot user://
	public final File game;      // patched pcks live here (sidebar: gamedata/)
	public final File work;      // install scratch, not exposed
	public final File savesDir;  // user://SavedGames
	public final File prefsDir;  // user://Prefs

	public MMonoPaths(Context ctx) {
		internal = ctx.getFilesDir();
		File ext = ctx.getExternalFilesDir(null);
		root = ext != null ? ext : new File(internal, "external");
		File extCache = ctx.getExternalCacheDir();
		incoming = extCache != null ? extCache : new File(internal, "incoming");
		game = new File(internal, "game");
		work = new File(internal, "work");
		savesDir = new File(internal, "SavedGames");
		prefsDir = new File(internal, "Prefs");
	}

	public File installedPack() {
		return new File(game, "MONOMOON.pck");
	}

	public void ensureDirs() {
		incoming.mkdirs();
		work.mkdirs();
		savesDir.mkdirs();
		prefsDir.mkdirs();
		game.mkdirs();
		// An earlier build guessed that user:// was a project-named
		// subdirectory and made an empty one; only an empty leftover deletes.
		new File(internal, "MONOMOON").delete();
		// The drop folder this app used to ask players to fill in. Only an
		// empty one goes: a pack someone had waiting there is theirs to keep.
		File dropped = new File(root, "installer");
		String[] waiting = dropped.list();
		if (waiting != null && waiting.length == 0) dropped.delete();
	}

	/**
	 * Throw away whatever is left of a picked installer file. Nothing
	 * legitimately lives in there between runs: a successful install deletes
	 * its copy, so anything found at startup is the remainder of an install
	 * that did not finish - up to 280 MB of it.
	 */
	public void clearIncoming() {
		String[] names = incoming.list();
		if (names == null) return;
		for (String n : names) {
			if (n.endsWith(".zip") || n.endsWith(".pck")) {
				File f = new File(incoming, n);
				if (f.delete()) Log.d("MMonoLaunch", "cleared stale " + n);
			}
		}
	}

	/**
	 * Written just before the game tears itself down. Godot's terminate
	 * kills the whole process, and Android then recreates the task's root
	 * activity (this launcher) to "restore" the app; the flag marks the
	 * difference between that callback and a player pressing the icon.
	 */
	public File quitFlag() {
		return new File(internal, ".quit-requested");
	}

	/** When the game last tore itself down, 0 if it never did. */
	public long quitMarkedAt() {
		return quitFlag().lastModified();
	}

	/**
	 * When the player last genuinely asked for the app, stamped on every
	 * launcher start that Android did not reconstruct for us. The launcher is
	 * only fooled when a quit is newer than that, which cannot be a race.
	 */
	public long launchedAt() {
		return launchMark().lastModified();
	}

	public void markLaunched() {
		try {
			File f = launchMark();
			if (f.exists() || f.createNewFile()) {
				f.setLastModified(System.currentTimeMillis());
			}
		} catch (Exception e) {
			Log.w("MMonoLaunch", "launch mark failed", e);
		}
	}

	private File launchMark() {
		return new File(internal, ".launched");
	}

	public void markQuitRequested() {
		try {
			java.io.FileWriter w = new java.io.FileWriter(quitFlag());
			w.write("1");
			w.close();
			Log.d("MMonoLaunch", "quit stamped");
		} catch (Exception e) {
			Log.w("MMonoLaunch", "quit stamp failed", e);
		}
	}

}
