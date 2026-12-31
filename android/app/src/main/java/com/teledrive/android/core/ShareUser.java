package com.teledrive.android.core;

/** A sharing account (used by both the FTP and SMB servers). */
public class ShareUser {
    public String username = "";
    /** hex salt for the PBKDF2 password verifier (FTP login). */
    public String salt = "";
    /** hex PBKDF2-HMAC-SHA256 verifier of the password (FTP login). */
    public String hash = "";
    /** hex NT hash = MD4(UTF-16LE(password)), needed to verify NTLMv2 (SMB login). */
    public String ntHash = "";
    public boolean readOnly = false;
    public boolean allowLocal = true;
    public boolean allowMounts = true;
    public boolean allowTelegram = true;

    public static ShareUser create(String username, String password, boolean readOnly, boolean allowLocal, boolean allowMounts) {
        return create(username, password, readOnly, allowLocal, allowMounts, true);
    }

    public static ShareUser create(String username, String password, boolean readOnly, boolean allowLocal, boolean allowMounts, boolean allowTelegram) {
        ShareUser u = new ShareUser();
        u.username = username;
        u.salt = Passwords.makeSalt();
        u.hash = Passwords.pbkdf2(password, u.salt);
        u.ntHash = Passwords.ntHash(password);
        u.readOnly = readOnly;
        u.allowLocal = allowLocal;
        u.allowMounts = allowMounts;
        u.allowTelegram = allowTelegram;
        return u;
    }

    public boolean verifyPassword(String password) {
        return Passwords.verify(password, salt, hash);
    }
}
