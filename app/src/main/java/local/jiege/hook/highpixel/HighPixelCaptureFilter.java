package local.jiege.hook.highpixel;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.hook.filterpanel.HighPixelFilterRow;
import local.jiege.settings.ModuleSettings;

/**
 * Carries the filter the row picked into the capture.
 *
 * <p>The row drives the presenter, which reaches the preview only. A photo mode's strip also fills the request
 * tag ({@code mbFilterOpen}, {@code mFilterType}) as the capture is built, and the SDK's filter stage is chosen
 * from there; 哈苏超清 had no filter feature, so nothing fills them and the jpeg comes out unfiltered.
 *
 * <p>Two things are needed, as the photo mode does them:
 *
 * <ul>
 *   <li>the two tag fields, written while the request is still being built - every {@code ApsProcessor} method
 *       handed a tag is stamped, not just {@code createMetaItemInfo}, because the algorithm list is read before
 *       that runs;
 *   <li>{@code aps_algo_filter} in the request's algorithm list. The mode's own list does not carry it, and the
 *       filter fields alone select nothing.
 * </ul>
 *
 * <p>Only 哈苏超清 while the feature is on and a filter other than the mode's own {@code default} is picked: the
 * unfiltered shot stays exactly as the camera builds it, and every other mode is untouched.
 */
final class HighPixelCaptureFilter {
    private static final String TAG = "HighPixelCapture";
    private static final String MODE = "high_pixel_mode";
    private static final String NODE = "aps_algo_filter";
    private static final String SDK = "com.oplus.ocs.camera.";

    private static ClassLoader loader;
    /** {@code FilterHelper.sFilterPathConvertMap}, the capture IDs; asked once, then reused by reference. */
    private static volatile Map<String, Integer> ids;
    private static final Set<String> seen =
        Collections.synchronizedSet(new HashSet<String>());
    private static final int SEEN_LIMIT = 64;

    private HighPixelCaptureFilter() {}

    /** Diagnostics are capped: filter IDs may be imported without a fixed upper bound. */
    private static boolean note(String value) {
        synchronized (seen) {
            if (seen.contains(value)) return false;
            if (seen.size() >= SEEN_LIMIT) return false;
            return seen.add(value);
        }
    }

