package com.teledrive.android.core;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Telegram QR-code login ("Link Desktop Device") implemented in pure Java on top of {@link MtProto}.
 *
 * Flow: auth.exportLoginToken -> show tg://login?token=... as QR -> user scans it with Telegram ->
 * server sends updateLoginToken -> exportLoginToken again -> loginTokenSuccess (or
 * loginTokenMigrateTo another DC, or SESSION_PASSWORD_NEEDED which is completed with the
 * 2FA SRP password check).
 */
public class TgQrLogin {

    /** Telegram API layer used by this client (matches the TL constructors we serialize). */
    public static final int LAYER = 198;

    public static class Account {
        public long userId;
        public String firstName = "";
        public String lastName = "";
        public String username = "";
        public String phone = "";
        public int dcId;
        public String host = "";
        public int port;
        public byte[] authKey;
        public long linkedAt;

        public String displayName() {
            String n = (firstName + " " + lastName).trim();
            if (n.isEmpty()) n = username.isEmpty() ? ("user " + userId) : ("@" + username);
            return n;
        }
    }

    public interface Listener {
        void onStatus(String text);

        /** A fresh login token is ready: render this URL as a QR code. expires is unix seconds. */
        void onQr(String url, int expires);

        /** The user scanned the QR; the login is waiting for confirmation in Telegram. */
        void onScanned();

        /** Two-step verification is enabled: ask the user for the password and call submitPassword(). */
        void onPasswordNeeded(String hint);

        void onLinked(Account account);

        void onError(String message);
    }

    public interface Log {
        void log(String msg);
    }

    /** Fallback addresses used before Telegram's own dcOptions (help.getConfig) are known. */
    private static final Map<Integer, String[]> DC_DEFAULTS = new HashMap<>();
    private static final int PORT = 443;
    private static final int DEFAULT_DC = 4;
    private static final int HELP_GET_CONFIG = 0xc4f9186b;
    private static final int CONFIG_TL = 0xcc1a241e;
    private static final int DC_OPTION_TL = 0x18b7a10d;

    static {
        DC_DEFAULTS.put(1, new String[]{"149.154.175.50", "149.154.175.53"});
        DC_DEFAULTS.put(2, new String[]{"149.154.167.51", "149.154.167.50"});
        DC_DEFAULTS.put(3, new String[]{"149.154.175.100"});
        DC_DEFAULTS.put(4, new String[]{"149.154.167.91"});
        DC_DEFAULTS.put(5, new String[]{"91.108.56.130", "149.154.171.5"});
    }

    private static final class Result {
        static final int LOGIN_TOKEN = 1;
        static final int MIGRATE = 2;
        static final int SUCCESS = 3;
        static final int NEED_PASSWORD = 4;

        int type;
        byte[] token;
        int expires;
        int dcId;
        Account account;

        Result(int type) {
            this.type = type;
        }

        static Result needPassword() {
            return new Result(NEED_PASSWORD);
        }
    }

    private final String apiHash;
    private final int apiIdInt;
    private final Listener listener;
    private final Log log;
    private final Object lock = new Object();
    private final Map<Integer, java.util.List<String>> dcOptions = new HashMap<>();

    private String deviceModel = "TeleDrive Android";
    private String systemVersion = "1.0";
    private String appVersion = "0.1.0";

    private volatile boolean cancelled;
    private volatile MtProto conn;
    private volatile String pendingPassword;
    private volatile boolean passwordSubmitted;
    private Thread thread;

    private int dcId;
    private String host;
    private int port;

    public TgQrLogin(String apiId, String apiHash, Listener listener, Log log) {
        this.apiIdInt = Integer.parseInt(apiId.trim());
        this.apiHash = apiHash.trim();
        this.listener = listener;
        this.log = log == null ? s -> { } : log;
    }

    public void setClientInfo(String deviceModel, String systemVersion, String appVersion) {
        if (deviceModel != null && !deviceModel.isEmpty()) this.deviceModel = deviceModel;
        if (systemVersion != null && !systemVersion.isEmpty()) this.systemVersion = systemVersion;
        if (appVersion != null && !appVersion.isEmpty()) this.appVersion = appVersion;
    }

