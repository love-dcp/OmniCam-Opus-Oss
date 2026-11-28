package local.jiege.hook.highpixel;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.util.Arrays;
import local.jiege.hook.common.Log;

/**
 * One log line per 哈苏超清 capture request: what the app asked the algorithms for (live photo, picture
 * size, HDR / 10-bit, sensor sizes, palette / filter, algorithm list). Read with the LSPosed module log;
 * it is how live 50MP and live 25MP requests are compared.
 */
final class HighPixelDiagnostics {
    private static final String TAG = "HighPixelRequest";
    private static final String MODE = "high_pixel_mode";

    private HighPixelDiagnostics() {}

    static void install(ClassLoader classLoader) throws Throwable {
        Class<?> processor = XposedHelpers.findClass("com.oplus.ocs.camera.consumer.ApsProcessor", classLoader);
        Class<?> tagClass = XposedHelpers.findClass("com.oplus.ocs.camera.common.util.CameraRequestTag", classLoader);
        Class<?> keys = XposedHelpers.findClass("com.oplus.ocs.camera.common.util.ParameterKeys", classLoader);
        final Object algorithmKey = XposedHelpers.getStaticObjectField(keys, "KEY_CAPTURE_ALGO_LIST");
        XposedHelpers.findAndHookMethod(processor, "createMetaItemInfo", tagClass, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Object tag = param.args[0];
                    if (!MODE.equals(XposedHelpers.getObjectField(tag, "mCaptureMode"))) return;
                    Object aps = XposedHelpers.getObjectField(tag, "mApsRequestTag");
                    String algorithms = "?";
                    if (!param.hasThrowable() && param.getResult() != null) {
                        Object list = XposedHelpers.callMethod(param.getResult(), "get", algorithmKey);
                        algorithms = list instanceof String[] ? Arrays.toString((String[]) list) : String.valueOf(list);
                    }
                    Log.i(TAG, "id=" + XposedHelpers.getIntField(tag, "mRequestId")
                        + " camera=" + XposedHelpers.getIntField(tag, "mRearFrontCameraId")
                        + " live=" + XposedHelpers.getBooleanField(tag, "mbIsLivePhotoOn")
                        + " pictureSize=" + XposedHelpers.getObjectField(aps, "mPictureSize")
                        + " highPictureSize=" + XposedHelpers.getBooleanField(aps, "mbHighPictureSizeEnable")
                        + " aiHighPixel=" + XposedHelpers.getBooleanField(aps, "mbAiHighPixelEnable")
                        + " tenBit=" + XposedHelpers.getBooleanField(tag, "mbPhoto10BitsEnable")
                        + " ultraHdr=" + XposedHelpers.getBooleanField(tag, "mbUltraHdrEnable")
                        + " rawSR=" + XposedHelpers.getBooleanField(tag, "mbRawSREnable")
                        + " sensorSizes=" + Arrays.toString((Object[]) XposedHelpers.getObjectField(tag, "mSensorSizes"))
                        + " evList=" + Arrays.toString((int[]) XposedHelpers.getObjectField(tag, "mCaptureEvList"))
                        + " palette=" + XposedHelpers.getBooleanField(tag, "mbPaletteEnable")
                        + " filterOpen=" + XposedHelpers.getBooleanField(tag, "mbFilterOpen")
                        + " filter=" + XposedHelpers.getObjectField(tag, "mFilterType")
                        + " softLight=" + XposedHelpers.getBooleanField(tag, "mbSoftLightOpen") + "/" + XposedHelpers.getObjectField(tag, "mSoftLightType")
                        + " algorithms=" + algorithms);
                } catch (Throwable error) {
                    Log.e(TAG, "log", error);
                }
            }
        });
        Log.i(TAG, "installed");
        installGroups(classLoader);
    }

    /** Which filter group the mode's strip is filled from, and with how many entries. */
    private static void installGroups(ClassLoader classLoader) {
        try {
            Class<?> group = XposedHelpers.findClass("com.oplus.camera.filter.FilterGroup", classLoader);
            final Class<?> manager = XposedHelpers.findClass("com.oplus.camera.filter.FilterGroupManager", classLoader);
            XposedHelpers.findAndHookMethod(group, "getTypeList", boolean.class, new XC_MethodHook() {
                /** {@code getTypeList} runs for every preview frame; the field scan and the log are kept to changes. */
                private final java.util.Map<Object, String> names =
                    java.util.Collections.synchronizedMap(new java.util.WeakHashMap<Object, String>());
                private final java.util.Set<String> seen = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object self = param.thisObject;
                        java.util.List<?> list = (java.util.List<?>) param.getResult();
                        String name = names.get(self);
                        if (name == null) {
                            StringBuilder groups = new StringBuilder();
                            for (java.lang.reflect.Field field : manager.getDeclaredFields()) {
                                if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                                if (field.getType() != self.getClass()) continue;
                                field.setAccessible(true);
                                if (field.get(null) == self) groups.append(field.getName()).append(' ');
                            }
                            name = groups.toString();
                            names.put(self, name);
                        }
                        StringBuilder key = new StringBuilder(name).append('|').append(param.args[0])
                            .append('|').append(list == null ? -1 : list.size());
                        for (int i = 0; i < Math.min(3, list == null ? 0 : list.size()); i++) key.append('|').append(list.get(i));
                        if (!seen.add(key.toString())) return;
                        StringBuilder types = new StringBuilder();
                        for (int i = 0; i < Math.min(5, list == null ? 0 : list.size()); i++) types.append(' ').append(list.get(i));
                        Log.i(TAG, "group " + name + "(" + param.args[0] + ") -> " + (list == null ? -1 : list.size()) + types);
                    } catch (Throwable error) {
                        Log.e(TAG, "group log", error);
                    }
                }
            });
        } catch (Throwable error) {
            Log.e(TAG, "group hook", error);
        }
    }
}
