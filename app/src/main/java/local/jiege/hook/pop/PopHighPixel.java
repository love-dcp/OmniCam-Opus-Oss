package local.jiege.hook.pop;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.Method;
import java.util.Arrays;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.settings.ModuleSettings;

/**
 * POP rear port: in good light, photo mode outputs 25M (5888x4416) instead of 12.5M. POP (retro
 * camera mode) already captures with the same full-pixel sensor mode and bracket decision, but
 * ApsProcessor.updateUpscaleSize applies the 25M output size only when the request's capture
 * mode is "photo_mode" or "super_text_mode".
 *
 * POP's preview decision leaves CameraRequestTag.mFullQBCOutputSizeType at zero. That field is
 * copied into the capture metadata and makes updateUpscaleSize choose a full-QBC size, so it has
 * to be set on the capture request as well. Setting only mCaptureMode during updateUpscaleSize
 * produces a larger, but still non-QBC, 3408x5488 image.
 *
 * While that method runs for a POP request, the capture mode is presented as "photo_mode"; it is
 * restored right after, so nothing else in the POP pipeline changes. Front POP never enters this
 * path: stock prepares its face retouch and preview buffers for the lower-resolution request, and
 * a full-QBC flag causes preview buffer exhaustion followed by an input-dispatch ANR.
 *
 * <p>Rear POP face captures must stay on the stock path. On PKJ110 the preview decision reports
 * feature 77 for this case; setting the full-QBC flag then makes BaseMode allocate an additional
 * 8192x6144 capture_full_size stream before APS starts. CameraServer cannot return the matching
 * metadata buffer, so the foreground capture never completes and the shutter stays stuck. This
 * happened even with PopFaceRetouchGuard installed, so the request itself has to remain at POP's
 * stock size. Keeping the feature check as well as mbIsDetectFace covers frame-to-frame detector
 * lag and prevents the known-bad stream combination.
 */
final class PopHighPixel {
    private static final String TAG = "PopPort";
    private static final String SDK = "com.oplus.ocs.camera.";
    private static final String PHOTO_MODE = "photo_mode";
    private static final String BEFORE_TAKE_PICTURE = "before_take_picture";
    private static final String SAVED_MODE = "pop.captureMode";
    private static final int POP_FACE_FEATURE = 77;

    private PopHighPixel() {}

    private static String cameraName(Object tag) {
        Object camera = XposedHelpers.getObjectField(tag, "mCameraType");
        return camera instanceof String ? (String) camera : "";
    }

    private static boolean isFrontCamera(Object tag) {
        return cameraName(tag).contains("front");
    }

    private static boolean mustKeepStockSize(Object tag) {
        return XposedHelpers.getBooleanField(tag, "mbIsDetectFace")
            || XposedHelpers.getIntField(tag, "mApsDecisionFeatureType") == POP_FACE_FEATURE;
    }

    static void install(ClassLoader classLoader) {
        // Temporary stability switch: PKJ110 rear POP still hangs on the non-face feature=61
        // 25MP path, and the module preference can remain cached as enabled in the running
        // camera process even after the on-disk preference is set to false. Keep POP on its
        // stock pipeline until the full-QBC path is reworked; ordinary photo-mode 25MP is a
        // separate hook and is not affected.
        Log.i(TAG, "POP high pixel disabled for stability");
    }

