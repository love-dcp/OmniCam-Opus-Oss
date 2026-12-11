package local.jiege.hook.natural;

import android.content.Context;
import android.database.Cursor;
import android.media.ExifInterface;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodHook.MethodHookParam;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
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
import local.jiege.hook.common.Settings;
import local.jiege.settings.ModuleSettings;

/**
 * "进一步柔化" on the saved still, for the natural photo mode.
 *
 * <p>{@link NaturalMode} keeps the slider in {@code files/jiege/natural/soften} for the native half
 * to read, but on the X8 Ultra nothing reads it: the library it was written for has a different
 * class name and no 1e-7 immediate (see {@link NaturalSoftenBlur}). So the same slider is honoured
 * here, on the file the camera hands to its save queue.
 *
 * <p>Only the plain photo mode is touched ({@code o == "common"}). Portrait, night, high-pixel,
 * POP, XPAN and every other mode keep exactly what the camera wrote - the softening is a look, not
 * a correction, and applying it where the user did not ask would be a surprise.
 *
 * <p>The still is a multi-picture file on this camera (main image plus the half-size HDR gain map
 * behind it). {@link JpegFile#keepEverything} carries the metadata and the trailing frames over and
 * shifts the MPF offsets, and {@link JpegFile#framesSane} plus {@link JpegFile#verify} are checked
 * before anything is written back; a file that fails either test is left as the camera saved it.
 */
public final class NaturalSoftenSave {
    private static final String TAG = "NaturalSoften";
    private static final String QUEUE = "in.k";
    private static final String PICTURE = "com.oplus.camera.picturestore.CameraPicture";
    /** The save queue's name for a plain photo. Portrait is "portrait" and stays untouched. */
    private static final String MODE = "common";
    private static final String PROP_OFF = "persist.omnicam.natural.soften";
    /** q97 keeps 32 MP detail; anything lower is visible as blocking on its own. */
    private static final int QUALITY = 97;
    /** How long to wait for the camera to finish writing the still. */
    private static final long WAIT_MS = 25_000L;
    /** A size that has held this long is not still being written. */
    private static final long QUIET_MS = 1_200L;
    /** How long a written photo is watched for the camera's own full-size write. */
    private static final long WATCH_MS = 120_000L;
    /** Rewrites allowed per photo: the draft, the full one, and one for an hdr merge after it. */
    private static final int WATCH_REPAIRS = 2;
    /** One heavy rewrite at a time, with a fixed burst limit shared by the save and deferred paths. */
    private static final int MAX_PENDING_REWRITES = 2;
    /** bake() answer: the file changed under us, bake the settled one (see {@link #rewrite}). */
    private static final long RETRY = -2L;

    /**
     * Local contrast the LCE switch takes out of every plain photo, and the tele one from 10x on.
     * The X8 Ultra's HybridRaw parses lceStrength / highZoomLceContrastParam into a struct nothing
     * reads (see docs/NATURAL.md), so the two switches cannot reach the stage they name; they take
     * the local contrast out of the saved frame instead, which is what the eye is being spared.
     */
    private static final float LCE_ALPHA = 0.30f;
    private static final float LCE_RADIUS = 0.004f;
    private static final float TELE_ALPHA = 0.30f;
    private static final float TELE_RADIUS = 0.006f;
    /** 10x on the wide camera: the zoom the tele-contrast switch speaks about. */
    private static final int TELE_FOCAL_35MM = 240;

    /** What this save needs done: softening percent, and the local-contrast switches that apply. */
    private static final class Plan {
        final int soften;
        final boolean lce;
        final boolean tele;

        Plan(int soften, boolean lce, boolean tele) {
            this.soften = soften;
            this.lce = lce && LCE_ALPHA > 0f;
            this.tele = tele && TELE_ALPHA > 0f;
        }

        boolean any() {
            return soften > 0 || lce || tele;
        }

        @Override public String toString() {
            return "soften=" + soften + "%" + (lce ? " lce" : "") + (tele ? " tele" : "");
        }
    }

    private static volatile ExecutorService worker;
    private static final Set<String> handled = new LinkedHashSet<>();

    private NaturalSoftenSave() {}

    public static void install(ClassLoader classLoader) {
        Log.guard(TAG, "soften save", () -> hookQueue(classLoader));
    }

