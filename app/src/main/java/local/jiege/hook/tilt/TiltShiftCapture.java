package local.jiege.hook.tilt;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import local.jiege.hook.common.Log;

/**
 * Tilt-shift mode: hooks for the capture side, kept for a firmware where that side works.
 *
 * <p><b>The mode is hidden since 3.2.02</b> (docs/TILT-SHIFT.md 18), because its capture cannot
 * produce a usable still on this build. Everything here therefore only runs when one of the switches
 * below is set explicitly; nothing of it is part of the shipped behaviour. The state of the question,
 * measured on PKJ110 2026-12-06:
 *
 * <ul>
 *   <li>as the app builds the request (hybridraw in the list, tag intact) the still comes back in
 *       false colour - the 10-bit buffer read as RGB;
 *   <li>the 8-bit route the tilt node is written for (hybridraw dropped, {@code tiltfix=mfnr} or
 *       {@code nohybrid}) does give a correct still, and then
 *       {@code APSCaptureModeManager::endCapture} aborts on {@code pipeline_cfg_invalid} and takes the
 *       camera process with it;
 *   <li>the JSON decision tree, the node list, the use case and the tag fields have all been tried -
 *       the trigger decision that would have to change lives in {@code libAlgoProcess.so}.
 * </ul>
 *
 * <p>Switches, none of them on by default (restart the camera process after changing one):
 * <ul>
 *   <li>{@code persist.omnicam.tillog=1} -- log every capture the hook sees, including the fields of
 *       the request tag and the algorithm list the decision produced.
 *   <li>{@code persist.omnicam.tiltfix} -- {@code mfnr} drops hybridraw and fb_hdr_convert,
 *       {@code nohybrid} drops hybridraw only, {@code nohdr} drops fb_hdr_convert only, {@code tone}
 *       inserts basic_tone before the tilt node, empty keeps the list as the decision made it.
 *   <li>{@code persist.omnicam.tiltalgo} -- {@code dump} logs the list, {@code remove} takes the tilt
 *       node out, {@code first} / {@code last} move it to either end, anything else makes sure it is
 *       in the list.
 *   <li>{@code persist.omnicam.tiltclear}, {@code tiltdown}, {@code tiltmeta}, {@code tiltflag} --
 *       the field-level experiments: clear the tag's tilt fields, restore the photo-mode downscale
 *       flag, write the engine's own meta keys, answer the feature flag. Each is documented where it
 *       is declared.
 * </ul>
 */
public final class TiltShiftCapture {
    /** The last "use case kept" value logged: the hook fires repeatedly with the same value. */
    private static volatile String lastKeptUseCase = "";

    private static final String TAG = "TiltShift";
    private static final String SDK = "com.oplus.ocs.camera.";
    private static final String TILT_SHIFT = "aps_algo_tilt_shift";
    private static final String ROTATE_MIRROR = "aps_algo_rotate_mirror";
    private static final String HYBRID_RAW = "aps_algo_hybridraw";
    private static final String HDR_CONVERT = "aps_algo_fb_hdr_convert";
    private static final String BASIC_TONE = "aps_algo_basic_tone";

    private static final String PROP_FIX = "persist.omnicam.tiltfix";
    private static final String PROP_LOG = "persist.omnicam.tillog";
    private static final String PROP_META = "persist.omnicam.tiltmeta";
    /** {@code dump} logs the algorithm list the engine is given, anything else also forces the tilt node in. */
    private static final String PROP_ALGO = "persist.omnicam.tiltalgo";
    /** Non-empty answers {@code com.oplus.feature.tilt.shift.photo.support} with 1 (the SDK default is 0). */
    private static final String PROP_FLAG = "persist.omnicam.tiltflag";
    /**
     * Non-empty puts {@code mbOutputSizeDownScaleEnable} back to the value photo mode uses.
     * {@code TiltShiftPhotoMode} clears that flag and the override is the only thing that tells this
     * mode apart from photo mode on the capture side. Off by default: it does not make the still
     * usable (docs/TILT-SHIFT.md 15.5), so the mode is left as the app built it.
     */
    private static final String PROP_DOWNSCALE = "persist.omnicam.tiltdown";
    /**
     * Takes the tilt fields out of the request tag before APS sees it. Off by default: measured on
     * PKJ110 2026-12-06, clearing them makes the capture come out in false colour (mean RGB
     * 228/101/8 - orange, no blue), while the untouched tag with the downscale flag restored writes
     * 103/104/95 at the same 1536x2048 size. Kept for experiments:
     * {@code setprop persist.omnicam.tiltclear 1}.
     */
    private static final String PROP_CLEAR = "persist.omnicam.tiltclear";