    @SuppressWarnings("unused")
    private static void installFullQbcHooks(ClassLoader classLoader) {
        Class<?> tagClass = XposedHelpers.findClass(SDK + "common.util.CameraRequestTag", classLoader);
        Class<?> retroMode = XposedHelpers.findClass(SDK + "producer.mode.RetroCameraMode", classLoader);
        XposedBridge.hookAllMethods(retroMode, "createRequestTag", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Object tag = param.getResult();
                if (tag == null || !(param.args.length > 3 && BEFORE_TAKE_PICTURE.equals(param.args[3]))) return;
                if (!Settings.get(ModuleSettings.POP_HIGH_PIXEL)) return;
                if (isFrontCamera(tag)) {
                    Log.i(TAG, "POP front request left on stock path camera=" + cameraName(tag));
                    return;
                }
                if (mustKeepStockSize(tag)) {
                    Log.i(TAG, "POP request left on stock path feature="
                        + XposedHelpers.getIntField(tag, "mApsDecisionFeatureType")
                        + " face=" + XposedHelpers.getBooleanField(tag, "mbIsDetectFace")
                        + " camera=" + cameraName(tag));
                    return;
                }
                XposedHelpers.setIntField(tag, "mFullQBCOutputSizeType", 1);
                Log.i(TAG, "POP request fullQBC=1 feature="
                    + XposedHelpers.getIntField(tag, "mApsDecisionFeatureType")
                    + " camera=" + cameraName(tag));
            }
        });

        Class<?> processor = XposedHelpers.findClass(SDK + "consumer.ApsProcessor", classLoader);
        Class<?> keys = XposedHelpers.findClass(SDK + "common.util.ParameterKeys", classLoader);
        final Object outputSizeKey = XposedHelpers.getStaticObjectField(keys, "KEY_OUTPUT_SIZE");
        int hooked = 0;
        for (Method method : processor.getDeclaredMethods()) {
            Class<?>[] parameters = method.getParameterTypes();
            if (!"updateUpscaleSize".equals(method.getName()) || parameters.length != 3 || parameters[2] != tagClass) continue;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    Object tag = param.args[2];
                    if (tag == null) return;
                    Object mode = XposedHelpers.getObjectField(tag, "mCaptureMode");
                    if (!(mode instanceof String) || !((String) mode).toLowerCase().contains("retro")) return;
                    if (!Settings.get(ModuleSettings.POP_HIGH_PIXEL)) return;
                    if (isFrontCamera(tag)) {
                        Log.i(TAG, "POP front capture left on stock path camera=" + cameraName(tag));
                        return;
                    }
                    if (mustKeepStockSize(tag)) {
                        Log.i(TAG, "POP capture left on stock path feature="
                            + XposedHelpers.getIntField(tag, "mApsDecisionFeatureType")
                            + " face=" + XposedHelpers.getBooleanField(tag, "mbIsDetectFace")
                            + " camera=" + cameraName(tag));
                        return;
                    }
                    boolean face = XposedHelpers.getBooleanField(tag, "mbIsDetectFace");
                    Log.i(TAG, "POP capture face=" + face + " feature=" + XposedHelpers.getObjectField(tag, "mApsDecisionFeatureType")
                        + " -> photo-mode output size");
                    Log.i(TAG, "POP size tag fullQBC=" + XposedHelpers.getIntField(tag, "mFullQBCOutputSizeType")
                        + " pipeline=" + XposedHelpers.getIntField(tag, "mMasterPipeline")
                        + " ratio=" + XposedHelpers.getIntField(tag, "mSizeRatioType")
                        + " sensorSizes=" + Arrays.toString((Object[]) XposedHelpers.getObjectField(tag, "mSensorSizes"))
                        + " upscale=" + Arrays.toString((int[]) XposedHelpers.getObjectField(tag, "mUpScaleOutputSize"))
                        + " hd=" + Arrays.toString((int[]) XposedHelpers.getObjectField(tag, "mHighDefinitionOutputSize"))
                        + " force=" + Arrays.toString((int[]) XposedHelpers.getObjectField(tag, "mForceUpScaleSize"))
                        + " algos=" + Arrays.toString((String[]) XposedHelpers.getObjectField(tag, "mApsAlgoFlags")));
                    param.setObjectExtra(SAVED_MODE, mode);
                    XposedHelpers.setObjectField(tag, "mCaptureMode", PHOTO_MODE);
                }

                @Override protected void afterHookedMethod(MethodHookParam param) {
                    Object mode = param.getObjectExtra(SAVED_MODE);
                    if (mode != null) {
                        Object outputSize = XposedHelpers.callMethod(param.args[1], "get", outputSizeKey);
                        Log.i(TAG, "POP size result=" + Arrays.toString((int[]) outputSize));
                        XposedHelpers.setObjectField(param.args[2], "mCaptureMode", mode);
                    }
                }
            });
            hooked++;
        }
        if (hooked == 0) throw new IllegalStateException("ApsProcessor.updateUpscaleSize(..., CameraRequestTag) not found");
    }
}
