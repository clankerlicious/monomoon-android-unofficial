package com.monomoon.droid;

import java.io.*;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * Patches a Godot 4.5+ (GDPC format v3) .pck by replacing files: the data
 * blob is copied verbatim, replacement payloads are appended before the
 * directory (stored at the end in v3 packs), and the directory is rewritten
 * with the replaced entries pointing at the new payload offsets.
 *
 * Layout (godot 4.6 core/io/file_access_pack.cpp):
 *   header: magic u32('GDPC') | pack_format u32 | major u32 | minor u32
 *           | patch u32 | flags u32 | file_base u64 | dir_offset u64 | ...
 *   data blob   [file_base, dir_offset)
 *   directory   at dir_offset: count u32, count * ( pathLen u32
 *             | path bytes (NUL padded, res-relative) | fileOffset u64
 *             | fileSize u64 | md5[16] | flags u32 )
 *   (fileOffset is relative to file_base when flags bit1 is set)
 *
 * usage: java PckPatch <in.pck> <out.pck> <localFile=res/path> ...
 */
public final class PckPatch {

	private PckPatch() {}

	static final class Entry {
		byte[] path; // NUL-padded as stored
		long ofs, size, flags;
		byte[] md5 = new byte[16];
	}

	/** The pack's own directory, for reading entries out before rewriting. */
	private static final class Pck {
		byte[] header = new byte[112];
		long fileBase, dirOff;
		int count;
		List<Entry> entries = new ArrayList<Entry>();
	}

	/**
	 * The whole of a file, read at once - in plain {@code java.io}, which is what
	 * keeps this working on the API 24 floor the manifest declares.
	 * {@code java.nio.file} is API 26 and {@code Path.of} is API 34, so a
	 * {@code Files.readAllBytes(Path.of(…))} here is a {@code NoSuchMethodError}
	 * on an Android 13 device, thrown on the install thread where the launcher has
	 * nothing left to do but die (the 0.6.0 report, a Poco X3 Pro on API 33).
	 * A read that comes up short is an error rather than a short array: a
	 * half-read patch asset must not be spliced into a pack.
	 */
	static byte[] readAll(File f) throws IOException {
		long len = f.length();
		if (len > Integer.MAX_VALUE) throw new IOException("file too large: " + f);
		byte[] b = new byte[(int) len];
		try (DataInputStream in = new DataInputStream(new FileInputStream(f))) {
			in.readFully(b);
		}
		return b;
	}

	private static Pck directory(RandomAccessFile f) throws IOException {
		Pck p = new Pck();
		byte[] header = p.header;
		f.seek(0);
		f.readFully(header);
		if (le32(header, 0) != 0x43504447) throw new IOException("not a GDPC pack");
		if (le32(header, 4) != 3) throw new IOException("pack_format must be 3");
		p.fileBase = le64(header, 24);
		p.dirOff = le64(header, 32);
		if (p.fileBase < 40 || p.fileBase > p.dirOff || p.dirOff >= f.length())
			throw new IOException("bogus offsets base=" + p.fileBase + " dir=" + p.dirOff);

		f.seek(p.dirOff);
		p.count = readU32(f);
		for (int i = 0; i < p.count; i++) {
			Entry e = new Entry();
			int plen = readU32(f);
			if (plen <= 0 || plen > 4096) throw new IOException("bad path length " + plen);
			e.path = new byte[plen];
			f.readFully(e.path);
			e.ofs = readU64(f);
			e.size = readU64(f);
			f.readFully(e.md5);
			e.flags = readU32(f) & 0xffffffffL;
			p.entries.add(e);
		}
		return p;
	}

	/**
	 * Stored path of the one entry whose path ends with {@code suffix}, or
	 * throws when the match is not unique. Exported resource names embed a hash
	 * of their source path, which only the exporting machine knows, so callers
	 * address them by name tail.
	 */
	public static String pathOf(File pckFile, String suffix) throws IOException {
		try (RandomAccessFile f = new RandomAccessFile(pckFile, "r")) {
			Pck p = directory(f);
			Entry hit = null;
			for (Entry e : p.entries) {
				if (!trimNul(e.path).endsWith(suffix)) continue;
				if (hit != null) throw new IOException("suffix " + suffix + " is ambiguous");
				hit = e;
			}
			if (hit == null) throw new IOException("pack has no entry ending in " + suffix);
			return trimNul(hit.path);
		}
	}

