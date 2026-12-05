package com.monomoon.droid;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Edits a Godot 4.6 binary resource (".res", magic RSRC) in place: it flips
 * named booleans and can append one boolean property, then repairs the
 * resource offset table. Nothing else in the file is rewritten, so the result
 * stays byte-identical to the pack's own copy apart from the edited bytes.
 *
 * Layout, from godot core/io/resource_format_binary.cpp at 4.6-stable. Fields
 * follow each other with no alignment padding; a string is a u32 length that
 * counts its NUL, then those bytes.
 *
 *   "RSRC" | u32 big_endian | u32 real_is_double
 *          | u32 major | u32 minor | u32 format
 *          | string root_class | u64 import_metadata_offset | u32 flags
 *          | u64 uid | [string script_class] | 11 x u32 reserved
 *          | u32 string_count | string[]
 *          | u32 ext_count | (string class, string path, u64 uid)[]
 *          | u32 int_count | (string path, u64 body_offset)[]
 *          | per internal resource: string class, u32 prop_count,
 *            (u32 name_string_index, variant)[]
 *          | "RSRC"
 *
 * Variants are tagged with the loader's own type numbers (VARIANT_* below),
 * which differ from Variant::Type.
 */
public final class ResDeviceSwitch {

	private ResDeviceSwitch() {}

	// Variant tags as stored (resource_format_binary.cpp, 4.6-stable).
	private static final int V_NIL = 1, V_BOOL = 2, V_INT = 3, V_FLOAT = 4, V_STRING = 5,
		V_VECTOR2 = 10, V_RECT2 = 11, V_VECTOR3 = 12, V_PLANE = 13, V_QUAT = 14, V_AABB = 15,
		V_BASIS = 16, V_TRANSFORM3D = 17, V_TRANSFORM2D = 18, V_COLOR = 20, V_NODE_PATH = 22,
		V_RID = 23, V_OBJECT = 24, V_DICTIONARY = 26, V_ARRAY = 30, V_BYTES = 31,
		V_INT32_ARRAY = 32, V_FLOAT32_ARRAY = 33, V_STRING_ARRAY = 34, V_VECTOR3_ARRAY = 35,
		V_COLOR_ARRAY = 36, V_VECTOR2_ARRAY = 37, V_INT64 = 40, V_DOUBLE = 41,
		V_CALLABLE = 42, V_SIGNAL = 43, V_STRING_NAME = 44, V_VECTOR2I = 45, V_RECT2I = 46,
		V_VECTOR3I = 47, V_INT64_ARRAY = 48, V_FLOAT64_ARRAY = 49, V_VECTOR4 = 50,
		V_VECTOR4I = 51, V_PROJECTION = 52, V_VECTOR4_ARRAY = 53;

	private static final int OBJECT_EMPTY = 0, OBJECT_EXTERNAL = 1, OBJECT_INTERNAL = 2,
		OBJECT_EXTERNAL_INDEX = 3;

	private static final int FLAG_HAS_SCRIPT_CLASS = 8;
	private static final int RESERVED_FIELDS = 11;

	/** A property's stored tag plus where its payload starts and ends. */
	public static final class Prop {
		public final String name;
		public final int type;
		public final int payload;   // first byte after the type tag
		public final int end;

		Prop(String name, int type, int payload, int end) {
			this.name = name;
			this.type = type;
			this.payload = payload;
			this.end = end;
		}

		/** The u32 of a stored BOOL. */
		public boolean boolValue(byte[] f) {
			return readU32(f, payload) != 0;
		}
	}

	/** One internal resource: its class and the properties as stored. */
	public static final class Resource {
		public final String type;
		public final int propCountAt;
		public final List<Prop> props = new ArrayList<Prop>();

		Resource(String type, int propCountAt) {
			this.type = type;
			this.propCountAt = propCountAt;
		}

		public Prop prop(String name) {
			for (Prop p : props) if (p.name.equals(name)) return p;
			return null;
		}

		/** True when this resource's `script` is the external at `index`. */
		public boolean scriptIsExternal(byte[] f, int index) {
			Prop s = prop("script");
			return s != null && s.type == V_OBJECT
				&& readU32(f, s.payload) == OBJECT_EXTERNAL_INDEX
				&& readU32(f, s.payload + 4) == index;
		}
	}

