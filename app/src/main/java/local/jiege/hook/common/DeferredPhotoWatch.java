package local.jiege.hook.common;

import java.io.File;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracks camera files that may be replaced by a later, full-resolution write.
 *
 * <p>All photos share one metadata poller. A change is handed to the caller's single save worker
 * instead of starting a new long-lived thread per photo. Entries are bounded by count and lifetime,
 * so rapid capture cannot retain file paths, image bytes, cloud results or watch threads forever.
 */
public final class DeferredPhotoWatch {
    private static final long POLL_MS = 2_000L;
    private static final int MAX_ENTRIES = 48;
    private static final int MAX_ATTEMPTS = 16;
    /**
     * Callers that keep image bytes alive while a deferred write is pending declare their weight.
     * The limit is deliberately below the camera's normal free-memory floor so a burst of photos
     * cannot turn the watch registry itself into the memory pressure it is meant to observe.
     */
    private static final long MAX_RETAINED_BYTES = 64L * 1024L * 1024L;

    private static final Map<String, Entry> ENTRIES = new ConcurrentHashMap<>();
    private static final AtomicLong RETAINED_BYTES = new AtomicLong();
    private static volatile ScheduledExecutorService scheduler;

    public enum Result {
        /** A rewrite was committed and counts toward the repair limit. */
        REPAIRED,
        /** The observed state is finished; wait for another disk change. */
        IGNORED,
        /** The file moved under the worker; retry from the next observed state. */
        RETRY
    }

    @FunctionalInterface
    public interface Change {
        Result run(File photo) throws Throwable;
    }

    private DeferredPhotoWatch() {}

    /**
     * Registers or refreshes one watched path.
     *
     * @param minimumSize ignore drafts smaller than this many bytes
     */
    public static void watch(File photo, ExecutorService executor, long durationMs,
                             int maxRepairs, long minimumSize, Change change) {
        watch(photo, executor, durationMs, maxRepairs, minimumSize, 0L, change);
    }

    /**
     * Registers or refreshes one watched path.
     *
     * @param retainedBytes approximate large payload kept by {@code change}; used only for the
     *                      shared memory budget
     */
    public static void watch(File photo, ExecutorService executor, long durationMs,
                             int maxRepairs, long minimumSize, long retainedBytes,
                             Change change) {
        if (photo == null || executor == null || change == null) return;
        String path = photo.getAbsolutePath();
        long retained = Math.max(0L, Math.min(MAX_RETAINED_BYTES, retainedBytes));
        Entry entry = new Entry(photo, executor, durationMs, maxRepairs, minimumSize, retained,
            change);
        Entry previous = ENTRIES.put(path, entry);
        if (previous != null) previous.release();
        RETAINED_BYTES.addAndGet(retained);
        trim();
        scheduler();
    }

    private static ScheduledExecutorService scheduler() {
        ScheduledExecutorService current = scheduler;
        if (current != null) return current;
        synchronized (DeferredPhotoWatch.class) {
            if (scheduler == null) {
                scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "omnicam-photo-watch");
                    thread.setDaemon(true);
                    return thread;
                });
                scheduler.scheduleWithFixedDelay(DeferredPhotoWatch::poll,
                    POLL_MS, POLL_MS, TimeUnit.MILLISECONDS);
            }
            return scheduler;
        }
    }

    private static void trim() {
        long now = System.currentTimeMillis();
        for (Entry entry : ENTRIES.values()) {
            if (entry.deadline < now) remove(entry);
        }
        while (ENTRIES.size() > MAX_ENTRIES || RETAINED_BYTES.get() > MAX_RETAINED_BYTES) {
            Entry oldest = null;
            for (Entry entry : ENTRIES.values()) {
                if (oldest == null || entry.deadline < oldest.deadline) oldest = entry;
            }
            if (oldest == null || !remove(oldest)) break;
        }
    }

    private static void poll() {
        try {
            long now = System.currentTimeMillis();
            for (Entry entry : ENTRIES.values()) {
                try {
                    if (now >= entry.deadline) {
                        remove(entry);
                        continue;
                    }
                    if (!entry.beginIfChanged()) continue;
                    try {
                        entry.executor.execute(() -> run(entry));
                    } catch (RejectedExecutionException rejected) {
                        entry.finish(Result.IGNORED);
                    }
                } catch (Throwable error) {
                    Log.e("DeferredPhotoWatch", "poll failed for " + entry.photo.getName(), error);
                }
            }
        } catch (Throwable error) {
            // scheduleWithFixedDelay stops forever if the task escapes once. Keep the shared poller
            // alive even if iteration, logging or a vendor file provider throws an Error.
            Log.e("DeferredPhotoWatch", "poll cycle failed", error);
        }
    }

    private static boolean remove(Entry entry) {
        if (!ENTRIES.remove(entry.path, entry)) return false;
        entry.release();
        return true;
    }

    private static void run(Entry entry) {
        Result result;
        try {
            result = entry.change.run(entry.photo);
            if (result == null) result = Result.IGNORED;
        } catch (Throwable error) {
            result = Result.IGNORED;
            Log.e("DeferredPhotoWatch", "watch failed for " + entry.photo.getName(), error);
        }
        entry.finish(result);
    }

    private static final class Entry {
        final String path;
        final File photo;
        final ExecutorService executor;
        final int maxRepairs;
        final long minimumSize;
        final long retainedBytes;
        final Change change;
        final AtomicBoolean released = new AtomicBoolean();
        volatile long deadline;
        long seenLength;
        long seenModified;
        int repairs;
        int attempts;
        boolean pending;

        Entry(File photo, ExecutorService executor, long durationMs,
              int maxRepairs, long minimumSize, long retainedBytes, Change change) {
            this.path = photo.getAbsolutePath();
            this.photo = photo;
            this.executor = executor;
            this.maxRepairs = Math.max(1, maxRepairs);
            this.minimumSize = Math.max(0L, minimumSize);
            this.retainedBytes = retainedBytes;
            this.change = change;
            this.deadline = System.currentTimeMillis() + Math.max(POLL_MS, durationMs);
            this.seenLength = photo.length();
            this.seenModified = photo.lastModified();
        }

        synchronized boolean beginIfChanged() {
            if (pending) return false;
            long length = photo.length();
            long modified = photo.lastModified();
            if (length == seenLength && modified == seenModified) return false;
            seenLength = length;
            seenModified = modified;
            if (length < minimumSize) return false;
            if (repairs >= maxRepairs || attempts >= MAX_ATTEMPTS) {
                remove(this);
                return false;
            }
            attempts++;
            pending = true;
            return true;
        }

        synchronized void finish(Result result) {
            if (result == Result.REPAIRED) {
                repairs++;
                // An atomic rewrite has a new timestamp. Advance past our own change so the next
                // poll only reacts to the camera replacing the file again.
                seenLength = photo.length();
                seenModified = photo.lastModified();
            } else if (result == Result.IGNORED) {
                seenLength = photo.length();
                seenModified = photo.lastModified();
            }
            // RETRY deliberately leaves the previous marker: if the camera has settled elsewhere,
            // the next poll sees the difference and bakes that version.
            pending = false;
            if (repairs >= maxRepairs || attempts >= MAX_ATTEMPTS) {
                remove(this);
            }
        }

        void release() {
            if (released.compareAndSet(false, true) && retainedBytes > 0L) {
                RETAINED_BYTES.addAndGet(-retainedBytes);
            }
        }
    }
}
