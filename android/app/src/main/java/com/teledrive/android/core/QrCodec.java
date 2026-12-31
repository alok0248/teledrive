package com.teledrive.android.core;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeWriter;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/** QR generation and decoding (ZXing core). Pure Java so it can be tested on the JVM. */
public final class QrCodec {

    private QrCodec() { }

    /** Encodes text as a QR code; returns sizePx*sizePx ARGB pixels (black on white). */
    public static int[] encode(String text, int sizePx) {
        try {
            Map<com.google.zxing.EncodeHintType, Object> hints = new EnumMap<>(com.google.zxing.EncodeHintType.class);
            hints.put(com.google.zxing.EncodeHintType.MARGIN, 1);
            BitMatrix m = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints);
            int w = m.getWidth(), h = m.getHeight();
            int[] px = new int[w * h];
            for (int y = 0; y < h; y++) {
                int off = y * w;
                for (int x = 0; x < w; x++) px[off + x] = m.get(x, y) ? 0xFF000000 : 0xFFFFFFFF;
            }
            return px;
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot encode QR: " + e.getMessage(), e);
        }
    }

    public static String decodeRgb(int[] pixels, int width, int height) {
        try {
            LuminanceSource src = new RGBLuminanceSource(width, height, pixels);
            return decode(src);
        } catch (Exception e) {
            return null;
        }
    }

    /** Camera frames: NV21's first width*height bytes are the Y (luminance) plane. */
    public static String decodeLuminance(byte[] y, int width, int height) {
        try {
            LuminanceSource src = new PlanarYUVLuminanceSource(y, width, height, 0, 0, width, height, false);
            return decode(src);
        } catch (Exception e) {
            return null;
        }
    }

    private static String decode(LuminanceSource src) {
        try {
            BinaryBitmap bmp = new BinaryBitmap(new HybridBinarizer(src));
            Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
            hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
            hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
            Result r = new MultiFormatReader().decode(bmp, hints);
            return r != null ? r.getText() : null;
        } catch (Exception e) {
            return null;
        }
    }
}