    static void install(ClassLoader classLoader) throws Throwable {
        loader = classLoader;
        Class<?> processor = XposedHelpers.findClass(SDK + "consumer.ApsProcessor", classLoader);
        Class<?> tagClass = XposedHelpers.findClass(SDK + "common.util.CameraRequestTag", classLoader);
        Class<?> keys = XposedHelpers.findClass(SDK + "common.util.ParameterKeys", classLoader);
        final Object algorithmKey = XposedHelpers.getStaticObjectField(keys, "KEY_CAPTURE_ALGO_LIST");

        // Every request method that starts with the tag, so the filter is on it before the SDK picks the stages.
        int stamped = 0;
        for (Method method : processor.getDeclaredMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 0 || params[0] != tagClass) continue;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    stamp(param.args[0]);
                }
            });
            stamped++;
        }

        XposedHelpers.findAndHookMethod(processor, "createMetaItemInfo", tagClass, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                stamp(param.args[0]);
            }

            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.hasThrowable()) return;
                try {
                    if (!on(param.args[0])) return;
                    addNode(param.getResult(), algorithmKey);
                    if (note("meta:" + typeOf(param.args[0]))) {
                        Log.i(TAG, "capture request: " + typeOf(param.args[0]) + " on "
                            + (param.getResult() == null ? "no meta" : param.getResult().getClass().getName()));
                    }
                } catch (Throwable error) {
                    Log.e(TAG, "meta", error);
                }
            }
        });
        Log.i(TAG, "capture filter installed on " + stamped + " request methods");
    }

    /** Whether this request is one of the mode's, with a filter picked and the feature on. */
    private static boolean on(Object tag) {
        return MODE.equals(modeOf(tag)) && picked(tag) != null;
    }

    /** The filter this request should carry, or null when the shot has to stay as the camera builds it. */
    private static String picked(Object tag) {
        try {
            if (!Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)) return null;
            if (!MODE.equals(modeOf(tag))) return null;
            String type = HighPixelFilterRow.currentType();
            if (type == null || type.isEmpty() || "default".equals(type)) return null;
            return known(type) ? type : null;
        } catch (Throwable error) {
            return null;
        }
    }

    /** Puts the picked filter on the request tag while it is still being built. */
    private static void stamp(Object tag) {
        try {
            String type = picked(tag);
            if (type == null) return;
            boolean already = XposedHelpers.getBooleanField(tag, "mbFilterOpen")
                && type.equals(String.valueOf(XposedHelpers.getObjectField(tag, "mFilterType")));
            if (already) return;
            XposedHelpers.setBooleanField(tag, "mbFilterOpen", true);
            XposedHelpers.setObjectField(tag, "mFilterType", type);
            // The stage list is chosen from the APS request tag, not from this one: the same two fields there
            // make the filter stage selectable at all.
            Object aps = XposedHelpers.getObjectField(tag, "mApsRequestTag");
            if (aps != null) {
                try { XposedHelpers.setBooleanField(aps, "mbFilterOpen", true); } catch (Throwable ignored) { }
                try { XposedHelpers.setObjectField(aps, "mFilterType", type); } catch (Throwable ignored) { }
            }
            if (note("stamp:" + type)) Log.i(TAG, "request carries the filter: " + type);
        } catch (Throwable error) {
            if (note("stampFail")) Log.e(TAG, "stamp", error);
        }
    }

    /**
     * Adds the filter stage to the request's algorithm list. The mode's own list does not have it, so without
     * this the filter fields select nothing and the jpeg keeps the unfiltered picture.
     */
    private static void addNode(Object meta, Object algorithmKey) {
        if (meta == null) return;
        try {
            Object value = XposedHelpers.callMethod(meta, "get", algorithmKey);
            if (!(value instanceof String[])) {
                if (note("metaType")) {
                    Log.i(TAG, "algorithm list is " + (value == null ? "null" : value.getClass().getName()));
                }
                return;
            }
            String[] current = (String[]) value;
            for (String name : current) {
                if (NODE.equals(name)) return;
            }
            List<String> next = new ArrayList<>(Arrays.asList(current));
            next.add(NODE);
            Object[] candidates = { (Object) next.toArray(new String[0]), (Object) next };
            String[] setters = { "setParameter", "setValue", "set", "put" };
            Throwable last = null;
            for (Object candidate : candidates) {
                for (String setter : setters) {
                    try {
                        XposedHelpers.callMethod(meta, setter, new Object[] { algorithmKey, candidate });
                        if (note("node")) {
                            Log.i(TAG, "filter stage added via " + setter + ": "
                                + Arrays.toString(current) + " + " + NODE);
                        }
                        return;
                    } catch (Throwable error) {
                        last = error;
                    }
                }
            }
            if (note("nodeFail")) Log.i(TAG, "no setter took the filter stage: " + last);
        } catch (Throwable error) {
            Log.e(TAG, "node", error);
        }
    }

    private static String modeOf(Object tag) {
        try {
            return tag == null ? null : String.valueOf(XposedHelpers.getObjectField(tag, "mCaptureMode"));
        } catch (Throwable error) {
            return null;
        }
    }

    private static String typeOf(Object tag) {
        try {
            return String.valueOf(XposedHelpers.getObjectField(tag, "mFilterType"));
        } catch (Throwable error) {
            return "?";
        }
    }

    /**
     * Whether the capture side knows the filter. A type missing from {@code sFilterPathConvertMap} has no ID to
     * send, and the request would fail or come out wrong; such a filter stays preview-only. An unreadable map
     * keeps the filter rather than silently dropping it.
     */
    private static boolean known(String type) {
        Map<String, Integer> map;
        try {
            map = ids;
            if (map == null) {
                if (loader == null) return true;
                Class<?> helper = XposedHelpers.findClass("com.oplus.camera.filter.FilterHelper", loader);
                @SuppressWarnings("unchecked") Map<String, Integer> found =
                    (Map<String, Integer>) XposedHelpers.getStaticObjectField(helper, "sFilterPathConvertMap");
                map = found;
                ids = found;
            }
        } catch (Throwable error) {
            if (note("idLookup")) Log.i(TAG, "capture ID lookup failed: " + error);
            return true;
        }
        if (map != null && map.get(type) != null) return true;
        if (note("noId:" + type)) Log.i(TAG, "no capture ID for " + type + ", kept to the preview");
        return false;
    }
}
