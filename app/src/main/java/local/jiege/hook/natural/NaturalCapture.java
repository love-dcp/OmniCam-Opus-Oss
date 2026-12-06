package local.jiege.hook.natural;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.settings.ModuleSettings;

/**
 * "关闭超长焦 AI 超分" where it can still be reached on the Find X8 Ultra.
 *
 * <p>The X9 Ultra switches the stage-2 route through {@code HybridRawImplStage2::enhanceDecision}
 * (hook/gan_off.cpp): route 3 is the generative super-resolution, route 0 the plain resize. That
 * symbol does not exist in the X8 Ultra's {@code libOPAlgoCamHybridRaw.so}, so the native hook
 * never installs and the flag file is read by nobody.
 *
 * <p>What the X8 Ultra does have is the APS side: from 20x up the capture's algorithm list carries
 * {@code aps_algo_upscale} (and, when the engine decided on the YUV model, {@code aps_algo_yuvsr}),
 * which is the stage that turns the small hybridraw crop into the 3072x4096 still and is where the
 * invented detail comes from. Taking those nodes out of the list is the same lever the tilt-shift
 * and palette ports already use, so it needs no native hook at all.
 *
 * <p>The list is read by the engine from {@code ApsProcessor.getAlgoFromApp} / {@code
 * createMetaItemInfo}; the hook edits the returned array, which is what the engine is handed.
 * Nothing happens below {@link #MIN_ZOOM} and nothing happens unless the master switch and this row
 * are both on.
 */
public final class NaturalCapture {
    private static final String TAG = "NaturalCapture";
    private static final String SDK = "com.oplus.ocs.camera.";
    /** The upscale node, and the YUV super-resolution model the engine sometimes picks instead. */
    private static final String UPSCALE = "aps_algo_upscale";
    private static final String YUVSR = "aps_algo_yuvsr";
    /** The switch names 20x; the engine starts upscaling from about there. */
    private static final float MIN_ZOOM = 20f;
    /** Non-empty dumps the algorithm list at high zoom without editing it. */
    private static final String PROP_PROBE = "persist.omnicam.natural.srprobe";
    /** Non-empty leaves the stock algorithm chain alone, for measuring what taking the nodes out costs. */
    private static final String PROP_KEEP = "persist.omnicam.natural.srkeep";

    private NaturalCapture() {}

    public static void installCamera(ClassLoader classLoader) {
        Log.guard(TAG, "capture algorithm list", () -> hook(classLoader));
    }

    private static void hook(ClassLoader classLoader) throws Throwable {
        Class<?> processor = XposedHelpers.findClass(SDK + "consumer.ApsProcessor", classLoader);
        Class<?> tagClass = XposedHelpers.findClass(SDK + "common.util.CameraRequestTag", classLoader);
        Class<?> resultClass = XposedHelpers.findClass(
            SDK + "consumer.apsAdapter.adapter.ApsCaptureResult", classLoader);
        XC_MethodHook edit = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                try {
                    String[] list = (String[]) param.getResult();
                    if (list == null || param.args.length == 0 || param.args[0] == null) return;
                    float zoom = zoom(param.args[0]);
                    boolean probe = !prop(PROP_PROBE).isEmpty();
                    if (probe && zoom >= MIN_ZOOM) {
                        Log.i(TAG, param.method.getName() + " zoom " + zoom + " list "
                            + Arrays.toString(list));
                    }
                    if (zoom < MIN_ZOOM || !wanted()) return;
                    String[] edited = without(list);
                    if (edited == list) return;
                    Log.i(TAG, "zoom " + zoom + ": super-resolution nodes off -> "
                        + Arrays.toString(edited));
                    param.setResult(edited);
                } catch (Throwable error) {
                    Log.e(TAG, "algorithm list edit failed", error);
                }
            }
        };
        XposedHelpers.findAndHookMethod(processor, "getAlgoFromApp", tagClass, resultClass, edit);
        try {
            XposedHelpers.findAndHookMethod(processor, "createMetaItemInfo", tagClass, resultClass, edit);
        } catch (Throwable error) {
            Log.i(TAG, "two-argument createMetaItemInfo absent on this build");
        }
        Log.i(TAG, "installed on " + SDK + "consumer.ApsProcessor");
    }

    /** Master switch and this row, both on. */
    private static boolean wanted() {
        if (!prop(PROP_KEEP).isEmpty()) return false;  // probe: leave the stock chain in place
        return Settings.get(ModuleSettings.NATURAL_MODE) && Settings.get(ModuleSettings.NATURAL_NO_TELE_SR);
    }

    /** The request's zoom ratio, falling back to the one the UI shows. */
    private static float zoom(Object tag) {
        for (String name : new String[]{"mZoomRatio", "mZoomDisplayRatio"}) {
            try {
                Object value = XposedHelpers.getObjectField(tag, name);
                if (value instanceof Float && (Float) value > 0f) return (Float) value;
            } catch (Throwable ignored) {
            }
        }
        return 0f;
    }

    /** The list without the super-resolution nodes, or the same array when neither is there. */
    private static String[] without(String[] list) {
        List<String> values = new ArrayList<>(Arrays.asList(list));
        boolean changed = values.remove(UPSCALE);
        changed |= values.remove(YUVSR);
        return changed ? values.toArray(new String[0]) : list;
    }

    private static String prop(String key) {
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            Object value = properties.getMethod("get", String.class, String.class)
                .invoke(null, key, "");
            return String.valueOf(value).trim();
        } catch (Throwable error) {
            return "";
        }
    }
}