	/** Parsed file plus the bytes it was parsed from. */
	public static final class Parsed {
		public final List<String> strings = new ArrayList<String>();
		public final List<String> externalPaths = new ArrayList<String>();
		public final List<Resource> resources = new ArrayList<Resource>();
		int[] bodyOffsets;      // the u64 table slots, by resource
		int tableStart;         // where that table begins
		int tableCount;
		int endOfBodies;
	}

	// Cursor over the file being parsed; set while a parse or edit runs.
	private static byte[] lastFile;

	/** Parse a .res, or throw with the offset that made no sense. */
	public static Parsed parse(byte[] f) {
		lastFile = f;
		Parsed r = new Parsed();
		if (f.length < 24 || readU32(f, 0) != 0x43525352) throw new IllegalArgumentException("not RSRC");
		int[] p = { 4 };
		u32(f, p);                    // big_endian
		u32(f, p);                    // real_is_double
		u32(f, p); u32(f, p); u32(f, p);   // major, minor, format
		str(f, p);                    // root class
		u64(f, p);                    // import metadata offset
		int flags = u32(f, p);
		u64(f, p);                    // uid
		if ((flags & FLAG_HAS_SCRIPT_CLASS) != 0) str(f, p);
		for (int i = 0; i < RESERVED_FIELDS; i++) u32(f, p);

		int strings = u32(f, p);
		for (int i = 0; i < strings; i++) r.strings.add(str(f, p));

		int ext = u32(f, p);
		for (int i = 0; i < ext; i++) {
			str(f, p);                       // class
			r.externalPaths.add(str(f, p));  // path
			u64(f, p);                       // uid
		}

		r.tableCount = u32(f, p);
		r.tableStart = p[0];
		r.bodyOffsets = new int[r.tableCount];
		String[] internalPaths = new String[r.tableCount];
		for (int i = 0; i < r.tableCount; i++) {
			internalPaths[i] = str(f, p);
			r.bodyOffsets[i] = p[0];
			u64(f, p);
		}

		for (int i = 0; i < r.tableCount; i++) {
			// The table's offsets are absolute; follow them, but insist that
			// bodies really are contiguous in stored order, so an edited file
			// with a stale table fails here instead of reading nonsense.
			if ((int) readU64(f, r.bodyOffsets[i]) != p[0]) {
				throw new IllegalArgumentException("resource " + i + " is stored at "
					+ readU64(f, r.bodyOffsets[i]) + ", expected " + p[0]);
			}
			Resource res = new Resource(str(f, p), p[0]);
			int count = u32(f, p);
			for (int j = 0; j < count; j++) {
				int nameIdx = u32(f, p);
				int typeAt = p[0];
				int type = u32(f, p);
				skip(f, p, type);
				res.props.add(new Prop(nameString(r, nameIdx), type, typeAt + 4, p[0]));
			}
			r.resources.add(res);
		}
		r.endOfBodies = p[0];
		return r;
	}

	private static String nameString(Parsed r, int idx) {
		return idx < r.strings.size() ? r.strings.get(idx) : ("<" + idx + ">");
	}

