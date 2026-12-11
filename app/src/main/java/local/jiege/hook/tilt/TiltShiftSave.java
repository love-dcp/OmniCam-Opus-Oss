package local.jiege.hook.tilt;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodHook.MethodHookParam;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import local.jiege.hook.common.DeferredPhotoWatch;
import local.jiege.hook.common.ImageBudget;
import local.jiege.hook.common.JpegFile;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.PhotoFile;

/**
 * Puts the tilt-shift band onto the still the camera saved.
 *
 * <p>The mode's preview blurs through {@code libBokehPre.so}, but the capture side of the same
 * feature lives in {@code libCaptureBokeh.so} - a library this build does not ship - so the saved
 * photo came out sharp everywhere. See {@link TiltShiftBlur} for how the band is drawn instead.
 *
 * <p>This class is the half that knows <em>which</em> photo: it listens where the camera hands a
 * still to its save queue, keeps only {@code tiltShift}, and works on the file the queue will
 * rename the picture to. The camera announces the picture while it still sits at
 * {@code .pending-...}, and may replace the file with the full-size one seconds later, so the file
 * is only touched once it says of itself that it is whole ({@link JpegFile#complete}), and after
 * writing it is watched for a while in case the camera writes over it.
 *
 * <p>Off with {@code setprop persist.omnicam.tiltshift.blur 0}; a copy of the untouched file is kept
 * under {@code /sdcard/DCIM/omnicam_tilt} while {@code persist.omnicam.tiltdebug=1}.
 *
 * <p><b>Off by default since 3.2.02, and the mode itself is hidden</b> (docs/TILT-SHIFT.md 18). The
 * band works - it is written, verified and visible in the still - but what it is drawn on does not:
 * on this build the camera's own tilt capture comes out in false colour (mean RGB 127/117/4, no blue)
 * and sometimes entirely orange (221/103/14), while the viewfinder is fine. A band on a broken frame
 * is not worth shipping. Turn it back on with {@code persist.omnicam.tiltshift.blur=1} for another
 * firmware; the mode also has to be brought back first (docs/TILT-SHIFT.md 18.3).
 */
public final class TiltShiftSave {
    private static final String TAG = "TiltShift";
    private static final String QUEUE = "in.k";
    private static final String PICTURE = "com.oplus.camera.picturestore.CameraPicture";
    /** The mode name the save queue reports for this capture. */
    private static final String MODE = "tiltShift";
    private static final String PROP_BLUR = "persist.omnicam.tiltshift.blur";
    private static final String PROP_DEBUG = "persist.omnicam.tiltdebug";
    /** JPEG quality for the rewrite: q97 keeps 32 MP detail; q95 measurably softens it. */
    private static final int QUALITY = 97;
    /** How long to wait for the camera to finish writing the still. */
    private static final long WAIT_MS = 25_000L;
    /** How often the file is looked at while waiting. */
    private static final long POLL_MS = 400L;
    /** A size that has held this long is not still being written. */
    private static final long QUIET_MS = 1_200L;
    /** How long a written photo is watched for the camera's own full-size write. */
    private static final long WATCH_MS = 120_000L;
    /** Rewrites allowed per photo: the draft, the full one, and one for an hdr merge after it. */
    private static final int WATCH_REPAIRS = 2;
    /** One heavy rewrite at a time; a burst may wait, but its tasks must not grow without limit. */
    private static final int MAX_PENDING_REWRITES = 2;
    /** bake() answer: the file changed under us, bake the settled one (see {@link #rewrite}). */
    private static final long RETRY = -2L;

    private static volatile ExecutorService worker;
    /** Photos already handled, so the queue announcing the same still twice costs one rewrite. */
    private static final Set<String> handled = new LinkedHashSet<>();

    private TiltShiftSave() {}