    public void start() {
        thread = new Thread(this::run, "tg-qr-login");
        thread.setDaemon(true);
        thread.start();
    }

    /** Supplies the 2FA password after {@link Listener#onPasswordNeeded(String)}. */
    public void submitPassword(String password) {
        synchronized (lock) {
            pendingPassword = password == null ? "" : password;
            passwordSubmitted = true;
            lock.notifyAll();
        }
    }

    public void cancel() {
        cancelled = true;
        synchronized (lock) {
            lock.notifyAll();
        }
        closeConn();
    }

    // ---------- main loop ----------

    private void run() {
        try {
            connect(DEFAULT_DC);
            flow();
        } catch (MtProto.RpcError e) {
            log.log("Telegram login RPC error: " + e.code + " " + e.text);
            if (!cancelled) listener.onError(describeRpcError(e));
        } catch (Exception e) {
            log.log("Telegram login failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            logStackTrace(e);
            if (!cancelled) listener.onError(describeIo(e));
        } finally {
            closeConn();
        }
    }

    private void logStackTrace(Throwable e) {
        StringBuilder sb = new StringBuilder();
        StackTraceElement[] st = e.getStackTrace();
        for (int i = 0; i < st.length && i < 6; i++) {
            sb.append("\n  at ").append(st[i].toString());
        }
        log.log("TG stack:" + sb);
    }

    private static String resultName(int type) {
        switch (type) {
            case Result.LOGIN_TOKEN: return "loginToken";
            case Result.MIGRATE: return "loginTokenMigrateTo";
            case Result.SUCCESS: return "loginTokenSuccess";
            case Result.NEED_PASSWORD: return "SESSION_PASSWORD_NEEDED";
            default: return "?" + type;
        }
    }

    private void flow() throws Exception {
        while (!cancelled) {
            Result r = exportLoginToken();
            log.log("Telegram exportLoginToken -> " + resultName(r.type));
            if (r.type == Result.LOGIN_TOKEN) {
                showQr(r);
                waitForScan(r.expires);
            } else if (r.type == Result.MIGRATE) {
                log.log("Telegram login: switching to DC" + r.dcId);
                connect(r.dcId);
                Result ir = importLoginToken(r.token);
                log.log("Telegram importLoginToken -> " + resultName(ir.type));
                if (ir.type == Result.LOGIN_TOKEN) {
                    showQr(ir);
                    waitForScan(ir.expires);
                } else if (ir.type == Result.SUCCESS) {
                    listener.onLinked(ir.account);
                    return;
                } else if (ir.type == Result.NEED_PASSWORD) {
                    if (doPassword()) return;
                }
            } else if (r.type == Result.SUCCESS) {
                listener.onLinked(r.account);
                return;
            } else if (r.type == Result.NEED_PASSWORD) {
                if (doPassword()) return;
            }
        }
    }

    private void connect(int dc) throws IOException {
        // Ask the current connection for Telegram's real DC address list before dropping it.
        if (conn != null && conn.hasAuthKey()) loadDcOptions();
        closeConn();
        java.util.List<String> candidates = new ArrayList<>();
        synchronized (dcOptions) {
            java.util.List<String> known = dcOptions.get(dc);
            if (known != null) candidates.addAll(known);
        }
        String[] defaults = DC_DEFAULTS.get(dc);
        if (defaults != null) {
            for (String d : defaults) if (!candidates.contains(d)) candidates.add(d);
        }
        if (candidates.isEmpty()) throw new IOException("Unknown Telegram data center " + dc);

        IOException last = null;
        for (int round = 0; round < 2 && !cancelled; round++) {
            for (String hp : candidates) {
                if (cancelled) break;
                String ip = hp;
                int p = PORT;
                int colon = hp.lastIndexOf(':');
                if (colon > 0) {
                    ip = hp.substring(0, colon);
                    try { p = Integer.parseInt(hp.substring(colon + 1)); } catch (Exception ignored) { p = PORT; }
                }
                listener.onStatus("Connecting to Telegram (DC" + dc + ")…");
                MtProto c = new MtProto(msg -> log.log(msg));
                c.setClientInfo(apiIdInt, deviceModel, systemVersion, appVersion, "en", "en");
                conn = c;
                try {
                    c.connectTcp(ip, p, 10000);
                    listener.onStatus("Creating encrypted session…");
                    c.generateAuthKey();
                    dcId = dc;
                    host = ip;
                    port = p;
                    return;
                } catch (IOException e) {
                    last = e;
                    c.close();
                    conn = null;
                    log.log("Telegram: DC" + dc + " " + ip + " failed: " + describeIo(e));
                }
            }
        }
        throw last != null ? last : new IOException("Cannot reach Telegram");
    }

    /** Parses help.getConfig().dc_options so we connect to Telegram's current DC addresses. */
    private void loadDcOptions() {
        try {
            byte[] resp = conn.call(new Tl.W().i32(HELP_GET_CONFIG).toByteArray());
            Tl.R r = new Tl.R(resp);
            if (r.i32() != CONFIG_TL) {
                log.log("Telegram: unexpected config object");
                return;
            }
            r.i32(); // flags
            r.i32(); // date
            r.i32(); // expires
            r.i32(); // test_mode (Bool constructor)
            r.i32(); // this_dc
            int vec = r.i32();
            if (vec != Tl.VECTOR) return;
            int count = r.i32();
            Map<Integer, java.util.List<String>> found = new HashMap<>();
            for (int i = 0; i < count; i++) {
                int opt = r.i32();
                if (opt != DC_OPTION_TL) break;
                int oflags = r.i32();
                int id = r.i32();
                String ip = r.str();
                int p = r.i32();
                if ((oflags & (1 << 10)) != 0) r.bytes(); // secret
                boolean ipv6 = (oflags & 1) != 0;
                boolean mediaOnly = (oflags & 2) != 0;
                boolean cdn = (oflags & 8) != 0;
                if (ipv6 || mediaOnly || cdn) continue;
                java.util.List<String> list = found.get(id);
                if (list == null) {
                    list = new ArrayList<>();
                    found.put(id, list);
                }
                String hp = ip + ":" + p;
                if (!list.contains(hp)) list.add(hp);
            }
            synchronized (dcOptions) {
                dcOptions.clear();
                dcOptions.putAll(found);
            }
            log.log("Telegram: got " + count + " DC options from config");
        } catch (Exception e) {
            log.log("Telegram: could not load DC options: " + describeIo(e));
        }
    }

    private void closeConn() {
        MtProto c = conn;
        conn = null;
        if (c != null) c.close();
    }

    private void showQr(Result r) {
        String url = "tg://login?token=" + Base64.getUrlEncoder().withoutPadding().encodeToString(r.token);
        listener.onQr(url, r.expires);
    }

    private void waitForScan(int expires) throws IOException {
        MtProto c = conn;
        if (c == null) return;
        long now = System.currentTimeMillis() + c.timeOffset() * 1000L;
        long expiresMs = expires * 1000L;
        if (expiresMs < now - 3600_000L) {
            // Some servers send the lifetime in seconds instead of a unix timestamp.
            expiresMs = now + expiresMs;
        }
        while (!cancelled) {
            // NOTE: never clear the scan flag blindly here — an updateLoginToken push may have
            // arrived while the previous request was in flight and must still be acted upon.
            if (c.isScanned()) {
                c.clearScanned();
                log.log("Telegram: QR accepted (updateLoginToken)");
                listener.onScanned();
                return;
            }
            long remain = expiresMs - (System.currentTimeMillis() + c.timeOffset() * 1000L) - 1500L;
            if (remain <= 0) {
                log.log("Telegram: login token expired, requesting a new QR");
                return;
            }
            c.poll((int) Math.min(remain, 600));
        }
    }

    // ---------- login token RPCs ----------

    private Result exportLoginToken() throws IOException {
        byte[] req = new Tl.W().i32(Tl.AUTH_EXPORT_LOGIN_TOKEN)
                .i32(apiIdInt).str(apiHash).vectorLongEmpty().toByteArray();
        try {
            return parseLoginResult(conn.call(req));
        } catch (MtProto.RpcError e) {
            if ("SESSION_PASSWORD_NEEDED".equals(e.text)) return Result.needPassword();
            throw e;
        }
    }

    private Result importLoginToken(byte[] token) throws IOException {
        byte[] req = new Tl.W().i32(Tl.AUTH_IMPORT_LOGIN_TOKEN).bytes(token).toByteArray();
        try {
            return parseLoginResult(conn.call(req));
        } catch (MtProto.RpcError e) {
            if ("SESSION_PASSWORD_NEEDED".equals(e.text)) return Result.needPassword();
            throw e;
        }
    }

    private Result parseLoginResult(byte[] obj) throws IOException {
        Tl.R r = new Tl.R(obj);
        int id = r.i32();
        if (id == Tl.AUTH_LOGIN_TOKEN) {
            Result res = new Result(Result.LOGIN_TOKEN);
            res.expires = r.i32();
            res.token = r.bytes();
            return res;
        }
        if (id == Tl.AUTH_LOGIN_TOKEN_MIGRATE_TO) {
            Result res = new Result(Result.MIGRATE);
            res.dcId = r.i32();
            res.token = r.bytes();
            return res;
        }
        if (id == Tl.AUTH_LOGIN_TOKEN_SUCCESS) {
            Result res = new Result(Result.SUCCESS);
            res.account = parseAuthorization(r);
            return res;
        }
        throw new IOException("Unexpected Telegram login response 0x" + Integer.toHexString(id));
    }

    private Account parseAuthorization(Tl.R r) throws IOException {
        int id = r.i32();
        if (id != Tl.AUTH_AUTHORIZATION) throw new IOException("Unexpected Telegram authorization 0x" + Integer.toHexString(id));
        int flags = r.i32();
        if ((flags & 2) != 0) r.i32();
        if ((flags & 1) != 0) r.i32();
        if ((flags & 4) != 0) r.bytes();
        int userId = r.i32();
        if (userId != Tl.USER) throw new IOException("Unexpected Telegram user object 0x" + Integer.toHexString(userId));
        int uflags = r.i32();
        r.i32(); // flags2
        Account a = new Account();
        a.userId = r.i64();
        if ((uflags & 1) != 0) r.i64(); // access_hash
        if ((uflags & 2) != 0) a.firstName = r.str();
        if ((uflags & 4) != 0) a.lastName = r.str();
        if ((uflags & 8) != 0) a.username = r.str();
        if ((uflags & 16) != 0) a.phone = r.str();
        a.dcId = dcId;
        a.host = host;
        a.port = port;
        a.authKey = conn.authKey();
        a.linkedAt = System.currentTimeMillis();
        log.log("Telegram: authorization parsed user id=" + a.userId + " name=" + a.firstName + " @" + a.username + " dc=" + dcId);
        return a;
    }

    // ---------- two-step verification (SRP) ----------

    private static final class PasswordInfo {
        byte[] salt1;
        byte[] salt2;
        byte[] p;
        byte[] srpB;
        int g;
        long srpId;
        String hint;
    }

    private PasswordInfo passwordInfo() throws IOException {
        byte[] resp = conn.call(new Tl.W().i32(Tl.ACCOUNT_GET_PASSWORD).toByteArray());
        Tl.R r = new Tl.R(resp);
        if (r.i32() != Tl.ACCOUNT_PASSWORD) throw new IOException("Unexpected account.getPassword response");
        int flags = r.i32();
        if ((flags & 4) == 0) throw new IOException("Account has no 2FA password");
        PasswordInfo pi = new PasswordInfo();
        int algoId = r.i32();
        if (algoId != Tl.PASSWORD_KDF_MOD_POW) throw new IOException("Unsupported Telegram password KDF 0x" + Integer.toHexString(algoId));
        pi.salt1 = r.bytes();
        pi.salt2 = r.bytes();
        pi.g = r.i32();
        pi.p = r.bytes();
        pi.srpB = r.bytes();
        pi.srpId = r.i64();
        if ((flags & 8) != 0) pi.hint = r.str();
        return pi;
    }

    /** Returns true when the login completed (account linked). */
    private boolean doPassword() throws Exception {
        log.log("Telegram 2FA: password required");
        while (!cancelled) {
            String hint = null;
            try {
                PasswordInfo hpi = passwordInfo();
                hint = hpi.hint;
                log.log("Telegram 2FA: got SRP params (g=" + hpi.g + ", p=" + hpi.p.length + "B, srpId=" + hpi.srpId + ", hint=" + hint + ")");
            } catch (MtProto.RpcError e) {
                log.log("Telegram 2FA getPassword RPC error: " + e.text);
            }
            synchronized (lock) {
                passwordSubmitted = false;
                pendingPassword = null;
            }
            listener.onPasswordNeeded(hint);
            String pw;
            synchronized (lock) {
                while (!passwordSubmitted && !cancelled) lock.wait(500);
                if (cancelled) return false;
                pw = pendingPassword;
            }
            if (pw == null) continue;
            log.log("Telegram 2FA: submitting password (" + pw.length() + " chars)");
            try {
                Account a = checkPassword(pw);
                if (a != null) {
                    log.log("Telegram 2FA: password accepted, user=" + a.userId + " @" + a.username);
                    listener.onLinked(a);
                    return true;
                }
            } catch (MtProto.RpcError e) {
                log.log("Telegram 2FA checkPassword RPC error: " + e.code + " " + e.text);
                if ("PASSWORD_HASH_INVALID".equals(e.text) || "SRP_ID_INVALID".equals(e.text) || "SRP_MODULUS_UNKNOWN".equals(e.text)) {
                    listener.onStatus("Wrong 2FA password — try again");
                    continue;
                }
                throw e;
            }
        }
        return false;
    }

    private Account checkPassword(String password) throws Exception {
        PasswordInfo pi = passwordInfo();
        byte[] pw = password.getBytes(StandardCharsets.UTF_8);
        byte[] hash1 = MtProto.sha256(MtProto.concat(pi.salt1, pw, pi.salt1));
        byte[] hash2 = MtProto.sha256(MtProto.concat(pi.salt2, hash1, pi.salt2));
        byte[] hash3 = pbkdf2HmacSha512(hash2, pi.salt1, 100000, 64);
        byte[] xBytes = MtProto.sha256(MtProto.concat(pi.salt2, hash3, pi.salt2));

        BigInteger p = new BigInteger(1, pi.p);
        BigInteger g = BigInteger.valueOf(pi.g);
        BigInteger x = new BigInteger(1, xBytes);
        BigInteger B = new BigInteger(1, pi.srpB);
        byte[] pForHash = padLeft(pi.p, 256);
        byte[] gForHash = MtProto.toFixedBigEndian(g, 256);
        byte[] bForHash = padLeft(pi.srpB, 256);
        BigInteger gX = g.modPow(x, p);
        BigInteger k = new BigInteger(1, MtProto.sha256(MtProto.concat(pForHash, gForHash)));
        BigInteger kgX = k.multiply(gX).mod(p);

        BigInteger a, A, u;
        byte[] aForHash;
        byte[] random = new byte[256];
        java.security.SecureRandom sr = new java.security.SecureRandom();
        while (true) {
            sr.nextBytes(random);
            a = new BigInteger(1, random);
            A = g.modPow(a, p);
            if (!isGoodModExpFirst(A, p)) continue;
            aForHash = MtProto.toFixedBigEndian(A, 256);
            u = new BigInteger(1, MtProto.sha256(MtProto.concat(aForHash, bForHash)));
            if (u.signum() > 0) break;
        }
        BigInteger gB = B.subtract(kgX).mod(p);
        if (!isGoodModExpFirst(gB, p)) throw new IOException("Bad SRP value from Telegram");
        BigInteger S = gB.modPow(a.add(u.multiply(x)), p);
        byte[] kS = MtProto.sha256(MtProto.toFixedBigEndian(S, 256));
        byte[] pSha = MtProto.sha256(pForHash);
        byte[] gSha = MtProto.sha256(gForHash);
        byte[] salt1Sha = MtProto.sha256(pi.salt1);
        byte[] salt2Sha = MtProto.sha256(pi.salt2);
        byte[] m1 = MtProto.sha256(MtProto.concat(MtProto.xor(pSha, gSha), salt1Sha, salt2Sha, aForHash, bForHash, kS));

        byte[] req = new Tl.W().i32(Tl.AUTH_CHECK_PASSWORD).i32(Tl.INPUT_CHECK_PASSWORD_SRP)
                .i64(pi.srpId).bytes(aForHash).bytes(m1).toByteArray();
        log.log("Telegram 2FA: sending SRP check (srpId=" + pi.srpId + ", A=" + aForHash.length + "B, M1=" + m1.length + "B)");
        byte[] resp = conn.call(req);
        Tl.R r = new Tl.R(resp);
        int id = r.i32();
        log.log("Telegram 2FA: checkPassword response 0x" + Integer.toHexString(id));
        if (id != Tl.AUTH_AUTHORIZATION) throw new IOException("Unexpected response to auth.checkPassword 0x" + Integer.toHexString(id));
        r.pos = 0; // parseAuthorization() reads the constructor id itself
        return parseAuthorization(r);
    }

    private static boolean isGoodModExpFirst(BigInteger modexp, BigInteger prime) {
        BigInteger diff = prime.subtract(modexp);
        int minBits = 2048 - 64;
        return diff.signum() >= 0 && diff.bitLength() >= minBits && modexp.bitLength() >= minBits
                && (modexp.bitLength() + 7) / 8 <= 256;
    }

    private static byte[] padLeft(byte[] b, int len) {
        if (b.length >= len) return b.length == len ? b : MtProto.slice(b, b.length - len, len);
        byte[] out = new byte[len];
        System.arraycopy(b, 0, out, len - b.length, b.length);
        return out;
    }

    private static byte[] pbkdf2HmacSha512(byte[] password, byte[] salt, int iterations, int dkLen) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(password, "HmacSHA512"));
        int hLen = 64;
        int blocks = (dkLen + hLen - 1) / hLen;
        byte[] out = new byte[blocks * hLen];
        for (int block = 1; block <= blocks; block++) {
            mac.update(salt);
            mac.update(new byte[]{(byte) (block >> 24), (byte) (block >> 16), (byte) (block >> 8), (byte) block});
            byte[] u = mac.doFinal();
            byte[] t = u.clone();
            for (int i = 1; i < iterations; i++) {
                u = mac.doFinal(u);
                for (int j = 0; j < t.length; j++) t[j] ^= u[j];
            }
            System.arraycopy(t, 0, out, (block - 1) * hLen, hLen);
        }
        return MtProto.slice(out, 0, dkLen);
    }

    // ---------- error helpers ----------

    private static String describeRpcError(MtProto.RpcError e) {
        if (e.text.startsWith("FLOOD_WAIT_")) return "Telegram asks to wait (" + e.text.replace("FLOOD_WAIT_", "") + "s) — try again later";
        if ("API_ID_INVALID".equals(e.text) || "API_ID_PUBLISHED_FLOOD".equals(e.text)) return "Telegram rejected api_id/api_hash (" + e.text + ")";
        if ("API_ID_PUBLISHED_FLOOD".equals(e.text)) return "This api_id is flooded; try again later";
        return "Telegram error " + e.code + ": " + e.text;
    }

    private static String describeIo(Exception e) {
        String m = e.getMessage();
        if (e instanceof java.net.SocketTimeoutException) return "Connection to Telegram timed out";
        if (e instanceof java.net.ConnectException) return "Cannot reach Telegram — check the internet connection";
        if (e instanceof java.net.UnknownHostException) return "Cannot resolve Telegram address";
        if (m == null || m.isEmpty()) return e.getClass().getSimpleName();
        return m;
    }
}