	/**
	 * Set the named booleans on every internal resource whose script is the
	 * external whose path ends with {@code scriptSuffix}. A name that is not
	 * stored yet (Godot omits properties left at their class default) is
	 * appended when the requested value is true; a false request for an absent
	 * property is already satisfied and needs no bytes.
	 *
	 * @return the edited file; unchanged bytes everywhere else
	 */
	public static byte[] setBooleans(byte[] f, String scriptSuffix, String[] names, boolean value) {
		Parsed r = parse(f);
		int scriptIdx = -1;
		for (int i = 0; i < r.externalPaths.size(); i++) {
			if (((String) r.externalPaths.get(i)).endsWith(scriptSuffix)) { scriptIdx = i; break; }
		}
		if (scriptIdx < 0) throw new IllegalArgumentException("no external ending in " + scriptSuffix);

		Map<Integer, Integer> flips = new LinkedHashMap<Integer, Integer>();
		ByteArrayOutputStream append = new ByteArrayOutputStream();
		int insertAt = -1, propCountAt = -1;
		for (int i = 0; i < r.resources.size(); i++) {
			Resource res = (Resource) r.resources.get(i);
			if (!res.scriptIsExternal(f, scriptIdx)) continue;
			for (int n = 0; n < names.length; n++) {
				Prop found = res.prop(names[n]);
				if (found != null) {
					if (found.type != V_BOOL) {
						throw new IllegalArgumentException(names[n] + " is variant " + found.type
							+ " at " + found.payload + ", not a bool");
					}
					if (found.boolValue(f) != value) {
						flips.put(Integer.valueOf(found.payload), Integer.valueOf(value ? 1 : 0));
					}
				} else if (value) {
					int nameIdx = indexOf(r.strings, names[n]);
					if (nameIdx < 0) {
						throw new IllegalArgumentException("the pack's string table has no \"" + names[n]
							+ "\"; this context cannot be edited without rebuilding it");
					}
					if (insertAt >= 0) {
						throw new IllegalArgumentException("more than one resource to append to");
					}
					// Appending stays inside this resource's body, so only
					// resources after it need their offsets moved.
					insertAt = lastEndOf(res);
					propCountAt = res.propCountAt;
					writeU32(append, nameIdx);
					writeU32(append, V_BOOL);
					writeU32(append, 1);
				}
			}
		}

		byte[] out;
		if (append.size() == 0) {
			out = f.clone();
		} else {
			byte[] more = append.toByteArray();
			out = new byte[f.length + more.length];
			System.arraycopy(f, 0, out, 0, insertAt);
			System.arraycopy(more, 0, out, insertAt, more.length);
			System.arraycopy(f, insertAt, out, insertAt + more.length, f.length - insertAt);
			writeU32(out, propCountAt, readU32(out, propCountAt) + more.length / 12);
			for (int i = 0; i < r.bodyOffsets.length; i++) {
				long target = readU64(out, r.bodyOffsets[i]);
				// The resource we appended to ends exactly where the new bytes
				// start, so every offset from there on has moved.
				if (target >= insertAt) writeU64(out, r.bodyOffsets[i], target + more.length);
			}
		}
		for (Integer at : flips.keySet()) {
			writeU32(out, at.intValue(), ((Integer) flips.get(at)).intValue());
		}
		return out;
	}

	private static int lastEndOf(Resource res) {
		int end = 0;
		for (Prop p : res.props) if (p.end > end) end = p.end;
		return end;
	}

	private static int indexOf(List<String> list, String s) {
		for (int i = 0; i < list.size(); i++) if (list.get(i).equals(s)) return i;
		return -1;
	}

	// --- variant walking -----------------------------------------------------

