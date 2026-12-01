package local.jiege.hook.filllight;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.settings.ModuleSettings;

/**
 * AI 人像补光: fills the face on a still, either locally or through the system AI unit.
 *
 * <p>The pill in the viewfinder ({@link FillLightFaces}) reports when a face is there. The fill
 * itself has two paths and only one of them is on by default:
 *
 * <ul>
 *   <li><b>Cloud</b> ({@link FillLightCloud}, {@code persist.omnicam.fillcloud=1}): sends the frame
 *       to the system AI unit {@code cloud_fill_light} - the same ability the gallery's AI editing
 *       uses - and blends the answer back. Best quality, but a few seconds per photo and it uploads
 *       the frame, so it is off unless switched on.</li>
 *   <li><b>Local</b> ({@link FillLightEngine}, {@code persist.omnicam.fillstill=1}): a classical
 *       face-aware shadow lift, no upload. Kept only as an offline fallback.</li>
 * </ul>
 *
 * <p>Both sit on {@code com.oplus.camera.jni.FormatConverter.getDataFromHardwareBuffer}, the JPEG
 * junction the still palette and the fisheye already use. That junction has been measured to hand
 * over a 3072x4096 copy while the camera saves 4928x6560 from its own encoder, so <em>neither path
 * reaches the saved photo</em> today; see {@code docs/FILLLIGHT.md} for the segment proof and the
 * remaining landing points.
 *
 * <p>Settings: {@code ai_fill_light} (on by default) only enables the pill; {@code
 * ai_fill_light_strength} 0-100 applies to the local path.
 */
public final class FillLight {
    private static final String TAG = "FillLight";
    private static final String CONVERTER = "com.oplus.camera.jni.FormatConverter";
    /**
     * The JPEG this junction hands over is a 3072x4096 copy; the camera saves 4928x6560 from its own
     * encoder, so replacing these bytes never reaches the photo (proved by the vendor APP2/APP4
     * segments still being intact on a "filled" shot). Off until the fill moves into the capture
     * pipeline; {@code setprop persist.omnicam.fillstill 1} re-enables it for experiments.
     */
    private static final String PROP = "persist.omnicam.fillstill";
    /**
     * The cloud path, off by default for the same reason plus two of its own: it uploads the frame
     * (a privacy decision the user has to make) and it costs a few seconds per photo.
     * {@code setprop persist.omnicam.fillcloud 1} turns it on.
     */
    private static final String PROP_CLOUD = "persist.omnicam.fillcloud";

    /** The saver hands over thumbnails too; only a full frame is worth the transform. */
    private static final int MIN_STILL_BYTES = 900 * 1024;

    private static volatile boolean installed;
    private static volatile boolean skippedLogged;

    private FillLight() {}

    public static void installCamera(ClassLoader classLoader) {
        if (installed) return;
        installed = true;
        FillLightFaces.install(classLoader);
        FillLightCloud.setClassLoader(classLoader);
        if (!Settings.get(ModuleSettings.AI_FILL_LIGHT)) {
            Log.i(TAG, "fill light off by setting");
        }
        boolean cloud = flag(PROP_CLOUD);
        boolean local = flag(PROP);
        if (!cloud && !local) {
            Log.i(TAG, "still fill off: neither " + PROP_CLOUD + " nor " + PROP
                + " is set, and " + CONVERTER + " does not carry the saved bytes anyway");
            return;
        }
        try {
            Class<?> converter = XposedHelpers.findClass(CONVERTER, classLoader);
            XposedBridge.hookAllMethods(converter, "getDataFromHardwareBuffer", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    Object result = param.getResult();
                    if (!(result instanceof byte[])) return;
                    byte[] jpeg = (byte[]) result;
                    if (!isStillJpeg(jpeg)) return;
                    if (!Settings.get(ModuleSettings.AI_FILL_LIGHT)) return;
                    if (!FillLightFaces.faceRecently()) {
                        if (!skippedLogged) {
                            skippedLogged = true;
                            Log.i(TAG, "still " + jpeg.length + " B skipped: no recent face");
                        }
                        return;
                    }
                    try {
                        if (cloud) {
                            // The cloud answer is not a replacement for this frame: it is a couple of
                            // megapixels and generative, and this junction is not what the camera
                            // saves anyway. FillLightCloud applies its lighting to the saved file.
                            FillLightCloud.fill(context(), jpeg);
                            return;
                        }
                        byte[] out = FillLightEngine.render(jpeg,
                            Settings.getInt(ModuleSettings.AI_FILL_LIGHT_STRENGTH) / 100f);
                        if (out != null && out.length > 0) {
                            param.setResult(out);
                        }
                    } catch (Throwable error) {
                        Log.e(TAG, "fill render failed " + error.getClass().getSimpleName()
                                + ": " + error.getMessage(), error);
                    }
                }
            });
            Log.i(TAG, "fill light installed on " + CONVERTER + " cloud=" + cloud + " local=" + local);
        } catch (Throwable error) {
            Log.e(TAG, "fill light unavailable", error);
        }
    }

    /** The process's own context; the AI unit client needs one to reach its service. */
    private static android.content.Context context() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object app = activityThread.getMethod("currentApplication").invoke(null);
            return app instanceof android.content.Context ? (android.content.Context) app : null;
        } catch (Throwable error) {
            return null;
        }
    }

    /** A 0/1 system property gate; anything but "0" is on. */
    private static boolean flag(String name) {
        try {
            Class<?> type = Class.forName("android.os.SystemProperties");
            Object value = type.getMethod("get", String.class, String.class)
                .invoke(null, name, "0");
            return !"0".equals(String.valueOf(value).trim());
        } catch (Throwable error) {
            return false;
        }
    }

    /** {@code persist.omnicam.fillstill}, default off; see {@link #PROP}. */
    private static boolean stillEnabled() {
        try {
            Class<?> type = Class.forName("android.os.SystemProperties");
            Object value = type.getMethod("get", String.class, String.class)
                .invoke(null, PROP, "0");
            return !"0".equals(String.valueOf(value).trim());
        } catch (Throwable error) {
            return false;
        }
    }

    private static boolean isStillJpeg(byte[] data) {
        if (data.length < MIN_STILL_BYTES) return false;
        return (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8
            && (data[2] & 0xFF) == 0xFF;
    }
}
