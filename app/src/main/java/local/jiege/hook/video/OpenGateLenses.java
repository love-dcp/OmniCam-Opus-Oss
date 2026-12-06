package local.jiege.hook.video;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import java.lang.reflect.Field;
import local.jiege.hook.common.DataStore;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Reflection;
import local.jiege.hook.common.Symbols;

/**
 * OpenGate offers the ultra wide, main and 3x lenses. In OpenGate the pro-video mode runs
 * physical single-camera sessions, and its zoom configuration (MasterVideoMode.zoomConfig) turns
 * on the 10x lens entry whenever the device has an ultra tele camera. With video_size_open_gate
 * chosen that entry (ZoomConfig.ultraTele) is turned off.
 *
 * A lens picked in OpenGate is kept in three "non-SAT lens" flags (ultra wide, tele, ultra tele).
 * The camera id of the pro-video mode follows them: with the ultra wide flag on it opens the physical
 * ultra wide. Leaving OpenGate only recreates the session when the id it computes equals the open
 * one, so a flag left on keeps the physical lens under the SAT zoom bar and no focal length switches
 * it back. Leaving OpenGate therefore clears the flags, and the size change opens the SAT camera.
 */
public final class OpenGateLenses {
    private static final String TAG = "OpenGateLenses";
    private static final String OPEN_GATE = "video_size_open_gate";
    private static final String SIZE_KEY = "pref_master_video_size_key";
    private static final String[] LENS_FLAGS = {
        "pref_none_sat_ultra_wide_angle_key", "pref_none_sat_tele_angle_key", "pref_none_sat_ultra_tele_key"};

    private OpenGateLenses() {}

    public static void installCamera(ClassLoader classLoader) {
        Log.guard(TAG, "OpenGate lenses", () -> {
            Symbols symbols = Symbols.get();
            Field ultraTele = symbols.field("ZoomConfig.ultraTele");
            XposedBridge.hookMethod(symbols.method("MasterVideoMode.zoomConfig"), new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    Object config = param.getResult();
                    if (config == null || !ultraTele.getBoolean(config)) return;
                    Object size = DataStore.get(symbols, classLoader, DataStore.key(symbols, "Keys.masterVideoSize", SIZE_KEY), "");
                    if (OPEN_GATE.equals(size)) ultraTele.setBoolean(config, false);
                }
            });
            XC_MethodHook leave = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam write) throws Throwable {
                    Object key = write.args[0];
                    boolean leaving = key != null && write.args[1] != null && !OPEN_GATE.equals(write.args[1])
                        && Reflection.hasStringField(key, SIZE_KEY) && OPEN_GATE.equals(symbols.call("DataManager.getOr", write.thisObject, key, ""));
                    write.setObjectExtra("leaving", leaving);
                }

                @Override protected void afterHookedMethod(MethodHookParam write) throws Throwable {
                    if (!Boolean.TRUE.equals(write.getObjectExtra("leaving"))) return;
                    for (String flag : LENS_FLAGS) {
                        try {
                            DataStore.put(symbols, classLoader, DataStore.key(symbols, "Keys.noneSatLens", flag), "off");
                        } catch (Throwable error) {
                            Log.e(TAG, "lens flag " + flag + " not cleared", error);
                        }
                    }
                    Log.i(TAG, "left OpenGate, lens flags cleared");
                }
            };
            XposedBridge.hookMethod(symbols.method("DataManager.put"), leave);
            XposedBridge.hookMethod(symbols.method("DataManager.putSync"), leave);
        });
    }
}
