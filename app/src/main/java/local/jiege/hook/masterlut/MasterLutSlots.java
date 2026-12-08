package local.jiege.hook.masterlut;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Symbols;
import local.jiege.hook.filters.FilterScope;

/**
 * Master LUT slots: the module's own tables in the stock master BasicTone chain, Pre before the stock
 * adjustments (SC 影调 / 饱和度, CWCM 冷暖 / 青品) and Post after them. The tables and the capture and
 * preview hooks are native (master_lut_slots.cpp); this half hands it the parameters, marks which preview
 * tables are master ones, and recombines the preview table when a parameter changes.
 *
 * Preview: Lut3dDataManager initialises the combiner with the mode name (Lut3d.load) and recombines
 * through CombineLutHelper.process. A master recombination is bracketed by nativePreviewBegin / End; End
 * covers the stock path that copies the LMT without merging (every stock adjustment at zero).
 */
public final class MasterLutSlots {
    private static final String TAG = "MasterLutSlots";
    private static final String COMBINER = "com.oplus.ocs.camera.CombineLutHelper";

    /** Slot parameters; the order is the native Param enum. Each is -100..100, 0 = identity; FX_BLUE uses 0..100, MONOPAN is 0 / 1 / 2 (none / MonoPan50 / MonoPan50 Pro is selected), GR_SATURATION is the GR row's own -40..40. */
    public enum Param { CONTRAST, FX_BLUE, MONOPAN, GR_SATURATION }

    /** Mode name of the GR mode, as {@code Lut3d.load} is told it, and PreviewKind 2 in native. */
    private static final String GR_MODE = "gr";
    private static final int KIND_NONE = 0, KIND_MASTER = 1, KIND_GR = 2;

    private static final int[] values = new int[Param.values().length];
    private static volatile String previewMode;
    private static volatile Object lut3d;

    private MasterLutSlots() {}

    private static native void nativeSetParams(int[] values);
    private static native void nativePreviewBegin(int kind);
    private static native void nativePreviewEnd(float[] table, int size);

    public static void installCamera(ClassLoader classLoader) {
        final Symbols symbols = Symbols.get();
        Log.guard(TAG, "parameters", () -> nativeSetParams(snapshot()));
        Log.guard(TAG, "preview mode", () -> XposedBridge.hookMethod(symbols.method("Lut3d.load"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                lut3d = param.thisObject;
                previewMode = (String) param.args[2];
            }
        }));
        Log.guard(TAG, "preview table", () -> XposedBridge.hookAllMethods(XposedHelpers.findClass(COMBINER, classLoader), "process",
            new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    nativePreviewBegin(kindOf(previewMode));
                }

                @Override protected void afterHookedMethod(MethodHookParam param) {
                    int[] size = null;
                    for (Object arg : param.args) if (arg instanceof int[]) size = (int[]) arg;
                    Object table = param.getResult();
                    nativePreviewEnd(table instanceof float[] ? (float[]) table : null, size != null && size.length > 0 ? size[0] : 0);
                }
            }));
    }

    /** Sets one parameter (-100..100) for capture and preview, and recombines the preview table. */
    public static void set(Param param, int value) {
        int clamped = Math.max(-100, Math.min(100, value));
        synchronized (values) {
            if (values[param.ordinal()] == clamped) return;
            values[param.ordinal()] = clamped;
        }
        nativeSetParams(snapshot());
        final Object target = lut3d;
        // As the stock adjustments: their value callbacks recombine on the calling thread, so a drag
        // updates the preview live.
        if (target == null || !FilterScope.MASTER_MODE.equals(previewMode)) return;
        try {
            Symbols.get().call("Lut3d.update", target);
        } catch (Throwable error) {
            Log.e(TAG, "preview recombination failed", error);
        }
    }

    public static int get(Param param) {
        synchronized (values) {
            return values[param.ordinal()];
        }
    }

    /**
     * The GR saturation row, in the row's own units (-40..40, step 10). The GR tone tree's Sat axis
     * only moves the SC table, which the engine reads as a luminance curve; the stage this sets is a
     * real colour matrix on the composed table, so it changes saturation in preview and capture alike.
     * The caller recombines (the row's own {@code Lut3dDataManager.A(value, true)} does), so this only
     * stores the parameter.
     */
    public static void setGrSaturation(int value) {
        int clamped = Math.max(-40, Math.min(40, value));
        synchronized (values) {
            if (values[Param.GR_SATURATION.ordinal()] == clamped) return;
            values[Param.GR_SATURATION.ordinal()] = clamped;
        }
        nativeSetParams(snapshot());
        Log.i(TAG, "GR saturation " + clamped);
    }

    /** The GR saturation row as the shader wants it: the row's own -40..40 scaled to -1..1. */
    public static float grSaturationAmount() {
        synchronized (values) {
            return Math.max(-1f, Math.min(1f, values[Param.GR_SATURATION.ordinal()] / 40f));
        }
    }

    /**
     * The GR saturation stage applied to a combined preview table in place: the table is the camera's
     * own {@code CWCM(SC(LMT(x)))} result, interleaved RGB, so this is exactly the point where a real
     * colour change can be made without touching the tone. {@code amount} is -1..1.
     */
    public static void saturate(float[] table, float amount) {
        if (table == null || table.length < 3) return;
        float a = Math.max(-1f, Math.min(1f, amount));
        if (a == 0f) return;
        float gain = 1f + 0.8f * a;
        for (int i = 0; i + 2 < table.length; i += 3) {
            float r = table[i], g = table[i + 1], b = table[i + 2];
            float luma = 0.2627f * r + 0.6780f * g + 0.0593f * b;
            shade(luma, gain, table, i, r - luma, g - luma, b - luma);
        }
    }

    /**
     * Writes {@code luma + delta * gain} for the three channels at {@code at}, attenuating the whole delta when a
     * channel would leave [0, 1]. Clamping per channel instead stops one channel at the rail while the others keep
     * moving, which shifts hue: at +40 that read as a warm cast (R-G +45%, B-G -18%).
     */
    private static void shade(float luma, float gain, float[] out, int at, float dr, float dg, float db) {
        float scale = 1f;
        scale = headroom(scale, luma, dr, gain);
        scale = headroom(scale, luma, dg, gain);
        scale = headroom(scale, luma, db, gain);
        out[at] = clamp(luma + dr * gain * scale);
        out[at + 1] = clamp(luma + dg * gain * scale);
        out[at + 2] = clamp(luma + db * gain * scale);
    }

    /** The largest fraction of {@code delta * gain} that keeps {@code luma + delta * gain * s} inside [0, 1]. */
    private static float headroom(float scale, float luma, float delta, float gain) {
        float step = delta * gain;
        if (step > 1e-6f) {
            float room = (1f - luma) / step;
            return Math.min(scale, Math.max(0f, room));
        }
        if (step < -1e-6f) {
            float room = luma / -step;
            return Math.min(scale, Math.max(0f, room));
        }
        return scale;
    }

    private static float clamp(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static int kindOf(String mode) {
        if (FilterScope.MASTER_MODE.equals(mode)) return KIND_MASTER;
        if (GR_MODE.equals(mode)) return KIND_GR;
        return KIND_NONE;
    }

    private static int[] snapshot() {
        synchronized (values) {
            return values.clone();
        }
    }
}
