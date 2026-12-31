package com.teledrive.android.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Tiny TL (Type Language) writer/reader used by the standalone Telegram MTProto client.
 * All integers are little-endian; strings/bytes are length-prefixed and padded to 4 bytes.
 */
public final class Tl {
    private Tl() { }

    // MTProto service constructors
    public static final int RPC_RESULT = 0xf35c6d01;
    public static final int RPC_ERROR = 0x2144ca19;
    public static final int MSG_CONTAINER = 0x73f1f8dc;
    public static final int GZIP_PACKED = 0x3072cfa1;
    public static final int MSGS_ACK = 0x62d6b459;
    public static final int BAD_MSG_NOTIFICATION = 0xa7eff811;
    public static final int BAD_SERVER_SALT = 0xedab447b;
    public static final int NEW_SESSION_CREATED = 0x9ec20908;
    public static final int PING = 0x7abe77ec;
    public static final int PING_DELAY_DISCONNECT = 0xf3427b8c;
    public static final int PONG = 0x347773c5;
    public static final int VECTOR = 0x1cb5c415;

    // Auth-key generation constructors
    public static final int REQ_PQ_MULTI = 0xbe7e8ef1;
    public static final int RES_PQ = 0x05162463;
    public static final int P_Q_INNER_DATA = 0x83c95aec;
    public static final int REQ_DH_PARAMS = 0xd712e4be;
    public static final int SERVER_DH_PARAMS_OK = 0xd0e8075c;
    public static final int SERVER_DH_PARAMS_FAIL = 0x79cb045d;
    public static final int SERVER_DH_INNER_DATA = 0xb5890dba;
    public static final int CLIENT_DH_INNER_DATA = 0x6643b654;
    public static final int SET_CLIENT_DH_PARAMS = 0xf5045f1f;
    public static final int DH_GEN_OK = 0x3bcbf734;
    public static final int DH_GEN_RETRY = 0x46dc1fb9;
    public static final int DH_GEN_FAIL = 0xa69dae02;

    // API layer constructors (layer 198)
    public static final int INVOKE_WITH_LAYER = 0xda9b0d0d;
    public static final int INIT_CONNECTION = 0xc1cd5ea9;
    public static final int AUTH_EXPORT_LOGIN_TOKEN = 0xb7e085fe;
    public static final int AUTH_IMPORT_LOGIN_TOKEN = 0x95ac5ce4;
    public static final int AUTH_LOGIN_TOKEN = 0x629f1980;
    public static final int AUTH_LOGIN_TOKEN_MIGRATE_TO = 0x68e9916;
    public static final int AUTH_LOGIN_TOKEN_SUCCESS = 0x390d5c5e;
    public static final int AUTH_AUTHORIZATION = 0x2ea2c0d4;
    public static final int USER = 0x4b46c37e;
    public static final int UPDATE_LOGIN_TOKEN = 0x564fe691;
    public static final int ACCOUNT_GET_PASSWORD = 0x548a30f5;
    public static final int ACCOUNT_PASSWORD = 0x957b50fb;
    public static final int PASSWORD_KDF_MOD_POW = 0x3a912d4a;
    public static final int AUTH_CHECK_PASSWORD = 0xd18b4d16;
    public static final int INPUT_CHECK_PASSWORD_SRP = 0xd27ff082;

    /** Growable TL writer. */
    public static class W {
        private byte[] buf = new byte[256];
        private int len;

        private void ensure(int n) {
            if (len + n <= buf.length) return;
            int cap = buf.length;
            while (cap < len + n) cap <<= 1;
            buf = Arrays.copyOf(buf, cap);
        }

        public W i32(int v) {
            ensure(4);
            putInt(buf, len, v);
            len += 4;
            return this;
        }

        public W i64(long v) {
            ensure(8);
            putLong(buf, len, v);
            len += 8;
            return this;
        }

