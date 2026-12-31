package com.teledrive.android.core;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Minimal NTLM (NTLMv2) and SPNEGO encoding helpers for the SMB2 server. */
public final class Ntlm {

    public static final byte[] MAGIC = "NTLMSSP\0".getBytes(StandardCharsets.US_ASCII);
    private static final int NEGOTIATE_FLAGS =
            0x00000001 | // UNICODE
            0x00000200 | // NTLM
            0x00008000 | // ALWAYS_SIGN
            0x00080000 | // EXTENDED_SESSIONSECURITY
            0x00800000 | // TARGET_INFO
            0x20000000 | // 128-bit
            0x80000000;  // 56-bit

    private Ntlm() { }

    public static class Type3 {
        public String username = "";
        public String domain = "";
        public byte[] ntResponse = new byte[0];
    }

    public static int indexOf(byte[] a, byte[] b) {
        if (a == null || b == null || a.length < b.length) return -1;
        outer:
        for (int i = 0; i + b.length <= a.length; i++) {
            for (int j = 0; j < b.length; j++) if (a[i + j] != b[j]) continue outer;
            return i;
        }
        return -1;
    }

    /** Returns the NTLM message type (1, 2, 3) found inside a SPNEGO/raw token, or 0. */
    public static int typeOf(byte[] token) {
        int off = indexOf(token, MAGIC);
        if (off < 0 || token.length < off + 12) return 0;
        return (token[off + 8] & 0xff) | ((token[off + 9] & 0xff) << 8) | ((token[off + 10] & 0xff) << 16) | ((token[off + 11] & 0xff) << 24);
    }

    /** Builds an NTLMSSP Type 2 (CHALLENGE) message. */
    public static byte[] makeChallenge(byte[] challenge8, long filetime) {
        byte[] target = "TELEDRIVE".getBytes(StandardCharsets.UTF_16LE);
        ByteArrayOutputStream ti = new ByteArrayOutputStream();
        avPair(ti, 2, "TELEDRIVE".getBytes(StandardCharsets.UTF_16LE)); // MsvAvNbDomainName
        avPair(ti, 1, "TELEDRIVE".getBytes(StandardCharsets.UTF_16LE)); // MsvAvNbComputerName
        byte[] ts = new byte[8];
        for (int i = 0; i < 8; i++) ts[i] = (byte) (filetime >>> (8 * i));
        avPair(ti, 7, ts); // MsvAvTimestamp
        ti.write(0); ti.write(0); ti.write(0); ti.write(0); // MsvAvEOL
        byte[] info = ti.toByteArray();
        int nameOff = 48;
        int infoOff = nameOff + target.length;
        ByteBuffer b = ByteBuffer.allocate(infoOff + info.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put(MAGIC);
        b.putInt(2);
        b.putShort((short) target.length);
        b.putShort((short) target.length);
        b.putInt(nameOff);
        b.putInt(NEGOTIATE_FLAGS);
        b.put(challenge8);
        b.putLong(0); // reserved
        b.putShort((short) info.length);
        b.putShort((short) info.length);
        b.putInt(infoOff);
        b.put(target);
        b.put(info);
        return b.array();
    }

    private static void avPair(ByteArrayOutputStream out, int id, byte[] val) {
        out.write(id & 0xff);
        out.write((id >> 8) & 0xff);
        out.write(val.length & 0xff);
        out.write((val.length >> 8) & 0xff);
        out.write(val, 0, val.length);
    }

    public static Type3 parseType3(byte[] token) {
        int off = indexOf(token, MAGIC);
        if (off < 0) return null;
        byte[] blob = Arrays.copyOfRange(token, off, token.length);
        if (blob.length < 64) return null;
        if (le32(blob, 8) != 3) return null;
        Type3 t = new Type3();
        int ntLen = le16(blob, 20), ntOff = le32(blob, 24);
        int domLen = le16(blob, 28), domOff = le32(blob, 32);
        int usrLen = le16(blob, 36), usrOff = le32(blob, 40);
        if (usrOff < 0 || usrLen < 0 || usrOff + usrLen > blob.length) return null;
        if (ntOff < 0 || ntLen < 0 || ntOff + ntLen > blob.length) return null;
        t.username = new String(blob, usrOff, usrLen, StandardCharsets.UTF_16LE);
        t.domain = domLen > 0 && domOff >= 0 && domOff + domLen <= blob.length
                ? new String(blob, domOff, domLen, StandardCharsets.UTF_16LE) : "";
        t.ntResponse = Arrays.copyOfRange(blob, ntOff, ntOff + ntLen);
        return t;
    }

    // ---------- SPNEGO ----------

    /** NegTokenInit with the NTLMSSP mechanism (sent in the NEGOTIATE response). */
    public static byte[] mechList() {
        byte[] ntlmOid = new byte[]{0x06, 0x0A, 0x2B, 0x06, 0x01, 0x04, 0x01, (byte) 0x82, 0x37, 0x02, 0x02, 0x0A};
        byte[] mechTypes = tlv(0x30, ntlmOid);
        byte[] negTokenInit = tlv(0xA0, tlv(0x30, tlv(0xA0, mechTypes)));
        byte[] spnegoOid = new byte[]{0x06, 0x06, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x02};
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(spnegoOid, 0, spnegoOid.length);
        o.write(negTokenInit, 0, negTokenInit.length);
        return tlv(0x60, o.toByteArray());
    }

    /** NegTokenResp: state 0 = accept-completed, 1 = accept-incomplete (+ NTLM challenge). */
    public static byte[] negTokenResp(int state, byte[] responseToken) {
        ByteArrayOutputStream seq = new ByteArrayOutputStream();
        byte[] negState = tlv(0xA0, new byte[]{0x0A, 0x01, (byte) state});
        seq.write(negState, 0, negState.length);
        if (responseToken != null && responseToken.length > 0) {
            byte[] rt = tlv(0xA2, tlv(0x04, responseToken));
            seq.write(rt, 0, rt.length);
        }
        return tlv(0xA1, tlv(0x30, seq.toByteArray()));
    }

    private static byte[] tlv(int tag, byte[] content) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        int len = content.length;
        if (len < 128) {
            o.write(len);
        } else if (len < 256) {
            o.write(0x81);
            o.write(len);
        } else {
            o.write(0x82);
            o.write((len >> 8) & 0xff);
            o.write(len & 0xff);
        }
        o.write(content, 0, len);
        return o.toByteArray();
    }

    private static int le16(byte[] b, int o) { return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8); }
    private static int le32(byte[] b, int o) { return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8) | ((b[o + 2] & 0xff) << 16) | ((b[o + 3] & 0xff) << 24); }
}