    private static void hookQueue(ClassLoader classLoader) throws Throwable {
        Class<?> queue = XposedHelpers.findClass(QUEUE, classLoader);
        XposedBridge.hookAllMethods(queue, "a", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                try {
                    if (param.args.length != 1 || !isPicture(param.args[0])) return;
                    consider(param.args[0]);
                } catch (Throwable error) {
                    Log.e(TAG, "soften save hook failed", error);
                }
            }
        });
        Log.i(TAG, "soften save trigger installed on " + QUEUE + ".a");
    }

    private static boolean isPicture(Object value) {
        return value != null && PICTURE.equals(value.getClass().getName());
    }

    /** Decides whether this save is a plain photo the switches apply to, and schedules the rewrite. */
    private static void consider(Object picture) {
        Plan plan = plan();
        if (!plan.any()) return;
        if (!"jpeg".equals(string(picture, "n"))) return;
        if (!MODE.equals(string(picture, "o"))) return;
        String path = resolve(field(picture, "g"));
        if (path == null) {
            Log.i(TAG, "no path for this photo");
            return;
        }
        File photo = finalFile(path);
        synchronized (handled) {
            if (!handled.add(photo.getAbsolutePath())) return;
            if (handled.size() > 32) handled.remove(handled.iterator().next());
        }
        Log.i(TAG, "photo " + photo.getName() + " queued for " + plan);
        try {
            worker().submit(() -> {
                try {
                    rewrite(photo, plan);
                } catch (Throwable error) {
                    Log.e(TAG, "rewrite failed for " + photo.getName(), error);
                }
            });
        } catch (RejectedExecutionException full) {
            synchronized (handled) {
                handled.remove(photo.getAbsolutePath());
            }
            Log.i(TAG, "soften queue full, skipped " + photo.getName());
        }
    }

    private static void rewrite(File photo, Plan plan) {
        byte[] original = await(photo);
        if (original == null) {
            Log.i(TAG, photo.getName() + " never turned up whole, left as the camera saved it");
            return;
        }
        long written = bake(photo, original, plan);
        if (written == RETRY) {
            // The camera posted its draft under the final name and replaced it with the full-size still
            // while we were working on the draft: wait for that file to settle and soften it instead.
            // Before, this path returned without writing and without starting the watch, so the
            // flattening (LCE / long-exposure contrast) was silently dropped - measured on a 30x still,
            // 2026-12-07: "changed while softening (2413444 -> 3313031 B), leaving it to the watch".
            byte[] settled = await(photo);
            if (settled != null) written = bake(photo, settled, plan);
        }
        if (written > 0) watch(photo, written, plan);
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

    /** Applies the plan to the file and writes it back; returns the size written, or -1 untouched. */
    private static long bake(File photo, byte[] original, Plan plan) {
        long sourceModified = photo.lastModified();
        BitmapFactory.Options probe = new BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(original, 0, original.length, probe);
        if (probe.outWidth <= 0 || probe.outHeight <= 0) {
            Log.i(TAG, "cannot read the still's size, no rewrite");
            return -1;
        }
        if (!ImageBudget.permits(probe.outWidth, probe.outHeight, 1)) {
            Log.i(TAG, "frame " + probe.outWidth + "x" + probe.outHeight + " too large");
            return -1;
        }
        // The tele switch only applies from 10x, and the only zoom the saved frame still carries is
        // its EXIF focal length (the camera writes the effective one, 576 mm at 25x on this build).
        Plan effective = plan;
        if (plan.tele && focal35(original) < TELE_FOCAL_35MM) {
            effective = new Plan(plan.soften, plan.lce, false);
            Log.i(TAG, "focal " + focal35(original) + "mm/35, tele contrast switch does not apply");
        }
        if (!effective.any()) return -1;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        // The camera's colour profile is not carried over to the rewritten file (JpegFile.metadata),
        // so decode straight to the profile the encoder writes: sRGB.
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
            boolean touched = false;
            if (effective.lce) {
                touched |= NaturalSoftenBlur.flatten(bitmap, LCE_ALPHA, LCE_RADIUS, "lce flattened");
            }
            if (effective.tele) {
                touched |= NaturalSoftenBlur.flatten(bitmap, TELE_ALPHA, TELE_RADIUS, "tele flattened");
            }
            if (effective.soften > 0) {
                touched |= NaturalSoftenBlur.apply(bitmap, effective.soften);
            }
            if (!touched) {
                Log.i(TAG, "nothing to do in " + photo.getName());
                return -1;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1 << 20, original.length / 4));
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)) {
                Log.i(TAG, "encode failed for " + photo.getName());
                return -1;
            }
            byte[] encoded = out.toByteArray();
            byte[] result = JpegFile.keepEverything(original, encoded);
            // A plain photo on this camera is a multi-picture file (main image plus the half-size
            // HDR gain map), so the file as a whole does not end in EOI - verifyMain checks the
            // main image's own scan instead.
            if (!JpegFile.verifyMain(result, bitmap.getWidth(), bitmap.getHeight())) {
                Log.i(TAG, "rewritten still does not check out, keeping the camera's file");
                return -1;
            }
            // The gain map behind the still is not softened, so the multi-picture block has to be
            // exactly as sane as it was - a stale offset here reads as a broken HDR photo.
            if (!JpegFile.framesSane(result)) {
                Log.i(TAG, "rewritten still has a broken multi-picture block, keeping the camera's file");
                return -1;
            }
            if (photo.length() != original.length || photo.lastModified() != sourceModified) {
                Log.i(TAG, photo.getName() + " changed while softening (" + original.length + " -> "
                    + photo.length() + " B), re-baking the settled file");
                return RETRY;
            }
            PhotoFile.replace(photo, result);
            PhotoFile.refresh(context(), photo);
            Log.i(TAG, "rewrote " + photo.getName() + " (" + effective + "), " + result.length + " B");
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
     * Keeps an eye on a written photo: the camera posts a smaller draft under the final name and
     * writes the full picture over it later, which would drop the softening with it.
     */
    private static void watch(File photo, long written, Plan plan) {
        long[] expected = {written};
        DeferredPhotoWatch.watch(photo, worker(), WATCH_MS, WATCH_REPAIRS, 4096L, deferred -> {
            long now = deferred.length();
            if (now <= expected[0]) {
                expected[0] = now;
                return DeferredPhotoWatch.Result.IGNORED;
            }
            // Only growth is the camera writing its full-size picture over the draft. A shrink, or
            // a tiny metadata correction, must not blur a band that is already present.
            if (now - expected[0] < Math.max(4096L, expected[0] / 50)) {
                return DeferredPhotoWatch.Result.IGNORED;
            }
            Log.i(TAG, deferred.getName() + " was replaced by the camera (" + expected[0]
                + " -> " + now + " B), softening again");
            byte[] fresh = JpegFile.readAll(deferred);
            if (fresh == null || !JpegFile.complete(fresh)) {
                return DeferredPhotoWatch.Result.IGNORED;
            }
            long result = bake(deferred, fresh, plan);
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
        synchronized (NaturalSoftenSave.class) {
            if (worker == null) {
                worker = new ThreadPoolExecutor(
                    1, 1, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(MAX_PENDING_REWRITES),
                    runnable -> {
                        Thread thread = new Thread(runnable, "omnicam-natural");
                        thread.setDaemon(true);
                        return thread;
                    },
                    new ThreadPoolExecutor.AbortPolicy());
            }
            return worker;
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

    /** What this save needs; the master switch off means nothing. */
    private static Plan plan() {
        if (!Settings.get(ModuleSettings.NATURAL_MODE)) return new Plan(0, false, false);
        int soften = Settings.getInt(ModuleSettings.NATURAL_SOFTEN);
        if ("0".equals(prop(PROP_OFF, "1"))) soften = 0;
        return new Plan(soften <= 0 ? 0 : Math.min(100, soften),
            Settings.get(ModuleSettings.NATURAL_NO_LCE),
            Settings.get(ModuleSettings.NATURAL_NO_TELE_CONTRAST));
    }

    /** EXIF focal length in 35 mm terms; 0 when the frame carries none. */
    private static int focal35(byte[] jpeg) {
        try {
            ExifInterface exif = new ExifInterface(new ByteArrayInputStream(jpeg));
            return exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0);
        } catch (Throwable error) {
            return 0;
        }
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
