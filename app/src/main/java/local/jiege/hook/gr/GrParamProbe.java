package local.jiege.hook.gr;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Symbols;

/**
 * Diagnostic probe for the GR parameter path (saturation / hue / tone).
 *
 * The stock GR bar hands (value, DataKey) to the panel's owner, which forwards saturation to
 * {@code BaseMode.x2}, hue to {@code BaseMode.e6} and tone to {@code BaseMode.i5}; the still is then
 * graded from the 63-byte effect struct {@code GrStylePanel.effect()} builds. When a parameter moves
 * on screen but not in the picture, one of those three links is dropping the value. This logs each
 * link so the drop is visible instead of inferred.
 *
 * Off by default: the link that was dropping the value turned out to be the LUT data itself (see
 * docs/MODULE.md, the SC / CWCM ladders), so this only earns its log lines when the path is suspect
 * again. On with {@code persist.omnicam.grprobe=1}.
 */
final class GrParamProbe {
    private static final String TAG = "GrProbe";
    private static final String ENABLE = "persist.omnicam.grprobe";
    private static int effects;
    private static String lastEffect;

    private GrParamProbe() {}

    static void install(final ClassLoader classLoader) {
        if (!"1".equals(local.jiege.hook.common.Props.get(ENABLE, "0"))) return;
        hookMode(classLoader, "x2", "saturation");
        hookMode(classLoader, "e6", "hue");
        hookMode(classLoader, "i5", "tone");
        Log.guard(TAG, "owner dispatch", () -> hookOwner(classLoader));
        Log.guard(TAG, "style gates", () -> hookGates(classLoader));
        Log.guard(TAG, "effect struct", GrParamProbe::hookEffect);
    }

    private static void hookMode(final ClassLoader classLoader, String name, final String what) {
        try {
            XposedHelpers.findAndHookMethod("com.oplus.camera.module.BaseMode", classLoader, name,
                int.class, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        Log.i(TAG, "BaseMode." + name + "(" + param.args[0] + ") [" + what + "] gr="
                            + GrState.isGrMode() + " mode=" + GrState.currentMode());
                    }
                });
        } catch (Throwable error) {
            Log.e(TAG, "hook BaseMode." + name + " failed", error);
        }
    }

    /** df.b.o(value, DataKey, preset): the panel owner every GR row lands on. */
    private static void hookOwner(final ClassLoader classLoader) {
        Class<?> type = XposedHelpers.findClassIfExists("df.b", classLoader);
        if (type == null) {
            Log.i(TAG, "owner class df.b absent");
            return;
        }
        for (Method method : type.getDeclaredMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (params.length != 3 || params[0] != int.class) continue;
            if (!"com.oplus.camera.data.DataKey".equals(params[1].getName())) continue;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    Object key = param.args[1];
                    Log.i(TAG, "owner(" + param.args[0] + ", " + describeKey(key) + ")");
                }
            });
            Log.i(TAG, "owner hooked: " + method);
            return;
        }
        Log.i(TAG, "owner method not found on df.b");
    }

    private static String describeKey(Object key) {
        if (key == null) return "null";
        try {
            Object name = XposedHelpers.callMethod(key, "toString");
            return String.valueOf(name);
        } catch (Throwable error) {
            return key.getClass().getSimpleName();
        }
    }

    /**
     * jf.o.Y4(int) is the "this style has saturation / hue" gate: the style row's value is passed
     * in, and both fields of the effect struct are skipped when it answers false.
     */
    private static void hookGates(final ClassLoader classLoader) {
        Class<?> gates = XposedHelpers.findClassIfExists("jf.o", classLoader);
        if (gates == null) {
            Log.i(TAG, "gate class jf.o absent");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(gates, "Y4", int.class, new XC_MethodHook() {
                private int seen = Integer.MIN_VALUE;

                @Override protected void afterHookedMethod(MethodHookParam param) {
                    int value = (Integer) param.args[0];
                    boolean result = Boolean.TRUE.equals(param.getResult());
                    if (value == seen) return;
                    seen = value;
                    Log.i(TAG, "Y4(" + value + ") = " + result + " [saturation/hue gate]");
                }
            });
        } catch (Throwable error) {
            Log.e(TAG, "hook Y4 failed", error);
        }
        try {
            XposedHelpers.findAndHookMethod(gates, "a3", new XC_MethodHook() {
                private Object seen;

                @Override protected void afterHookedMethod(MethodHookParam param) {
                    Object row = param.getResult();
                    if (row == null || row == seen) return;
                    seen = row;
                    try {
                        Log.i(TAG, "a3() row value = " + XposedHelpers.getIntField(row, "e")
                            + " key=" + describeKey(XposedHelpers.getObjectField(row, "g")));
                    } catch (Throwable error) {
                        Log.e(TAG, "a3() read failed", error);
                    }
                }
            });
        } catch (Throwable error) {
            Log.e(TAG, "hook a3 failed", error);
        }
    }

    /** The 63-byte struct handed to APS: shows whether the rows reached the still at all. */
    private static void hookEffect() {
        final Symbols symbols = Symbols.get();
        XposedBridge.hookMethod(symbols.method("GrStylePanel.effect"), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                try {
                    if (++effects > 60) return;
                    Object effect = param.getResult();
                    if (effect == null) {
                        Log.i(TAG, "effect() = null");
                        return;
                    }
                    Object table = symbols.call("GrEffect.table", effect);
                    StringBuilder line = new StringBuilder("effect()");
                    for (Field field : table.getClass().getDeclaredFields()) {
                        if (!field.getType().getName().endsWith("$c")) continue;
                        field.setAccessible(true);
                        Object member = field.get(table);
                        Object value = XposedHelpers.callMethod(member, "c");
                        line.append(' ').append(field.getName()).append('=').append(value);
                    }
                    ByteBuffer buffer = ((ByteBuffer) symbols.call("GrEffectTable.buffer", table)).duplicate();
                    byte[] bytes = new byte[buffer.capacity()];
                    buffer.clear();
                    buffer.get(bytes);
                    line.append(" bytes=");
                    for (byte b : bytes) line.append(String.format("%02x", b));
                    String text = line.toString();
                    if (!text.equals(lastEffect)) {
                        lastEffect = text;
                        Log.i(TAG, text);
                    }
                } catch (Throwable error) {
                    Log.e(TAG, "effect() read failed", error);
                }
            }
        });
    }
}
