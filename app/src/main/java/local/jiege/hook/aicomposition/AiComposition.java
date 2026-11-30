package local.jiege.hook.aicomposition;

import android.app.Application;
import android.content.Context;
import android.hardware.HardwareBuffer;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.Method;
import java.util.Set;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.hook.common.Symbols;
import local.jiege.settings.ModuleSettings;

/**
 * AI 灵感构图 through the cloud.
 *
 * The camera's composition engine (OplusAICompositionHelper) needs vendor native code this device
 * lacks. The suggestion comes from the system AI unit's cloud ability instead (AiCompositionCloud)
 * and is fed through the camera's own streaming callback; tracking follows the attitude the camera
 * gives the tracker (AiCompositionAttitude). The camera's own feature list and config flags already
 * offer the composition entry; only the engine behind it is replaced.
 *
 * <p>That last sentence is true of the phone this hook was written on, not of PKJ110: here the
 * entry icon is gated by {@code FeatureConfigureAdapter.getFeatureInfoList(int)}, which does not
 * list {@code com.oplus.camera.feature.ai_composition}, so the module never loads. {@link
 * #installGates} opens the same three gates the camera asks the protobuf feature table.
 *
 * - The camera asks for one suggestion per composition round and tracks afterwards: asking per
 *   frame reads as a scene change and ends the round.
 * - The tracker's fourth value must be 3 or 6 (locked), otherwise the state machine reports a large
 *   change and the camera leaves composition.
 */
public final class AiComposition {
    private static final String TAG = "AiComposition";
    private static final String HELPER = "com.oplus.ocs.camera.OplusAICompositionHelper";
    private static final String FEATURE_ADAPTER = "com.oplus.ocs.camera.config.FeatureConfigureAdapter";
    private static final String CAMERA_CONFIG = "com.oplus.camera.configure.CameraConfig";
    /** Pseudo feature name the camera's module list looks for; without it nothing loads. */
    private static final String FEATURE = "com.oplus.camera.feature.ai_composition";
    /** Real-scene composition: suggested frame over the viewfinder. */
    private static final String REAL_SCENE = "com.oplus.feature.aicomposition.realscene.support";
    /** Inspiration composition: pick a reference shot and match it. */
    private static final String INSPIRATION = "com.oplus.feature.aicomposition.inspiration.support";
    /**
     * Keeps the presenter's debug text on the viewfinder.
     *
     * <p>{@code wb.h3.W3()} builds the block that sits in the top-left corner of the preview -
     * {@code Zoom:}, {@code Crop:}, {@code Track:}, {@code 图像审核}, {@code Sat Mapping} - and
     * pushes it into {@code CompositionViewDelegate.f2} (a TextView) through
     * {@code CompositionViewDelegate.g2}. It is the camera's own readout, written every round, and
     * it was handy while 哈苏超清 was being brought up but has no place in normal shooting. Off
     * unless this property asks for it back.
     */
    private static final String TEXT_PROP = "persist.omnicam.aicomposition.text";
    /** The composition presenter; the class that owns the debug block. */
    private static final String PRESENTER = "wb.h3";

    private static volatile boolean delivered;
    /** The preview frame the composition processor is working on, for the cloud request. */
    private static final ThreadLocal<HardwareBuffer> FRAME = new ThreadLocal<>();
    /** Latest target pixel on the tracking frame. */
    private static volatile float[] last = {0f, 0f};
    /** Probe: whether the config hook is alive at all, logged once. */
    private static volatile boolean sawConfigQuery;

    private AiComposition() {}

    public static void installCamera(ClassLoader loader) {
        if (!Settings.get(ModuleSettings.AI_COMPOSITION_CLOUD)) return;
        AiCompositionCloud.setClassLoader(loader);
        Log.i(TAG, "cloud composition on");
        Log.guard(TAG, "gates", () -> installGates(loader));
        Class<?> helper;
        try {
            helper = Symbols.get().cls("AiCompositionHelper");
        } catch (Throwable error) {
            Log.e(TAG, "composition engine unavailable", error);
            return;
        }
        Log.guard(TAG, "engine bypass", () -> installEngineBypass(helper));
        Log.guard(TAG, "frame source", AiComposition::installFrameSource);
        Log.guard(TAG, "streaming", () -> installStreaming(helper, loader));
        Log.guard(TAG, "tracker", () -> installTracker(helper));
        Log.guard(TAG, "reset", () -> installReset(helper));
        // A mode with focal lengths but no zoom ring (哈苏超清) has to be asked for one of them.
        Log.guard(TAG, "focal lengths", () -> CompositionZoom.installCamera(loader));
        if (!textWanted()) {
            Log.guard(TAG, "debug text", () -> installDebugTextOff(loader));
        }
    }

