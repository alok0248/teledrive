package com.teledrive.android.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;

/**
 * Minimal standalone MTProto 2.0 client (TCP full transport) used for Telegram QR login.
 * Pure Java: no Telegram libraries, no Android APIs. Supports auth-key generation,
 * encrypted RPC calls, 2FA SRP helpers and update/ping handling.
 */
public class MtProto implements Closeable {

    public static class RpcError extends IOException {
        public final int code;
        public final String text;

        public RpcError(int code, String text) {
            super(code + ": " + text);
            this.code = code;
            this.text = text == null ? "" : text;
        }
    }

    public interface Log {
        void log(String msg);
    }

    private static final class RsaKey {
        final long fingerprint;
        final BigInteger modulus;
        final BigInteger exponent;

        RsaKey(long fingerprint, String n, int e) {
            this.fingerprint = fingerprint;
            this.modulus = new BigInteger(n);
            this.exponent = BigInteger.valueOf(e);
        }
    }

    // Telegram production RSA public keys (fingerprint is the signed 64-bit value the server sends).
    private static final RsaKey[] SERVER_KEYS = new RsaKey[]{
            new RsaKey(-3414540481677951611L,
                    "293795981706693370229861771494561285653884311200588637681625"
                            + "564240475121913308474551465763444877644086617018905050662086"
                            + "321691122695810637742931025773084905312827484659861398809772"
                            + "803022427728329725394035313160108704012876427630091361567343"
                            + "395380424193887227773571344877461690935390938502512438971889"
                            + "287359033894517727302452530629633841088128420798875389763604"
                            + "652909461396386914914960620995708364764548559963191927476636"
                            + "159556337780348971409825174464053344237013591088101820977494"
                            + "672105095842934280766545733848288095742170799443883012394313"
                            + "091150138433313178773744358684687799720144863255578077838255"
                            + "02498215169806323", 65537),
            new RsaKey(-5595554452916591101L,
                    "253428894488404155649716895907134732068988477590847790525820"
                            + "265945460224638539405858852159511684919657082226493991806038"
                            + "180742006204637761354248846321625124031637930839216416315647"
                            + "409595294193595958529411668489405859523376133330223960965841"
                            + "179548922160312292373029437018775884567383353986024616752250"
                            + "817918203931537575049526362349513232378200365435810478269061"
                            + "209279724873668052921157922314236842612623303943247507854509"
                            + "425897517553901566477514607193514399690599495696153028090507"
                            + "215003302390050778898553239175099482557220816446894421272976"
                            + "054225797071426466607688253028322019083022955732574278960318"
                            + "30742328565032949", 65537),
    };

    private static final byte[] UPDATE_LOGIN_TOKEN_LE = {(byte) 0x91, (byte) 0xe6, (byte) 0x4f, (byte) 0x56};
    private static final int MAX_PACKET = 4 * 1024 * 1024;

    private final Log log;
    private final SecureRandom rnd = new SecureRandom();

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private volatile boolean closed;
    private int sendCounter;

    private byte[] authKey;
    private byte[] authKeyId;
    private long serverSalt;
    private long sessionId;
    private long lastMsgId;
    private long seqNo;
    private long timeOffset;
    private boolean initSent;
    private volatile boolean scanned;
    private boolean needResend;

    // initConnection parameters
    private int apiId;
    private String deviceModel = "TeleDrive Android";
    private String systemVersion = "1.0";
    private String appVersion = "0.1.0";
    private String systemLangCode = "en";
    private String langCode = "en";

    public MtProto(Log log) {
        this.log = log == null ? s -> { } : log;
        do {
            sessionId = rnd.nextLong();
        } while (sessionId == 0);
    }

    public void setClientInfo(int apiId, String deviceModel, String systemVersion, String appVersion,
                              String systemLangCode, String langCode) {
        this.apiId = apiId;
        if (deviceModel != null) this.deviceModel = deviceModel;
        if (systemVersion != null) this.systemVersion = systemVersion;
        if (appVersion != null) this.appVersion = appVersion;
        if (systemLangCode != null) this.systemLangCode = systemLangCode;
        if (langCode != null) this.langCode = langCode;
    }

    // ---------- connection management ----------

