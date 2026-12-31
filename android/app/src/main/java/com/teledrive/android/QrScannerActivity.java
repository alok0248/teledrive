package com.teledrive.android;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.Camera;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.teledrive.android.core.QrCodec;

import java.io.InputStream;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Scans a QR code with the camera, or decodes one from a picked image. Returns the raw text. */
public class QrScannerActivity extends Activity implements SurfaceHolder.Callback {

    public static final String EXTRA_TEXT = "text";
    private static final int REQ_CAM = 51;
    private static final int REQ_IMG = 52;

    private SurfaceView surface;
    private TextView hint;
    private Camera camera;
    private int previewW = 1280, previewH = 720;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private volatile boolean decoding = false;
    private long lastFrame = 0;
    private boolean done = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF000000);

        surface = new SurfaceView(this);
        root.addView(surface, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        hint = new TextView(this);
        hint.setTextColor(0xFFFFFFFF);
        hint.setTextSize(14);
        hint.setPadding(24, 16, 24, 8);
        hint.setText("Point the camera at a TeleDrive QR code");
        root.addView(hint);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(16, 8, 16, 16);
        Button pick = new Button(this);
        pick.setText("Pick image");
        pick.setAllCaps(false);
        pick.setOnClickListener(v -> pickImage());
        Button cancel = new Button(this);
        cancel.setText("Cancel");
        cancel.setAllCaps(false);
        cancel.setOnClickListener(v -> finish());
        row.addView(pick, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(cancel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(row);
        setContentView(root);

        surface.getHolder().addCallback(this);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAM);
        }
    }

    private void startCamera() {
        if (camera != null) return;
        try {
            camera = Camera.open();
            if (camera == null) throw new RuntimeException("No camera");
            Camera.Parameters p = camera.getParameters();
            List<Camera.Size> sizes = p.getSupportedPreviewSizes();
            Camera.Size best = sizes != null && !sizes.isEmpty() ? sizes.get(0) : null;
            if (best != null) {
                int target = 1280 * 720;
                for (Camera.Size s : sizes) {
                    int d = Math.abs(s.width * s.height - target);
                    int bd = Math.abs(best.width * best.height - target);
                    if (d < bd) best = s;
                }
                previewW = best.width;
                previewH = best.height;
                p.setPreviewSize(previewW, previewH);
            }
            List<String> focus = p.getSupportedFocusModes();
            if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            }
            camera.setParameters(p);
            camera.setDisplayOrientation(90);
            camera.setPreviewDisplay(surface.getHolder());
            camera.setPreviewCallback(this::onFrame);
            camera.startPreview();
        } catch (Exception e) {
            camera = null;
            hint.setText("Camera unavailable (" + e.getMessage() + ") - use Pick image");
        }
    }

    private void onFrame(byte[] data, Camera cam) {
        if (done || decoding || data == null) return;
        long now = System.currentTimeMillis();
        if (now - lastFrame < 350) return;
        lastFrame = now;
        int w = previewW, h = previewH;
        if (data.length < w * h) return;
        final byte[] y = new byte[w * h];
        System.arraycopy(data, 0, y, 0, y.length);
        decoding = true;
        exec.execute(() -> {
            String text = QrCodec.decodeLuminance(y, w, h);
            decoding = false;
            if (text != null) runOnUiThread(() -> finishWith(text));
        });
    }

    private void finishWith(String text) {
        if (done) return;
        done = true;
        Intent out = new Intent();
        out.putExtra(EXTRA_TEXT, text);
        setResult(RESULT_OK, out);
        finish();
    }

    private void pickImage() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        try {
            startActivityForResult(i, REQ_IMG);
        } catch (Exception e) {
            hint.setText("No image picker: " + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_IMG && resultCode == RESULT_OK && data != null && data.getData() != null) {
            decodeImage(data.getData());
        }
    }

    private void decodeImage(final Uri uri) {
        hint.setText("Decoding image...");
        exec.execute(() -> {
            String text = null;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                Bitmap bmp = BitmapFactory.decodeStream(in);
                if (bmp != null) {
                    int max = Math.max(bmp.getWidth(), bmp.getHeight());
                    if (max > 1400) {
                        float s = 1400f / max;
                        bmp = Bitmap.createScaledBitmap(bmp, Math.max(1, (int) (bmp.getWidth() * s)),
                                Math.max(1, (int) (bmp.getHeight() * s)), true);
                    }
                    int w = bmp.getWidth(), h = bmp.getHeight();
                    int[] px = new int[w * h];
                    bmp.getPixels(px, 0, w, 0, 0, w, h);
                    text = QrCodec.decodeRgb(px, w, h);
                }
            } catch (Exception ignored) {
            }
            final String result = text;
            runOnUiThread(() -> {
                if (result != null) finishWith(result);
                else hint.setText("No QR code found in that image");
            });
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAM && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else if (requestCode == REQ_CAM) {
            hint.setText("Camera permission denied - use Pick image");
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        stopCamera();
    }

    private void stopCamera() {
        if (camera != null) {
            try {
                camera.setPreviewCallback(null);
                camera.stopPreview();
                camera.release();
            } catch (Exception ignored) {
            }
            camera = null;
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopCamera();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopCamera();
        exec.shutdownNow();
    }
}