	private static void skip(byte[] f, int[] p, int type) {
		switch (type) {
			case V_NIL: case V_CALLABLE: case V_SIGNAL:
				return;
			case V_BOOL: case V_INT: case V_FLOAT:
				u32(f, p); return;
			case V_INT64: case V_DOUBLE: case V_RID:
				u64(f, p); return;
			case V_STRING: case V_STRING_NAME:
				str(f, p); return;
			case V_VECTOR2: case V_VECTOR2I:
				u32(f, p); u32(f, p); return;
			case V_VECTOR3: case V_VECTOR3I: case V_PLANE:
				u32(f, p); u32(f, p); u32(f, p); return;
			case V_RECT2: case V_RECT2I: case V_VECTOR4: case V_VECTOR4I:
				u32(f, p); u32(f, p); u32(f, p); u32(f, p); return;
			case V_COLOR:
				u32(f, p); u32(f, p); u32(f, p); u32(f, p); return;
			case V_AABB:
				for (int i = 0; i < 6; i++) u32(f, p); return;
			case V_BASIS:
				for (int i = 0; i < 9; i++) u32(f, p); return;
			case V_TRANSFORM3D:
				for (int i = 0; i < 12; i++) u32(f, p); return;
			case V_TRANSFORM2D:
				for (int i = 0; i < 9; i++) u32(f, p); return;
			case V_PROJECTION:
				for (int i = 0; i < 16; i++) u32(f, p); return;
			case V_NODE_PATH: {
				int names = u32(f, p) & 0x3fffffff;
				int subnames = u32(f, p) & 0x3fffffff;
				for (int i = 0; i < names + subnames; i++) str(f, p);
				return;
			}
			case V_OBJECT: {
				int enc = u32(f, p);
				if (enc == OBJECT_EXTERNAL) str(f, p);
				else if (enc == OBJECT_INTERNAL || enc == OBJECT_EXTERNAL_INDEX) u32(f, p);
				return;
			}
			case V_DICTIONARY: {
				int n = u32(f, p) & 0x7fffffff;
				for (int i = 0; i < n; i++) { skip(f, p, u32(f, p)); skip(f, p, u32(f, p)); }
				return;
			}
			case V_ARRAY: {
				int n = u32(f, p) & 0x7fffffff;
				for (int i = 0; i < n; i++) skip(f, p, u32(f, p));
				return;
			}
			case V_BYTES: {
				int n = u32(f, p);
				p[0] += n + pad(n);
				return;
			}
			case V_INT32_ARRAY: case V_FLOAT32_ARRAY: {
				int n = u32(f, p);
				p[0] += n * 4;
				return;
			}
			case V_INT64_ARRAY: case V_FLOAT64_ARRAY: {
				int n = u32(f, p);
				p[0] += n * 8;
				return;
			}
			case V_STRING_ARRAY: {
				int n = u32(f, p);
				for (int i = 0; i < n; i++) str(f, p);
				return;
			}
			case V_VECTOR2_ARRAY: {
				int n = u32(f, p);
				p[0] += n * 8;
				return;
			}
			case V_VECTOR3_ARRAY: {
				int n = u32(f, p);
				p[0] += n * 12;
				return;
			}
			case V_VECTOR4_ARRAY: {
				int n = u32(f, p);
				p[0] += n * 16;
				return;
			}
			case V_COLOR_ARRAY: {
				int n = u32(f, p);
				p[0] += n * 16;
				return;
			}
			default:
				throw new IllegalArgumentException("variant type " + type + " at byte " + (p[0] - 4));
		}
	}

	/** FileAccess pads byte arrays to a multiple of four. */
	private static int pad(int n) {
		return (4 - (n % 4)) % 4;
	}

	// --- little-endian accessors --------------------------------------------

	private static int readU32(byte[] f, int at) {
		return (f[at] & 0xff) | ((f[at + 1] & 0xff) << 8) | ((f[at + 2] & 0xff) << 16)
			| ((f[at + 3] & 0xff) << 24);
	}

	private static long readU64(byte[] f, int at) {
		return (readU32(f, at) & 0xffffffffL) | ((long) readU32(f, at + 4) << 32);
	}

	private static void writeU32(byte[] f, int at, int v) {
		f[at] = (byte) v;
		f[at + 1] = (byte) (v >> 8);
		f[at + 2] = (byte) (v >> 16);
		f[at + 3] = (byte) (v >> 24);
	}

	private static void writeU64(byte[] f, int at, long v) {
		writeU32(f, at, (int) v);
		writeU32(f, at + 4, (int) (v >> 32));
	}

	private static void writeU32(ByteArrayOutputStream out, int v) {
		out.write(v & 0xff);
		out.write((v >> 8) & 0xff);
		out.write((v >> 16) & 0xff);
		out.write((v >> 24) & 0xff);
	}

	private static int u32(byte[] f, int[] p) {
		int v = readU32(f, p[0]);
		p[0] += 4;
		return v;
	}

	private static long u64(byte[] f, int[] p) {
		long v = readU64(f, p[0]);
		p[0] += 8;
		return v;
	}

	private static String str(byte[] f, int[] p) {
		int len = u32(f, p);
		if (len == 0) return "";
		if (len > f.length - p[0]) throw new IllegalArgumentException("string length " + len + " at " + p[0]);
		String s = new String(f, p[0], len - 1, java.nio.charset.StandardCharsets.UTF_8);
		p[0] += len;
		return s;
	}
}
