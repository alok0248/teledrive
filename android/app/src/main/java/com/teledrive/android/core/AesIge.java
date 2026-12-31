package com.teledrive.android.core;

import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256 in Infinite Garble Extension (IGE) mode, as used by Telegram MTProto.
 * IV is 32 bytes: first half is the "previous ciphertext" block, second half the
 * "previous plaintext" block.
 */
public final class AesIge {
    private AesIge() { }

    public static byte[] encrypt(byte[] key, byte[] iv, byte[] data) {
        try {
            if (iv.length != 32) throw new IllegalArgumentException("IGE IV must be 32 bytes");
            if ((data.length & 15) != 0) throw new IllegalArgumentException("IGE data must be a multiple of 16 bytes");
            Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            byte[] out = new byte[data.length];
            byte[] prevC = Arrays.copyOfRange(iv, 0, 16);
            byte[] prevM = Arrays.copyOfRange(iv, 16, 32);
            byte[] x = new byte[16];
            for (int off = 0; off < data.length; off += 16) {
                for (int i = 0; i < 16; i++) x[i] = (byte) (data[off + i] ^ prevC[i]);
                byte[] e = c.doFinal(x);
                for (int i = 0; i < 16; i++) out[off + i] = (byte) (e[i] ^ prevM[i]);
                prevM = Arrays.copyOfRange(data, off, off + 16);
                prevC = Arrays.copyOfRange(out, off, off + 16);
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("AES-IGE encrypt failed: " + e.getMessage(), e);
        }
    }

    public static byte[] decrypt(byte[] key, byte[] iv, byte[] data) {
        try {
            if (iv.length != 32) throw new IllegalArgumentException("IGE IV must be 32 bytes");
            if ((data.length & 15) != 0) throw new IllegalArgumentException("IGE data must be a multiple of 16 bytes");
            Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
            byte[] out = new byte[data.length];
            byte[] prevC = Arrays.copyOfRange(iv, 0, 16);
            byte[] prevM = Arrays.copyOfRange(iv, 16, 32);
            byte[] x = new byte[16];
            for (int off = 0; off < data.length; off += 16) {
                for (int i = 0; i < 16; i++) x[i] = (byte) (data[off + i] ^ prevM[i]);
                byte[] d = c.doFinal(x);
                for (int i = 0; i < 16; i++) out[off + i] = (byte) (d[i] ^ prevC[i]);
                prevC = Arrays.copyOfRange(data, off, off + 16);
                prevM = Arrays.copyOfRange(out, off, off + 16);
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("AES-IGE decrypt failed: " + e.getMessage(), e);
        }
    }
}
