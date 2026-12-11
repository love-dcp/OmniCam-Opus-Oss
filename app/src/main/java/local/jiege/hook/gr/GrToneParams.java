package local.jiege.hook.gr;

import android.os.Handler;
import android.os.Looper;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Props;
import local.jiege.hook.common.Symbols;
import local.jiege.hook.masterlut.MasterLutSlots;

/**
 * Carries the GR saturation and hue rows into the picture.
 *
 * The camera's GR bar hands each row to {@code BaseMode.x2} (saturation) and {@code BaseMode.e6}
 * (hue). Both keep the useful half - store the value in {@code Lut3dDataManager} (which rebuilds the
 * combined LUT the preview renders through) and publish it as a master key the SDK forwards to APS -
 * behind {@code "vibe".equals(k())}. Every other mode, GR included, gets a Camera2 control key
 * instead. GR grades from the BasicTone LUT tree and never reads that control key, so moving those
 * two rows changed the number and nothing else; the tone row works because {@code i5} has no such
 * branch.
 *
 * So on GR the missing half is done here, before the mode's own request refresh runs: the value goes
 * into {@code Lut3dDataManager} (rebuilding the LUT with the new saturation / hue), and the master
 * key is published so the capture request carries it too. The mode's own branch is left untouched.
 *
 * Everything is resolved on first use: asking for the manager's instance runs its class initialiser,
 * which builds the LUT helper and expects the camera to be up, so doing it at hook-install time
 * (before the activity exists) blocks the launch screen.
 *
 * {@code persist.omnicam.grsat} / {@code persist.omnicam.grhue} drive the two rows without the bar,
 * through the same {@code x2} / {@code e6} entry the seekbar calls: a way to put the picture into a
 * known state from the command line when measuring. Leave them unset for normal use.
 *
 * Off with {@code persist.omnicam.grtone=0}.
 */
public final class GrToneParams {
    private static final String TAG = "GrTone";
    private static final String ENABLE = "persist.omnicam.grtone";
    private static final String SATURATION = "persist.omnicam.grsat";
    private static final String HUE = "persist.omnicam.grhue";
    /** Diagnostic escape hatch: 0 skips only the APS master-key publish, not local LUT stages. */
    private static final String MASTER_KEYS = "persist.omnicam.grkeys";
    private static final int UNSET = Integer.MIN_VALUE;
    /** Only used if this ColorOS build does not expose the property-change callback. */
    private static final long FALLBACK_POLL_MS = 2000;

    private static ClassLoader loader;
    /** Lut3dDataManager holds the combined-LUT inputs (x, y, saturation, hue, ...). */
    private static Object lut;
    private static boolean lutMissing;
    private static Class<?> parameter;
    private static Object saturationKey;
    private static Object hueKey;
    private static boolean keysMissing;
    /** The GR mode the rows last arrived on: what the property poller drives. */
    private static volatile WeakReference<Object> mode = new WeakReference<>(null);
    private static int polledSaturation = UNSET;
    private static int polledHue = UNSET;
    /** The combined preview table as the camera built it, before the GR saturation stage. */
    private static float[] pristine;
    /** Fingerprint of the table this class last produced, so a no-op rebuild is recognised. */
    private static int lastOutput;
    private static volatile boolean wasGr;
    private static volatile boolean watchingProperties;

    /** Measurement switch: skips the module's own saturation stage so the camera's row can be measured alone. */
    private static boolean stageOff() {
        return "1".equals(Props.get("persist.omnicam.grsatoff", "0"));
    }

    /**
     * Whether the preview's saturation is done on the final colour in the shader (default) rather than on the
     * composed table here. The table stage sits before the camera's tone mapping and gamut LUT, which scaled the
     * channels unevenly: at +40 R-G rose 94% while B-G rose 41%, a visible warm cast.
     */
    private static boolean tableStageOff() {
        return stageOff() || !"0".equals(Props.get("persist.omnicam.grsatgl", "1"));
    }

    private GrToneParams() {}

    /** GR mode currently shown: the shader's saturation stage only applies there. */
    public static boolean inGrMode() {
        try {
            return GrState.isGrMode();
        } catch (Throwable error) {
            return false;
        }
    }

    static void install(final ClassLoader classLoader) {
        if ("0".equals(Props.get(ENABLE, "1"))) return;
        loader = classLoader;
        // x2 stores saturation and reloads the LUT (A(int, boolean)); e6 stores hue and reloads (u(int)).
        hook("x2", "A", true, true);
        hook("e6", "u", false, false);
        hookRebuild();
        watchProperties();
        Log.i(TAG, "GR saturation/hue transport installed");
    }

