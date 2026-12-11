package local.jiege.hook.selfie;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;
import android.net.Uri;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodHook.MethodHookParam;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import local.jiege.hook.common.DeferredPhotoWatch;
import local.jiege.hook.common.JpegFile;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.PhotoFile;
import local.jiege.hook.common.Props;

/**
 * A small, skin-selective colour correction for front-camera stills in the plain photo mode.
 *
 * <p>The X9U's photo mode exposes a front selfie more than its portrait mode: the measured face
 * luma is about 164 against 134 in portrait, and the camera applies the ordinary photo pipeline
 * without {@code aps_algo_single_portrait}. With every module hook disabled the saved photo still
 * had the same red bias, so this is an original camera look rather than fill light, a module LUT,
 * or the palette. Correcting the original pipeline from here would risk every other photo mode;
 * this class changes only the saved front-photo still, after the camera has finished with it.
 *
 * <p>The correction works in BT.601 Cr/Cb and is limited by a soft skin mask. It leaves Y
 * untouched, uses the high-Cr skin tail to decide whether a face is actually red, and moves Cr/Cb
 * back toward the portrait-mode reference. Keeping the original Ultra HDR gain map is important:
 * it is effectively monochrome and carries the brightness the gallery expects. Dropping it made
 * the same face visibly darker even though the SDR Y plane had not changed.
 *
 * <p>This rewrite is opt-in. The latest module-off X9U samples were visually confirmed correct
 * even though their Cr statistics were warmer than the portrait reference. Automatic correction
 * therefore treated normal camera warmth as a defect and made the saved colour depend on the
 * module. Keep the stock JPEG unless the user explicitly enables this experiment:
 *
 * <pre>
 * setprop persist.omnicam.selfieskin 1
 * setprop persist.omnicam.selfieskin.strength 40
 * </pre>
 */
public final class FrontSelfieSkin {
    private static final String TAG = "FrontSelfieSkin";
    private static final String QUEUE = "in.k";
    private static final String PICTURE = "com.oplus.camera.picturestore.CameraPicture";
    private static final String MODE = "common";
    private static final String PROP_ON = "persist.omnicam.selfieskin";
    private static final String PROP_STRENGTH = "persist.omnicam.selfieskin.strength";

    /** q97 keeps the detail of the 32 MP front still; the edit itself is chroma-only. */
    private static final int QUALITY = 97;
    /** The X9U's 25 MP front photo is 4928x6560 (32.3 MP), so the old 30 MP guard was too low. */
    private static final int MAX_PIXELS = 36_000_000;
    private static final int MAX_DECODE_BYTES = 192 * 1024 * 1024;
    private static final int ANALYSIS_SAMPLES = 160_000;
    private static final int BAND_ROWS = 256;
    private static final long WAIT_MS = 25_000L;
    private static final long QUIET_MS = 1_200L;
    /*
     * The camera first posts a small quick JPEG under the final name, then replaces it with the
     * full-resolution picture after APS has finished. On a loaded X9U that second write was
     * measured at about 129 seconds, just after the old two-minute watch window had expired.
     * Keep watching long enough to cover the deferred full-resolution save, and notice a rewrite
     * even when its length happens to match the quick file.
     */
    private static final long WATCH_MS = 300_000L;
    private static final int WATCH_REPAIRS = 3;
    private static final long RETRY = -2L;
    /** A 32 MP rewrite needs roughly 160 MB; never queue an unbounded burst behind the worker. */
    private static final int MAX_PENDING_REWRITES = 4;
    /**
     * The normal-photo face is much redder than the portrait reference. The old broad-skin mean
     * diluted that red tail with hair, background and neutral skin, so it barely corrected the
     * cheeks. Measure the Cr>=145 skin tail instead. The final target is a little above portrait
     * Cr so the result stays warm rather than turning cyan.
     */
    private static final float TARGET_CR = 146.5f;
    private static final float TARGET_CB = 117.0f;
    private static final float MIN_CHROMA_SCALE = 0.55f;
    private static final float RED_SKIN_CR = 145.0f;
    private static final float RED_TRIGGER_CR = 149.0f;
    private static final float RED_TRIGGER_RG = 1.25f;
    private static final float CB_LIFT_TRIGGER = 114.0f;
    private static final float MIN_RED_FRACTION = 0.10f;
    private static final float CR_TAIL_CEILING = 150.0f;
    private static final float CB_CEILING = 119.0f;
    /**
     * A JPEG comment marks the corrected scan. The camera may touch the file again after the
     * module's atomic replacement; without this marker the deferred watcher would apply the same
     * skin transform repeatedly, eventually turning the face gray.
     */
    private static final byte[] PROCESSED_MARKER =
        "OmniCamSelfieSkin:v3".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    private static final byte[] FRONT_CAMERA = {
        'f', 'r', 'o', 'n', 't', ' ', 'c', 'a', 'm', 'e', 'r', 'a'
    };
    private static volatile ExecutorService worker;
    private static final Set<String> handled = new LinkedHashSet<>();

