package com.monomoon.droid;

import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * Single sidebar root "MONOMOON" exposing the folders a player needs:
 *   gamedata/     — the installed MONOMOON.pck, the file the app runs
 *   SavedGames/   — the game's save files (Godot user://SavedGames)
 *   Prefs/        — the game's settings  (Godot user://Prefs)
 * The rest of the data dir (shader cache, engine logs, install scratch) stays
 * out of the picker.
 */
public class MMonoProvider extends DocumentsProvider {

	/** Matches the authority in the manifest, which derives from the
	 *  application id: an installed old-`com.godot.game` build declares
	 *  `com.monomoon.droid.documents`, and two providers cannot share one. */
	public static final String AUTHORITY = "unofficial.android.monomoon.documents";

	private static final String ROOT_ID = "root";
	private static final String DIR_GAMEDATA = "gamedata";
	/** Sidebar folders, in display order. Tags double as document-id roots. */
	private static final String[] TAGS = { DIR_GAMEDATA, "SavedGames", "Prefs" };

	private static final String[] DEFAULT_ROOT_PROJECTION = new String[] {
		Root.COLUMN_ROOT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY,
		Root.COLUMN_DOCUMENT_ID, Root.COLUMN_FLAGS,
		Root.COLUMN_AVAILABLE_BYTES,
	};

	private static final String[] DEFAULT_DOCUMENT_PROJECTION = new String[] {
		Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
		Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS,
		Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE,
	};

	private MMonoPaths paths;

	@Override
	public boolean onCreate() {
		paths = new MMonoPaths(getContext());
		paths.ensureDirs();
		return true;
	}

	/** Real directory behind a sidebar tag, or null for an unknown one. */
	private File dirFor(String tag) {
		if (DIR_GAMEDATA.equals(tag)) return paths.game;
		if ("SavedGames".equals(tag)) return paths.savesDir;
		if ("Prefs".equals(tag)) return paths.prefsDir;
		return null;
	}

	/** doc id ("tag/rest") -> real file; null docId/root returns null. */
	private File resolve(String docId) {
		if (docId == null || docId.isEmpty() || docId.equals(ROOT_ID)) return null;
		int slash = docId.indexOf('/');
		File base = dirFor(slash < 0 ? docId : docId.substring(0, slash));
		if (base == null) throw new SecurityException("unknown document id");
		return childOf(base, slash < 0 ? "" : docId.substring(slash + 1));
	}

	private static File childOf(File base, String rel) {
		File f = new File(base, rel);
		String bp;
		try { bp = base.getCanonicalPath(); } catch (IOException e) { bp = base.getAbsolutePath(); }
		String fp;
		try { fp = f.getCanonicalPath(); } catch (IOException e) { fp = f.getAbsolutePath(); }
		if (!fp.equals(bp) && !fp.startsWith(bp + File.separatorChar))
			throw new SecurityException("path escapes root");
		return f;
	}

	private static String docIdOf(File base, String dirTag, File f) {
		String bp = base.getAbsolutePath();
		String fp = f.getAbsolutePath();
		if (!fp.startsWith(bp)) return null;
		String rel = fp.substring(bp.length());
		if (rel.startsWith(File.separator)) rel = rel.substring(1);
		return rel.isEmpty() ? dirTag : dirTag + "/" + rel;
	}

	@Override
	public Cursor queryRoots(String[] projection) {
		String[] cols = projection == null ? DEFAULT_ROOT_PROJECTION : projection;
		MatrixCursor c = new MatrixCursor(cols);
		MatrixCursor.RowBuilder r = c.newRow();
		addIf(c, cols, r, Root.COLUMN_ROOT_ID, ROOT_ID);
		addIf(c, cols, r, Root.COLUMN_TITLE, "MONOMOON");
		addIf(c, cols, r, Root.COLUMN_SUMMARY, "game data, saves, settings");
		addIf(c, cols, r, Root.COLUMN_DOCUMENT_ID, ROOT_ID);
		// Root.FLAG_SUPPORTS_CREATE is what gets this root listed as a "Copy
		// to…" / "Move to…" destination in DocumentsUI; a root that only says
		// LOCAL_ONLY can be browsed from the sidebar but nothing can be pushed
		// into it. Creating directly at the root is still refused by
		// createDocument(), which wants one of the three folders.
		addIf(c, cols, r, Root.COLUMN_FLAGS,
			Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_CREATE);
		addIf(c, cols, r, Root.COLUMN_ICON, android.R.drawable.ic_menu_save);
		addIf(c, cols, r, Root.COLUMN_AVAILABLE_BYTES, paths.root.getUsableSpace());
		return c;
	}

	@Override
	public Cursor queryDocument(String documentId, String[] projection) {
		String[] cols = projection == null ? DEFAULT_DOCUMENT_PROJECTION : projection;
		MatrixCursor c = new MatrixCursor(cols);
		if (documentId == null || documentId.isEmpty() || documentId.equals(ROOT_ID)) {
			MatrixCursor.RowBuilder r = c.newRow();
			addIf(c, cols, r, Document.COLUMN_DOCUMENT_ID, ROOT_ID);
			addIf(c, cols, r, Document.COLUMN_DISPLAY_NAME, "MONOMOON");
			addIf(c, cols, r, Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR);
			addIf(c, cols, r, Document.COLUMN_FLAGS, Document.FLAG_DIR_SUPPORTS_CREATE);
			addIf(c, cols, r, Document.COLUMN_LAST_MODIFIED, 0L);
			addIf(c, cols, r, Document.COLUMN_SIZE, 0L);
			return c;
		}
		File f = resolve(documentId);
		if (f != null) row(c, cols, documentId, f);
		return c;
	}