	/**
	 * Bytes of the one entry whose stored path ends with {@code suffix}, so a
	 * caller can start from the pack's own copy of a file instead of shipping
	 * one. Godot names exported resources
	 * `.godot/exported/<id>/export-<hash>-<name>`, where the hash comes from
	 * the source path, so the tail is the part worth matching on.
	 *
	 * @throws IOException when the suffix matches no entry or more than one
	 */
	public static byte[] readBySuffix(File pckFile, String suffix) throws IOException {
		try (RandomAccessFile f = new RandomAccessFile(pckFile, "r")) {
			Pck p = directory(f);
			Entry hit = null;
			for (Entry e : p.entries) {
				String path = trimNul(e.path);
				if (!path.endsWith(suffix)) continue;
				if (hit != null) throw new IOException("suffix " + suffix + " matches both "
					+ trimNul(hit.path) + " and " + path);
				hit = e;
			}
			if (hit == null) throw new IOException("pack has no entry ending in " + suffix);
			if (hit.size > 8L << 20) throw new IOException("entry " + suffix + " is " + hit.size + " bytes");
			byte[] out = new byte[(int) hit.size];
			f.seek(p.fileBase + hit.ofs);
			f.readFully(out);
			return out;
		}
	}


	/** Returns number of replaced entries. */
	public static int patch(File in, File out, String[] specs) throws Exception {
		try (RandomAccessFile f = new RandomAccessFile(in, "r")) {
			Pck dir = directory(f);
			final long fileBase = dir.fileBase;
			final long dirOff = dir.dirOff;
			final int count = dir.count;
			List<Entry> entries = dir.entries;

			// Specs: "file=path" replaces; "+file=path" adds;
			// "+file:path:key:replacement" rewrites the "key=" line of the
			// existing entry at path and re-stores it.
			byte[][] payloads = new byte[specs.length][];
			String[] targets = new String[specs.length];
			boolean[] added = new boolean[specs.length];
			String[] rw = new String[specs.length]; // {entryPath,key,repl}
			for (int i = 0; i < specs.length; i++) {
				String spec = specs[i];
				String src = spec;
				added[i] = src.startsWith("+");
				if (added[i]) src = src.substring(1);
				String dataFile = src, targetPath = null;
				int eq = src.indexOf('=');
				if (eq < 0) throw new IOException("bad spec: " + spec);
				String[] parts = src.substring(eq + 1).split(":", 3);
				if (parts.length == 3) {
					dataFile = src.substring(0, eq);
					targetPath = parts[0];
					rw[i] = parts[1] + "\0" + parts[2];
				} else {
					dataFile = src.substring(0, eq);
					targetPath = src.substring(eq + 1);
				}
				targets[i] = targetPath;
				byte[] data;
				if (rw[i] != null) {
					String key = rw[i].substring(0, rw[i].indexOf('\0'));
					String repl = rw[i].substring(rw[i].indexOf('\0') + 1);
					byte[] bodyBytes = null;
					for (Entry e : entries) {
						if (trimNul(e.path).equals(targetPath)) {
							bodyBytes = new byte[(int) e.size];
							f.seek(fileBase + e.ofs);
							f.readFully(bodyBytes);
							break;
						}
					}
					if (bodyBytes == null) throw new IOException("no entry to rewrite: " + targetPath);
					String body = new String(bodyBytes, java.nio.charset.StandardCharsets.UTF_8);
					StringBuilder sb = new StringBuilder();
					boolean hit = false;
					for (String ln : body.split("\n", -1)) {
						if (ln.startsWith(key + "=")) { ln = key + "=" + repl; hit = true; }
						sb.append(ln).append('\n');
					}
					if (!hit) { sb.append(key).append('=').append(repl).append('\n'); }
					if (sb.length() > 0) sb.setLength(sb.length() - 1);
					data = sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
				} else {
					data = readAll(new File(dataFile));
				}
				payloads[i] = data;
			}

			// Pass 1: assign append slots in directory iteration order (this
			// is the order payloads are concatenated after the data blob).
			long[] newRel = new long[specs.length];
			long appended = 0;
			for (Entry e : entries) {
				String ps = trimNul(e.path);
				for (int i = 0; i < targets.length; i++) {
					if (!added[i] && targets[i].equals(ps)) {
						newRel[i] = (dirOff - fileBase) + appended;
						appended += payloads[i].length;
						break;
					}
				}
			}
			for (int i = 0; i < specs.length; i++) {
				if (added[i]) {
					newRel[i] = (dirOff - fileBase) + appended;
					appended += payloads[i].length;
				} else if (newRel[i] == 0) {
					throw new IOException("no entry for " + targets[i]);
				}
			}

			int matched = 0;
			ByteArrayOutputStream dirBuf = new ByteArrayOutputStream(1 << 20);
			DataOutputStream d = new DataOutputStream(dirBuf);
			int nAdded = 0;
			for (int i = 0; i < specs.length; i++) if (added[i]) nAdded++;
			writeU32(d, count + nAdded);
			for (Entry e : entries) {
				String ps = trimNul(e.path);
				int r = -1;
				for (int i = 0; i < targets.length; i++) {
					if (!added[i] && targets[i].equals(ps)) { r = i; break; }
				}
				if (r >= 0) {
					writeEntry(d, e.path, newRel[r], payloads[r].length, md5(payloads[r]), 0);
					matched |= 1 << r;
				} else {
					writeEntry(d, e.path, e.ofs, e.size, e.md5, e.flags);
				}
			}
			for (int i = 0; i < specs.length; i++) {
				if (added[i]) {
					byte[] p = targets[i].getBytes(java.nio.charset.StandardCharsets.UTF_8);
					int pad = (4 - (p.length % 4)) % 4; // NUL-terminate + align
					byte[] path = new byte[p.length + 1 + pad];
					System.arraycopy(p, 0, path, 0, p.length);
					writeEntry(d, path, newRel[i], payloads[i].length, md5(payloads[i]), 0);
					matched |= 1 << i;
				}
			}

			headerPut64(dir.header, 32, dirOff + appended);
			// Payloads in the same (directory) order slots were assigned in.
			List<byte[]> ordered = new ArrayList<>();
			for (Entry e : entries) {
				String ps = trimNul(e.path);
				for (int i = 0; i < targets.length; i++) {
					if (!added[i] && targets[i].equals(ps)) { ordered.add(payloads[i]); break; }
				}
			}
			for (int i = 0; i < specs.length; i++) if (added[i]) ordered.add(payloads[i]);
			try (OutputStream o = new BufferedOutputStream(new FileOutputStream(out), 1 << 20)) {
				o.write(dir.header);
				long toCopy = dirOff - fileBase;
				long pos = fileBase;
				byte[] chunk = new byte[1 << 20];
				while (toCopy > 0) {
					int c = (int) Math.min(chunk.length, toCopy);
					f.seek(pos);
					f.readFully(chunk, 0, c);
					o.write(chunk, 0, c);
					pos += c;
					toCopy -= c;
				}
				for (byte[] p : ordered) o.write(p);
				d.flush();
				o.write(dirBuf.toByteArray());
			}
			return Integer.bitCount(matched);
		}
	}

