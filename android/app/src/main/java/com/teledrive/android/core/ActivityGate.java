package com.teledrive.android.core;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracks foreground use of shared folders and files (FTP/SMB browsing, playback, local downloads)
 * so background Telegram uploads and sync can yield bandwidth while the user is active.
 */
public final class ActivityGate {

    /** Keep uploads paused briefly after the last folder browse. */
    private static final long FOLDER_GRACE_MS = 20_000L;
    /** Keep uploads paused briefly after the last file read (covers gaps between player ranges). */
    private static final long READ_GRACE_MS = 30_000L;
    /** A long-lived stream with no data for this long is considered abandoned. */
    private static final long STREAM_STALE_MS = 120_000L;

    private static final AtomicInteger openReads = new AtomicInteger();
    private static final AtomicLong lastReadAt = new AtomicLong();
    private static final AtomicLong lastFolderAt = new AtomicLong();

    private ActivityGate() { }

    /** Marks that a folder was listed/opened by a user. */
    public static void folderUsed() {
        lastFolderAt.set(System.currentTimeMillis());
    }

    /** Starts a tracked file read/stream. Call {@link Lease#close()} when the read finishes. */
    public static Lease beginRead() {
        long now = System.currentTimeMillis();
        openReads.incrementAndGet();
        lastReadAt.set(now);
        return new Lease();
    }

    /** Updates the read timestamp while bytes are actually being transferred. */
    public static void readProgress() {
        lastReadAt.set(System.currentTimeMillis());
    }

    /** True while a user is playing/downloading/browsing through FTP, SMB, local player or Files. */
    public static boolean isUserActive() {
        long now = System.currentTimeMillis();
        long lr = lastReadAt.get();
        boolean streaming = openReads.get() > 0 && now - lr < STREAM_STALE_MS;
        return streaming || now - lr < READ_GRACE_MS || now - lastFolderAt.get() < FOLDER_GRACE_MS;
    }

    public static final class Lease implements AutoCloseable {
        private boolean closed;

        private Lease() { }

        /** Marks active data transfer on this read. */
        public void touch() {
            if (!closed) readProgress();
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            readProgress();
            int n = openReads.decrementAndGet();
            if (n < 0) openReads.set(0);
        }
    }
}