    private static void watchProperties() {
        if (watchingProperties) return;
        watchingProperties = true;
        final Handler main = new Handler(Looper.getMainLooper());
        Runnable check = () -> {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                checkProperties();
            } else {
                main.post(GrToneParams::checkProperties);
            }
        };
        checkProperties();
        if (!Props.addChangeCallback(check)) poll();
    }

    private static void checkProperties() {
        try {
            step(SATURATION, "x2", true);
            step(HUE, "e6", false);
        } catch (Throwable error) {
            Log.e(TAG, "property update failed", error);
        }
    }

    private static void hook(String method, final String apply, final boolean withReload,
                             final boolean saturation) {
        try {
            Method target = XposedHelpers.findMethodExact(
                "com.oplus.camera.module.BaseMode", loader, method, int.class);
            XposedBridge.hookMethod(target, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object current = param.thisObject;
                        if (!isGr(current)) return;
                        mode = new WeakReference<>(current);
                        int value = (Integer) param.args[0];
                        // The GR tone tree's Sat axis only moves the SC table's luminance curve, so the
                        // picture needs a colour stage of our own: MasterLutSlots applies one to the
                        // composed preview / capture table, and the A(.., true) below recombines it.
                        if (saturation) MasterLutSlots.setGrSaturation(value);
                        Object manager = lut();
                        if (manager != null) {
                            if (withReload) XposedHelpers.callMethod(manager, apply, value, true);
                            else XposedHelpers.callMethod(manager, apply, value);
                        }
                        if (masterKeysOff()) {
                            Log.i(TAG, (saturation ? "saturation" : "hue") + " = " + value
                                + " -> lut=" + (manager != null) + probe(manager)
                                + ", master key skipped by grkeys=0");
                        } else {
                            publish(current, saturation ? key(true) : key(false), value);
                            Log.i(TAG, (saturation ? "saturation" : "hue") + " = " + value
                                + " -> lut=" + (manager != null) + probe(manager));
                        }
                    } catch (Throwable error) {
                        Log.e(TAG, "GR " + apply + " dispatch failed", error);
                    }
                }
            });
        } catch (Throwable error) {
            Log.e(TAG, "hook BaseMode." + method + " failed", error);
        }
    }

    /** The combined-LUT state the engine keeps, for telling "rebuilt" from "the value just sat there". */
    private static String probe(Object manager) {
        if (manager == null) return "";
        try {
            Object table = XposedHelpers.getObjectField(manager, "c");
            return ", rebuilt=" + XposedHelpers.getBooleanField(manager, "i")
                + "/" + XposedHelpers.getBooleanField(manager, "j")
                + ", table=" + (table instanceof float[] ? ((float[]) table).length : -1)
                + ", ready=" + XposedHelpers.getBooleanField(manager, "O")
                + "/" + XposedHelpers.getBooleanField(manager, "X");
        } catch (Throwable error) {
            return ", probe failed " + error;
        }
    }

    /**
     * The GR preview table is the camera's own combined LUT ({@code CWCM(SC(LMT(x)))}): {@code p()}
     * rebuilds it on every value change, and the GL side uploads it from field {@code c}. The GR tone
     * tree's Sat axis only reaches the SC table, which the engine reads as a luminance curve, so the
     * colour change is written into that table here, right after it is built. Table is interleaved RGB.
     */
    private static void hookRebuild() {
        try {
            Class<?> manager = XposedHelpers.findClass(
                "com.oplus.camera.common.utils.Lut3dDataManager", loader);
            XposedBridge.hookAllMethods(manager, "p", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object table = XposedHelpers.getObjectField(param.thisObject, "c");
                        if (!(table instanceof float[])) return;
                        float[] built = (float[]) table;
                        // p() also runs when it decides nothing changed; the table then still holds
                        // this class's own output. Recognise that by fingerprint so it is not taken
                        // for a fresh build (which would poison the clean copy and apply twice).
                        int hash = fingerprint(built);
                        if (hash == lastOutput) return;
                        // The rebuild ran on the untouched tables, so this is the clean table the
                        // camera would have used; keep it for leaving GR (see restore()).
                        if (pristine == null || pristine.length != built.length)
                            pristine = new float[built.length];
                        System.arraycopy(built, 0, pristine, 0, built.length);
                        if (!GrState.isGrMode()) return;
                        int value = MasterLutSlots.get(MasterLutSlots.Param.GR_SATURATION);
                        if (value == 0 || tableStageOff()) return;
                        MasterLutSlots.saturate(built, value / 40f);
                        lastOutput = fingerprint(built);
                        Log.i(TAG, "table saturated at " + value);
                    } catch (Throwable error) {
                        Log.e(TAG, "table saturation failed", error);
                    }
                }
            });
            // Leaving GR: the camera keeps the last combined table for the next mode instead of
            // rebuilding it, so the saturated one would leak into 照片 / 人像. Put the clean copy
            // back and mark the table dirty so the GL side uploads it again.
            XposedBridge.hookMethod(Symbols.get().method("Lut3d.load"), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    boolean gr = "gr".equals(param.args[2]);
                    if (!gr && wasGr) restore();
                    wasGr = gr;
                }
            });
        } catch (Throwable error) {
            Log.e(TAG, "Lut3dDataManager.p hook failed", error);
        }
    }

    /** A cheap sampled signature of the table: 96 entries spread over it, mixed into one int. */
    private static int fingerprint(float[] table) {
        int hash = 1, step = Math.max(1, table.length / 96);
        for (int i = 0; i < table.length; i += step) hash = hash * 31 + Float.floatToIntBits(table[i]);
        return hash;
    }

    private static void restore() {
        Object manager = lut();
        if (manager == null || pristine == null) return;
        try {
            Object table = XposedHelpers.getObjectField(manager, "c");
            if (!(table instanceof float[])) return;
            float[] live = (float[]) table;
            if (live.length != pristine.length) return;
            System.arraycopy(pristine, 0, live, 0, live.length);
            XposedHelpers.setBooleanField(manager, "i", true);
            XposedHelpers.setBooleanField(manager, "j", true);
            Log.i(TAG, "table restored on leaving GR");
        } catch (Throwable error) {
            Log.e(TAG, "table restore failed", error);
        }
    }

    /** Reads the two properties and replays them through the mode, for measuring without the bar. */
    private static void poll() {
        final Handler handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                checkProperties();
                handler.postDelayed(this, FALLBACK_POLL_MS);
            }
        }, FALLBACK_POLL_MS);
    }

    private static void step(String property, String method, boolean saturation) {
        int wanted = parse(Props.get(property, null));
        // Clearing the property after a measurement must also undo the value it drove: the mode
        // keeps whatever it was last told, so leaving that behind reads as a look change.
        if (wanted == UNSET) {
            if ((saturation ? polledSaturation : polledHue) == UNSET) return;
            wanted = 0;
        }
        if (saturation ? wanted == polledSaturation : wanted == polledHue) return;
        WeakReference<Object> reference = mode;
        Object current = reference == null ? null : reference.get();
        if (current == null || !isGr(current)) return;
        if (saturation) polledSaturation = wanted; else polledHue = wanted;
        try {
            XposedHelpers.callMethod(current, method, wanted);
        } catch (Throwable error) {
            Log.e(TAG, "property " + property + " could not drive " + method, error);
        }
    }

    private static int parse(String text) {
        if (text == null || text.isEmpty()) return UNSET;
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException error) {
            return UNSET;
        }
    }

    /** Whatever the mode calls itself, the GR question is answered by the camera's own check too. */
    private static boolean isGr(Object mode) {
        try {
            Object name = XposedHelpers.callMethod(mode, "k");
            if ("gr".equals(name)) return true;
        } catch (Throwable ignored) {
            // k() is not readable on some subclasses; the shared check answers for them.
        }
        return GrState.isGrMode();
    }

    private static synchronized Object lut() {
        if (lut != null || lutMissing) return lut;
        try {
            Class<?> holder = XposedHelpers.findClass(
                "com.oplus.camera.common.utils.Lut3dDataManager$b", loader);
            lut = XposedHelpers.getStaticObjectField(holder, "a");
        } catch (Throwable error) {
            lutMissing = true;
            Log.e(TAG, "Lut3dDataManager instance unavailable", error);
        }
        return lut;
    }

    private static synchronized Object key(boolean saturation) {
        if (keysMissing) return null;
        if (saturationKey != null && hueKey != null) return saturation ? saturationKey : hueKey;
        try {
            parameter = XposedHelpers.findClass("com.oplus.ocs.camera.CameraParameter", loader);
            saturationKey = XposedHelpers.getStaticObjectField(parameter, "KEY_MASTER_MODE_SATURATION");
            hueKey = XposedHelpers.getStaticObjectField(parameter, "KEY_MASTER_MODE_CYAN_MAGENTA");
        } catch (Throwable error) {
            keysMissing = true;
            Log.e(TAG, "master keys unavailable", error);
        }
        return saturation ? saturationKey : hueKey;
    }

    private static boolean masterKeysOff() {
        return "0".equals(Props.get(MASTER_KEYS, "1"));
    }

    /** The same preview-key write the vibe branch does, on the mode's own data manager. */
    private static void publish(Object mode, Object key, int value) {
        if (key == null) {
            Log.i(TAG, "publish skipped: no key");
            return;
        }
        Object data;
        try {
            data = XposedHelpers.getObjectField(mode, "W0");
        } catch (Throwable error) {
            Log.e(TAG, "publish: W0 not reachable", error);
            return;
        }
        if (data == null) {
            Log.i(TAG, "publish skipped: no data manager");
            return;
        }
        try {
            Method set = XposedHelpers.findMethodExact(
                data.getClass(), "e", key.getClass(), Object.class);
            set.invoke(data, key, Integer.valueOf(value));
            Log.i(TAG, "publish " + value + " on " + data.getClass().getName());
        } catch (Throwable error) {
            Log.e(TAG, "publish failed on " + data.getClass().getName(), error);
        }
    }
}