	/**
	 * md5 as the pack stores it for the one entry whose path ends with
	 * {@code suffix}, compared against bytes a caller has on hand: null when the
	 * pack already holds exactly those bytes, or has no such entry at all, and the
	 * entry's full path when it holds something else. That is the whole question a
	 * patch refresh asks - was this pack patched by this build?
	 *
	 * @throws IOException when the suffix matches more than one entry
	 */
	public static String pathIfStale(File pckFile, String suffix, byte[] data) throws IOException {
		try (RandomAccessFile f = new RandomAccessFile(pckFile, "r")) {
			Pck p = directory(f);
			Entry hit = null;
			for (Entry e : p.entries) {
				if (!trimNul(e.path).endsWith(suffix)) continue;
				if (hit != null) throw new IOException("suffix " + suffix + " is ambiguous");
				hit = e;
			}
			if (hit == null) return null;
			try {
				return java.util.Arrays.equals(hit.md5, md5(data)) ? null
					: trimNul(hit.path);
			} catch (java.security.NoSuchAlgorithmException e) {
				throw new IOException(e);
			}
		}
	}

	/**
	 * Replace the payload of entries that already exist inside an installed pack,
	 * without copying the pack. New payloads are appended after the current data
	 * blob, a rewritten directory of the same entry count goes after them, and the
	 * only in-place edit is the header's directory pointer: 8 bytes that either got
	 * written or did not. A crash before that leaves the pack exactly as it was with
	 * a tail nothing references; after it the new directory is complete. Only
	 * existing entries can be replaced this way - the same `"localFile=res/path"`
	 * specs as {@link #patch}, no `+` additions - which is all a refresh needs.
	 *
	 * What was displaced stays in the file as dead weight: a pack refreshed a few
	 * times carries a few kilobytes no directory points at, in exchange for never
	 * needing a second copy of a multi-gigabyte game.
	 *
	 * @return number of entries rewritten
	 */
	public static int replaceInPlace(File pack, String[] specs) throws Exception {
		try (RandomAccessFile f = new RandomAccessFile(pack, "rw")) {
			Pck dir = directory(f);
			String[] targets = new String[specs.length];
			byte[][] payloads = new byte[specs.length][];
			for (int i = 0; i < specs.length; i++) {
				int eq = specs[i].indexOf('=');
				if (eq < 0) throw new IOException("bad spec: " + specs[i]);
				targets[i] = specs[i].substring(eq + 1);
				payloads[i] = readAll(new File(specs[i].substring(0, eq)));
			}

			// Slots are assigned in directory order and the payloads are written in
			// that same order, so the append is one sequential run.
			long first = f.length(), at = first;
			long[] rel = new long[specs.length];
			for (Entry e : dir.entries) {
				String ps = trimNul(e.path);
				for (int i = 0; i < targets.length; i++) {
					if (rel[i] == 0 && targets[i].equals(ps)) {
						rel[i] = at - dir.fileBase;   // below file_base is never 0
						at += payloads[i].length;
						break;
					}
				}
			}
			for (int i = 0; i < specs.length; i++) {
				if (rel[i] == 0) throw new IOException("pack has no entry " + targets[i]);
			}

			ByteArrayOutputStream dirBuf = new ByteArrayOutputStream(1 << 20);
			DataOutputStream d = new DataOutputStream(dirBuf);
			writeU32(d, dir.count);
			int matched = 0;
			f.seek(first);
			for (Entry e : dir.entries) {
				String ps = trimNul(e.path);
				int r = -1;
				for (int i = 0; i < targets.length; i++) {
					if (targets[i].equals(ps)) { r = i; break; }
				}
				if (r < 0) {
					writeEntry(d, e.path, e.ofs, e.size, e.md5, e.flags);
					continue;
				}
				f.write(payloads[r]);
				writeEntry(d, e.path, rel[r], payloads[r].length, md5(payloads[r]), 0);
				matched++;
			}
			d.flush();
			long dirAt = at;
			f.write(dirBuf.toByteArray());
			f.getFD().sync();
			headerPut64(dir.header, 32, dirAt);       // the only in-place edit
			f.seek(32);
			f.write(dir.header, 32, 8);
			f.getFD().sync();
			return matched;
		}
	}



