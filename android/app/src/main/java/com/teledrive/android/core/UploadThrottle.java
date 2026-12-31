package com.teledrive.android.core;

import java.io.IOException;

/**
 * Limits background Telegram uploads so they leave headroom for foreground downloads, playback
 * and other apps. Only threads marked as background uploads are throttled; interactive uploads
 * and all downloads run at full speed.
 */
public final class UploadThrottle {

    /** Upper bound for background Telegram uploads (bytes per second). */
    private static final long BACKGROUND_BYTES_PER_SEC = 1536L * 1024L; // 1.5 MiB/s

    private static final ThreadLocal<Boolean> BACKGROUND = new ThreadLocal<>();
    private static final ThreadLocal<Long> LAST_PART_AT = new ThreadLocal<>();

    private UploadThrottle() { }

    /** Marks the calling thread as a background upload thread (or clears the flag). */
    public static void setBackground(boolean background) {
        BACKGROUND.set(background);
        if (!background) LAST_PART_AT.remove();
    }

    public static boolean isBackground() {
        return Boolean.TRUE.equals(BACKGROUND.get());
    }

    /** Blocks a background upload thread while the user is browsing, playing or downloading. */
    public static void waitWhileActive() throws IOException {
        if (!isBackground()) return;
        while (ActivityGate.isUserActive()) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Upload interrupted");
            }
        }
    }

    /**
     * Paces a background upload after a part was sent so its average rate stays under
     * {@link #BACKGROUND_BYTES_PER_SEC}. Does nothing for foreground threads.
     */
    public static void pace(long bytes) {
        if (!isBackground() || bytes <= 0) return;
        Long last = LAST_PART_AT.get();
        long now = System.currentTimeMillis();
        if (last != null) {
            long due = (long) ((double) bytes * 1000.0 / BACKGROUND_BYTES_PER_SEC);
            long elapsed = now - last;
            if (elapsed < due) {
                try {
                    Thread.sleep(due - elapsed);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                now = System.currentTimeMillis();
            }
        }
        LAST_PART_AT.set(now);
    }
}
