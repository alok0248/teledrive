package com.teledrive.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Encrypted storage for credentials, connection profiles and API keys.
 * Values are AES-256-GCM encrypted with a key held in the Android Keystore
 * (hardware-backed where available) and stored as base64 in private SharedPreferences.
 */
public class SecureStore {

    private static final String PREFS = "teledrive_secure";
    private static final String KEY_ALIAS = "teledrive_master_key";
    private static final String TRANSFORM = "AES/GCM/NoPadding";

    private final SharedPreferences prefs;

    public SecureStore(Context ctx) {
        this.prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    public synchronized void save(String name, String value) {
        try {
            if (value == null) { prefs.edit().remove(name).apply(); return; }
            Cipher c = Cipher.getInstance(TRANSFORM);
            c.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = c.getIV();
            byte[] ct = c.doFinal(value.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[1 + iv.length + ct.length];
            out[0] = (byte) iv.length;
            System.arraycopy(iv, 0, out, 1, iv.length);
            System.arraycopy(ct, 0, out, 1 + iv.length, ct.length);
            prefs.edit().putString(name, Base64.encodeToString(out, Base64.NO_WRAP)).apply();
        } catch (Exception e) {
            // keep a graceful failure: do not store plaintext
        }
    }

    public synchronized String load(String name) {
        String b64 = prefs.getString(name, null);
        if (b64 == null) return null;
        try {
            byte[] raw = Base64.decode(b64, Base64.NO_WRAP);
            if (raw.length < 13) return null;
            int ivLen = raw[0] & 0xff;
            byte[] iv = new byte[ivLen];
            System.arraycopy(raw, 1, iv, 0, ivLen);
            byte[] ct = new byte[raw.length - 1 - ivLen];
            System.arraycopy(raw, 1 + ivLen, ct, 0, ct.length);
            Cipher c = Cipher.getInstance(TRANSFORM);
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            return new String(c.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    public synchronized void remove(String name) {
        prefs.edit().remove(name).apply();
    }
}