    public void connectTcp(String host, int port, int timeoutMs) throws IOException {
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), timeoutMs);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(15000);
        in = new BufferedInputStream(socket.getInputStream());
        out = socket.getOutputStream();
        sendCounter = 0;
        closed = false;
    }

    public byte[] authKey() {
        return authKey == null ? null : Arrays.copyOf(authKey, authKey.length);
    }

    public boolean hasAuthKey() {
        return authKey != null;
    }

    public void setExistingAuthKey(byte[] key) {
        authKey = Arrays.copyOf(key, key.length);
        authKeyId = slice(sha1(authKey), 12, 8);
        serverSalt = 0;
        initSent = false;
    }

    public long timeOffset() {
        return timeOffset;
    }

    public boolean isScanned() {
        return scanned;
    }

    public void clearScanned() {
        scanned = false;
    }

    @Override
    public void close() {
        closed = true;
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        socket = null;
        in = null;
        out = null;
    }

    // ---------- transport (TCP full: length + seq + data + crc32) ----------

    private void writePacket(byte[] data) throws IOException {
        int len = data.length + 12;
        byte[] header = new byte[8];
        Tl.putInt(header, 0, len);
        Tl.putInt(header, 4, sendCounter++);
        CRC32 crc = new CRC32();
        crc.update(header);
        crc.update(data);
        byte[] tail = new byte[4];
        Tl.putInt(tail, 0, (int) crc.getValue());
        out.write(header);
        out.write(data);
        out.write(tail);
        out.flush();
    }

    private byte[] readPacket() throws IOException {
        byte[] hdr = readN(8);
        int len = Tl.getInt(hdr, 0);
        if (len < 12 || len > MAX_PACKET) throw new IOException("Bad packet length " + len);
        byte[] rest = readN(len - 8);
        int got = Tl.getInt(rest, rest.length - 4);
        CRC32 crc = new CRC32();
        crc.update(hdr);
        crc.update(rest, 0, rest.length - 4);
        if ((int) crc.getValue() != got) throw new IOException("CRC mismatch");
        return Arrays.copyOf(rest, rest.length - 4);
    }

    private byte[] readN(int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new IOException("Connection closed by Telegram");
            off += r;
        }
        return b;
    }

    // ---------- message ids ----------

    private synchronized long nextMsgId() {
        long ms = System.currentTimeMillis();
        long sec = ms / 1000 + timeOffset;
        long nanos = (ms % 1000) * 1_000_000L;
        long id = (sec << 32) | ((nanos << 2) & 0xffffffffL);
        id &= ~3L;
        if (Long.compareUnsigned(id, lastMsgId) <= 0) id = lastMsgId + 4;
        lastMsgId = id;
        return id;
    }

    // ---------- auth key creation (unencrypted handshake) ----------

    /** Performs the full Diffie-Hellman auth-key handshake on the current connection. */
    public void generateAuthKey() throws IOException {
        // 1) req_pq_multi -> resPQ
        byte[] nonce = randomBytes(16);
        byte[] resPQ = sendPlain(new Tl.W().i32(Tl.REQ_PQ_MULTI).raw(nonce).toByteArray());
        Tl.R r = new Tl.R(resPQ);
        if (r.i32() != Tl.RES_PQ) throw new IOException("Unexpected resPQ response");
        byte[] rNonce = r.raw(16);
        byte[] serverNonce = r.raw(16);
        byte[] pqBytes = r.bytes();
        int vecId = r.i32();
        if (vecId != Tl.VECTOR) throw new IOException("Unexpected fingerprint vector 0x" + Integer.toHexString(vecId));
        int nFp = r.i32();
        long[] fingerprints = new long[nFp];
        for (int i = 0; i < nFp; i++) fingerprints[i] = r.i64();
        if (!Arrays.equals(nonce, rNonce)) throw new IOException("resPQ nonce mismatch");

        BigInteger pq = new BigInteger(1, pqBytes);
        BigInteger[] factors = factorize(pq);
        BigInteger pFactor = factors[0];
        BigInteger qFactor = factors[1];
        byte[] pBytes = pFactor.toByteArray();
        if (pBytes[0] == 0) pBytes = Arrays.copyOfRange(pBytes, 1, pBytes.length);
        byte[] qBytes = qFactor.toByteArray();
        if (qBytes[0] == 0) qBytes = Arrays.copyOfRange(qBytes, 1, qBytes.length);

        // 2) p_q_inner_data + RSA_PAD -> req_DH_params
        byte[] newNonce = randomBytes(32);
        byte[] inner = new Tl.W().i32(Tl.P_Q_INNER_DATA)
                .bytes(pqBytes).bytes(pBytes).bytes(qBytes)
                .raw(nonce).raw(serverNonce).raw(newNonce).toByteArray();
        if (inner.length > 144) throw new IOException("p_q_inner_data too long");
        byte[] dataWithPadding = concat(inner, randomBytes(192 - inner.length));
        byte[] reversed = new byte[192];
        for (int i = 0; i < 192; i++) reversed[i] = dataWithPadding[191 - i];

        RsaKey key = null;
        for (long fp : fingerprints) {
            for (RsaKey k : SERVER_KEYS) {
                if (k.fingerprint == fp) {
                    key = k;
                    break;
                }
            }
            if (key != null) break;
        }
        if (key == null) throw new IOException("No matching Telegram RSA key fingerprint");

        byte[] encryptedData = null;
        for (int attempt = 0; attempt < 20 && encryptedData == null; attempt++) {
            byte[] tempKey = randomBytes(32);
            byte[] digest = sha256(concat(tempKey, dataWithPadding));
            byte[] aesEncrypted = AesIge.encrypt(tempKey, new byte[32], concat(reversed, digest));
            byte[] tempKeyXor = xor(tempKey, sha256(aesEncrypted));
            byte[] keyAesEncrypted = concat(tempKeyXor, aesEncrypted);
            BigInteger v = new BigInteger(1, keyAesEncrypted);
            if (v.compareTo(key.modulus) >= 0) continue;
            encryptedData = toFixedBigEndian(v.modPow(key.exponent, key.modulus), 256);
        }
        if (encryptedData == null) throw new IOException("Could not create RSA-encrypted payload");

        // 3) req_DH_params -> server_DH_params_ok
        byte[] dhParamsReq = new Tl.W().i32(Tl.REQ_DH_PARAMS)
                .raw(nonce).raw(serverNonce).bytes(pBytes).bytes(qBytes)
                .i64(key.fingerprint).bytes(encryptedData).toByteArray();
        byte[] dhResp = sendPlain(dhParamsReq);
        Tl.R dr = new Tl.R(dhResp);
        int dhId = dr.i32();
        if (dhId == Tl.SERVER_DH_PARAMS_FAIL) throw new IOException("Telegram refused DH params");
        if (dhId != Tl.SERVER_DH_PARAMS_OK) throw new IOException("Unexpected server_DH_params response");
        byte[] eNonce = dr.raw(16);
        byte[] eServerNonce = dr.raw(16);
        byte[] encryptedAnswer = dr.bytes();
        if (!Arrays.equals(eNonce, nonce) || !Arrays.equals(eServerNonce, serverNonce))
            throw new IOException("server_DH_params nonce mismatch");

        // 4) decrypt server_DH_inner_data
        byte[] h1 = sha1(concat(newNonce, serverNonce));
        byte[] h2 = sha1(concat(serverNonce, newNonce));
        byte[] h3 = sha1(concat(newNonce, newNonce));
        byte[] tmpKey = concat(h1, slice(h2, 0, 12));
        byte[] tmpIv = concat(slice(h2, 12, 8), h3, slice(newNonce, 0, 4));
        byte[] answer = AesIge.decrypt(tmpKey, tmpIv, encryptedAnswer);
        if (answer.length < 20) throw new IOException("Short DH answer");
        Tl.R ar = new Tl.R(answer, 20);
        if (ar.i32() != Tl.SERVER_DH_INNER_DATA) throw new IOException("Unexpected server_DH_inner_data");
        byte[] iNonce = ar.raw(16);
        byte[] iServerNonce = ar.raw(16);
        int g = ar.i32();
        byte[] dhPrimeBytes = ar.bytes();
        byte[] gABytes = ar.bytes();
        int serverTime = ar.i32();
        int innerEnd = ar.pos;
        if (!Arrays.equals(iNonce, nonce) || !Arrays.equals(iServerNonce, serverNonce))
            throw new IOException("server_DH_inner_data nonce mismatch");
        byte[] checkHash = sha1(Arrays.copyOfRange(answer, 20, innerEnd));
        if (!Arrays.equals(checkHash, Arrays.copyOfRange(answer, 0, 20)))
            throw new IOException("server_DH_inner_data hash mismatch");
        timeOffset = serverTime - System.currentTimeMillis() / 1000;

        // 5) compute g_b and auth_key
        BigInteger dhPrime = new BigInteger(1, dhPrimeBytes);
        BigInteger gA = new BigInteger(1, gABytes);
        BigInteger gBI = BigInteger.valueOf(g);
        BigInteger b = new BigInteger(1, randomBytes(256));
        BigInteger gB = gBI.modPow(b, dhPrime);
        BigInteger authKeyInt = gA.modPow(b, dhPrime);

        byte[] clientDh = new Tl.W().i32(Tl.CLIENT_DH_INNER_DATA)
                .raw(nonce).raw(serverNonce).i64(0).bytes(toBigEndian(gB)).toByteArray();
        byte[] cd = concat(sha1(clientDh), clientDh);
        int pad = (16 - (cd.length & 15)) & 15;
        if (pad > 0) cd = concat(cd, randomBytes(pad));
        byte[] encClientDh = AesIge.encrypt(tmpKey, tmpIv, cd);
        byte[] setReq = new Tl.W().i32(Tl.SET_CLIENT_DH_PARAMS)
                .raw(nonce).raw(serverNonce).bytes(encClientDh).toByteArray();
        byte[] genResp = sendPlain(setReq);
        Tl.R gr = new Tl.R(genResp);
        int grId = gr.i32();
        if (grId != Tl.DH_GEN_OK) throw new IOException("DH key exchange failed (dh_gen " + Integer.toHexString(grId) + ")");
        byte[] gNonce = gr.raw(16);
        byte[] gServerNonce = gr.raw(16);
        if (!Arrays.equals(gNonce, nonce) || !Arrays.equals(gServerNonce, serverNonce))
            throw new IOException("dh_gen_ok nonce mismatch");

        authKey = toFixedBigEndian(authKeyInt, 256);
        authKeyId = slice(sha1(authKey), 12, 8);
        serverSalt = Tl.getLong(newNonce, 0) ^ Tl.getLong(serverNonce, 0);
        initSent = false;
        log.log("MTProto auth key created (offset " + timeOffset + "s)");
    }

    private byte[] sendPlain(byte[] body) throws IOException {
        long msgId = nextMsgId();
        byte[] pkt = new byte[8 + 8 + 4 + body.length];
        Tl.putLong(pkt, 8, msgId);
        Tl.putInt(pkt, 16, body.length);
        System.arraycopy(body, 0, pkt, 20, body.length);
        writePacket(pkt);
        byte[] data = readPacket();
        if (data.length < 20) throw new IOException("Short plain reply");
        if (Tl.getLong(data, 0) != 0) throw new IOException("Unexpected encrypted reply during handshake");
        long rMsgId = Tl.getLong(data, 8);
        if (rMsgId == 0) throw new IOException("Bad reply msg id");
        int len = Tl.getInt(data, 16);
        if (len <= 0 || 20 + len > data.length) throw new IOException("Bad reply length");
        byte[] rb = Arrays.copyOfRange(data, 20, 20 + len);
        if (rb.length >= 4 && Tl.getInt(rb, 0) == Tl.BAD_MSG_NOTIFICATION) {
            Tl.R br = new Tl.R(rb);
            br.i32(); br.i64(); br.i32();
            int code = br.i32();
            throw new IOException("Telegram refused plain message (code " + code + ")");
        }
        return rb;
    }

    // ---------- encrypted messaging ----------

    private static final class Encrypted {
        final long msgId;
        final int seqNo;
        final byte[] body;

        Encrypted(long msgId, int seqNo, byte[] body) {
            this.msgId = msgId;
            this.seqNo = seqNo;
            this.body = body;
        }
    }

    private byte[] wrapInit(byte[] query) {
        byte[] init = new Tl.W().i32(Tl.INIT_CONNECTION).i32(0)
                .i32(apiId).str(deviceModel).str(systemVersion).str(appVersion)
                .str(systemLangCode).str("").str(langCode).raw(query).toByteArray();
        return new Tl.W().i32(Tl.INVOKE_WITH_LAYER).i32(TgQrLogin.LAYER).raw(init).toByteArray();
    }

    private byte[] encryptMessage(long msgId, byte[] body, boolean contentRelated) throws IOException {
        int seq = contentRelated ? (int) (seqNo * 2 + 1) : (int) (seqNo * 2);
        if (contentRelated) seqNo++;
        int baseLen = 32 + body.length;
        int pad = mod(-(baseLen + 12), 16) + 12;
        byte[] plain = new byte[baseLen + pad];
        Tl.putLong(plain, 0, serverSalt);
        Tl.putLong(plain, 8, sessionId);
        Tl.putLong(plain, 16, msgId);
        Tl.putInt(plain, 24, seq);
        Tl.putInt(plain, 28, body.length);
        System.arraycopy(body, 0, plain, 32, body.length);
        byte[] rndPad = randomBytes(pad);
        System.arraycopy(rndPad, 0, plain, baseLen, pad);
        byte[] msgKeyLarge = sha256(concat(slice(authKey, 88, 32), plain));
        byte[] msgKey = slice(msgKeyLarge, 8, 16);
        byte[][] ki = calcKey(authKey, msgKey, true);
        byte[] enc = AesIge.encrypt(ki[0], ki[1], plain);
        byte[] pkt = new byte[8 + 16 + enc.length];
        System.arraycopy(authKeyId, 0, pkt, 0, 8);
        System.arraycopy(msgKey, 0, pkt, 8, 16);
        System.arraycopy(enc, 0, pkt, 24, enc.length);
        return pkt;
    }

    private Encrypted readEncrypted() throws IOException {
        byte[] data = readPacket();
        if (data.length >= 20 && Tl.getLong(data, 0) == 0) {
            int len = Tl.getInt(data, 16);
            byte[] body = (len > 0 && 20 + len <= data.length) ? Arrays.copyOfRange(data, 20, 20 + len) : new byte[0];
            return new Encrypted(0, 0, body);
        }
        if (data.length < 24) throw new IOException("Short encrypted packet");
        if (!Arrays.equals(authKeyId, Arrays.copyOfRange(data, 0, 8))) throw new IOException("Unknown auth key id");
        byte[] msgKey = Arrays.copyOfRange(data, 8, 24);
        byte[][] ki = calcKey(authKey, msgKey, false);
        byte[] plain = AesIge.decrypt(ki[0], ki[1], Arrays.copyOfRange(data, 24, data.length));
        byte[] check = sha256(concat(slice(authKey, 96, 32), plain));
        if (!Arrays.equals(Arrays.copyOfRange(check, 8, 24), msgKey)) throw new IOException("msg_key mismatch");
        long msgId = Tl.getLong(plain, 16);
        int seq = Tl.getInt(plain, 24);
        int len = Tl.getInt(plain, 28);
        if (len < 0 || 32 + len > plain.length) throw new IOException("Bad encrypted message length");
        byte[] body = Arrays.copyOfRange(plain, 32, 32 + len);
        return new Encrypted(msgId, seq, body);
    }

    /** Sends an RPC request and waits for its result. Returns the raw TL result object bytes. */
    public byte[] call(byte[] request) throws IOException {
        byte[] full;
        if (!initSent) {
            full = wrapInit(request);
            initSent = true;
        } else {
            full = request;
        }
        for (int attempt = 0; attempt < 6; attempt++) {
            long msgId = nextMsgId();
            writePacket(encryptMessage(msgId, full, true));
            needResend = false;
            while (true) {
                Encrypted e = readEncrypted();
                byte[] res = dispatch(e.msgId, e.body, msgId, 0);
                if (e.msgId != 0 && (e.seqNo & 1) == 1) {
                    try {
                        sendAck(e.msgId);
                    } catch (IOException ignored) {
                    }
                }
                if (res != null) return res;
                if (needResend) break;
            }
        }
        throw new IOException("Telegram request failed after retries");
    }

    /** Reads and handles incoming messages for up to timeoutMs (used while waiting for updates). */
    public void poll(int timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!closed && !scanned) {
            InputStream input = in;
            Socket sock = socket;
            if (input == null || sock == null) return;
            try {
                if (input.available() > 0) {
                    sock.setSoTimeout(8000);
                    Encrypted e = readEncrypted();
                    dispatch(e.msgId, e.body, -1, 0);
                    continue;
                }
            } catch (SocketTimeoutException te) {
                return;
            } catch (java.net.SocketException se) {
                if (closed) return;
                throw se;
            }
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) return;
            try {
                Thread.sleep(Math.min(40, remain));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void sendAck(long msgId) throws IOException {
        byte[] b = new Tl.W().i32(Tl.MSGS_ACK).i32(Tl.VECTOR).i32(1).i64(msgId).toByteArray();
        long mid = nextMsgId();
        writePacket(encryptMessage(mid, b, false));
    }

    private void replyPong(long pingMsgId, long pingId) throws IOException {
        byte[] b = new Tl.W().i32(Tl.PONG).i64(pingMsgId).i64(pingId).toByteArray();
        long mid = nextMsgId();
        writePacket(encryptMessage(mid, b, false));
    }

    private byte[] dispatch(long outerMsgId, byte[] body, long expectId, int depth) throws IOException {
        if (depth > 4 || body.length < 4) return null;
        Tl.R r = new Tl.R(body);
        int id = r.peekId();
        log.log("MTProto <- 0x" + Integer.toHexString(id) + " (" + body.length + "B)");
        if (id == Tl.RPC_RESULT) {
            r.i32();
            long reqId = r.i64();
            byte[] inner = r.rest();
            int innerId = inner.length >= 4 ? Tl.getInt(inner, 0) : 0;
            if (innerId == Tl.RPC_ERROR) {
                Tl.R er = new Tl.R(inner);
                er.i32();
                int code = er.i32();
                String text = er.str();
                if (reqId == expectId) throw new RpcError(code, text);
                return null;
            }
            if (innerId == Tl.GZIP_PACKED) {
                Tl.R gr = new Tl.R(inner);
                gr.i32();
                inner = gunzip(gr.bytes());
            }
            return reqId == expectId ? inner : null;
        }
        if (id == Tl.MSG_CONTAINER) {
            r.i32();
            int n = r.i32();
            for (int i = 0; i < n; i++) {
                long mid = r.i64();
                r.i32();
                byte[] ib = r.bytes();
                byte[] res = dispatch(mid, ib, expectId, depth + 1);
                if (res != null) return res;
                if (needResend) return null;
            }
            return null;
        }
        if (id == Tl.GZIP_PACKED) {
            r.i32();
            return dispatch(outerMsgId, gunzip(r.bytes()), expectId, depth + 1);
        }
        if (id == Tl.NEW_SESSION_CREATED) {
            r.i32();
            r.i64();
            r.i64();
            serverSalt = r.i64();
            return null;
        }
        if (id == Tl.BAD_SERVER_SALT) {
            r.i32();
            long badId = r.i64();
            r.i32();
            r.i32();
            serverSalt = r.i64();
            log.log("MTProto: server salt updated");
            if (badId == expectId) needResend = true;
            return null;
        }
        if (id == Tl.BAD_MSG_NOTIFICATION) {
            r.i32();
            long badId = r.i64();
            r.i32();
            int code = r.i32();
            log.log("MTProto: bad msg notification " + code);
            if (code >= 16 && code <= 22) {
                timeOffset = (outerMsgId >>> 32) - System.currentTimeMillis() / 1000;
            }
            if (badId == expectId) needResend = true;
            return null;
        }
        if (id == Tl.PING) {
            r.i32();
            long pingId = r.i64();
            replyPong(outerMsgId, pingId);
            return null;
        }
        if (id == Tl.PING_DELAY_DISCONNECT) {
            r.i32();
            long pingId = r.i64();
            r.i32();
            replyPong(outerMsgId, pingId);
            return null;
        }
        if (id == Tl.MSGS_ACK) return null;
        if (id == Tl.UPDATE_LOGIN_TOKEN) {
            scanned = true;
            return null;
        }
        if (containsBytes(body, UPDATE_LOGIN_TOKEN_LE)) {
            scanned = true;
        }
        return null;
    }

    // ---------- crypto helpers ----------

    static byte[][] calcKey(byte[] authKey, byte[] msgKey, boolean client) throws IOException {
        int x = client ? 0 : 8;
        byte[] sha256a = sha256(concat(msgKey, slice(authKey, x, 36)));
        byte[] sha256b = sha256(concat(slice(authKey, x + 40, 36), msgKey));
        byte[] key = concat(slice(sha256a, 0, 8), slice(sha256b, 8, 16), slice(sha256a, 24, 8));
        byte[] iv = concat(slice(sha256b, 0, 8), slice(sha256a, 8, 16), slice(sha256b, 24, 8));
        return new byte[][]{key, iv};
    }

    /** Pollard-Brent factorization for the 63-bit semiprime Telegram sends in resPQ. */
    static BigInteger[] factorize(BigInteger n) throws IOException {
        if (n.testBit(0)) {
            int[] small = {3, 5, 7, 11, 13, 17, 19, 23, 29, 31, 37, 41, 43, 47, 53, 59, 61, 67, 71, 73, 79, 83, 89, 97,
                    101, 103, 107, 109, 113, 127, 131, 137, 139, 149, 151, 157, 163, 167, 173, 179, 181, 191, 193, 197, 199};
            for (int sp : small) {
                BigInteger p = BigInteger.valueOf(sp);
                if (n.mod(p).signum() == 0) return new BigInteger[]{p, n.divide(p)};
            }
            for (int c = 1; c < 80; c++) {
                BigInteger cc = BigInteger.valueOf(c);
                BigInteger y = BigInteger.valueOf(2 + c);
                BigInteger g = BigInteger.ONE;
                BigInteger x = BigInteger.ZERO;
                BigInteger ys = BigInteger.ZERO;
                BigInteger q = BigInteger.ONE;
                long r = 1;
                while (g.equals(BigInteger.ONE) && r < (1L << 42)) {
                    x = y;
                    for (long i = 0; i < r; i++) y = y.multiply(y).add(cc).mod(n);
                    long k = 0;
                    while (k < r && g.equals(BigInteger.ONE)) {
                        ys = y;
                        long lim = Math.min(128, r - k);
                        for (long i = 0; i < lim; i++) {
                            y = y.multiply(y).add(cc).mod(n);
                            BigInteger diff = x.subtract(y).abs();
                            if (diff.signum() != 0) q = q.multiply(diff).mod(n);
                        }
                        g = q.gcd(n);
                        k += lim;
                    }
                    r <<= 1;
                }
                if (g.equals(n)) {
                    do {
                        ys = ys.multiply(ys).add(cc).mod(n);
                        g = x.subtract(ys).abs().gcd(n);
                    } while (g.equals(BigInteger.ONE));
                }
                if (!g.equals(BigInteger.ONE) && !g.equals(n)) return new BigInteger[]{g, n.divide(g)};
            }
        }
        throw new IOException("Could not factorize pq");
    }

    static byte[] toBigEndian(BigInteger v) {
        byte[] b = v.toByteArray();
        if (b.length > 1 && b[0] == 0) return Arrays.copyOfRange(b, 1, b.length);
        return b;
    }

    static byte[] toFixedBigEndian(BigInteger v, int len) {
        byte[] minimal = toBigEndian(v);
        if (minimal.length == len) return minimal;
        if (minimal.length > len) return Arrays.copyOfRange(minimal, minimal.length - len, minimal.length);
        byte[] out = new byte[len];
        System.arraycopy(minimal, 0, out, len - minimal.length, minimal.length);
        return out;
    }

    static byte[] sha1(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] slice(byte[] src, int off, int len) {
        return Arrays.copyOfRange(src, off, off + len);
    }

    static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    static byte[] xor(byte[] a, byte[] b) {
        byte[] out = new byte[Math.min(a.length, b.length)];
        for (int i = 0; i < out.length; i++) out[i] = (byte) (a[i] ^ b[i]);
        return out;
    }

    static int mod(int a, int b) {
        int r = a % b;
        return r < 0 ? r + b : r;
    }

    private byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        rnd.nextBytes(b);
        return b;
    }

    static byte[] gunzip(byte[] packed) throws IOException {
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(packed))) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            while ((r = gz.read(buf)) > 0) bos.write(buf, 0, r);
            return bos.toByteArray();
        }
    }

    static boolean containsBytes(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }
}
