package local.jiege.hook.master;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.ByteArrayOutputStream;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.JpegExif;
import local.jiege.hook.common.Log;

/**
 * Carries the palette dial into the saved frame.
 *
 * <p>The still pipeline in master mode only ever receives two scalars -- a contrast and a
 * saturation -- and applies them as a one-dimensional S-curve, which is why a dial position reads
 * as a tenth of what the viewfinder shows. The viewfinder itself is not built from those scalars:
 * {@code Lut3dDataManager.p()} hands the tone pair to {@code CombineLutHelper.process} and gets a
 * 64^3 table back, and that table is what the GL shader samples.
 *
 * <p>{@link LutProbe} keeps the table built while the palette was armed. On that path the table is
 * identity at tone 0 / saturation 0 and is exactly the dial everywhere else, so it can be applied
 * to the saved frame as-is -- no inverse, no re-derivation. The transform is resampled to a 33^3
 * byte cube once per table and looked up trilinearly per pixel.
 *
 * <p>Disable with {@code persist.omnicam.palettestill=0}, or leave the palette path alone with
 * {@code persist.omnicam.palettepath=0} (then no armed table is ever built).
 */
final class MasterStill {
    private static final String TAG = "MasterStill";
    private static final String CONVERTER = "com.oplus.camera.jni.FormatConverter";
    private static final String PROP = "persist.omnicam.palettestill";

    /** The saver hands over thumbnails too; only a full frame is worth the transform. */
    private static final int MIN_STILL_BYTES = 900 * 1024;

    /** Sampling cube: 33^3 keeps the error under a code value and fits in the CPU cache. */
    private static final int SIDE = 33;
    private static final int EDGE = SIDE - 1;

    private static volatile boolean installed;

    /** Resampled table, together with the source it came from (the camera rebuilds per dial step). */
    private static byte[] cube;
    private static float[] cubeSource;

    private MasterStill() {
    }

