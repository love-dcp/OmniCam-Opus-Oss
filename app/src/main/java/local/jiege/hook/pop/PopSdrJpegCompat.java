package local.jiege.hook.pop;

import android.graphics.Rect;
import android.graphics.YuvImage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.io.ByteArrayOutputStream;
import java.util.Locale;
import local.jiege.hook.common.DeviceProfile;
import local.jiege.hook.common.Log;

/**
 * X8U P010 -> JPEG save compatibility for the POP (retro camera) still.
 *
 * <p>On PKJ110 every POP capture comes back from APS as a P010 (10-bit) buffer regardless of the
 * Ultra HDR switch -- the capture surface is format 37 either way -- and the engine's own encoder
 * renders that buffer as if it were 8-bit, which crushes the saved JPEG several stops dark with a
 * red shift. Measured 2026-11-30 21:56: the CCD-film still IMG20261130215624 carries a mean RGB of
 * ~18 while the same scene through any non-retro film is normal, and the camera's own EXIF
 * thumbnail (encoded by the same engine path, before this module touches anything) is dark too.
 *
 * <p>Ported from OmniCam Muse V4's PopSdrJpegCompat + PopSdrJpegEncoder: hook
 * {@code ApsProcessor.onHeicReceived}, and for retro captures whose request did not enable Ultra
 * HDR (the POP SDR style removes retroCamera from the HDR capture list, see {@link PopSdrStyle})
 * convert the P010 buffer to an NV21 block and re-encode it as JPEG ourselves, then hand the
 * result to {@code onJpegReceived} instead of letting the engine encode it.
 *
 * <p>P010 layout: 16-bit little-endian samples with the 10-bit value in the top bits (low six
 * bits always zero), a full-resolution Y plane followed by an interleaved 16-bit UV plane. Taking
 * the high byte of each sample yields the 8-bit SDR frame.
 */
public final class PopSdrJpegCompat {
    private static final String TAG = "PopSdrJpeg";
    private static final String SDK = "com.oplus.ocs.camera.";
    /** Vendor P010 buffer type, and HAL_PIXEL_FORMAT_YCBCR_P010. */
    private static final int P010_VENDOR = 2141391882;
    private static final int P010_HAL = 54;
    /** ImageFormat.NV21. */
    private static final int NV21 = 17;
    /** JPEG buffer type on the APSCaptureBuffer contract. */
    private static final int TYPE_JPEG = 256;
    /** Guard against absurd allocations; POP stills are 12~50 MP but the compat targets SDR saves. */
    private static final int MAX_PIXELS = 16_000_000;

    private PopSdrJpegCompat() {}

    public static void install(ClassLoader classLoader) {
        if (!DeviceProfile.isPkj110()) return;
        try {
            XposedBridge.hookAllMethods(
                XposedHelpers.findClass(SDK + "consumer.ApsProcessor", classLoader),
                "onHeicReceived", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            handle(param);
                        } catch (Throwable error) {
                            Log.e(TAG, "P010 compat failed", error);
                        }
                    }
                });
            Log.i(TAG, "P010 -> JPEG save compatibility installed, follows POP SDR style");
        } catch (Throwable error) {
            Log.e(TAG, "P010 compat unavailable", error);
        }
    }

    private static void handle(XC_MethodHook.MethodHookParam param) {
        Object buffer = param.args == null || param.args.length == 0 ? null : param.args[0];
        if (buffer == null || !isRetroSdr(param.thisObject)) return;
        int type = XposedHelpers.getIntField(buffer, "mBufferType");
        if (type != P010_VENDOR && type != P010_HAL) return;
        if (XposedHelpers.getBooleanField(buffer, "mbHeifProcessInAps")) return;
        Object data = XposedHelpers.getObjectField(buffer, "mCopyBuffer");
        if (!(data instanceof byte[])) return;
        int width = XposedHelpers.getIntField(buffer, "mWidth");
        int height = XposedHelpers.getIntField(buffer, "mHeight");
        int stride = XposedHelpers.getIntField(buffer, "mStride");
        int scanline = XposedHelpers.getIntField(buffer, "mScanline");
        if (stride != width || scanline != height) {
            Log.i(TAG, "unsupported padded result; no guessed conversion");
            return;
        }
        long start = android.os.SystemClock.elapsedRealtime();
        byte[] jpeg;
        try {
            jpeg = encode((byte[]) data, width, height);
        } catch (Throwable error) {
            Log.e(TAG, "SDR encoding failed", error);
            return;
        }
        if (jpeg == null) {
            Log.i(TAG, "unsupported P010 shape or packing; conversion skipped");
            return;
        }
        XposedHelpers.setObjectField(buffer, "mCopyBuffer", jpeg);
        XposedHelpers.setIntField(buffer, "mBufferType", TYPE_JPEG);
        XposedHelpers.setLongField(buffer, "mDataSize", (long) jpeg.length);
        Log.i(TAG, "encoded " + width + "x" + height + " " + ((byte[]) data).length
            + " -> " + jpeg.length + " bytes in " + (android.os.SystemClock.elapsedRealtime() - start) + "ms");
        param.setResult(null);
        XposedHelpers.callMethod(param.thisObject, "onJpegReceived", buffer);
    }

    /** Retro capture whose request did not enable Ultra HDR (POP SDR style). */
    private static boolean isRetroSdr(Object processor) {
        try {
            Object tag = XposedHelpers.getObjectField(processor, "mApsRequestTag");
            String mode = String.valueOf(XposedHelpers.getObjectField(tag, "mModeName"))
                .toLowerCase(Locale.ROOT);
            return mode.contains("retro")
                && !XposedHelpers.getBooleanField(tag, "mbUltraHdrEnable");
        } catch (Throwable error) {
            return false;
        }
    }

    /**
     * P010 bytes to a JPEG, via a packed NV21 block. Returns null when the buffer does not have
     * the exact P010 shape (3 bytes per pixel, even size, the low six bits of sampled bytes zero).
     */
    private static byte[] encode(byte[] p010, int width, int height) {
        long pixels = (long) width * height;
        if (p010 == null || width < 2 || height < 2 || ((width | height) & 1) != 0
            || pixels > MAX_PIXELS || 3 * pixels != p010.length) return null;
        // Sample the plane every 194 bytes: on a real P010 the low six bits of the little-endian
        // sample bytes are always zero, so a nonzero one means this is some other 16-bit packing.
        for (int at = 0; at < p010.length; at += 194) {
            if ((p010[at] & 63) != 0) return null;
        }
        int count = (int) pixels;
        byte[] nv21 = new byte[count * 3 / 2];
        for (int i = 0; i < count; i++) nv21[i] = p010[i * 2 + 1];       // Y high bytes
        for (int i = 0; i < count / 4; i++) {                            // V,U high bytes
            int source = i * 4 + count * 2;
            int target = i * 2 + count;
            nv21[target] = p010[source + 3];
            nv21[target + 1] = p010[source + 1];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(65536, count / 3));
        if (!new YuvImage(nv21, NV21, width, height, null)
            .compressToJpeg(new Rect(0, 0, width, height), 100, out)) return null;
        byte[] jpeg = out.toByteArray();
        if (jpeg.length > 4 && (jpeg[0] & 255) == 255 && (jpeg[1] & 255) == 216) return jpeg;
        return null;
    }
}