    private FrontSelfieSkin() {}

    public static void install(ClassLoader classLoader) {
        try {
            Class<?> queue = XposedHelpers.findClass(QUEUE, classLoader);
            XposedBridge.hookAllMethods(queue, "a", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length != 1 || !isPicture(param.args[0])) return;
                        consider(param.args[0]);
                    } catch (Throwable error) {
                        Log.e(TAG, "save hook failed", error);
                    }
                }
            });
            Log.i(TAG, "front selfie skin installed on " + QUEUE + ".a");
        } catch (Throwable error) {
            Log.e(TAG, "front selfie skin unavailable", error);
        }
    }

    private static boolean isPicture(Object value) {
        return value != null && PICTURE.equals(value.getClass().getName());
    }

    private static void consider(Object picture) {
        if (!enabled()) return;
        if (!"jpeg".equals(string(picture, "n"))) return;
        if (!MODE.equals(string(picture, "o"))) return;
        String path = resolve(field(picture, "g"));
        if (path == null) return;
        File photo = finalFile(path);
        synchronized (handled) {
            if (!handled.add(photo.getAbsolutePath())) return;
            if (handled.size() > 32) handled.remove(handled.iterator().next());
        }
        float strength = strength();
        worker().submit(() -> {
            try {
                rewrite(photo, strength);
            } catch (Throwable error) {
                Log.e(TAG, "rewrite failed for " + photo.getName(), error);
            }
        });
    }

    private static void rewrite(File photo, float strength) {
        byte[] original = await(photo);
        if (original == null) {
            Log.i(TAG, photo.getName() + " never turned up whole");
            return;
        }
        if (!isFrontCamera(original)) {
            Log.i(TAG, photo.getName() + " is not a front-camera still");
            return;
        }
        long written = bake(photo, original, strength);
        if (written == RETRY) {
            byte[] settled = await(photo);
            if (settled != null) written = bake(photo, settled, strength);
        }
        // The camera can post a small quick JPEG that is not representative of the final still.
        // Keep watching front photos even when the quick draft needs no change, otherwise the
        // later full-resolution write bypasses the correction completely.
        if (written > 0 || !isMarked(original)) watch(photo, strength);
    }

    private static byte[] await(File photo) {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        long lastLength = -1L;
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

    private static long bake(File photo, byte[] original, float strength) {
        if (isMarked(original)) {
            Log.i(TAG, photo.getName() + " already carries the selfie-skin marker");
            return -1;
        }
        long sourceModified = photo.lastModified();
        BitmapFactory.Options probe = new BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(original, 0, original.length, probe);
        if (probe.outWidth <= 0 || probe.outHeight <= 0) return -1;
        long pixels = (long) probe.outWidth * probe.outHeight;
        long memory = pixels * 4L;
        if (pixels > MAX_PIXELS || memory > MAX_DECODE_BYTES) {
            Log.i(TAG, "frame " + probe.outWidth + "x" + probe.outHeight
                + " is too large for the skin pass");
            return -1;
        }

        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB);
        options.inMutable = true;
        Bitmap bitmap = null;
        try {
            bitmap = BitmapFactory.decodeByteArray(original, 0, original.length, options);
            if (bitmap == null) return -1;
            if (!bitmap.isMutable()) {
                Bitmap copy = bitmap.copy(Bitmap.Config.ARGB_8888, true);
                bitmap.recycle();
                bitmap = copy;
                if (bitmap == null) return -1;
            }
            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            Stats stats = analyse(bitmap, strength, sourceModified);
            if (stats == null || stats.amount < 0.01f) {
                Log.i(TAG, "no red skin region in " + photo.getName() + ", left unchanged");
                return -1;
            }
            apply(bitmap, stats);
            ByteArrayOutputStream out =
                new ByteArrayOutputStream(Math.max(1 << 20, Math.min(8 << 20, original.length / 3)));
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)) return -1;
            byte[] encoded = out.toByteArray();
            bitmap.recycle();
            bitmap = null;

            // Keep the camera's HDR gain map. On the X9U it is effectively monochrome and mainly
            // restores display brightness; dropping it made the corrected face noticeably darker.
            // The edit here is a small chroma move, so the gain map still describes the same image.
            byte[] result = JpegFile.keepEverything(original, encoded, true);
            result = mark(result);
            if (!JpegFile.verifyMain(result, width, height)
                || !JpegFile.framesSane(result)) {
                Log.i(TAG, "rewritten still does not check out, keeping the camera's file");
                return -1;
            }
            if (photo.length() != original.length
                || photo.lastModified() != stats.sourceModified) {
                Log.i(TAG, photo.getName() + " changed while correcting ("
                    + original.length + " -> " + photo.length() + " B), retrying");
                return RETRY;
            }
            PhotoFile.replace(photo, result);
            PhotoFile.refresh(context(), photo);
            Log.i(TAG, "corrected " + photo.getName() + ", Cr " + format(stats.meanCr)
                + " -> " + format(stats.meanCr - stats.meanCrReduction)
                + ", Cb " + format(stats.meanCb)
                + " -> " + format(stats.meanCb + stats.meanCbLift)
                + ", skin " + stats.skinSamples + "/" + stats.samples
                + ", red tail Cr " + format(stats.redMeanCr)
                + "/Cb " + format(stats.redMeanCb)
                + " (" + stats.redSkinSamples + ")"
                + ", " + result.length + " B");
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

    private static Stats analyse(Bitmap bitmap, float strength, long sourceModified) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int step = Math.max(2, Math.round((float) Math.sqrt(
            (double) width * height / ANALYSIS_SAMPLES)));
        int[] row = new int[width];
        long samples = 0L;
        long skin = 0L;
        long redSkin = 0L;
        double sumR = 0, sumG = 0, sumB = 0, sumCr = 0, sumCb = 0;
        double redR = 0, redG = 0, redCr = 0, redCb = 0;
        float amount = Math.min(1f, strength / 0.4f);
        for (int y = 0; y < height; y += step) {
            bitmap.getPixels(row, 0, width, 0, y, width, 1);
            for (int x = 0; x < width; x += step) {
                int p = row[x];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                samples++;
                if (!plainSkin(r, g, b)) continue;
                int cbValue = cb(r, g, b);
                int crValue = cr(r, g, b);
                skin++;
                sumR += r;
                sumG += g;
                sumB += b;
                sumCr += crValue;
                sumCb += cbValue;
                if (crValue >= RED_SKIN_CR) {
                    redSkin++;
                    redR += r;
                    redG += g;
                    redCr += crValue;
                    redCb += cbValue;
                }
            }
        }
        if (samples == 0 || skin < Math.max(64L, Math.round(samples * 0.008))
            || redSkin < 32L) return null;
        float meanCr = (float) (sumCr / skin);
        float meanCb = (float) (sumCb / skin);
        float redMeanCr = (float) (redCr / redSkin);
        float redMeanCb = (float) (redCb / redSkin);
        float redMeanR = (float) (redR / redSkin);
        float redMeanG = (float) (redG / redSkin);
        float redFraction = (float) redSkin / skin;

        // A normal X9U reference measured Cr about 149 and R/G about 1.22 on its red tail.
        // Requiring both a high Cr tail and a strong R/G ratio leaves that stock look alone.
        float crScale = 1f;
        if (redMeanCr >= RED_TRIGGER_CR
            && redMeanR / Math.max(1f, redMeanG) >= RED_TRIGGER_RG) {
            crScale = targetScale(redMeanCr, TARGET_CR, false);
        }
        // Low Cb is the yellow-green side of the same cast. Lift it only when it is part of a
        // substantial red-skin population, not on a few isolated warm pixels.
        float cbScale = 1f;
        if (redMeanCb <= CB_LIFT_TRIGGER && redFraction >= MIN_RED_FRACTION) {
            cbScale = targetScale(redMeanCb, TARGET_CB, true);
        }
        if (crScale >= 0.999f && cbScale >= 0.999f) {
            Log.i(TAG, "skin stats Cr " + format(redMeanCr)
                + "/Cb " + format(redMeanCb)
                + ", red " + redSkin + "/" + skin
                + " (" + format(redFraction) + "), no correction needed");
            return null;
        }

        double sumCrCorrection = 0;
        double sumCbCorrection = 0;
        for (int y = 0; y < height; y += step) {
            bitmap.getPixels(row, 0, width, 0, y, width, 1);
            for (int x = 0; x < width; x += step) {
                int p = row[x];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                if (!plainSkin(r, g, b)) continue;
                float weight = skinWeight(r, g, b);
                sumCrCorrection += correctedCr(cr(r, g, b), crScale, amount, weight)
                    - cr(r, g, b);
                sumCbCorrection += correctedCb(cb(r, g, b), cbScale, amount, weight)
                    - cb(r, g, b);
            }
        }

        return new Stats(width, height, step, samples, skin, redSkin, meanCr, meanCb,
            redMeanCr, redMeanCb, crScale, cbScale, amount, sourceModified,
            (float) (-sumCrCorrection / skin), (float) (-sumCbCorrection / skin));
    }

    private static void apply(Bitmap bitmap, Stats stats) {
        int width = stats.width;
        int[] band = new int[width * BAND_ROWS];
        for (int top = 0; top < stats.height; top += BAND_ROWS) {
            int rows = Math.min(BAND_ROWS, stats.height - top);
            int count = width * rows;
            bitmap.getPixels(band, 0, width, 0, top, width, rows);
            for (int i = 0; i < count; i++) {
                int p = band[i];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                float weight = skinWeight(r, g, b);
                if (weight <= 0.003f) continue;
                int cr = cr(r, g, b);
                int cb = cb(r, g, b);
                float dCr = correctedCr(cr, stats.crScale, stats.amount, weight) - cr;
                float dCb = correctedCb(cb, stats.cbScale, stats.amount, weight) - cb;
                if (Math.abs(dCr) < 0.01f && Math.abs(dCb) < 0.01f) continue;
                int nr = clamp(r + 1.402f * dCr);
                int ng = clamp(g - 0.714f * dCr - 0.344f * dCb);
                int nb = clamp(b + 1.772f * dCb);
                band[i] = (p & 0xFF000000) | (nr << 16) | (ng << 8) | nb;
            }
            bitmap.setPixels(band, 0, width, 0, top, width, rows);
        }
    }

    private static float correctedCr(int cr, float scale, float amount, float weight) {
        float pixelScale = 1f - (1f - scale) * amount * weight;
        float value = 128f + (cr - 128f) * pixelScale;
        // Preserve cheek shading below the knee, but keep the small residual high-Cr tail from
        // becoming a hard red patch after the soft mask fades toward the face edge.
        if (scale < 0.999f) value = Math.min(CR_TAIL_CEILING, value);
        return value;
    }

    private static float correctedCb(int cb, float scale, float amount, float weight) {
        float pixelScale = 1f - (1f - scale) * amount * weight;
        float value = 128f + (cb - 128f) * pixelScale;
        if (scale < 0.999f) value = Math.min(CB_CEILING, value);
        return value;
    }

    private static boolean plainSkin(int r, int g, int b) {
        int y = luma(r, g, b);
        int cb = cb(r, g, b);
        int cr = cr(r, g, b);
        return y >= 30 && y <= 248 && cb >= 72 && cb <= 132
            && cr >= 127 && cr <= 182 && r >= Math.round(g * 0.96f) && r > b;
    }

    /**
     * A soft version of {@link #plainSkin}. It fades out at each edge of the broad skin box, so a
     * cheek edge gets less correction than its centre instead of producing a visible chroma seam.
     */
    private static float skinWeight(int r, int g, int b) {
        int y = luma(r, g, b);
        int cb = cb(r, g, b);
        int cr = cr(r, g, b);
        float weight = fade(y, 24, 38, 244, 254)
            * fade(cb, 66, 78, 126, 136)
            * fade(cr, 124, 134, 190, 200);
        if (weight <= 0f) return 0f;
        if (r < g * 0.94f || r <= b) weight *= 0.18f;
        return weight;
    }

    private static float fade(float value, float lowEdge, float lowFull,
                              float highFull, float highEdge) {
        if (value <= lowEdge || value >= highEdge) return 0f;
        if (value < lowFull) return (value - lowEdge) / (lowFull - lowEdge);
        if (value > highFull) return (highEdge - value) / (highEdge - highFull);
        return 1f;
    }

    private static float targetScale(float current, float target, boolean belowNeutral) {
        if (belowNeutral) {
            if (current >= target - 0.05f || current >= 128f) return 1f;
        } else {
            if (current <= target + 0.05f || current <= 128f) return 1f;
        }
        float scale = (target - 128f) / (current - 128f);
        return Math.max(MIN_CHROMA_SCALE, Math.min(1f, scale));
    }

    private static int luma(int r, int g, int b) {
        return (77 * r + 151 * g + 28 * b) >> 8;
    }

    private static int cb(int r, int g, int b) {
        return 128 + ((-43 * r - 85 * g + 128 * b) >> 8);
    }

    private static int cr(int r, int g, int b) {
        return 128 + ((128 * r - 107 * g - 21 * b) >> 8);
    }

    private static int clamp(float value) {
        return value < 0f ? 0 : (value > 255f ? 255 : Math.round(value));
    }

    private static boolean isMarked(byte[] jpeg) {
        if (jpeg == null || jpeg.length < 4) return false;
        int at = 2;
        int limit = Math.min(jpeg.length, 1024 * 1024);
        while (at + 4 <= limit && (jpeg[at] & 0xFF) == 0xFF) {
            int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xDA) break;
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                at += 2;
                continue;
            }
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            if (length < 2 || at + 2 + length > jpeg.length) break;
            if (marker == 0xFE && contains(jpeg, at + 4, at + 2 + length)) return true;
            at += 2 + length;
        }
        return false;
    }

    private static boolean contains(byte[] data, int from, int to) {
        if (to - from < PROCESSED_MARKER.length) return false;
        outer:
        for (int i = from; i + PROCESSED_MARKER.length <= to; i++) {
            for (int j = 0; j < PROCESSED_MARKER.length; j++) {
                if (data[i + j] != PROCESSED_MARKER[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static byte[] mark(byte[] jpeg) {
        if (jpeg == null || jpeg.length < 4 || isMarked(jpeg)) return jpeg;
        int length = PROCESSED_MARKER.length + 2;
        byte[] marked = new byte[jpeg.length + PROCESSED_MARKER.length + 4];
        marked[0] = jpeg[0];
        marked[1] = jpeg[1];
        marked[2] = (byte) 0xFF;
        marked[3] = (byte) 0xFE;
        marked[4] = (byte) (length >> 8);
        marked[5] = (byte) length;
        System.arraycopy(PROCESSED_MARKER, 0, marked, 6, PROCESSED_MARKER.length);
        System.arraycopy(jpeg, 2, marked, 6 + PROCESSED_MARKER.length, jpeg.length - 2);
        return marked;
    }

    /**
     * The camera's XMP lens string says {@code front camera}; sampling its absence on a rear photo
     * is the only camera-direction marker that survives in the saved file. The scan is metadata
     * only and stops before pixel data.
     */
    private static boolean isFrontCamera(byte[] jpeg) {
        int limit = Math.min(jpeg.length, 1024 * 1024);
        outer:
        for (int i = 0; i + FRONT_CAMERA.length <= limit; i++) {
            for (int j = 0; j < FRONT_CAMERA.length; j++) {
                int value = jpeg[i + j] & 0xFF;
                if (value >= 'A' && value <= 'Z') value += 'a' - 'A';
                if (value != FRONT_CAMERA[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static void watch(File photo, float strength) {
        DeferredPhotoWatch.watch(photo, worker(), WATCH_MS, WATCH_REPAIRS, 4096L,
            deferred -> repairDeferredSave(deferred, strength));
    }

    private static DeferredPhotoWatch.Result repairDeferredSave(File photo, float strength) {
        byte[] fresh = JpegFile.readAll(photo);
        if (fresh == null || !JpegFile.complete(fresh) || !isFrontCamera(fresh)) {
            return DeferredPhotoWatch.Result.IGNORED;
        }
        long result = bake(photo, fresh, strength);
        if (result > 0) {
            Log.i(TAG, photo.getName() + " final save corrected after deferred write");
            return DeferredPhotoWatch.Result.REPAIRED;
        }
        return result == RETRY
            ? DeferredPhotoWatch.Result.RETRY
            : DeferredPhotoWatch.Result.IGNORED;
    }

    private static ExecutorService worker() {
        ExecutorService current = worker;
        if (current != null) return current;
        synchronized (FrontSelfieSkin.class) {
            if (worker == null) {
                ThreadPoolExecutor pool = new ThreadPoolExecutor(
                    1, 1, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(MAX_PENDING_REWRITES),
                    runnable -> {
                        Thread thread = new Thread(runnable, "omnicam-selfie-skin");
                        thread.setDaemon(true);
                        return thread;
                    },
                    new ThreadPoolExecutor.DiscardOldestPolicy());
                worker = pool;
            }
            return worker;
        }
    }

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

    private static boolean enabled() {
        return "1".equals(Props.get(PROP_ON, "0"));
    }

    private static float strength() {
        int value = Props.getInt(PROP_STRENGTH, 40);
        return Math.max(0, Math.min(100, value)) / 100f;
    }

    private static String format(float value) {
        return String.format(java.util.Locale.US, "%.2f", value);
    }

    private static final class Stats {
        final int width;
        final int height;
        final int step;
        final long samples;
        final long skinSamples;
        final long redSkinSamples;
        final float meanCr;
        final float meanCb;
        final float redMeanCr;
        final float redMeanCb;
        final float crScale;
        final float cbScale;
        final float amount;
        final long sourceModified;
        final float meanCrReduction;
        final float meanCbLift;

        Stats(int width, int height, int step, long samples, long skinSamples,
              long redSkinSamples, float meanCr, float meanCb, float redMeanCr,
              float redMeanCb, float crScale, float cbScale, float amount, long sourceModified,
              float meanCrReduction, float meanCbLift) {
            this.width = width;
            this.height = height;
            this.step = step;
            this.samples = samples;
            this.skinSamples = skinSamples;
            this.redSkinSamples = redSkinSamples;
            this.meanCr = meanCr;
            this.meanCb = meanCb;
            this.redMeanCr = redMeanCr;
            this.redMeanCb = redMeanCb;
            this.crScale = crScale;
            this.cbScale = cbScale;
            this.amount = amount;
            this.sourceModified = sourceModified;
            this.meanCrReduction = meanCrReduction;
            this.meanCbLift = meanCbLift;
        }
    }
}
