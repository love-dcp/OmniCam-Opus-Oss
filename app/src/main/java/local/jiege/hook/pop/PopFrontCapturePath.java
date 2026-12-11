package local.jiege.hook.pop;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.util.Objects;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Props;

/**
 * POP port: keep the front camera on the ordinary synchronous capture path.
 *
 * <p>The ported front POP pipeline inherits the app's first-capture defer choice. Its request tag
 * reaches APS with {@code mCaptureJobType == 1}, so APS creates FIRST_CANCELABLE_DEFER_JOB. The
 * subsequent START transaction never returns on this device; the preview command queue fills and
 * the shutter remains occupied after the first picture.
 *
 * <p>The request tag returned by RetroCameraMode.createRequestTag is the last stable application
 * object before ProducerImpl copies these fields into APS metadata. Clear the defer-only fields
 * there. The capture itself still goes through APS normally; this change only prevents APS from
 * creating a deferred job. Other modes, including rear POP, keep their stock defer behaviour.
 *
 * <p>Enabled by default. {@code persist.omnicam.pop.frontcapturefix=0} is available only as a
 * temporary diagnostic escape hatch.
 */
final class PopFrontCapturePath {
    private static final String TAG = "PopPort";
    private static final String SDK = "com.oplus.ocs.camera.";
    private static final String BEFORE_TAKE_PICTURE = "before_take_picture";
    private static final String FIX_PROPERTY = "persist.omnicam.pop.frontcapturefix";

    private PopFrontCapturePath() {}

    static void install(ClassLoader classLoader) {
        if (Props.getInt(FIX_PROPERTY, 1) == 0) {
            Log.i(TAG, "front POP non-defer request guard disabled");
            return;
        }

        Class<?> retroMode = XposedHelpers.findClass(SDK + "producer.mode.RetroCameraMode", classLoader);
        Class<?> takePictureKeys = XposedHelpers.findClass(
            SDK + "metadata.UTakePictureKeys", classLoader);
        final Object jobTypeKey = XposedHelpers.getStaticObjectField(
            takePictureKeys, "KEY_CAPTURE_JOB_TYPE");
        final Object defer200mKey = XposedHelpers.getStaticObjectField(
            takePictureKeys, "KEY_CAPTURE_200M_DEFER_JOB_TYPE");
        final Object forceStartKey = XposedHelpers.getStaticObjectField(
            takePictureKeys, "KEY_CAPTURE_FORCE_START");
        final Object groupIdKey = XposedHelpers.getStaticObjectField(
            takePictureKeys, "KEY_DEFER_JOB_GROUP_ID");
        final Object quickVisibleKey = XposedHelpers.getStaticObjectField(
            takePictureKeys, "KEY_DEFER_JOB_ALL_QUICK_VISIBLE");

        XposedBridge.hookAllMethods(retroMode, "createRequestTag", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.hasThrowable()) return;
                if (param.args.length <= 4 || !BEFORE_TAKE_PICTURE.equals(param.args[3])) return;
                Object tag = param.getResult();
                if (!isFrontCamera(tag)) return;

                int jobType = XposedHelpers.getIntField(tag, "mCaptureJobType");
                int defer200m = XposedHelpers.getIntField(tag, "mCapture200mDeferJobType");
                int forceStart = XposedHelpers.getIntField(tag, "mForceStart");
                long groupId = XposedHelpers.getLongField(tag, "mDeferJobGroupId");
                boolean quickVisible = XposedHelpers.getBooleanField(tag, "mDeferJobQuickVisible");
                boolean defer200mEnabled =
                    XposedHelpers.getBooleanField(tag, "mbDeferHighPixel200mpEnable");

                XposedHelpers.setIntField(tag, "mCaptureJobType", 0);
                XposedHelpers.setIntField(tag, "mCapture200mDeferJobType", 0);
                XposedHelpers.setIntField(tag, "mForceStart", 0);
                XposedHelpers.setLongField(tag, "mDeferJobGroupId", -1L);
                XposedHelpers.setBooleanField(tag, "mDeferJobQuickVisible", false);
                XposedHelpers.setBooleanField(tag, "mbDeferHighPixel200mpEnable", false);

                Object builder = param.args[4];
                overrideBuilderKey(builder, jobTypeKey, 0);
                overrideBuilderKey(builder, defer200mKey, 0);
                overrideBuilderKey(builder, forceStartKey, 0);
                overrideBuilderKey(builder, groupIdKey, -1L);
                overrideBuilderKey(builder, quickVisibleKey, false);

                Log.i(TAG, "front POP request uses synchronous capture camera="
                    + cameraName(tag) + " before=[job=" + jobType + ",defer200m=" + defer200m
                    + ",group=" + groupId + ",forceStart=" + forceStart
                    + ",quick=" + quickVisible + ",defer200mEnabled=" + defer200mEnabled + "]"
                    + " after=[job=0,defer200m=0,group=-1,forceStart=0,quick=false]");
            }
        });
        Log.i(TAG, "front POP non-defer request guard installed");
    }

    private static boolean isFrontCamera(Object tag) {
        if (tag == null) return false;
        String name = cameraName(tag);
        if (!name.isEmpty()) return name.contains("front");
        try {
            return XposedHelpers.getIntField(tag, "mRearFrontCameraId") != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String cameraName(Object tag) {
        try {
            Object camera = XposedHelpers.getObjectField(tag, "mCameraType");
            return camera instanceof String ? (String) camera : "";
        } catch (Throwable error) {
            return "";
        }
    }

    private static void overrideBuilderKey(Object builder, Object key, Object value) {
        if (builder == null || key == null) return;
        try {
            XposedHelpers.callMethod(builder, "set", key, value);
        } catch (Throwable error) {
            // The CameraRequestTag is authoritative for ProducerImpl. Builder cleanup is defensive
            // only, so an SDK overload change must not block the actual fix.
            Log.e(TAG, "front POP preview parameter cleanup failed for "
                + Objects.toString(key), error);
        }
    }
}