    /**
     * Stops the presenter from writing its debug block into the viewfinder.
     *
     * <p>{@code W3()} is what builds the string and hands it to
     * {@code CompositionViewDelegate.f2}; nothing else writes that TextView, and the round itself
     * does not depend on it, so the method is stopped before it produces anything and the view is
     * hidden in case an earlier round already filled it. Both field names are the obfuscated ones
     * of camera 7.006.352 - if a later build renames them the hook simply does nothing, which is
     * the same as leaving the text on.
     */
    private static void installDebugTextOff(ClassLoader loader) {
        Class<?> presenter = XposedHelpers.findClass(PRESENTER, loader);
        XposedBridge.hookAllMethods(presenter, "W3", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                hideText(param.thisObject);
                param.setResult(null);
            }
        });
        Log.i(TAG, "composition debug text silenced");
    }

    private static void hideText(Object presenter) {
        try {
            Object delegate = XposedHelpers.getObjectField(presenter, "Q");
            Object view = XposedHelpers.getObjectField(delegate, "f2");
            if (view instanceof android.view.View) {
                android.view.View text = (android.view.View) view;
                if (text.getVisibility() != android.view.View.GONE) {
                    text.post(() -> text.setVisibility(android.view.View.GONE));
                }
            }
        } catch (Throwable ignored) {
            // A field that moved only costs the early hide; W3 is stopped either way.
        }
    }

    /**
     * The three answers that keep the composition module out of the camera on this build. All of
     * them read the same protobuf feature table:
     *
     * <ul>
     *   <li>{@code getFeatureInfoList(int)} - the per-opmode feature name set. Without
     *       {@code com.oplus.camera.feature.ai_composition} the module is never created, so the
     *       entry icon never appears and no hook below is ever reached.</li>
     *   <li>{@code hasConfigFeature(String)} - the two switches the module asks about.</li>
     *   <li>{@code CameraConfig.d(String, boolean, boolean)} - the same two keys.</li>
     * </ul>
     *
     * <p>Polarity matters on the last two: real-scene true takes the box-over-the-viewfinder
     * branch, while false switches the same panel to inspiration recommendation, which uploads
     * stills and waits for cloud templates (and then reports "未识别到人像" when the upload is
     * refused). Both are answered true.
     */
    private static void installGates(ClassLoader loader) {
        Class<?> adapter = XposedHelpers.findClass(FEATURE_ADAPTER, loader);
        XposedBridge.hookAllMethods(adapter, "getFeatureInfoList", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Object result = param.getResult();
                if (!(result instanceof Set)) return;
                try {
                    @SuppressWarnings("unchecked") Set<Object> names = (Set<Object>) result;
                    if (names.add(FEATURE)) {
                        Log.i(TAG, "composition feature added (opmode "
                                + (param.args.length > 0 ? param.args[0] : "?") + ")");
                    }
                } catch (Throwable error) {
                    Log.e(TAG, "feature set is not writable", error);
                }
            }
        });
        XposedBridge.hookAllMethods(adapter, "hasConfigFeature", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                answer(param, "hasConfigFeature");
            }
        });
        Class<?> config = XposedHelpers.findClass(CAMERA_CONFIG, loader);
        XposedBridge.hookAllMethods(config, "d", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!sawConfigQuery) {
                    sawConfigQuery = true;
                    Log.i(TAG, "CameraConfig.d hooked, first key " + param.args[0]);
                }
                answer(param, "CameraConfig.d");
            }
        });
        Log.i(TAG, "composition gates installed, debug text "
            + (textWanted() ? "on" : "off"));
    }

    private static boolean interesting(Object key) {
        return REAL_SCENE.equals(key) || INSPIRATION.equals(key);
    }

    /**
     * Answers one of the two composition keys. Both are answered true: real-scene is the branch
     * that frames the viewfinder, inspiration is the panel's other half, and neither is touched -
     * only the debug text below is silenced.
     */
    private static void answer(XC_MethodHook.MethodHookParam param, String source) {
        if (!(param.method instanceof java.lang.reflect.Method)) return;
        if (((java.lang.reflect.Method) param.method).getReturnType() != boolean.class) return;
        if (param.args == null || param.args.length < 1) return;
        Object key = param.args[0];
        if (!interesting(key)) return;
        if (Boolean.TRUE.equals(param.getResult())) return;
        param.setResult(Boolean.TRUE);
        Log.i(TAG, "gate " + source + " " + key + " -> true");
    }

    /** Whether the presenter may write its debug block on the preview; off by default. */
    private static boolean textWanted() {
        return "1".equals(prop(TEXT_PROP));
    }

    private static String prop(String name) {
        try {
            Class<?> type = Class.forName("android.os.SystemProperties");
            return String.valueOf(type.getMethod("get", String.class, String.class)
                .invoke(null, name, ""));
        } catch (Throwable error) {
            return "";
        }
    }

    /**
     * Make the helper usable although the class it forwards to is missing here.
     *
     * <p>{@code OplusAICompositionHelper} keeps a {@code com.oplus.camera.aicomposition.
     * OplusAIComposition} created in its constructor, and this build has no such class in any of
     * its 35 dex files: the constructor throws {@code NoClassDefFoundError}. The composition
     * processor ({@code xb.t.f}) creates the helper with no try/catch around it, so the engine
     * never exists and the streaming callback below is never reached -- the entry icon would open
     * a panel that cannot answer.
     *
     * <p>So the constructor's failure is swallowed and every forwarding call is short-circuited;
     * what is left is the helper as a plain object, and the streaming entry falls through to the
     * cloud. Only that one method is left running (its own body fails on the null engine, and
     * {@link #installStreaming} answers in the after hook).
     */
    private static void installEngineBypass(Class<?> helper) {
        XposedBridge.hookAllConstructors(helper, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Throwable error = param.getThrowable();
                if (error == null) return;
                Log.i(TAG, "engine class missing, helper kept empty: " + error);
                param.setThrowable(null);
                param.setResult(null);
            }
        });
        for (String name : new String[]{"initComposition", "initTracker", "setDumpEnabled",
                "setUseGyro", "release", "runComposition"}) {
            XposedBridge.hookAllMethods(helper, name, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(null);
                }
            });
        }
    }

    /** The processor's 11 argument entry sees the RGBA preview frame the engine's buffer was made from. */
    private static void installFrameSource() {
        Method feed = Symbols.get().method("AiCompositionHelper.feed");
        XposedBridge.hookMethod(feed, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                // The second buffer is the RGBA preview frame; the first (RGB) copies out empty.
                Object frame = param.args.length > 1 ? param.args[1] : null;
                if (frame instanceof HardwareBuffer) FRAME.set((HardwareBuffer) frame);
            }
        });
    }

    /** Streaming composition: when the native engine does not run, the cloud's suggestion is delivered. */
    private static void installStreaming(Class<?> helper, ClassLoader loader) throws Exception {
        Class<?> callback = loader.loadClass(HELPER + "$CompositionStreamCallback");
        XposedHelpers.findAndHookMethod(helper, "runCompositionStreaming", HardwareBuffer.class, callback, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.getThrowable() != null) {
                    // The helper's forwarding target is absent here (installEngineBypass), so the
                    // call cannot have produced a result. Swallow it and decide below.
                    param.setThrowable(null);
                    param.setResult(Boolean.FALSE);
                }
                if (Boolean.TRUE.equals(param.getResult())) return;
                Object argument = param.args[0];
                Object listener = param.args[1];
                if (!(argument instanceof HardwareBuffer) || listener == null) return;
                if (delivered) {
                    param.setThrowable(null);
                    param.setResult(Boolean.TRUE);
                    return;
                }
                HardwareBuffer frame = FRAME.get();
                FRAME.remove();
                if (frame == null || frame.isClosed()) frame = (HardwareBuffer) argument;
                String json = AiCompositionCloud.suggest(context(), frame);
                if (json == null) return;
                try {
                    XposedHelpers.callMethod(listener, "onEvent", 1, json);
                    XposedHelpers.callMethod(listener, "onEvent", 2, json);
                    delivered = true;
                    Log.i(TAG, "suggestion delivered " + json);
                } catch (Throwable error) {
                    Log.e(TAG, "callback failed", error);
                }
                param.setThrowable(null);
                param.setResult(Boolean.TRUE);
            }
        });
    }

    /**
     * Tracker: the camera's own attitude drives the pixel position (AiCompositionAttitude) and the state is
     * locked. The target is where the camera put the anchor; without an attitude the last position holds.
     */
    private static void installTracker(Class<?> helper) {
        XposedHelpers.findAndHookMethod(helper, "initializeTracker", HardwareBuffer.class, int.class, int.class,
            float[].class, float[].class, float[].class, float.class, long.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    float[] x = (float[]) param.args[3];
                    float[] y = (float[]) param.args[4];
                    AiCompositionAttitude.anchor((float[]) param.args[5], x[0], y[0], (int) param.args[1], (int) param.args[2],
                        (float) param.args[6]);
                    last = new float[]{x[0], y[0]};
                    param.setThrowable(null);
                    param.setResult(Boolean.TRUE);
                }
            });
        XposedHelpers.findAndHookMethod(helper, "track", HardwareBuffer.class, int.class, int.class, float[].class,
            long.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    float[] at = AiCompositionAttitude.project((float[]) param.args[3], (int) param.args[1], (int) param.args[2]);
                    if (at != null) last = at;
                    param.setThrowable(null);
                    param.setResult(new float[]{last[0], last[1], 0.0f, 3.0f});
                }
            });
    }

    /** The camera resets composition: the next round asks again. */
    private static void installReset(Class<?> helper) {
        XposedHelpers.findAndHookMethod(helper, "reset", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                delivered = false;
                // reset() forwards to the missing engine as well; keep it from throwing.
                param.setResult(null);
            }
        });
    }

    private static Context context() {
        try {
            Application app = (Application) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
            return app;
        } catch (Throwable error) {
            return null;
        }
    }
}