	static void writeEntry(DataOutputStream d, byte[] path, long relOfs, long size, byte[] md5, long flags) throws IOException {
		writeU32(d, path.length);
		d.write(path);
		writeU64(d, relOfs);
		writeU64(d, size);
		d.write(md5);
		writeU32(d, flags);
	}

	static void writeU64(DataOutputStream d, long v) throws IOException {
		for (int i = 0; i < 8; i++) d.write((int) ((v >> (8 * i)) & 0xff));
	}

	static String trimNul(byte[] b) {
		int n = b.length;
		while (n > 0 && b[n - 1] == 0) n--;
		return new String(b, 0, n, java.nio.charset.StandardCharsets.UTF_8);
	}

	static void writeU32(DataOutputStream d, long v) throws IOException {
		d.write((int) (v & 0xff));
		d.write((int) ((v >> 8) & 0xff));
		d.write((int) ((v >> 16) & 0xff));
		d.write((int) ((v >> 24) & 0xff));
	}

	static int readU32(RandomAccessFile f) throws IOException {
		return f.read() | (f.read() << 8) | (f.read() << 16) | (f.read() << 24);
	}

	static long readU64(RandomAccessFile f) throws IOException {
		long v = 0;
		for (int i = 0; i < 8; i++) v |= ((long) f.read()) << (8 * i);
		return v;
	}

	static int le32(byte[] b, int o) {
		return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8) | ((b[o + 2] & 0xff) << 16) | ((b[o + 3] & 0xff) << 24);
	}

	static long le64(byte[] b, int o) {
		long v = 0;
		for (int i = 0; i < 8; i++) v |= ((long) (b[o + i] & 0xff)) << (8 * i);
		return v;
	}

	static void headerPut64(byte[] b, int o, long v) {
		for (int i = 0; i < 8; i++) b[o + i] = (byte) ((v >> (8 * i)) & 0xff);
	}

	static byte[] md5(byte[] data) throws java.security.NoSuchAlgorithmException {
		return MessageDigest.getInstance("MD5").digest(data);
	}
}
