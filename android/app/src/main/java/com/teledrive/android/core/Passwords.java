package com.teledrive.android.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/** Password helpers: PBKDF2 for FTP, NT hash + NTLMv2 verification for SMB. Pure Java, no Android deps. */
public final class Passwords {

    public static final int ITERATIONS = 12000;
    private static final SecureRandom RND = new SecureRandom();

    private Passwords() { }

    public static String makeSalt() {
        byte[] b = new byte[16];
        RND.nextBytes(b);
        return hex(b);
    }

    public static String pbkdf2(String password, String saltHex) {
        try {
            byte[] salt = unhex(saltHex);
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256);
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return hex(f.generateSecret(spec).getEncoded());
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 unavailable", e);
        }
    }

    public static boolean verify(String password, String saltHex, String hashHex) {
        if (password == null || saltHex == null || hashHex == null) return false;
        try {
            return constantTimeEquals(unhex(pbkdf2(password, saltHex)), unhex(hashHex));
        } catch (Exception e) {
            return false;
        }
    }

    /** NT hash = MD4(UTF-16LE(password)). Required to check SMB NTLMv2 responses. */
    public static String ntHash(String password) {
        byte[] utf16 = (password == null ? "" : password).getBytes(StandardCharsets.UTF_16LE);
        return hex(md4(utf16));
    }

    /**
     * Verifies an NTLMv2 NTChallengeResponse (16-byte NTProofStr + client blob).
     * NTOWFv2 = HMAC_MD5(NT hash, UTF-16LE(UPPER(user) + domain)), then
     * NTProofStr = HMAC_MD5(NTOWFv2, serverChallenge + blob). NTLMv1 (24-byte) is rejected.
     */
    public static boolean verifyNtlmV2(String ntHashHex, String user, String domain, byte[] serverChallenge, byte[] ntResponse) {
        if (ntHashHex == null || serverChallenge == null || ntResponse == null) return false;
        if (ntResponse.length < 16 + 28) return false; // NTLMv2 has a proof + at least the 28-byte blob header
        try {
            byte[] ntHash = unhex(ntHashHex);
            String identity = (user == null ? "" : user.toUpperCase(java.util.Locale.US)) + (domain == null ? "" : domain);
            Mac k = Mac.getInstance("HmacMD5");
            k.init(new SecretKeySpec(ntHash, "HmacMD5"));
            byte[] responseKey = k.doFinal(identity.getBytes(StandardCharsets.UTF_16LE));
            byte[] proof = Arrays.copyOfRange(ntResponse, 0, 16);
            byte[] blob = Arrays.copyOfRange(ntResponse, 16, ntResponse.length);
            Mac mac = Mac.getInstance("HmacMD5");
            mac.init(new SecretKeySpec(responseKey, "HmacMD5"));
            mac.update(serverChallenge);
            mac.update(blob);
            byte[] expected = mac.doFinal();
            return constantTimeEquals(proof, expected);
        } catch (Exception e) {
            return false;
        }
    }

    public static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
        return sb.toString();
    }

    public static byte[] unhex(String s) {
        if (s == null) return new byte[0];
        int n = s.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) return false;
        int d = 0;
        for (int i = 0; i < a.length; i++) d |= a[i] ^ b[i];
        return d == 0;
    }

    public static byte[] md4(byte[] msg) {
        int len = msg.length;
        int paddedLen = ((len + 8) / 64 + 1) * 64;
        byte[] p = new byte[paddedLen];
        System.arraycopy(msg, 0, p, 0, len);
        p[len] = (byte) 0x80;
        long bitLen = (long) len * 8;
        for (int i = 0; i < 8; i++) p[paddedLen - 8 + i] = (byte) (bitLen >>> (8 * i));
        int a = 0x67452301, b = 0xefcdab89, c = 0x98badcfe, d = 0x10325476;
        int[] x = new int[16];
        int[] k2 = {0, 4, 8, 12, 1, 5, 9, 13, 2, 6, 10, 14, 3, 7, 11, 15};
        int[] k3 = {0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15};
        for (int off = 0; off < paddedLen; off += 64) {
            for (int i = 0; i < 16; i++) {
                int j = off + i * 4;
                x[i] = (p[j] & 0xff) | ((p[j + 1] & 0xff) << 8) | ((p[j + 2] & 0xff) << 16) | ((p[j + 3] & 0xff) << 24);
            }
            int aa = a, bb = b, cc = c, dd = d;
            // round 1
            for (int i = 0; i < 16; i++) {
                int k = i;
                switch (i % 4) {
                    case 0: a = rotl(a + ((b & c) | (~b & d)) + x[k], 3); break;
                    case 1: d = rotl(d + ((a & b) | (~a & c)) + x[k], 7); break;
                    case 2: c = rotl(c + ((d & a) | (~d & b)) + x[k], 11); break;
                    default: b = rotl(b + ((c & d) | (~c & a)) + x[k], 19); break;
                }
            }
            // round 2
            for (int i = 0; i < 16; i++) {
                int k = k2[i];
                switch (i % 4) {
                    case 0: a = rotl(a + ((b & c) | (b & d) | (c & d)) + x[k] + 0x5a827999, 3); break;
                    case 1: d = rotl(d + ((a & b) | (a & c) | (b & c)) + x[k] + 0x5a827999, 5); break;
                    case 2: c = rotl(c + ((d & a) | (d & b) | (a & b)) + x[k] + 0x5a827999, 9); break;
                    default: b = rotl(b + ((c & d) | (c & a) | (d & a)) + x[k] + 0x5a827999, 13); break;
                }
            }
            // round 3
            for (int i = 0; i < 16; i++) {
                int k = k3[i];
                switch (i % 4) {
                    case 0: a = rotl(a + (b ^ c ^ d) + x[k] + 0x6ed9eba1, 3); break;
                    case 1: d = rotl(d + (a ^ b ^ c) + x[k] + 0x6ed9eba1, 9); break;
                    case 2: c = rotl(c + (d ^ a ^ b) + x[k] + 0x6ed9eba1, 11); break;
                    default: b = rotl(b + (c ^ d ^ a) + x[k] + 0x6ed9eba1, 15); break;
                }
            }
            a += aa; b += bb; c += cc; d += dd;
        }
        byte[] out = new byte[16];
        putLE(out, 0, a);
        putLE(out, 4, b);
        putLE(out, 8, c);
        putLE(out, 12, d);
        return out;
    }

    private static int rotl(int v, int s) { return (v << s) | (v >>> (32 - s)); }

    private static void putLE(byte[] out, int off, int v) {
        out[off] = (byte) v;
        out[off + 1] = (byte) (v >>> 8);
        out[off + 2] = (byte) (v >>> 16);
        out[off + 3] = (byte) (v >>> 24);
    }
}
