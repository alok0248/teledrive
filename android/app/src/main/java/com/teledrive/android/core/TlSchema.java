package com.teledrive.android.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Schema-driven TL decoder for layer 198 responses (see resources/tl_schema.txt, extracted from
 * the layer-198 type table). Decodes any TL object into a tree of {@link TlObj} values so the
 * Telegram drive client can read channels, messages, documents, etc. without per-type parsers.
 */
public final class TlSchema {

    /** Decoded TL object: constructor name + field values. */
    public static final class TlObj {
        public final String ctor;
        public final Map<String, Object> fields = new LinkedHashMap<>();

        TlObj(String ctor) {
            this.ctor = ctor;
        }

        public Object get(String name) {
            return fields.get(name);
        }

        public boolean has(String name) {
            return fields.containsKey(name);
        }

        public TlObj obj(String name) {
            Object v = fields.get(name);
            return v instanceof TlObj ? (TlObj) v : null;
        }

        @SuppressWarnings("unchecked")
        public List<Object> list(String name) {
            Object v = fields.get(name);
            return v instanceof List ? (List<Object>) v : null;
        }

        public String str(String name) {
            Object v = fields.get(name);
            return v instanceof String ? (String) v : null;
        }

        public long num(String name, long def) {
            Object v = fields.get(name);
            if (v instanceof Number) return ((Number) v).longValue();
            if (v instanceof Boolean) return ((Boolean) v) ? 1 : 0;
            return def;
        }

        public byte[] bytes(String name) {
            Object v = fields.get(name);
            return v instanceof byte[] ? (byte[]) v : null;
        }

        public boolean flag(String name) {
            Object v = fields.get(name);
            if (v instanceof Boolean) return (Boolean) v;
            if (v instanceof Number) return ((Number) v).longValue() != 0;
            return false;
        }

        @Override
        public String toString() {
            return ctor + fields.keySet();
        }
    }

    private static final class FieldDef {
        String name;
        String type;
        boolean vector;
        String flagName;
        int flagBit = -1;
    }

    private static final class Def {
        String name;
        long id;
        List<FieldDef> fields;
    }

    private static final Map<Long, Def> BY_ID = new HashMap<>();
    private static volatile boolean loaded;

    private static final Pattern FLAG_RE = Pattern.compile("^(flags\\d*)\\.(\\d+)\\?(.+)$");

    private TlSchema() {
    }

    public static synchronized void ensureLoaded() {
        if (loaded) return;
        try {
            InputStream in = TlSchema.class.getResourceAsStream("/tl_schema.txt");
            if (in == null) throw new IllegalStateException("tl_schema.txt missing from resources");
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            load(new String(bos.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("Cannot load TL schema", e);
        }
    }

    public static synchronized void load(String text) {
        BY_ID.clear();
        for (String raw : text.split("\n")) {
            String s = raw.trim();
            if (s.isEmpty() || s.startsWith("//") || s.contains("{") || s.contains("[") || s.startsWith("---")) continue;
            int hash = s.indexOf('#');
            int eq = s.indexOf('=');
            if (hash <= 0 || eq < 0) continue;
            String name = s.substring(0, hash).trim();
            int sp = indexOfWhitespace(s, hash + 1);
            String hex = sp < 0 ? s.substring(hash + 1, eq).trim() : s.substring(hash + 1, sp).trim();
            String mid = sp < 0 ? "" : s.substring(sp, eq).trim();
            if (!hex.matches("[0-9a-fA-F]+")) continue;
            Def d = new Def();
            d.name = name;
            d.id = Long.parseUnsignedLong(hex, 16);
            d.fields = new ArrayList<>();
            if (!mid.isEmpty()) {
                for (String tok : mid.split("\\s+")) {
                    int ci = tok.indexOf(':');
                    if (ci <= 0) continue;
                    FieldDef f = new FieldDef();
                    f.name = tok.substring(0, ci);
                    String t = tok.substring(ci + 1);
                    if ("#".equals(t)) {
                        f.type = "#";
                    } else {
                        Matcher m = FLAG_RE.matcher(t);
                        if (m.matches()) {
                            f.flagName = m.group(1);
                            f.flagBit = Integer.parseInt(m.group(2));
                            t = m.group(3);
                        }
                        if ((t.startsWith("Vector<") || t.startsWith("vector<")) && t.endsWith(">")) {
                            f.vector = true;
                            t = t.substring(t.indexOf('<') + 1, t.length() - 1);
                        }
                        f.type = t;
                    }
                    d.fields.add(f);
                }
            }
            BY_ID.put(d.id, d);
        }
        loaded = true;
    }

    private static int indexOfWhitespace(String s, int from) {
        for (int i = from; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return i;
        }
        return -1;
    }

    public static TlObj decode(byte[] data) throws IOException {
        ensureLoaded();
        Tl.R r = new Tl.R(data);
        Object o = readObject(r);
        if (!(o instanceof TlObj)) throw new IOException("TL response is not an object");
        return (TlObj) o;
    }

    private static Object readValue(Tl.R r, String type) throws IOException {
        switch (type) {
            case "int": return r.i32();
            case "long": return r.i64();
            case "int128": return r.raw(16);
            case "int256": return r.raw(32);
            case "double": return Double.longBitsToDouble(r.i64());
            case "string": return r.str();
            case "bytes": return r.bytes();
            case "Bool": {
                int c = r.i32();
                if (c == 0x997275b5) return Boolean.TRUE;
                if (c == 0xbc799737) return Boolean.FALSE;
                throw new IOException("Bad Bool constructor 0x" + Integer.toHexString(c));
            }
            case "true": return Boolean.TRUE;
            case "false": return Boolean.FALSE;
            default: return readObject(r);
        }
    }

    private static boolean isPrimitive(String type) {
        switch (type) {
            case "int": case "long": case "int128": case "int256": case "double":
            case "string": case "bytes": case "Bool": case "true": case "false":
                return true;
            default:
                return false;
        }
    }

    private static List<Object> readVector(Tl.R r, String elemType) throws IOException {
        int ctor = r.i32();
        if (ctor != Tl.VECTOR) throw new IOException("Expected vector, got 0x" + Integer.toHexString(ctor));
        int count = r.i32();
        if (count < 0 || count > 1_000_000) throw new IOException("Bad vector size " + count);
        List<Object> out = new ArrayList<>(Math.min(count, 1024));
        boolean prim = isPrimitive(elemType);
        for (int i = 0; i < count; i++) {
            out.add(prim ? readValue(r, elemType) : readObject(r));
        }
        return out;
    }

    private static TlObj readObject(Tl.R r) throws IOException {
        long id = r.i32() & 0xffffffffL;
        Def d = BY_ID.get(id);
        if (d == null) throw new IOException("Unknown TL constructor 0x" + Long.toHexString(id));
        TlObj o = new TlObj(d.name);
        Map<String, Long> flagWords = new HashMap<>(2);
        for (FieldDef f : d.fields) {
            if ("#".equals(f.type)) {
                int v = r.i32();
                flagWords.put(f.name, v & 0xffffffffL);
                o.fields.put(f.name, v);
                continue;
            }
            if (f.flagName != null) {
                Long fw = flagWords.get(f.flagName);
                long bits = fw == null ? 0 : fw;
                if ((bits & (1L << f.flagBit)) == 0) continue;
            }
            if (f.vector) {
                o.fields.put(f.name, readVector(r, f.type));
            } else {
                o.fields.put(f.name, readValue(r, f.type));
            }
        }
        return o;
    }
}