    static synchronized void install(ClassLoader classLoader) {
        if (installed) return;
        installed = true;
        if (!enabled()) {
            Log.i(TAG, "still palette off by property");
            return;
        }
        try {
            Class<?> converter = XposedHelpers.findClass(CONVERTER, classLoader);
            XposedBridge.hookAllMethods(converter, "getDataFromHardwareBuffer", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    float[] lut = LutProbe.stillTable();
                    if (lut == null) return;
                    Object result = param.getResult();
                    if (!(result instanceof byte[])) return;
                    byte[] jpeg = (byte[]) result;
                    if (!isStillJpeg(jpeg)) return;
                    try {
                        long started = System.currentTimeMillis();
                        byte[] out = render(jpeg, lut);
                        if (out != null && out.length > 0) {
                            param.setResult(out);
                            Log.i(TAG, "dial applied " + jpeg.length + " -> " + out.length
                                    + " in " + (System.currentTimeMillis() - started) + " ms");
                        }
                    } catch (Throwable error) {
                        Log.e(TAG, "dial apply failed " + error.getClass().getSimpleName()
                                + ": " + error.getMessage(), error);
                    }
                }
            });
            Log.i(TAG, "still palette installed on " + CONVERTER);
        } catch (Throwable error) {
            Log.e(TAG, "still palette unavailable", error);
        }
    }

    private static boolean enabled() {
        try {
            Class<?> type = Class.forName("android.os.SystemProperties");
            Object value = type.getMethod("get", String.class, String.class)
                .invoke(null, PROP, "1");
            return !"0".equals(String.valueOf(value).trim());
        } catch (Throwable error) {
            return true;
        }
    }

    private static boolean isStillJpeg(byte[] data) {
        if (data.length < MIN_STILL_BYTES) return false;
        return (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8
            && (data[2] & 0xFF) == 0xFF;
    }

    private static byte[] render(byte[] jpeg, float[] lut) {
        byte[] table = cube(lut);
        if (table == null) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        // A decoded bitmap is immutable; setPixels() would throw IllegalStateException on it.
        options.inMutable = true;
        Bitmap source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
        if (source == null) return null;
        if (!source.isMutable()) {
            Bitmap copy = source.copy(Bitmap.Config.ARGB_8888, true);
            source.recycle();
            source = copy;
            if (source == null) return null;
        }
        try {
            int width = source.getWidth();
            int height = source.getHeight();
            // 50 MP frames would need a 200 MB int[]; leave them alone rather than OOM the process.
            if ((long) width * height > 25_000_000L) {
                Log.i(TAG, "frame too large for the dial table: " + width + "x" + height);
                return null;
            }
            int[] pixels = new int[width * height];
            source.getPixels(pixels, 0, width, 0, 0, width, height);
            map(pixels, table);
            source.setPixels(pixels, 0, width, 0, 0, width, height);
            ByteArrayOutputStream out = new ByteArrayOutputStream(jpeg.length);
            if (!source.compress(Bitmap.CompressFormat.JPEG, 96, out)) return null;
            return JpegExif.splice(jpeg, out.toByteArray());
        } finally {
            source.recycle();
        }
    }

    /** {@code Cube -> SIDE^3 * 3 bytes}, rebuilt only when the camera hands over a new table. */
    private static synchronized byte[] cube(float[] lut) {
        if (lut == cubeSource && cube != null) return cube;
        int size = LutProbe.sizeOf(lut);
        if (size < 2) return null;
        byte[] out = new byte[SIDE * SIDE * SIDE * 3];
        int at = 0;
        for (int b = 0; b < SIDE; b++) {
            double bz = (double) b * (size - 1) / EDGE;
            for (int g = 0; g < SIDE; g++) {
                double gy = (double) g * (size - 1) / EDGE;
                for (int r = 0; r < SIDE; r++) {
                    double rx = (double) r * (size - 1) / EDGE;
                    int r0 = (int) rx, g0 = (int) gy, b0 = (int) bz;
                    int r1 = Math.min(r0 + 1, size - 1);
                    int g1 = Math.min(g0 + 1, size - 1);
                    int b1 = Math.min(b0 + 1, size - 1);
                    double fr = rx - r0, fg = gy - g0, fb = bz - b0;
                    for (int c = 0; c < 3; c++) {
                        double v000 = lut[((b0 * size + g0) * size + r0) * 3 + c];
                        double v100 = lut[((b0 * size + g0) * size + r1) * 3 + c];
                        double v010 = lut[((b0 * size + g1) * size + r0) * 3 + c];
                        double v110 = lut[((b0 * size + g1) * size + r1) * 3 + c];
                        double v001 = lut[((b1 * size + g0) * size + r0) * 3 + c];
                        double v101 = lut[((b1 * size + g0) * size + r1) * 3 + c];
                        double v011 = lut[((b1 * size + g1) * size + r0) * 3 + c];
                        double v111 = lut[((b1 * size + g1) * size + r1) * 3 + c];
                        double lo = (v000 * (1 - fr) + v100 * fr) * (1 - fg)
                                  + (v010 * (1 - fr) + v110 * fr) * fg;
                        double hi = (v001 * (1 - fr) + v101 * fr) * (1 - fg)
                                  + (v011 * (1 - fr) + v111 * fr) * fg;
                        double v = (lo * (1 - fb) + hi * fb) * 255.0;
                        out[at++] = (byte) Math.max(0, Math.min(255, (int) Math.round(v)));
                    }
                }
            }
        }
        cube = out;
        cubeSource = lut;
        return out;
    }

    /**
     * Integer trilinear lookup over the whole frame. R fastest, matching {@code ((b*SIDE+g)*SIDE+r)*3}.
     */
    private static void map(int[] pixels, byte[] table) {
        for (int i = 0; i < pixels.length; i++) {
            int argb = pixels[i];
            int r = (argb >> 16) & 0xFF;
            int g = (argb >> 8) & 0xFF;
            int b = argb & 0xFF;

            int rx = (r * EDGE * 256) / 255;
            int gy = (g * EDGE * 256) / 255;
            int bz = (b * EDGE * 256) / 255;
            int r0 = rx >> 8, g0 = gy >> 8, b0 = bz >> 8;
            int r1 = r0 < EDGE ? r0 + 1 : r0;
            int g1 = g0 < EDGE ? g0 + 1 : g0;
            int b1 = b0 < EDGE ? b0 + 1 : b0;
            int fr = rx & 0xFF, fg = gy & 0xFF, fb = bz & 0xFF;
            int ifr = 256 - fr, ifg = 256 - fg, ifb = 256 - fb;

            int i000 = ((b0 * SIDE + g0) * SIDE + r0) * 3;
            int i100 = ((b0 * SIDE + g0) * SIDE + r1) * 3;
            int i010 = ((b0 * SIDE + g1) * SIDE + r0) * 3;
            int i110 = ((b0 * SIDE + g1) * SIDE + r1) * 3;
            int i001 = ((b1 * SIDE + g0) * SIDE + r0) * 3;
            int i101 = ((b1 * SIDE + g0) * SIDE + r1) * 3;
            int i011 = ((b1 * SIDE + g1) * SIDE + r0) * 3;
            int i111 = ((b1 * SIDE + g1) * SIDE + r1) * 3;

            int nr = 0, ng = 0, nb = 0;
            for (int c = 0; c < 3; c++) {
                int v000 = table[i000 + c] & 0xFF;
                int v100 = table[i100 + c] & 0xFF;
                int v010 = table[i010 + c] & 0xFF;
                int v110 = table[i110 + c] & 0xFF;
                int v001 = table[i001 + c] & 0xFF;
                int v101 = table[i101 + c] & 0xFF;
                int v011 = table[i011 + c] & 0xFF;
                int v111 = table[i111 + c] & 0xFF;
                int lo = ((v000 * ifr + v100 * fr) >> 8) * ifg
                       + ((v010 * ifr + v110 * fr) >> 8) * fg;
                int hi = ((v001 * ifr + v101 * fr) >> 8) * ifg
                       + ((v011 * ifr + v111 * fr) >> 8) * fg;
                int v = ((lo >> 8) * ifb + (hi >> 8) * fb) >> 8;
                if (v < 0) v = 0; else if (v > 255) v = 255;
                if (c == 0) nr = v; else if (c == 1) ng = v; else nb = v;
            }
            pixels[i] = (argb & 0xFF000000) | (nr << 16) | (ng << 8) | nb;
        }
    }
}
