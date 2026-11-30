package local.jiege.hook.pop;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.io.ByteArrayOutputStream;
import local.jiege.hook.common.JpegExif;
import local.jiege.hook.common.Log;

/**
 * POP fish-eye, still half, done in software.
 *
 * <p>On PKJ110 the lens previews correctly once the Meishe library is swapped in, but the saved
 * frame never carries it: the still is produced by APS, whose fish-eye parameter the X8U engine does
 * not read ({@code mbFishEyeEnable} stays false, and the {@code retro_fish_eye_enable} channel only
 * reaches the preview). The V4 port sidesteps that by warping the finished JPEG, and the measurement
 * here matches its output: the lens is replaced by a circular barrel projection painted over black.
 *
 * <p>The hook is the last place the camera has the image as bytes:
 * {@code FormatConverter.getDataFromHardwareBuffer} hands the encoder's output to the saver. The
 * buffer is decoded, warped with a 48 x 48 mesh ({@code Canvas.drawBitmapMesh}), the original Exif
 * segment is spliced back in and the result takes the place of the original bytes.
 *
 * <p>Only runs while the POP lens is on ({@link PopFisheyeSupport#lensRequested()}), only for real
 * stills, and only for JPEG payloads. {@code persist.omnicam.fisheye.still=0} turns it off without a
 * rebuild.
 */
public final class PopStillFisheye {
    private static final String TAG = "PopStillFish";
    private static final String CONVERTER = "com.oplus.camera.jni.FormatConverter";
    private static final String PROP = "persist.omnicam.fisheye.still";
    /** Below this a payload is a thumbnail or a preview dump, never the frame the user keeps. */
    private static final int MIN_STILL_BYTES = 900 * 1024;
    /** Mesh resolution; V4 uses 48 and it is smooth enough at 50 MP without costing seconds. */
    private static final int MESH = 48;
    /** {@code Math.atan(r) / (r * PI / 4)} at r -> 0. */
    private static final double CENTRE_SLOPE = 4.0 / Math.PI;
    private static volatile boolean installed;

    private PopStillFisheye() {}

    public static synchronized void install(ClassLoader classLoader) {
        if (installed) return;
        installed = true;
        if (!enabled()) {
            Log.i(TAG, "still fish-eye off by property");
            return;
        }
        try {
            Class<?> converter = XposedHelpers.findClass(CONVERTER, classLoader);
            XposedBridge.hookAllMethods(converter, "getDataFromHardwareBuffer", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (!PopFisheyeSupport.lensRequested()) return;
                    Object result = param.getResult();
                    if (!(result instanceof byte[])) return;
                    byte[] jpeg = (byte[]) result;
                    if (!isStillJpeg(jpeg)) return;
                    try {
                        byte[] warped = render(jpeg);
                        if (warped != null && warped.length > 0) {
                            param.setResult(warped);
                            Log.i(TAG, "still warped " + jpeg.length + " -> " + warped.length);
                        }
                    } catch (Throwable error) {
                        Log.e(TAG, "still fish-eye failed", error);
                    }
                }
            });
            Log.i(TAG, "still fish-eye installed on " + CONVERTER);
        } catch (Throwable error) {
            Log.e(TAG, "still fish-eye unavailable", error);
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

    /** Decode, warp, re-encode with the original Exif segment put back on top. */
    private static byte[] render(byte[] jpeg) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
        if (source == null) return null;
        Bitmap warped = null;
        try {
            warped = circular(source);
            ByteArrayOutputStream out = new ByteArrayOutputStream(jpeg.length);
            if (!warped.compress(Bitmap.CompressFormat.JPEG, 96, out)) return null;
            return JpegExif.splice(jpeg, out.toByteArray());
        } finally {
            if (warped != null && warped != source) warped.recycle();
            source.recycle();
        }
    }

    /**
     * The circular projection. For every mesh vertex the destination coordinate is normalised by the
     * short half extent, run through {@code atan(r) / (r * PI / 4)} and scaled back by the circle
     * radius, so the centre is magnified and the rim is squeezed; the corners fall outside and stay
     * black. A radial gradient fading over the last pixel softens the rim the way the preview does.
     */
    private static Bitmap circular(Bitmap source) {
        int width = source.getWidth();
        int height = source.getHeight();
        float cx = width * 0.5f;
        float cy = height * 0.5f;
        float base = Math.min(cx, cy);
        float radius = base * 0.997f;
        float[] verts = new float[(MESH + 1) * (MESH + 1) * 2];
        int at = 0;
        for (int y = 0; y <= MESH; y++) {
            float ny = (y / (float) MESH * height - cy) / base;
            for (int x = 0; x <= MESH; x++) {
                float nx = (x / (float) MESH * width - cx) / base;
                double r = Math.hypot(nx, ny);
                double slope = r < 1e-6
                    ? CENTRE_SLOPE
                    : Math.atan(r) / (r * Math.PI / 4.0);
                verts[at++] = (float) (nx * slope) * radius + cx;
                verts[at++] = (float) (ny * slope) * radius + cy;
            }
        }
        Bitmap out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        canvas.drawColor(Color.BLACK);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        canvas.drawBitmapMesh(source, MESH, MESH, verts, 0, null, 0, paint);
        Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        rim.setShader(new RadialGradient(cx, cy, radius,
            new int[] {0x00000000, 0xFF000000},
            new float[] {1f - 1f / radius, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, width, height, rim);
        return out;
    }

}