    public static void install(ClassLoader classLoader) {
        Log.guard(TAG, "tilt shift geometry", () -> TiltShiftGeometry.install(classLoader));
        Log.guard(TAG, "tilt shift save", () -> hookQueue(classLoader));
    }

    private static void hookQueue(ClassLoader classLoader) {
        Class<?> queue = XposedHelpers.findClass(QUEUE, classLoader);
        XposedBridge.hookAllMethods(queue, "a", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                try {
                    if (param.args.length != 1 || !isPicture(param.args[0])) return;
                    consider(param.args[0]);
                } catch (Throwable error) {
                    Log.e(TAG, "tilt save hook failed", error);
                }
            }
        });
        Log.i(TAG, "tilt shift save trigger installed on " + QUEUE + ".a");
    }

    private static boolean isPicture(Object value) {
        return value != null && PICTURE.equals(value.getClass().getName());
    }

    /** Decides whether this save is a tilt-shift still, and schedules the rewrite. */
    private static void consider(Object picture) {
        if (!enabled()) return;
        String frame = string(picture, "n");
        if (!"jpeg".equals(frame)) return;
        String mode = string(picture, "o");
        if (!MODE.equals(mode)) return;
        String path = resolve(field(picture, "g"));
        if (path == null) {
            Log.i(TAG, "no path for this tilt still");
            return;
        }
        File photo = finalFile(path);
        synchronized (handled) {
            if (!handled.add(photo.getAbsolutePath())) return;
            if (handled.size() > 32) handled.remove(handled.iterator().next());
        }
        Log.i(TAG, "tilt still " + photo.getName() + " queued for the band");
        try {
            worker().submit(() -> {
                try {
                    rewrite(photo);
                } catch (Throwable error) {
                    Log.e(TAG, "tilt rewrite failed for " + photo.getName(), error);
                }
            });
        } catch (RejectedExecutionException full) {
            synchronized (handled) {
                handled.remove(photo.getAbsolutePath());
            }
            Log.i(TAG, "tilt queue full, skipped " + photo.getName());
        }
    }

    /**
     * Waits until the camera is done with the file, blurs it, writes it back, then keeps an eye on it.
     */
    private static void rewrite(File photo) throws Exception {
        byte[] original = await(photo);
        if (original == null) {
            Log.i(TAG, photo.getName() + " never turned up whole, no band");
            return;
        }
        long written = bake(photo, original);
        if (written == RETRY) {
            // The camera finished its own write during ours: wait for that file to settle and bake it
            // once. Every tilt still on this build goes through this (the queue hears the draft).
            byte[] settled = await(photo);
            if (settled != null) written = bake(photo, settled);
        }
        if (written > 0) watch(photo, written);
    }

    /** Reads the file once it exists, is whole, and has stopped growing. */
    private static byte[] await(File photo) {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        long lastLength = -1;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (photo.isFile()) {
                    long length = photo.length();
                    if (length > 0 && length == lastLength) {
                        byte[] data = JpegFile.readAll(photo);
                        if (data != null && JpegFile.complete(data)) return data;
                    }
                    lastLength = length;
                }
                Thread.sleep(QUIET_MS / 3);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Throwable error) {
                Log.e(TAG, "waiting for " + photo.getName() + " failed", error);
            }
        }
        return null;
    }

    /** Blurs the file and writes it back; returns the size written, or -1 when nothing changed. */
    private static long bake(File photo, byte[] original) {
        long sourceModified = photo.lastModified();
        BitmapFactory.Options probe = new BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(original, 0, original.length, probe);
        if (probe.outWidth <= 0 || probe.outHeight <= 0) {
            Log.i(TAG, "cannot read the still's size, no band");
            return -1;
        }
        if (!ImageBudget.permits(probe.outWidth, probe.outHeight, 1)) {
            Log.i(TAG, "frame " + probe.outWidth + "x" + probe.outHeight + " too large for the band");
            return -1;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        // Decode to sRGB explicitly: JpegFile.metadata no longer carries the camera's colour profile
        // over to the rewritten file, so the pixels have to be in the profile the encoder writes.
        options.inPreferredColorSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB);
        // decoded bitmaps are immutable and setPixels() would throw
        options.inMutable = true;
        Bitmap bitmap = null;
        try {
            bitmap = BitmapFactory.decodeByteArray(original, 0, original.length, options);
            if (bitmap == null) {
                Log.i(TAG, "decode failed for " + photo.getName());
                return -1;
            }
            if (!bitmap.isMutable()) {
                Bitmap copy = bitmap.copy(Bitmap.Config.ARGB_8888, true);
                bitmap.recycle();
                bitmap = copy;
                if (bitmap == null) return -1;
            }
            TiltShiftBlur.Shape shape = TiltShiftGeometry.shape();
            if (!TiltShiftBlur.apply(bitmap, shape)) {
                Log.i(TAG, "nothing to blur in " + photo.getName());
                return -1;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1 << 20, original.length / 4));
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)) {
                Log.i(TAG, "encode failed for " + photo.getName());
                return -1;
            }
            byte[] encoded = out.toByteArray();
            // keepTrailing = false: the still becomes a plain SDR file. Keeping the camera's Ultra HDR
            // gain map left the gallery rendering a neutral image (103/104/95 in the file) bright
            // orange, because the gain map still described the camera's own pixels.
            byte[] result = JpegFile.keepEverything(original, encoded, false);
            // verify() insists the whole file ends on an end-of-image mark, which a still carrying
            // trailing frames (the Ultra HDR gain map) never does: the gain map does. That is what
            // threw away every band this module drew until it was split, so a file whose
            // multi-picture block still checks out is accepted on its main image instead.
            boolean checked = JpegFile.verify(result, bitmap.getWidth(), bitmap.getHeight())
                || (JpegFile.framesSane(result)
                    && JpegFile.verifyMain(result, bitmap.getWidth(), bitmap.getHeight()));
            if (!checked) {
                Log.i(TAG, "rewritten still does not check out, keeping the camera's file");
                return -1;
            }
            if (photo.length() != original.length || photo.lastModified() != sourceModified) {
                // The camera replaced its draft with the full-size still while we were decoding: bake
                // that file instead. Before, this path logged "leaving it to the watch" and returned,
                // but no watch is started unless a band was written, so the still came back sharp.
                Log.i(TAG, photo.getName() + " changed while baking (" + original.length + " -> "
                    + photo.length() + " B), re-baking the settled file");
                return -2;
            }
            if (debug()) backup(photo);
            PhotoFile.replace(photo, result);
            PhotoFile.refresh(context(), photo);
            Log.i(TAG, "band written to " + photo.getName() + " " + result.length + " B");
            return result.length;
        } catch (OutOfMemoryError memoryError) {
            Log.e(TAG, "not enough memory for " + photo.getName(), memoryError);
            return -1;
        } catch (Throwable error) {
            Log.e(TAG, "bake failed for " + photo.getName(), error);
            return -1;
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    /**
     * Keeps an eye on a written photo.
     *
     * <p>The camera posts a smaller draft under the final name and writes the full picture over it
     * later - ten seconds to three minutes, while the photo queue drains. Without this the band would
     * sit in a draft that then gets replaced by a sharp full-size frame. Nothing is delayed by the
     * watch: the band is already in the file when it starts.
     */
    private static void watch(File photo, long written) {
        long[] expected = {written};
        DeferredPhotoWatch.watch(photo, worker(), WATCH_MS, WATCH_REPAIRS, 4096L, deferred -> {
            long now = deferred.length();
            if (now <= expected[0]) {
                expected[0] = now;
                return DeferredPhotoWatch.Result.IGNORED;
            }
            // Only growth is the camera writing its full-size picture over the draft. A shrink, or
            // a tiny metadata correction, must not blur the band twice.
            if (now - expected[0] < Math.max(4096L, expected[0] / 50)) {
                return DeferredPhotoWatch.Result.IGNORED;
            }
            Log.i(TAG, deferred.getName() + " was replaced by the camera (" + expected[0]
                + " -> " + now + " B), baking the band again");
            byte[] fresh = JpegFile.readAll(deferred);
            if (fresh == null || !JpegFile.complete(fresh)) {
                return DeferredPhotoWatch.Result.IGNORED;
            }
            long result = bake(deferred, fresh);
            if (result > 0) {
                expected[0] = result;
                return DeferredPhotoWatch.Result.REPAIRED;
            }
            return result == RETRY
                ? DeferredPhotoWatch.Result.RETRY
                : DeferredPhotoWatch.Result.IGNORED;
        });
    }

    /** One worker: rewriting a 16 MP still is heavy, and two at once would only fight for memory. */
    private static ExecutorService worker() {
        ExecutorService current = worker;
        if (current != null) return current;
        synchronized (TiltShiftSave.class) {
            if (worker == null) {
                worker = new ThreadPoolExecutor(
                    1, 1, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(MAX_PENDING_REWRITES),
                    runnable -> {
                        Thread thread = new Thread(runnable, "omnicam-tilt");
                        thread.setDaemon(true);
                        return thread;
                    },
                    new ThreadPoolExecutor.AbortPolicy());
            }
            return worker;
        }
    }

    /** Only with persist.omnicam.tiltdebug=1: keeps the untouched file next to it. */
    private static void backup(File photo) {
        try {
            File dir = new File("/sdcard/DCIM/omnicam_tilt");
            if (!dir.exists() && !dir.mkdirs()) return;
            File target = new File(dir, photo.getName());
            try (java.io.FileInputStream in = new java.io.FileInputStream(photo);
                 OutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            }
        } catch (Throwable error) {
            Log.e(TAG, "tilt backup failed", error);
        }
    }

    /**
     * The name the file will have once the save queue renames it. The queue announces the picture
     * while it still sits at {@code .pending-<stamp>-IMG....jpg}.
     */
    private static File finalFile(String path) {
        int at = path.lastIndexOf("/.pending-");
        if (at < 0) return new File(path);
        String rest = path.substring(at + "/.pending-".length());
        int dash = rest.indexOf('-');
        String name = dash >= 0 ? rest.substring(dash + 1) : rest;
        return new File(path.substring(0, at), name);
    }

    private static Object field(Object target, String name) {
        try {
            return XposedHelpers.getObjectField(target, name);
        } catch (Throwable error) {
            return null;
        }
    }

    private static String string(Object target, String name) {
        Object value = field(target, name);
        return value instanceof String ? (String) value : null;
    }

    /** Turns a media Uri into a path. */
    private static String resolve(Object uri) {
        if (!(uri instanceof Uri)) return null;
        Context context = context();
        if (context == null) return null;
        try (Cursor cursor = context.getContentResolver().query((Uri) uri,
            new String[]{"_data"}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) return cursor.getString(0);
        } catch (Throwable error) {
            Log.e(TAG, "uri lookup failed", error);
        }
        return null;
    }

    private static Context context() {
        try {
            Object app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null);
            return app instanceof Context ? (Context) app : null;
        } catch (Throwable error) {
            return null;
        }
    }

    /** Off by default: the tilt still is not supported on this build (see the class comment). */
    private static boolean enabled() {
        return "1".equals(prop(PROP_BLUR, "0"));
    }

    private static boolean debug() {
        return !"0".equals(prop(PROP_DEBUG, "0"));
    }

    private static String prop(String key, String fallback) {
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            Object value = properties.getMethod("get", String.class, String.class)
                .invoke(null, key, fallback);
            return String.valueOf(value).trim();
        } catch (Throwable error) {
            return fallback;
        }
    }
}
