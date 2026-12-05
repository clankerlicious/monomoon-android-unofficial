package com.monomoon.droid;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Deploys a user-supplied installer into files/game/MONOMOON.pck, patched
 * steam-free (assets/patch/*.gdc injected via PckPatch). Accepts a bare
 * MONOMOON.pck (the artifact the sidebar asks for), the raw Steam
 * MONOMOON.zip (engine + pck), or an already patched pack. Never executes
 * installer code.
 *
 * One patch set covers every pack shipped so far: the five targets in
 * deployPatches() were compared byte-for-byte between the 1.0.23 and 1.0.24
 * depot packs (identical md5, same GDPC format 3 / Godot 4.6.0 header, same
 * .godot/exported/133200997 tag), so nothing needs keying to a version. A
 * future pack that changes one of those paths or the engine version needs a
 * second spec list chosen from the pack header, not a blind replace.
 */
public final class MMonoInstaller {

	private static final String TAG = "MMono";

	public interface Progress {
		void on(String msg);
	}

	private final Context ctx;
	private final MMonoPaths paths;

	public MMonoInstaller(Context ctx, MMonoPaths paths) {
		this.ctx = ctx;
		this.paths = paths;
	}

	public boolean isInstalled() {
		File p = paths.installedPack();
		return p.length() > 100_000_000L && hasGdpc(p);
	}

	public void install(File src, Progress cb) throws Exception {
		paths.ensureDirs();
		File tmp = new File(paths.work, "incoming.bin");
		File out = new File(paths.game, "MONOMOON.pck");
		cb.on("Extracting pack (" + src.getName() + ")...");
		if (src.getName().toLowerCase().endsWith(".zip")) {
			extractLargestPck(src, tmp, cb);
		} else {
			copy(src, tmp, cb);
		}
		if (!hasGdpc(tmp)) throw new IOException("no GDPC pck inside " + src.getName());
		cb.on("Patching (Steam-free)...");
		File patched = new File(paths.work, "patching.pck");
		deployPatches(tmp, patched);
		if (!hasGdpc(patched)) throw new IOException("patched pack invalid");
		if (out.exists() && !out.delete()) throw new IOException("cannot replace pack");
		if (!patched.renameTo(out)) throw new IOException("cannot move pack into place");
		tmp.delete();
		writeManifest(src.getName(), "installed");
		cb.on("Installed " + out.length() + " bytes");
		Log.i(TAG, "installed " + out.getAbsolutePath() + " " + out.length());
	}

	/**
	 * The patch files this build carries, paired with the pack path each one
	 * replaces. One table for the staleness check, the refresh, and the identity
	 * written to the manifest, so a patch can never be added to one and forgotten
	 * in another.
	 */
	private static final String[][] PATCHES = {
		{ "patch/steamworks.gdc", "gg/scripts/game/steamworks.gdc" },
		{ "patch/steam_achievements_controller.gdc",
			"gg/scripts/game/achievements/steam_achievements_controller.gdc" },
		{ "patch/guide_input_tracker.gdc", "addons/guide/guide_input_tracker.gdc" },
	};

	/**
	 * Bring an installed pack up to this build's patch set. Installing copies the
	 * player's pack and patches it once, so without this an APK update would leave
	 * the old patched copy - and the old behaviour, whatever it was - in place for
	 * the life of the install. Each bundled patch is compared against the md5 the
	 * pack already stores for its entry and only the ones that differ are written
	 * back in place, so the launch after the one that refreshed anything pays for
	 * reading the pack's directory and nothing else.
	 *
	 * The two GUIDE device contexts are deliberately not refreshed: they were
	 * edited out of the player's own pack at install time and re-deriving them from
	 * an already-edited copy is not a thing that can be done idempotently.
	 *
	 * @return how many entries were rewritten, 0 when the pack was current
	 */
	public int refreshPatches() throws Exception {
		File pack = paths.installedPack();
		if (!pack.isFile()) return 0;
		java.util.List<String> specs = new java.util.ArrayList<String>();
		for (String[] p : PATCHES) stale(specs, p[0], p[1]);
		if (specs.isEmpty()) return 0;
		int n = PckPatch.replaceInPlace(pack, specs.toArray(new String[0]));
		Log.i(TAG, "refreshed " + n + " patched entr" + (n == 1 ? "y" : "ies")
			+ " in " + pack.getName());
		if (n > 0) writeManifest(null, "refreshed " + n + " entries");
		return n;
	}

	/** Adds a spec for one bundled patch, when the installed pack lacks those bytes. */
	private void stale(java.util.List<String> specs, String asset, String suffix)
			throws IOException {
		File staged = stage(asset);
		String path = PckPatch.pathIfStale(paths.installedPack(), suffix,
			Files.readAllBytes(staged.toPath()));
		if (path != null) {
			Log.i(TAG, "pack is stale: " + path);
			specs.add(staged.getAbsolutePath() + "=" + path);
		}
	}

	/* ------------------------------------------------------- pack identity (manifest)
	 *
	 * The installed pack is the player's own copy rewritten by whichever build patched
	 * it, so "is the game on this phone current?" is really three questions: which pack
	 * did they hand over, which patch bytes are in it, and which port build put them
	 * there. All three go into files/pack-manifest.txt every time the pack is written,
	 * together with the sha256 of the patched pack itself.
	 *
	 * That digest is what makes a field report decidable. A trigger complaint against a
	 * pack whose digest does not match the one the build with the fix produced is a
	 * report about the old pack, and nothing learned from it transfers; the same digest
	 * on two phones says the difference between them is not the game files.
	 *
	 * Re-hashing 292 MB costs a second or two on this hardware, so the digest is only
	 * recomputed when the pack actually moved: `bytes` and `mtime` are the cheap change
	 * detector, and every writer of the pack updates all three together.
	 */
	private File manifestFile() {
		return new File(paths.internal, "pack-manifest.txt");
	}

	/**
	 * Write down what the installed pack is, as of now.
	 *
	 * @param source the file the player picked, or null to keep the recorded origin
	 *               - a patch refresh does not change where a pack came from
	 * @param note   what just happened to it, for the log line
	 */
	public void writeManifest(String source, String note) throws Exception {
		File pack = paths.installedPack();
		String origin = source != null ? source : manifestValue("source");
		String pck = sha256(pack);
		String patchset = patchsetId();
		String port = portVersion();
		StringBuilder sb = new StringBuilder();
		sb.append("pck=").append(pck).append('\n');
		sb.append("bytes=").append(pack.length()).append('\n');
		sb.append("mtime=").append(pack.lastModified()).append('\n');
		sb.append("patchset=").append(patchset).append('\n');
		sb.append("port=").append(port).append('\n');
		if (origin != null) sb.append("source=").append(origin).append('\n');
		File f = manifestFile();
		File tmp = new File(f.getAbsolutePath() + ".tmp");
		try (OutputStream os = new FileOutputStream(tmp)) {
			os.write(sb.toString().getBytes("UTF-8"));
		}
		if (!tmp.renameTo(f)) throw new IOException("cannot write " + f.getName());
		Log.i(TAG, "pck " + note + ": sha256=" + pck + " bytes=" + pack.length()
			+ " patchset=" + patchset + " port=" + port
			+ (origin != null ? " source=" + origin : ""));
	}

	/**
	 * The launcher's cheap check that the pack on disk is the pack the manifest
	 * describes. Nothing is hashed unless the file moved, so a launch of an unchanged
	 * pack pays for two stat calls and one line in the log.
	 */
	public void syncManifest() throws Exception {
		File pack = paths.installedPack();
		if (!pack.isFile()) return;
		boolean recorded = String.valueOf(pack.length()).equals(manifestValue("bytes"))
			&& String.valueOf(pack.lastModified()).equals(manifestValue("mtime"));
		if (recorded) {
			Log.i(TAG, "pck unchanged: sha256=" + manifestValue("pck")
				+ " patchset=" + manifestValue("patchset") + " port=" + manifestValue("port"));
			return;
		}
		writeManifest(null, manifestFile().isFile()
			? "changed since it was recorded" : "recorded for the first time");
	}

	/** One field of the manifest, or null when there is no manifest or no such field. */
	private String manifestValue(String key) {
		File f = manifestFile();
		if (!f.isFile()) return null;
		try (java.io.BufferedReader r = new java.io.BufferedReader(
				new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"))) {
			String line;
			while ((line = r.readLine()) != null) {
				int eq = line.indexOf('=');
				if (eq > 0 && line.substring(0, eq).equals(key)) return line.substring(eq + 1);
			}
		} catch (IOException e) {
			Log.w(TAG, "manifest unreadable", e);
		}
		return null;
	}

	/**
	 * Digest over the patch bytes this build would write. Two builds that patch
	 * identically share an id; any change to any bundled patch moves it, which is how
	 * a manifest line says "this pack has the fix" rather than "this build is new".
	 * The two device-context edits are deliberately absent: they are derived from the
	 * player's own pack, so they change with the pack, not with the build, and the
	 * pack digest covers them.
	 */
	private String patchsetId() throws Exception {
		java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
		for (String[] p : PATCHES) {
			File f = stage(p[0]);
			md.update(p[1].getBytes("UTF-8"));
			try (InputStream is = new java.io.FileInputStream(f)) {
				byte[] b = new byte[64 * 1024];
				int n;
				while ((n = is.read(b)) > 0) md.update(b, 0, n);
			}
		}
		return hex(md.digest());
	}

	private String portVersion() {
		try {
			return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
		} catch (Exception e) {
			return "?";
		}
	}

	static String sha256(File f) throws Exception {
		java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
		try (InputStream is = new java.io.FileInputStream(f)) {
			byte[] b = new byte[1 << 20];
			int n;
			while ((n = is.read(b)) > 0) md.update(b, 0, n);
		}
		return hex(md.digest());
	}

	private static String hex(byte[] bytes) {
		StringBuilder sb = new StringBuilder(bytes.length * 2);
		for (byte b : bytes) {
			sb.append(Character.forDigit((b >> 4) & 0xF, 16));
			sb.append(Character.forDigit(b & 0xF, 16));
		}
		return sb.toString();
	}

	/** Name tails of the two GUIDE device-mode contexts inside the pack. */
	private static final String CTX_KEYBOARD = "-global_keyboard_and_mouse.res";
	private static final String CTX_CONTROLLER = "-global_controller.res";
	/** GUIDE's "any input from these devices" node, by its script path. */
	private static final String INPUT_ANY = "addons/guide/inputs/guide_input_any.gd";

	void deployPatches(File in, File out) throws Exception {
		File sw = stage("patch/steamworks.gdc");
		File ac = stage("patch/steam_achievements_controller.gdc");
		// GUIDE's two device-mode contexts each carry one action bound to
		// "any input of class X": mouse and keyboard activity performs the
		// game's use_keyboard_and_mouse action, gamepad activity performs
		// use_controller, and that is how the shipped game flips its prompts
		// between profiles. On a phone the engine turns touch into mouse
		// motion, so the keyboard profile wins the moment you touch anything.
		// Both edits are made to the pack's own copies, in place:
		//   controller profile  - stop mouse and keyboard activity from
		//                         triggering the switch back, so the injected
		//                         keys and mouse motion stay controller-flavoured
		//   keyboard profile    - let a finger count as that profile's trigger
		//                         device, which is what puts the game into
		//                         controller prompts on the first touch
		File kb = stageDerived(in, CTX_KEYBOARD, new String[] { "touch" }, true);
		File ctl = stageDerived(in, CTX_CONTROLLER,
			new String[] { "mouse_buttons", "mouse_movement", "keyboard", "mouse" }, false);
		// GUIDE's input tracker forwards events from _unhandled_input, so it
		// only sees input no Control wanted: mouse motion and mouse buttons
		// reach the game that way, keys do not, which leaves every keyboard
		// binding (Move, Jump, Interact) dead no matter how the key event is
		// synthesised. The patched copy takes keys in the earlier _input
		// callback and leaves all other event types on the original path.
		File gt = stage("patch/guide_input_tracker.gdc");
		// project.binary is deliberately left alone: the game ships a
		// 640x352 base viewport with stretch=viewport/scale_mode=integer, and
		// on this surface that integer factor is what makes the pixel art
		// readable. Forcing a 1920x1080 viewport drops the factor to 1 and
		// everything renders thumb-sized.
		PckPatch.patch(in, out, new String[] {
			sw.getAbsolutePath() + "=gg/scripts/game/steamworks.gdc",
			ac.getAbsolutePath() + "=gg/scripts/game/achievements/steam_achievements_controller.gdc",
			kb.getAbsolutePath() + "=" + PckPatch.pathOf(in, CTX_KEYBOARD),
			ctl.getAbsolutePath() + "=" + PckPatch.pathOf(in, CTX_CONTROLLER),
			gt.getAbsolutePath() + "=addons/guide/guide_input_tracker.gdc",
		});
	}

	/**
	 * The pack's own copy of `suffix`, with the named booleans on GUIDE's
	 * GuideInputAny nodes set to `value`, staged where PckPatch can read it.
	 */
	private File stageDerived(File in, String suffix, String[] names, boolean value)
			throws Exception {
		byte[] original = PckPatch.readBySuffix(in, suffix);
		byte[] edited = ResDeviceSwitch.setBooleans(original, INPUT_ANY, names, value);
		File f = new File(ctx.getCodeCacheDir(), "derived_" + suffix.replace('-', '_'));
		try (OutputStream os = new FileOutputStream(f)) {
			os.write(edited);
		}
		Log.i(TAG, "derived " + f.getName() + " from " + original.length + " -> " + edited.length);
		return f;
	}

	private File stage(String asset) throws IOException {
		File f = new File(ctx.getCodeCacheDir(), asset.replace('/', '_'));
		try (InputStream is = ctx.getAssets().open(asset); OutputStream os = new FileOutputStream(f)) {
			byte[] b = new byte[64 * 1024];
			int n;
			while ((n = is.read(b)) > 0) os.write(b, 0, n);
		}
		return f;
	}

	static void extractLargestPck(File zipFile, File dest, Progress cb) throws Exception {
		ZipFile zf = new ZipFile(zipFile);
		try {
			ZipEntry best = null;
			Enumeration<? extends ZipEntry> en = zf.entries();
			while (en.hasMoreElements()) {
				ZipEntry e = en.nextElement();
				if (e.isDirectory()) continue;
				if (!e.getName().toLowerCase().endsWith(".pck")) continue;
				if (best == null || e.getSize() > best.getSize()) best = e;
			}
			if (best == null) throw new IOException("archive contains no .pck entry");
			cb.on("Unpacking " + best.getName() + " (" + best.getSize() / 1024 / 1024 + " MB)...");
			try (InputStream is = zf.getInputStream(best); OutputStream os = new FileOutputStream(dest)) {
				byte[] b = new byte[1 << 20];
				long total = 0;
				int n;
				long next = 32 << 20;
				while ((n = is.read(b)) > 0) {
					os.write(b, 0, n);
					total += n;
					if (total >= next) { next += 64 << 20; cb.on("Unpacking... " + (total >> 20) + " MB"); }
				}
			}
		} finally {
			zf.close();
		}
	}

	static boolean hasGdpc(File f) {
		if (!f.isFile()) return false;
		try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r")) {
			byte[] h = new byte[4];
			r.readFully(h);
			return h[0] == 'G' && h[1] == 'D' && h[2] == 'P' && h[3] == 'C';
		} catch (IOException e) {
			return false;
		}
	}

	static void copy(File src, File dst, Progress cb) throws IOException {
		try (InputStream is = new java.io.FileInputStream(src); OutputStream os = new FileOutputStream(dst)) {
			byte[] b = new byte[1 << 20];
			long total = 0;
			int n;
			long next = 64 << 20;
			while ((n = is.read(b)) > 0) {
				os.write(b, 0, n);
				total += n;
				if (total >= next) { next += 64 << 20; cb.on("Copying... " + (total >> 20) + " MB"); }
			}
		}
	}
}
