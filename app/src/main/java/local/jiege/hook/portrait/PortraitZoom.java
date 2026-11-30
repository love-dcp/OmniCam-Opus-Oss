package local.jiege.hook.portrait;

import android.os.Handler;
import android.os.Looper;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Symbols;

/**
 * Opens 人像 on 1x instead of the 3x this build picks.
 *
 * <p>The mode's entry value is answered by
 * {@code CameraConfig.j("com.oplus.portrait.zoom.value.default")}, which ships as {@code 3.0} - so
 * the mode switches to the tele lens as soon as it is entered. Rewriting that answer is what makes
 * the first frame 1x, with nothing jumping; correcting the zoom afterwards always shows 3x for a
 * moment first.
 *
 * <p>That tag is read on every preview frame while 人像 is open (measured: ~25 times a second), so
 * this hook is on a hot path and keeps its work to a string compare and a float compare. One
 * consequence: the line about the rewrite is written once per entry, not per read - logging it every
 * time put ~25 lines a second into logcat and into the diagnostics ring, which is both a cost on the
 * frame path and enough noise to push every other module line out of the ring.
 *
 * <p>An earlier version also hooked {@code DataManager.b(DataKey, Object)} to answer the stored
 * {@code pref_key_portrait_zoom_value} with 1x. That hook never matched once in a full session: the
 * tag above already feeds 1.0 into the store, and 人像 comes back to 1x even after a manual 3x with
 * the store hook absent. It was pure overhead on the camera's most-called getter, so it is gone.
 *
 * <p>A tap on 1x stays as a last resort for a build that reaches the lens without asking the tag
 * (the menu is not always ready on the first try, hence the retry). A deliberate tap on 3x
 * afterwards is left alone, and {@code persist.omnicam.portrait1x=0} turns the whole thing off.
 */
public final class PortraitZoom {
    private static final String TAG = "PortraitZoom";
    /** The zoom menu the focal lengths are tapped in (measured on 7.006.352). */
    private static final String MENU = "com.oplus.camera.feature.zoom.ui.o2";
    /** The config reader the mode's default zoom is asked for (measured on 7.006.352). */
    private static final String CONFIG = "com.oplus.camera.configure.CameraConfig";
    /** The tag the portrait default zoom comes from; the vendor ships it as 3.0. */
    private static final String ZOOM_TAG = "com.oplus.portrait.zoom.value.default";
    /** The mode name the zoom presenter reports for 人像. */
    private static final String PORTRAIT = "portrait";
    private static final String OFF_PROP = "persist.omnicam.portrait1x";
    private static final float DEFAULT = 1.0f;
    private static final float SAME = 0.01f;
    /** Last resort when the mode sets the lens without pushing it through the menu. */
    private static final long FALLBACK_MS = 60L;
    /** The menu is not always ready on the first try, so the tap gets one more chance. */
    private static final long RETRY_MS = 600L;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static volatile WeakReference<Object> menu = new WeakReference<>(null);
    /** The mode the zoom presenter last reported. */
    private static volatile String mode = "";
    /** The last zoom any caller asked the menu for, so the mode's own 3x can be told apart. */
    private static volatile float asked = -1f;
    private static volatile boolean scheduled;
    private static volatile boolean noMenu;
    /** The tag is answered on every frame; the line about it is written once per entry. */
    private static volatile boolean told;

    private PortraitZoom() {}