	@Override
	public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder) {
		String[] cols = projection == null ? DEFAULT_DOCUMENT_PROJECTION : projection;
		MatrixCursor c = new MatrixCursor(cols);
		if (parentDocumentId == null || parentDocumentId.equals(ROOT_ID)) {
			for (String tag : TAGS) addVirtualDir(c, cols, tag, tag);
			return c;
		}
		File parent = resolve(parentDocumentId);
		if (parent == null) return c;
		File[] kids = parent.listFiles();
		if (kids != null) {
			for (File k : kids) {
				String id = docIdOfRootLevel(parentDocumentId, k);
				if (id != null) row(c, cols, id, k);
			}
		}
		return c;
	}

	private static String docIdOfRootLevel(String parentDocId, File child) {
		// parentDocId is a tag ("gamedata", "SavedGames", "Prefs") or a path
		// below one of them.
		return parentDocId + "/" + child.getName();
	}

	@Override
	public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
			throws FileNotFoundException {
		File f = resolve(documentId);
		if (f == null) throw new FileNotFoundException("unknown document " + documentId);
		boolean write = mode != null && mode.contains("w");
		int m = write
			? ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE
				| ParcelFileDescriptor.MODE_WRITE_ONLY
			: ParcelFileDescriptor.MODE_READ_ONLY;
		if (f.exists() && f.isDirectory()) throw new FileNotFoundException("is a directory");
		return ParcelFileDescriptor.open(f, m);
	}

	@Override
	public String createDocument(String parentDocumentId, String mimeType, String displayName) {
		if (parentDocumentId == null || parentDocumentId.isEmpty()
				|| parentDocumentId.equals(ROOT_ID))
			throw new SecurityException("pick one of the folders to create in");
		File parent = resolve(parentDocumentId);
		File f = new File(parent, displayName);
		try {
			if (Document.MIME_TYPE_DIR.equals(mimeType)) {
				if (!f.mkdirs() && !f.isDirectory()) throw new IOException("mkdir failed");
			} else if (!f.createNewFile() && !f.isFile()) {
				throw new IOException("create failed");
			}
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
		return parentDocumentId + "/" + displayName;
	}

	/** Files-app rename; an existing target of the same name is replaced. */
	@Override
	public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
		File f = resolve(documentId);
		if (f == null) throw new FileNotFoundException("unknown document " + documentId);
		if (displayName == null || displayName.isEmpty() || displayName.contains("/"))
			throw new FileNotFoundException("bad name " + displayName);
		File dst = new File(f.getParentFile(), displayName);
		if (dst.exists() && !dst.delete()) throw new FileNotFoundException("cannot replace " + displayName);
		if (!f.renameTo(dst)) throw new FileNotFoundException("cannot rename to " + displayName);
		int slash = documentId.lastIndexOf('/');
		return slash < 0 ? displayName : documentId.substring(0, slash) + "/" + displayName;
	}

	@Override
	public void deleteDocument(String documentId) {
		File f = resolve(documentId);
		if (f == null) return;
		deleteRecursive(f);
	}

	private static void deleteRecursive(File f) {
		File[] kids = f.listFiles();
		if (kids != null) for (File k : kids) deleteRecursive(k);
		f.delete();
	}

	private void addVirtualDir(MatrixCursor c, String[] cols, String docId, String name) {
		MatrixCursor.RowBuilder r = c.newRow();
		addIf(c, cols, r, Document.COLUMN_DOCUMENT_ID, docId);
		addIf(c, cols, r, Document.COLUMN_DISPLAY_NAME, name);
		addIf(c, cols, r, Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR);
		addIf(c, cols, r, Document.COLUMN_FLAGS,
			Document.FLAG_DIR_SUPPORTS_CREATE | Document.FLAG_SUPPORTS_WRITE | Document.FLAG_SUPPORTS_DELETE);
		addIf(c, cols, r, Document.COLUMN_LAST_MODIFIED, 0L);
		addIf(c, cols, r, Document.COLUMN_SIZE, 0L);
	}

	private void row(MatrixCursor c, String[] cols, String docId, File f) {
		MatrixCursor.RowBuilder r = c.newRow();
		addIf(c, cols, r, Document.COLUMN_DOCUMENT_ID, docId);
		addIf(c, cols, r, Document.COLUMN_DISPLAY_NAME, f.getName());
		addIf(c, cols, r, Document.COLUMN_MIME_TYPE, mime(f));
		int flags = 0;
		if (f.isDirectory()) flags = Document.FLAG_DIR_SUPPORTS_CREATE;
		else if (f.canWrite()) flags = Document.FLAG_SUPPORTS_WRITE | Document.FLAG_SUPPORTS_DELETE;
		addIf(c, cols, r, Document.COLUMN_FLAGS, flags);
		addIf(c, cols, r, Document.COLUMN_LAST_MODIFIED, f.lastModified());
		addIf(c, cols, r, Document.COLUMN_SIZE, f.length());
	}

	private static void addIf(MatrixCursor c, String[] cols, MatrixCursor.RowBuilder r, String col, Object v) {
		for (String want : cols) {
			if (want.equals(col)) { r.add(col, v); return; }
		}
	}

	private static String mime(File f) {
		if (f.isDirectory()) return Document.MIME_TYPE_DIR;
		String n = f.getName().toLowerCase();
		// A .pck is a Godot pack, not an archive: calling it application/zip
		// invites other apps to offer "extract", which cannot work. Both this
		// type and zip are accepted by the launcher's VIEW/SEND filter.
		if (n.endsWith(".pck")) return "application/octet-stream";
		if (n.endsWith(".zip")) return "application/zip";
		String ext = MimeTypeMap.getFileExtensionFromUrl(n);
		String m = ext == null ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
		return m != null ? m : "application/octet-stream";
	}
}
