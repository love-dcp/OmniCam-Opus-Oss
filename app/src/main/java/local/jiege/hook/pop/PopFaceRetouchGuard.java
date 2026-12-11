package local.jiege.hook.pop;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Props;

/**
 * POP port: POP captures run the face-base retouch node
 * (aps_algo_facebase_retouch -> libOPAlgoCamAiUnifySkin, calculateMeanSkinColor /
 * fp16Tofp32_neon_accelerate_convert) against a ported pipeline whose capture buffers were not
 * tuned with it. Rear captures have crashed inside that node; 2026-12-10 device logs also show
 * that front POP loses its preview buffers and ANRs. Keep the node off both POP cameras.
 * Front POP also carries the filter node, which ordinary photo front capture does not, and the
 * filter node is the remaining POP-only stage in that failing path. Drop it for front captures
 * only while testing that distinction; rear POP keeps its filter. Ordinary photo, portrait and
 * other camera modes are untouched.
 *
 * <p>Front POP also inherits the rear camera's two-stream deferred-capture metadata even though
 * the front sensor delivers one image per timestamp. APS therefore waits forever for a stream
 * that never arrives. Keep the front POP request single-stream and synchronous at the APS layer.
 */
final class PopFaceRetouchGuard {
    private static final String TAG = "PopPort";
    private static final String SDK = "com.oplus.ocs.camera.";
    private static final String FACE_RETOUCH = "aps_algo_facebase_retouch";
    private static final String FILTER = "aps_algo_filter";
    private static final String WATERMARK = "aps_algo_watermark";
    private static final String FRONT_WATERMARK_PROPERTY =
        "persist.omnicam.pop.frontwatermarkguard";

    private PopFaceRetouchGuard() {}