    public static void installCamera(ClassLoader loader) {
        if ("0".equals(prop(OFF_PROP))) {
            Log.i(TAG, "off (" + OFF_PROP + "=0)");
            return;
        }
        answerConfig(loader);
        try {
            Class<?> menuType = XposedHelpers.findClass(MENU, loader);
            XposedBridge.hookAllConstructors(menuType, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    menu = new WeakReference<>(param.thisObject);
                    asked = -1f;
                }
            });
            XposedBridge.hookMethod(
                XposedHelpers.findMethodExact(menuType, "Y", float.class, boolean.class),
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        asked = (Float) param.args[0];
                    }
                });
            Log.i(TAG, "zoom menu hooked, 人像 opens on " + DEFAULT + "x");
        } catch (Throwable error) {
            Log.i(TAG, "zoom menu unavailable, portrait zoom left stock: " + error);
            return;
        }
        try {
            Symbols symbols = Symbols.get();
            XposedBridge.hookMethod(symbols.method("Zoom.updateZoom"), new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    Object name;
                    try {
                        name = symbols.get("FeaturePresenter.modeName", param.thisObject);
                    } catch (Throwable error) {
                        return;
                    }
                    if (name == null) return;
                    String value = String.valueOf(name);
                    if (value.equals(mode)) return;
                    boolean entering = PORTRAIT.equals(value);
                    if (entering) {
                        told = false;
                        if (!scheduled) {
                            scheduled = true;
                            Log.i(TAG, "entered 人像, holding " + DEFAULT + "x");
                            main.postDelayed(PortraitZoom::fallback, FALLBACK_MS);
                        }
                    } else {
                        scheduled = false;
                    }
                    mode = value;
                }
            });
        } catch (Throwable error) {
            Log.i(TAG, "mode tracking unavailable: " + error);
        }
    }

    /**
     * Answers the mode's default zoom with 1x.
     *
     * <p>{@code CameraConfig.j("com.oplus.portrait.zoom.value.default", false)} is what the camera
     * asks for the entry value, and on this build it returns 3.0 - that is the whole reason 人像
     * opens on the tele lens. The exact overload is hooked when it can be found; only that one is
     * read per frame, and hooking every {@code j} would put a dispatch on the integer and object
     * overloads as well.
     */
    private static void answerConfig(ClassLoader loader) {
        XC_MethodHook answer = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.args.length != 2) return;
                if (!ZOOM_TAG.equals(param.args[0])) return;
                Object result = param.getResult();
                if (!(result instanceof Float)) return;
                float value = (Float) result;
                if (Math.abs(value - DEFAULT) < SAME) return;
                param.setResult(DEFAULT);
                if (!told) {
                    told = true;
                    Log.i(TAG, ZOOM_TAG + " " + value + " -> " + DEFAULT
                        + " (answered silently from here on)");
                }
            }
        };
        try {
            Class<?> config = XposedHelpers.findClass(CONFIG, loader);
            Method exact = null;
            try {
                exact = XposedHelpers.findMethodExact(config, "j", String.class, boolean.class);
            } catch (Throwable ignored) {
                // A build that renamed the overload: fall back to every j below.
            }
            if (exact != null) {
                XposedBridge.hookMethod(exact, answer);
            } else {
                XposedBridge.hookAllMethods(config, "j", answer);
            }
            Log.i(TAG, "config answered (" + (exact != null ? "j(String, boolean)" : "all j")
                + "), 人像 default zoom " + DEFAULT + "x");
        } catch (Throwable error) {
            Log.i(TAG, "config unavailable: " + error);
        }
    }

    /**
     * Only fires when the lens was moved by something other than a tap - the mode set it through
     * another path - so the entry lands on 1x a frame later instead of not at all.
     */
    private static void fallback() {
        scheduled = false;
        if (!PORTRAIT.equals(mode)) return;
        if (Math.abs(asked - DEFAULT) < SAME) return;
        if (!click("fallback")) main.postDelayed(PortraitZoom::retry, RETRY_MS);
    }

    /** The menu is built slightly after the mode switch, so the first tap can fall on nothing. */
    private static void retry() {
        if (!PORTRAIT.equals(mode)) return;
        if (Math.abs(asked - DEFAULT) < SAME) return;
        click("retry");
    }

    private static boolean click(String reason) {
        Object target = menu.get();
        if (target == null) {
            if (!noMenu) {
                noMenu = true;
                Log.i(TAG, "no zoom menu on screen yet, " + DEFAULT + "x not taken (" + reason + ")");
            }
            return false;
        }
        try {
            Object taken = XposedHelpers.callMethod(target, "Y", DEFAULT, true);
            Log.i(TAG, DEFAULT + "x asked (" + reason + "), taken: " + taken);
            return Boolean.TRUE.equals(taken);
        } catch (Throwable error) {
            Log.e(TAG, "zoom to " + DEFAULT + " failed", error);
            return false;
        }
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
}