        public W raw(byte[] b) {
            if (b != null && b.length > 0) {
                ensure(b.length);
                System.arraycopy(b, 0, buf, len, b.length);
                len += b.length;
            }
            return this;
        }

        /** TL string/bytes: length prefix (1 byte, or 0xFE + 3 bytes) + data + padding to 4 bytes. */
        public W bytes(byte[] b) {
            if (b == null) b = new byte[0];
            int n = b.length;
            int start = len;
            if (n <= 253) {
                ensure(1 + n + 3);
                buf[len++] = (byte) n;
            } else {
                ensure(4 + n + 3);
                buf[len++] = (byte) 0xFE;
                buf[len++] = (byte) (n & 0xff);
                buf[len++] = (byte) ((n >> 8) & 0xff);
                buf[len++] = (byte) ((n >> 16) & 0xff);
            }
            raw(b);
            int pad = (4 - ((len - start) & 3)) & 3;
            for (int i = 0; i < pad; i++) {
                ensure(1);
                buf[len++] = 0;
            }
            return this;
        }

        public W str(String s) {
            return bytes(s == null ? new byte[0] : s.getBytes(StandardCharsets.UTF_8));
        }

        public W vectorLongEmpty() {
            return i32(VECTOR).i32(0);
        }

        public int size() { return len; }

        public byte[] toByteArray() { return Arrays.copyOf(buf, len); }
    }

    /** TL reader over a byte array. */
    public static class R {
        public final byte[] b;
        public int pos;

        public R(byte[] b) { this(b, 0); }

        public R(byte[] b, int pos) {
            this.b = b;
            this.pos = pos;
        }

        public int remaining() { return b.length - pos; }

        public void need(int n) throws IOException {
            if (n < 0 || pos + n > b.length) throw new IOException("TL underflow");
        }

        public int i32() throws IOException {
            need(4);
            int v = getInt(b, pos);
            pos += 4;
            return v;
        }

        public long i64() throws IOException {
            need(8);
            long v = getLong(b, pos);
            pos += 8;
            return v;
        }

        public byte[] raw(int n) throws IOException {
            need(n);
            byte[] out = Arrays.copyOfRange(b, pos, pos + n);
            pos += n;
            return out;
        }

        public byte[] bytes() throws IOException {
            need(1);
            int start = pos;
            int n = b[pos++] & 0xff;
            if (n >= 254) {
                need(3);
                n = (b[pos] & 0xff) | ((b[pos + 1] & 0xff) << 8) | ((b[pos + 2] & 0xff) << 16);
                pos += 3;
            }
            byte[] out = raw(n);
            int pad = (4 - ((pos - start) & 3)) & 3;
            if (pad > 0) {
                need(pad);
                pos += pad;
            }
            return out;
        }

        public String str() throws IOException {
            return new String(bytes(), StandardCharsets.UTF_8);
        }

        public int peekId() throws IOException {
            need(4);
            return getInt(b, pos);
        }

        public byte[] rest() {
            return Arrays.copyOfRange(b, pos, b.length);
        }
    }

    // ---------- little-endian helpers ----------

    public static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16);
        b[off + 3] = (byte) (v >> 24);
    }

    public static void putLong(byte[] b, int off, long v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16);
        b[off + 3] = (byte) (v >> 24);
        b[off + 4] = (byte) (v >> 32);
        b[off + 5] = (byte) (v >> 40);
        b[off + 6] = (byte) (v >> 48);
        b[off + 7] = (byte) (v >> 56);
    }

    public static int getInt(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8) | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    public static long getLong(byte[] b, int off) {
        return (b[off] & 0xffL) | ((b[off + 1] & 0xffL) << 8) | ((b[off + 2] & 0xffL) << 16) | ((b[off + 3] & 0xffL) << 24)
                | ((b[off + 4] & 0xffL) << 32) | ((b[off + 5] & 0xffL) << 40) | ((b[off + 6] & 0xffL) << 48) | ((b[off + 7] & 0xffL) << 56);
    }
}