    static void install(ClassLoader classLoader) {
        Class<?> processor = XposedHelpers.findClass(SDK + "consumer.ApsProcessor", classLoader);
        Class<?> tagClass = XposedHelpers.findClass(SDK + "common.util.CameraRequestTag", classLoader);
        Class<?> parameterKeys = XposedHelpers.findClass(
            SDK + "common.util.ParameterKeys", classLoader);
        Class<?> apsParameters = XposedHelpers.findClass(
            SDK + "consumer.apsAdapter.adapter.ApsParameters", classLoader);
        final Object algorithmKey = XposedHelpers.getStaticObjectField(
            parameterKeys, "KEY_CAPTURE_ALGO_LIST");
        final SyncKeys syncKeys = new SyncKeys(
            staticField(apsParameters, "KEY_CAPTURE_STREAM_NUMBER"),
            staticField(parameterKeys, "KEY_CAPTURE_JOB_TYPE"),
            staticField(parameterKeys, "KEY_200M_CAPTURE_DEFER_JOB_TYPE"),
            staticField(parameterKeys, "KEY_FORCE_START"),
            staticField(parameterKeys, "KEY_DEFER_JOB_GROUP_ID"),
            staticField(parameterKeys, "KEY_DEFER_JOB_ALL_QUICK_VISIBLE"),
            staticField(parameterKeys, "KEY_OTEST_FORCE_DEFER_JOB"),
            staticField(apsParameters, "KEY_DEFER_HIGH_PIXEL_200MP_ENABLE"),
            staticField(apsParameters, "KEY_IS_QUICK_SHOT_MODE"));
        XposedHelpers.findAndHookMethod(processor, "createMetaItemInfo", tagClass, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.hasThrowable()) return;
                Object tag = param.args[0];
                Object mode = XposedHelpers.getObjectField(tag, "mCaptureMode");
                if (!(mode instanceof String) || !((String) mode).toLowerCase().contains("retro")) return;
                int cameraId = XposedHelpers.getIntField(tag, "mRearFrontCameraId");
                boolean front = cameraId != 0 || cameraName(tag).contains("front");
                Object meta = param.getResult();
                if (front) {
                    PopFrontDeferGuard.markFrontPopRequest();
                    applyFrontSingleStreamSync(tag, meta, syncKeys);
                } else {
                    PopFrontDeferGuard.clearFrontPopRequest();
                }
                String[] algorithms = (String[]) XposedHelpers.callMethod(meta, "get", algorithmKey);
                Log.i(TAG, (front ? "front" : "rear") + " POP algorithms "
                    + Arrays.toString(algorithms));
                if (algorithms == null) return;
                boolean removeWatermark = front && Props.getInt(FRONT_WATERMARK_PROPERTY, 0) != 0;
                List<String> kept = new ArrayList<>();
                for (String algorithm : algorithms) {
                    if (FACE_RETOUCH.equals(algorithm)) continue;
                    if (front && FILTER.equals(algorithm)) continue;
                    if (removeWatermark && WATERMARK.equals(algorithm)) continue;
                    kept.add(algorithm);
                }
                if (kept.size() == algorithms.length) return;
                XposedHelpers.callMethod(meta, "setParameter", algorithmKey, (Object) kept.toArray(new String[0]));
                // CameraUnit logs and reads its own copy of the stage list as well as the metadata.
                // Keep both in step so the removed native stage cannot still be selected there.
                final String[] blocked;
                if (!front) {
                    blocked = new String[] {FACE_RETOUCH};
                } else if (removeWatermark) {
                    blocked = new String[] {FACE_RETOUCH, FILTER, WATERMARK};
                } else {
                    blocked = new String[] {FACE_RETOUCH, FILTER};
                }
                removeTagNodes(tag, blocked);
                Log.i(TAG, (front ? "front" : "rear") + " POP blocked stages removed"
                    + (!front ? " (face retouch)"
                        : removeWatermark
                            ? " (face retouch, filter, watermark)"
                            : " (face retouch, filter)"));
            }
        });
    }

    private static void applyFrontSingleStreamSync(Object tag, Object meta, SyncKeys keys) {
        if (meta == null) return;
        try {
            Object apsTag = XposedHelpers.getObjectField(tag, "mApsRequestTag");
            int tagStreams = apsTag == null ? -1
                : XposedHelpers.getIntField(apsTag, "mCaptureStreamNumber");
            String before = "streams=" + parameter(meta, keys.captureStream)
                + ",job=" + parameter(meta, keys.captureJob)
                + ",defer200m=" + parameter(meta, keys.defer200m)
                + ",forceStart=" + parameter(meta, keys.forceStart)
                + ",group=" + parameter(meta, keys.deferGroup)
                + ",quick=" + parameter(meta, keys.quickVisible)
                + ",otestDefer=" + parameter(meta, keys.otestDefer)
                + ",defer200mEnabled=" + parameter(meta, keys.defer200mEnabled)
                + ",quickMode=" + parameter(meta, keys.quickMode);

            if (apsTag != null) {
                XposedHelpers.setIntField(apsTag, "mCaptureStreamNumber", 1);
            }
            setParameter(meta, keys.captureStream, 1);
            setParameter(meta, keys.captureJob, 0);
            setParameter(meta, keys.defer200m, 0);
            setParameter(meta, keys.forceStart, 0);
            setParameter(meta, keys.deferGroup, -1L);
            setParameter(meta, keys.quickVisible, false);
            setParameter(meta, keys.otestDefer, false);
            setParameter(meta, keys.defer200mEnabled, 0);
            setParameter(meta, keys.quickMode, 0);

            Log.i(TAG, "front POP APS sync before=[tagStreams=" + tagStreams + "," + before
                + "] after=[tagStreams=1,streams=" + parameter(meta, keys.captureStream)
                + ",job=" + parameter(meta, keys.captureJob)
                + ",defer200m=" + parameter(meta, keys.defer200m)
                + ",forceStart=" + parameter(meta, keys.forceStart)
                + ",group=" + parameter(meta, keys.deferGroup)
                + ",quick=" + parameter(meta, keys.quickVisible)
                + ",otestDefer=" + parameter(meta, keys.otestDefer)
                + ",defer200mEnabled=" + parameter(meta, keys.defer200mEnabled)
                + ",quickMode=" + parameter(meta, keys.quickMode) + "]");
        } catch (Throwable error) {
            Log.e(TAG, "front POP APS synchronous metadata failed", error);
        }
    }

    private static Object staticField(Class<?> owner, String name) {
        try {
            return XposedHelpers.getStaticObjectField(owner, name);
        } catch (Throwable error) {
            Log.e(TAG, "POP APS key unavailable: " + name, error);
            return null;
        }
    }

    private static Object parameter(Object model, Object key) {
        if (model == null || key == null) return "<unavailable>";
        try {
            return XposedHelpers.callMethod(model, "get", key);
        } catch (Throwable error) {
            return "<error:" + error.getClass().getSimpleName() + ">";
        }
    }

    private static void setParameter(Object model, Object key, Object value) {
        if (model == null || key == null) return;
        XposedHelpers.callMethod(model, "setParameter", key, value);
    }

    private static String cameraName(Object tag) {
        try {
            Object camera = XposedHelpers.getObjectField(tag, "mCameraType");
            return camera instanceof String ? (String) camera : "";
        } catch (Throwable error) {
            return "";
        }
    }

    private static void removeTagNodes(Object tag, String[] blocked) {
        try {
            String[] algorithms = (String[]) XposedHelpers.getObjectField(tag, "mApsAlgoFlags");
            if (algorithms == null) return;
            List<String> kept = new ArrayList<>();
            for (String algorithm : algorithms) {
                boolean remove = false;
                for (String node : blocked) remove |= node.equals(algorithm);
                if (!remove) kept.add(algorithm);
            }
            if (kept.size() == algorithms.length) return;
            XposedHelpers.setObjectField(tag, "mApsAlgoFlags", kept.toArray(new String[0]));
            Log.i(TAG, "POP capture tag algorithms " + Arrays.toString(kept.toArray(new String[0])));
        } catch (Throwable error) {
            Log.e(TAG, "POP capture tag stages not updated", error);
        }
    }

    private static final class SyncKeys {
        final Object captureStream;
        final Object captureJob;
        final Object defer200m;
        final Object forceStart;
        final Object deferGroup;
        final Object quickVisible;
        final Object otestDefer;
        final Object defer200mEnabled;
        final Object quickMode;

        SyncKeys(Object captureStream, Object captureJob, Object defer200m, Object forceStart,
                Object deferGroup, Object quickVisible, Object otestDefer,
                Object defer200mEnabled, Object quickMode) {
            this.captureStream = captureStream;
            this.captureJob = captureJob;
            this.defer200m = defer200m;
            this.forceStart = forceStart;
            this.deferGroup = deferGroup;
            this.quickVisible = quickVisible;
            this.otestDefer = otestDefer;
            this.defer200mEnabled = defer200mEnabled;
            this.quickMode = quickMode;
        }
    }
}
