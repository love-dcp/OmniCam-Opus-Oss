package local.jiege.hook.filllight;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.settings.ModuleSettings;

/**
 * AI 人像补光: applies a local face-aware fill light to the saved still.
 *
 * <p>Sits on the same junction the still palette and the fisheye already use
 * ({@code com.oplus.camera.jni.FormatConverter.getDataFromHardwareBuffer}, which hands over the
 * full-size JPEG before the saver), so every mode that produces a normal still goes through it.
 *
 * <p>Two gates keep the frame untouched unless a face actually needs light: the camera's own face
 * detection must have reported a face recently ({@link FillLightFaces}), and the skin-tone
 * measurement on the still itself must show the face darker than the scene (see
 * {@link FillLightEngine}).
 *
 * <p>Settings: {@code ai_fill_light} (on by default), {@code ai_fill_light_strength} 0-100.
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

    /** The saver hands over thumbnails too; only a full frame is worth the transform. */
    private static final int MIN_STILL_BYTES = 900 * 1024;

    private static volatile boolean installed;
    private static volatile boolean skippedLogged;

    private FillLight() {}

    public static void installCamera(ClassLoader classLoader) {
        if (installed) return;
        installed = true;
        FillLightFaces.install(classLoader);
        if (!Settings.get(ModuleSettings.AI_FILL_LIGHT)) {
            Log.i(TAG, "fill light off by setting");
        }
        try {
            Class<?> converter = XposedHelpers.findClass(CONVERTER, classLoader);
            if (!stillEnabled()) {
                Log.i(TAG, "still fill off: the saver's JPEG never comes through " + CONVERTER);
                return;
            }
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
                        float strength = Settings.getInt(ModuleSettings.AI_FILL_LIGHT_STRENGTH) / 100f;
                        byte[] out = FillLightEngine.render(jpeg, strength);
                        if (out != null && out.length > 0) {
                            param.setResult(out);
                        }
                    } catch (Throwable error) {
                        Log.e(TAG, "fill render failed " + error.getClass().getSimpleName()
                                + ": " + error.getMessage(), error);
                    }
                }
            });
            Log.i(TAG, "fill light installed on " + CONVERTER);
        } catch (Throwable error) {
            Log.e(TAG, "fill light unavailable", error);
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