    /** The tilt capture is left as the app built it; see {@link #PROP_CLEAR}. */
    private static boolean clearTilt() {
        return !prop(PROP_CLEAR).isEmpty();
    }

    /** Keys the engine's {@code ApsPreviewDecision::appAlgoflagDecision} reads out of the meta. */
    private static final String META_OPEN = "tiltshift_open";
    private static final String META_BLUR = "blur_value";

    private static final AtomicBoolean fieldsDumped = new AtomicBoolean();
    private static final AtomicBoolean metaDumped = new AtomicBoolean();

    private TiltShiftCapture() {}

    public static void installCamera(ClassLoader classLoader) {
        Log.guard(TAG, "capture algorithm", () -> hookCaptureList(classLoader));
        Log.guard(TAG, "use case", () -> hookUseCase(classLoader));
        Log.guard(TAG, "aps client", () -> hookApsClient(classLoader));
        Log.guard(TAG, "algo list", () -> hookAlgoList(classLoader));
        Log.guard(TAG, "vendor tag", () -> hookVendorTag(classLoader));
        Log.guard(TAG, "output size", () -> hookOutputSize(classLoader));
        Log.guard(TAG, "clear tilt", () -> hookClearTilt(classLoader));
    }

    /**
     * Keeps the mode but takes the tilt fields out of the request tag, so the still is rendered by the
     * plain photo pipeline. If that comes out clean, the false colour follows the parameters rather
     * than the mode; if it still comes out wrong, the mode itself is what the pipeline cannot render.
     */
    private static void hookClearTilt(ClassLoader classLoader) {
        if (!clearTilt()) {
            Log.i(TAG, "tilt capture left stock (" + PROP_CLEAR + "=0)");
            return;
        }
        Class<?> processor = XposedHelpers.findClass(SDK + "consumer.ApsProcessor", classLoader);
        Class<?> tagClass = XposedHelpers.findClass(SDK + "common.util.CameraRequestTag", classLoader);
        Class<?> resultClass = XposedHelpers.findClass(
            SDK + "consumer.apsAdapter.adapter.ApsCaptureResult", classLoader);
        XC_MethodHook clear = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    Object tag = param.args[0];
                    XposedHelpers.setBooleanField(tag, "mbTiltShiftOpen", false);
                    XposedHelpers.setIntField(tag, "mTiltShiftBlurValue", 0);
                    Log.i(TAG, "tag tilt fields cleared in " + param.method.getName());
                } catch (Throwable t) {
                    Log.e(TAG, "clear tilt failed", t);
                }
            }
        };
        XposedHelpers.findAndHookMethod(processor, "createMetaItemInfo", tagClass, clear);
        XposedHelpers.findAndHookMethod(processor, "getAlgoFromApp", tagClass, resultClass, clear);
    }

    /**
     * {@code persist.omnicam.tiltdown} non-empty restores {@code mbOutputSizeDownScaleEnable} to the
     * value photo mode uses. Off by default: it was an experiment (see docs/TILT-SHIFT.md 15.5) and
     * it does not make the still usable - the capture is broken either way - so the mode is left as
     * the app built it.
     */
    private static boolean restoreDownscale() {
        return !prop(PROP_DOWNSCALE).isEmpty();
    }

    private static void hookOutputSize(ClassLoader classLoader) {
        if (!restoreDownscale()) return;
        Class<?> mode = XposedHelpers.findClass(SDK + "producer.mode.TiltShiftPhotoMode", classLoader);
        Class<?> tagClass = XposedHelpers.findClass(SDK + "common.util.CameraRequestTag", classLoader);
        XposedHelpers.findAndHookMethod(mode, "updateOutputSizeWithDecision", tagClass, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Object tag = param.args[0];
                    boolean before = XposedHelpers.getBooleanField(tag, "mbOutputSizeDownScaleEnable");
                    XposedHelpers.setBooleanField(tag, "mbOutputSizeDownScaleEnable", true);
                    Log.i(TAG, "output size downscale " + before + " -> true");
                } catch (Throwable t) {
                    Log.e(TAG, "output size hook failed", t);
                }
            }
        });
    }

    /**
     * The list the engine is really handed is built by the two-argument overload
     * {@code createMetaItemInfo(CameraRequestTag, ApsCaptureResult)}, which calls
     * {@code getAlgoFromApp}; that method adds {@code aps_algo_tilt_shift} itself as soon as
     * {@code mbTiltShiftOpen && mTiltShiftBlurValue > 0} (SDK dex 0x2346c2..0x2346d2). The
     * one-argument overload hooked in {@link #hookCaptureList} only edits the meta's own copy of
     * the list, so a forced insert there can be overwritten or simply not be the list APS gets.
     */
    private static void hookAlgoList(ClassLoader classLoader) {
        if (prop(PROP_ALGO).isEmpty()) return;
        Class<?> processor = XposedHelpers.findClass(SDK + "consumer.ApsProcessor", classLoader);
        Class<?> tagClass = XposedHelpers.findClass(SDK + "common.util.CameraRequestTag", classLoader);
        Class<?> resultClass = XposedHelpers.findClass(
            SDK + "consumer.apsAdapter.adapter.ApsCaptureResult", classLoader);
        XC_MethodHook hook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Object tag = param.args[0];
                    String[] list = (String[]) param.getResult();
                    String mode = prop(PROP_ALGO);
                    Log.i(TAG, param.method.getName() + " " + tiltFields(tag) + "list="
                        + (list == null ? "null" : Arrays.toString(list)));
                    if (list == null || "dump".equals(mode)) return;
                    String[] edited = editAlgo(list, mode);
                    if (edited != list) {
                        Log.i(TAG, "algo list " + mode + " -> " + Arrays.toString(edited));
                        param.setResult(edited);
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "algo list hook failed", t);
                }
            }
        };
        XposedHelpers.findAndHookMethod(processor, "getAlgoFromApp", tagClass, resultClass, hook);
        try {
            XposedHelpers.findAndHookMethod(processor, "createMetaItemInfo", tagClass, resultClass, hook);
        } catch (Throwable t) {
            Log.i(TAG, "two-argument createMetaItemInfo absent on this build");
        }
    }

    /**
     * {@code dump} leaves the list alone, {@code remove} takes the tilt node out (the control that
     * shows whether the false-colour frame is the node's doing), {@code first} / {@code last} move it
     * to either end so it sees a different input format, anything else only makes sure it is there.
     */
    private static String[] editAlgo(String[] list, String mode) {
        List<String> values = new ArrayList<>(Arrays.asList(list));
        int at = values.indexOf(TILT_SHIFT);
        if ("remove".equals(mode)) {
            if (at < 0) return list;
            values.remove(at);
        } else if ("first".equals(mode)) {
            if (at == 0) return list;
            if (at > 0) values.remove(at);
            values.add(0, TILT_SHIFT);
        } else if ("last".equals(mode)) {
            if (at == values.size() - 1) return list;
            if (at >= 0) values.remove(at);
            values.add(TILT_SHIFT);
        } else {
            return withAlgo(list, TILT_SHIFT);
        }
        return values.toArray(new String[0]);
    }

    /** The tilt fields the request tag carries into APS, as the engine sees them. */
    private static String tiltFields(Object tag) {
        StringBuilder text = new StringBuilder();
        for (String name : new String[] {"mbTiltShiftOpen", "mTiltShiftBlurValue", "mTiltShiftType",
            "mTiltShiftCenterPosition", "mTiltShiftClearDistance", "mTiltShiftRotateAngle",
            "mTiltShiftPreviewSize"}) {
            try {
                Field field = XposedHelpers.findField(tag.getClass(), name);
                field.setAccessible(true);
                text.append(name).append('=').append(field.get(tag)).append(' ');
            } catch (Throwable ignored) { }
        }
        return text.toString();
    }

    /**
     * {@code DefaultUtil.setDefaultVendorTagConfigure} seeds {@code com.oplus.feature.tilt.shift.photo.support}
     * and {@code ...fastvideo.support} with "0" and the X8 Ultra's {@code oplus_camera_config} has no entry
     * for either, so the vendor tag the platform reads says tilt-shift capture is unsupported. Answering
     * the reader with 1 is the cheapest way to see whether that flag is what keeps the node away.
     */
    private static void hookVendorTag(ClassLoader classLoader) {
        if (prop(PROP_FLAG).isEmpty()) return;
        Class<?> apsUtils = XposedHelpers.findClass(
            SDK + "consumer.apsAdapter.adapter.ApsUtils", classLoader);
        XposedBridge.hookAllMethods(apsUtils, "getVendorTagConfig", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Object key = param.args[0];
                if (key instanceof String && ((String) key).startsWith("com.oplus.feature.tilt.shift")) {
                    Log.i(TAG, "vendor tag " + key + " " + param.getResult() + " -> 1");
                    param.setResult("1");
                }
            }
        });
    }

    /**
     * The parameter table the engine reads is not the capture meta: {@code ApsParameters} keeps a
     * {@code Map<String, String>} that {@code APSClient} hands to native as the {@code newParameters}
     * pair array, and that array is what {@code ApsPreviewDecision::appAlgoflagDecision} walks. So the
     * tilt keys have to go in here, at the last Java step before the JNI call.
     */
    private static void hookApsClient(ClassLoader classLoader) {
        final Class<?> client = XposedHelpers.findClass(SDK + "consumer.apsAdapter.APSClient", classLoader);
        final AtomicInteger seen = new AtomicInteger();
        XposedBridge.hookAllMethods(client, "addFrameBuff", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                String mode = prop(PROP_META);
                if (mode.isEmpty()) return;
                if (seen.incrementAndGet() <= 2) describe(param.method.getName(), param.args);
                if ("dump".equals(mode)) return;
                for (int i = 0; i < param.args.length; i++) {
                    if (!(param.args[i] instanceof String[])) continue;
                    String[] values = (String[]) param.args[i];
                    if (values.length > 0 && values[0] != null && values[0].startsWith("aps_algo_")) {
                        param.args[i] = withAlgo(values, TILT_SHIFT);
                    } else if (values.length >= 4) {
                        param.args[i] = withPairs(values);
                    }
                }
            }
        });
        final Class<?> parameters = XposedHelpers.findClass(
            SDK + "consumer.apsAdapter.adapter.ApsParameters", classLoader);
        XposedBridge.hookAllMethods(parameters, "setAll", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (prop(PROP_META).isEmpty() || !seen.compareAndSet(0, 1)) return;
                for (Object a : param.args) {
                    if (a instanceof Map) Log.i(TAG, "ApsParameters.setAll " + mapKeys((Map<?, ?>) a));
                }
            }
        });
        // The tilt flag is decided before the frame is buffered: appAlgoflagDecision reads the
        // preview-decision parameters, so the keys have to be there, not in addFrameBuff.
        final AtomicInteger decided = new AtomicInteger();
        XposedBridge.hookAllMethods(client, "previewDecision", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                String mode = prop(PROP_META);
                if (mode.isEmpty()) return;
                if (decided.incrementAndGet() <= 2) {
                    StringBuilder text = new StringBuilder("previewDecision");
                    for (Object a : param.args) {
                        text.append(' ').append(a == null ? "null" : a.getClass().getSimpleName());
                        if (a != null) text.append('{').append(fields(a)).append('}');
                    }
                    Log.i(TAG, text.toString());
                }
                if ("dump".equals(mode)) return;
                for (Object a : param.args) {
                    if (a == null) continue;
                    putParams(a, META_OPEN, "1");
                    putParams(a, META_BLUR, "70");
                }
            }
        });
    }

    /** Field names and types of one object, one level deep. */
    private static String fields(Object holder) {
        StringBuilder text = new StringBuilder();
        for (Field f : holder.getClass().getDeclaredFields()) {
            text.append(f.getName()).append(':').append(f.getType().getSimpleName()).append(' ');
        }
        return text.toString();
    }

    /**
     * Walks the fields of {@code holder} and, for any field whose class has a
     * {@code set(String, String)} method (that is {@code ApsParameters}), writes the pair there.
     */
    private static boolean putParams(Object holder, String key, String value) {
        for (Field f : holder.getClass().getDeclaredFields()) {
            f.setAccessible(true);
            try {
                Object target = f.get(holder);
                if (target == null) continue;
                for (Method m : target.getClass().getMethods()) {
                    if (!"set".equals(m.getName())) continue;
                    Class<?>[] types = m.getParameterTypes();
                    if (types.length != 2 || types[0] != String.class || types[1] != String.class) continue;
                    m.invoke(target, key, value);
                    Log.i(TAG, "params " + key + "=" + value + " into " + f.getName());
                    return true;
                }
            } catch (Throwable ignored) { }
        }
        return false;
    }

    /** Adds the node to the algorithm list handed to native; keeps the list byte-identical otherwise. */
    private static String[] withAlgo(String[] values, String algorithm) {
        for (String value : values) if (algorithm.equals(value)) return values;
        int at = values.length;
        for (int i = 0; i < values.length; i++) {
            if (ROTATE_MIRROR.equals(values[i])) { at = i; break; }
        }
        String[] out = new String[values.length + 1];
        System.arraycopy(values, 0, out, 0, at);
        out[at] = algorithm;
        System.arraycopy(values, at, out, at + 1, values.length - at);
        return out;
    }

    /** Adds {@code tiltshift_open=1} and {@code blur_value=70} to the key/value pair array. */
    private static String[] withPairs(String[] values) {
        String[] extra = {META_OPEN, "1", META_BLUR, "70"};
        List<String> out = new ArrayList<>(Arrays.asList(values));
        for (int i = 0; i + 1 < extra.length; i += 2) {
            int at = out.indexOf(extra[i]);
            if (at >= 0 && at + 1 < out.size()) out.set(at + 1, extra[i + 1]);
        }
        for (int i = 0; i + 1 < extra.length; i += 2) {
            if (!out.contains(extra[i])) { out.add(extra[i]); out.add(extra[i + 1]); }
        }
        if (out.size() == values.length) return values;
        Log.i(TAG, "addFrameBuff pairs " + values.length + " -> " + out.size());
        return out.toArray(new String[0]);
    }

    private static void describe(String where, Object[] args) {
        StringBuilder text = new StringBuilder(where).append(' ');
        for (Object a : args) {
            if (a == null) { text.append("null "); continue; }
            if (a instanceof String[]) {
                String[] values = (String[]) a;
                text.append("String[").append(values.length).append("]=");
                for (int i = 0; i < Math.min(values.length, 40); i++) text.append(values[i]).append(',');
            } else {
                text.append(a.getClass().getSimpleName());
            }
            text.append(' ');
        }
        Log.i(TAG, text.toString());
    }

    private static void hookUseCase(ClassLoader classLoader) {
        final Class<?> tiltShift = XposedHelpers.findClass(SDK + "producer.mode.TiltShiftPhotoMode", classLoader);
        final Class<?> photoMode = XposedHelpers.findClass(SDK + "producer.mode.PhotoMode", classLoader);
        XC_MethodHook remap = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.hasThrowable()) return;
                String useCase = (String) param.getResult();
                String withYuv = "sat_photo_none_yuv_case".equals(useCase) ? "sat_photo_case"
                    : "sat_photo_none_yuv_full_size_case".equals(useCase) ? "sat_photo_full_size_case" : null;
                if (withYuv == null) {
                    if (!prop(PROP_LOG).isEmpty() && !useCase.equals(lastKeptUseCase)) {
                        lastKeptUseCase = useCase;
                        Log.i(TAG, "use case kept " + useCase);
                    }
                    return;
                }
                param.setResult(withYuv);
                Log.i(TAG, "use case " + useCase + " -> " + withYuv + " (" + param.method.getDeclaringClass().getSimpleName() + ")");
            }
        };
        XposedHelpers.findAndHookMethod(photoMode, "getSurfaceUseCase", String.class, Boolean.TYPE, Float.class, remap);
        // The mode itself may override the method, and a hook on the base class does not see an
        // override: nothing was ever remapped before this, so the tilt capture ran on a use case
        // without the capture_yuv stream and came back as false colour.
        try {
            XposedHelpers.findAndHookMethod(tiltShift, "getSurfaceUseCase", String.class, Boolean.TYPE, Float.class, remap);
            Log.i(TAG, "use case hooked on TiltShiftPhotoMode as well");
        } catch (Throwable absent) {
            Log.i(TAG, "TiltShiftPhotoMode declares no getSurfaceUseCase of its own");
        }
    }

    private static void hookCaptureList(ClassLoader classLoader) {
        Class<?> processor = XposedHelpers.findClass(SDK + "consumer.ApsProcessor", classLoader);
        Class<?> tagClass = XposedHelpers.findClass(SDK + "common.util.CameraRequestTag", classLoader);
        final Object algorithmKey = XposedHelpers.getStaticObjectField(
            XposedHelpers.findClass(SDK + "common.util.ParameterKeys", classLoader), "KEY_CAPTURE_ALGO_LIST");
        Log.i(TAG, "processor " + processor.getName() + " methods: " + methodNames(processor));
        for (String name : new String[] {"consumer.apsAdapter.ApsAdapter",
            "consumer.apsAdapter.adapter.ApsParameters", "consumer.apsAdapter.APSClient"}) {
            try {
                Class<?> type = XposedHelpers.findClass(SDK + name, classLoader);
                Log.i(TAG, "class " + name + ": " + methodNames(type));
            } catch (Throwable t) {
                Log.i(TAG, "class " + name + " missing");
            }
        }
        XposedHelpers.findAndHookMethod(processor, "createMetaItemInfo", tagClass, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.hasThrowable()) return;
                try {
                    Object tag = param.args[0];
                    boolean open = false;
                    int blur = -1;
                    try { open = XposedHelpers.getBooleanField(tag, "mbTiltShiftOpen"); }
                    catch (Throwable t) { Log.e(TAG, "no mbTiltShiftOpen", t); }
                    try { blur = XposedHelpers.getIntField(tag, "mTiltShiftBlurValue"); }
                    catch (Throwable t) { Log.e(TAG, "no mTiltShiftBlurValue", t); }
                    boolean verbose = !prop(PROP_LOG).isEmpty();
                    if (!open) {
                        if (verbose) Log.i(TAG, "capture without tilt-shift (blur " + blur + ")");
                        return;
                    }
                    if (verbose) dumpFields(tag);
                    Object meta = param.getResult();
                    tiltMeta(meta, algorithmKey);
                    String[] algorithms = (String[]) XposedHelpers.callMethod(meta, "get", algorithmKey);
                    if (algorithms == null) {
                        Log.i(TAG, "capture has no algorithm list (blur " + blur + ")");
                        return;
                    }
                    List<String> updated = new ArrayList<>(Arrays.asList(algorithms));
                    String fix = prop(PROP_FIX);
                    if ("mfnr".equals(fix)) {
                        updated.remove(HYBRID_RAW);
                        updated.remove(HDR_CONVERT);
                    } else if ("nohdr".equals(fix)) {
                        // Only the HDR convert node out: the still then comes from hybridraw alone.
                        updated.remove(HDR_CONVERT);
                    } else if ("nohybrid".equals(fix)) {
                        // Only hybridraw out (the 10-bit source the tilt node cannot read).
                        updated.remove(HYBRID_RAW);
                    } else if ("tone".equals(fix) && updated.contains(HYBRID_RAW)) {
                        int at = updated.indexOf(TILT_SHIFT);
                        if (at < 0) at = updated.indexOf(ROTATE_MIRROR);
                        updated.add(at < 0 ? updated.size() : at, BASIC_TONE);
                    }
                    String algoMode = prop(PROP_ALGO);
                    // Default: the node is taken out, matching the cleared tag above. Asking for a node
                    // whose library the ODM does not ship is what makes the capture abort.
                    if (algoMode.isEmpty() && clearTilt()) algoMode = "remove";
                    String[] edited = algoMode.isEmpty()
                        ? withAlgo(updated.toArray(new String[0]), TILT_SHIFT)
                        : editAlgo(updated.toArray(new String[0]), algoMode);
                    updated = new ArrayList<>(Arrays.asList(edited));
                    if (!updated.equals(Arrays.asList(algorithms))) {
                        XposedHelpers.callMethod(meta, "setParameter", algorithmKey,
                            (Object) updated.toArray(new String[0]));
                    }
                    Log.i(TAG, "tilt-shift capture blur " + blur + " fix " + (fix.isEmpty() ? "none" : fix)
                        + " " + algorithms.length + " -> " + updated);
                } catch (Throwable t) { Log.e(TAG, "capture algorithm update failed", t); }
            }
        });
    }

    /** Every declared field of the request tag, once per process: the tilt names are what the hook reads. */
    private static void dumpFields(Object tag) {
        if (!fieldsDumped.compareAndSet(false, true)) return;
        StringBuilder names = new StringBuilder();
        for (Field field : tag.getClass().getDeclaredFields()) names.append(field.getName()).append(' ');
        Log.i(TAG, "tag fields: " + names);
        try {
            Object maps = XposedHelpers.getObjectField(tag, "mMetaMaps");
            Log.i(TAG, "tag mMetaMaps (" + (maps == null ? "null" : maps.getClass().getName()) + ") = "
                + (maps instanceof Map ? mapKeys((Map<?, ?>) maps) : abbreviate(maps)));
        } catch (Throwable t) {
            Log.i(TAG, "tag mMetaMaps unreadable");
        }
    }

    /**
     * The engine does not pick the tilt-shift node from the algorithm list alone:
     * {@code ApsPreviewDecision::appAlgoflagDecision} (libAlgoInterface.so +0x1e9a094) first looks up
     * the meta key {@code tiltshift_open} and, only when that is set, {@code blur_value}. The OPPO
     * app has the constants ({@code CameraParameter.TILT_SHIFT_ENABLE} is
     * {@code com.oplus.tilt.shift.enable}) but never writes either engine key, so the flag vector
     * never gets the tilt ids and the node is never built -- even though the list names it.
     *
     * <p>{@code persist.omnicam.tiltmeta} turns this on: {@code dump} only logs the meta shape and the
     * values already in it; any other value also writes {@code tiltshift_open=true} and
     * {@code blur_value=70}. Restart the camera process after changing it.
     */
    private static void tiltMeta(Object meta, Object algorithmKey) {
        String mode = prop(PROP_META);
        if (mode.isEmpty() || meta == null) return;
        try {
            if (metaDumped.compareAndSet(false, true)) dumpMeta(meta, algorithmKey);
            if ("dump".equals(mode)) return;
            putMeta(meta, algorithmKey, META_OPEN, Boolean.class, Boolean.TRUE);
            putMeta(meta, algorithmKey, META_BLUR, Integer.class, 70);
        } catch (Throwable t) { Log.e(TAG, "tilt meta failed", t); }
    }

    /** The meta object's class, methods and fields (including any backing map), once per process. */
    private static void dumpMeta(Object meta, Object algorithmKey) {
        for (Class<?> type = meta.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            StringBuilder methods = new StringBuilder();
            for (Method m : type.getDeclaredMethods()) {
                if (m.isSynthetic()) continue;
                methods.append(m.getName()).append('(');
                Class<?>[] types = m.getParameterTypes();
                for (int i = 0; i < types.length; i++) {
                    if (i > 0) methods.append(',');
                    methods.append(types[i].getSimpleName());
                }
                methods.append("); ");
            }
            Log.i(TAG, "meta " + type.getName() + " methods: " + methods);
            for (Field f : type.getDeclaredFields()) {
                f.setAccessible(true);
                try {
                    Object v = f.get(meta);
                    Log.i(TAG, "  meta " + f.getName() + " (" + f.getType().getSimpleName() + ") = "
                        + (v instanceof Map ? mapKeys((Map<?, ?>) v) : abbreviate(v)));
                } catch (Throwable t) {
                    Log.i(TAG, "  meta " + f.getName() + " (" + f.getType().getSimpleName() + ") unreadable");
                }
            }
        }
        Log.i(TAG, "algo key " + algorithmKey.getClass().getName());
        StringBuilder keyMethods = new StringBuilder();
        for (Method m : algorithmKey.getClass().getDeclaredMethods()) {
            if (m.isSynthetic()) continue;
            keyMethods.append(m.getName()).append(signature(m.getParameterTypes())).append(' ');
        }
        Log.i(TAG, "  key methods: " + keyMethods);
        StringBuilder keyCtors = new StringBuilder();
        for (Constructor<?> c : algorithmKey.getClass().getDeclaredConstructors()) {
            keyCtors.append(signature(c.getParameterTypes())).append(' ');
        }
        Log.i(TAG, "  key ctors: " + keyCtors);
        for (Field f : algorithmKey.getClass().getDeclaredFields()) {
            f.setAccessible(true);
            try {
                Object v = Modifier.isStatic(f.getModifiers()) ? f.get(null) : f.get(algorithmKey);
                Log.i(TAG, "  key " + f.getName() + " = " + abbreviate(v));
            } catch (Throwable ignored) { }
        }
        StringBuilder metaCtors = new StringBuilder();
        for (Constructor<?> c : meta.getClass().getDeclaredConstructors()) {
            metaCtors.append(signature(c.getParameterTypes())).append(' ');
        }
        Log.i(TAG, "  meta ctors: " + metaCtors);
    }

    private static String methodNames(Class<?> type) {
        StringBuilder text = new StringBuilder();
        for (Method m : type.getDeclaredMethods()) {
            if (m.isSynthetic()) continue;
            text.append(m.getName()).append(signature(m.getParameterTypes())).append(' ');
        }
        return text.toString();
    }

    private static String signature(Class<?>[] types) {        StringBuilder text = new StringBuilder("(");
        for (int i = 0; i < types.length; i++) {
            if (i > 0) text.append(',');
            text.append(types[i].getSimpleName());
        }
        return text.append(')').toString();
    }

    /** Names of the parameters a meta already carries, so the log stays one readable line. */
    private static String mapKeys(Map<?, ?> map) {
        StringBuilder text = new StringBuilder("[").append(map.size()).append("] ");
        int shown = 0;
        for (Object key : map.keySet()) {
            if (shown++ >= 150) { text.append("..."); break; }
            text.append(keyName(key)).append(' ');
        }
        return text.toString();
    }

    private static String keyName(Object key) {
        for (Field f : key.getClass().getDeclaredFields()) {
            if (!"mKeyName".equals(f.getName())) continue;
            f.setAccessible(true);
            try { return String.valueOf(f.get(key)); } catch (Throwable ignored) { }
        }
        return String.valueOf(key);
    }

    /**
     * Writes one key. The meta's parameters live in a {@code Map<Key, Object>} whose key class is
     * {@code ApsParameters$Key(String name, int category, Object default)}, so the key has to be
     * built the same way; then {@code setParameter(Key, Object)} is the supported path.
     */
    private static void putMeta(Object meta, Object model, String name, Class<?> type, Object value) {
        Object key = makeKey(model, name, type, value);
        String failure = null;
        if (key != null) {
            for (String setter : new String[] {"setParameter", "set", "put"}) {
                try {
                    XposedHelpers.callMethod(meta, setter, key, value);
                    Log.i(TAG, "meta " + name + " = " + value + " via " + setter
                        + "(" + key.getClass().getSimpleName() + ")");
                    return;
                } catch (Throwable t) {
                    if (failure == null) failure = setter + ": " + t;
                }
            }
        }
        if (key != null) {
            for (Field f : meta.getClass().getSuperclass().getDeclaredFields()) {
                if (!Map.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                try {
                    @SuppressWarnings("unchecked")
                    Map<Object, Object> map = (Map<Object, Object>) f.get(meta);
                    if (map == null) continue;
                    map.put(key, value);
                    Log.i(TAG, "meta " + name + " = " + value + " via map field " + f.getName());
                    return;
                } catch (Throwable ignored) { }
            }
        }
        Log.i(TAG, "meta " + name + " not writable (key " + (key == null ? "unbuilt" : "built") + ")"
            + (failure == null ? "" : ", " + failure));
    }

    private static Object makeKey(Object model, String name, Class<?> type, Object value) {
        for (Constructor<?> c : model.getClass().getDeclaredConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            try {
                c.setAccessible(true);
                if (p.length == 3 && p[0] == String.class && p[1] == Integer.TYPE) {
                    return c.newInstance(name, 1, value);
                }
                if (p.length == 2 && p[0] == String.class && p[1] == Integer.TYPE) {
                    return c.newInstance(name, 1);
                }
                if (p.length == 3 && p[0] == String.class && p[1] == Class.class) {
                    return c.newInstance(name, type, value);
                }
                if (p.length == 2 && p[0] == String.class && p[1] == Class.class) {
                    return c.newInstance(name, type);
                }
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private static String abbreviate(Object value) {
        String text = String.valueOf(value);
        return text.length() > 600 ? text.substring(0, 600) + "..." : text;
    }

    private static String prop(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object value = sp.getMethod("get", String.class, String.class).invoke(null, key, "");
            return value == null ? "" : (String) value;
        } catch (Throwable ignored) { return ""; }
    }
}
