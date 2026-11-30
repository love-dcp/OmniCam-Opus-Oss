package local.jiege.hook.aicomposition;

import android.os.Handler;
import android.os.Looper;
import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Symbols;

/**
 * Focal lengths of a mode that only has stops.
 *
 * <p>Real-scene composition zooms the preview to the suggested crop, so the viewfinder and the
 * reference thumbnail frame the same thing. Most modes take any value between the stops and the
 * camera does this on its own. 哈苏超清 ({@code highPixel}) does not: it has no zoom ring, only the
 * focal lengths 0.6 / 1 / 3 / 6 (the log's {@code clickValues: [0.6, 1.0, 3.0, 6.0]}), so a
 * suggestion of 2.5 is not one of them — the camera logs its own zoom, the zoom points are
 * refreshed, and the preview stays at 1x while composition shows its guide and thumbnail.
 *
 * <p>Tapping a focal length does move the lens there (measured on the device, in the middle of a
 * composition round), so that is what this does: the suggestion is snapped to the nearest focal
 * length and pushed through the zoom menu, the way a tap does. The crop is built for that focal
 * length too (see {@link #snap}), keeping viewfinder and thumbnail in agreement.
 *
 * <p>The camera reads that zoom as a large change of scene and ends the round — a real tap does the
 * same — so the entry is tapped once more after the zoom has settled, which starts the next round on
 * the new focal length. From there the suggestion already equals the focal length in use, nothing is
 * asked of the lens again, and the round runs as usual.
 *
 * <p>Only that mode is touched. The others zoom themselves, and a request there would be a second,
 * competing zoom — the bar's own {@code getCurrentZoom} does not follow composition anyway, so
 * there is nothing here that could tell whether such a request was taken.
 */
final class CompositionZoom {
    private static final String TAG = "CompositionZoom";
    private static final String BAR = "com.oplus.camera.feature.zoom.view.ZoomSeekBar";
    /** The zoom menu the focal lengths are tapped in, the only way into the lens in this mode. */
    private static final String MENU = "com.oplus.camera.feature.zoom.ui.o2";
    /** The composition presenter; its constructor is handed the mode it belongs to. */
    private static final String PRESENTER = "wb.h3";
    /** The only mode that has focal lengths but no zoom ring. */
    private static final String FOCAL_ONLY = "highPixel";
    /** Time for the zoom to settle and the camera to end the round, before starting the next one. */
    private static final long REOPEN_MS = 1600;
    /** A stop closer than this is the same focal length, so nothing is asked of the lens again. */
    private static final float MOVED = 0.05f;
    /** Crops below this are dropped by the camera, so the stops under it are of no use here. */
    private static final float MIN_ZOOM = 1.0f;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static volatile WeakReference<Object> bar = new WeakReference<>(null);
    private static volatile WeakReference<Object> menu = new WeakReference<>(null);
    /** The mode the composition presenter was built for. */
    private static volatile String mode;
    /** The focal length the zoom menu was last asked for, by anyone, so it is not taken twice. */
    private static volatile float taken = -1f;
    /** The last focal length whose ask was logged, so a pinch writes one line, not sixty. */
    private static volatile float lastTold = -1f;
    private static volatile boolean logged;
    private static volatile boolean noMenu;

    private CompositionZoom() {}

    static void installCamera(ClassLoader loader) {
        Symbols symbols = Symbols.get();
        if (!symbols.has("Zoom.stops")) {
            Log.i(TAG, "zoom symbols unavailable, leaving zoom requests alone");
            return;
        }
        Log.guard(TAG, "bar", () -> XposedBridge.hookAllConstructors(
            XposedHelpers.findClass(BAR, loader), new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    Object view = param.thisObject;
                    if (view != bar.get()) {
                        // A new bar is a new camera session (or a new mode): the lens starts over.
                        bar = new WeakReference<>(view);
                        taken = -1f;
                    }
                }
            }));
        Log.guard(TAG, "mode", () -> XposedBridge.hookAllConstructors(
            XposedHelpers.findClass(PRESENTER, loader), new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    StringBuilder names = new StringBuilder();
                    for (Object arg : param.args) {
                        if (!(arg instanceof String)) continue;
                        names.append(arg).append(' ');
                        if (((String) arg).toLowerCase(java.util.Locale.ROOT).contains("highpixel")) {
                            mode = (String) arg;
                        }
                    }
                    Log.i(TAG, "presenter " + names + "-> " + mode);
                }
            }));
        Class<?> menuType;
        try {
            menuType = XposedHelpers.findClass(MENU, loader);
        } catch (Throwable error) {
            Log.i(TAG, "zoom menu unavailable, focal lengths cannot be tapped here");
            return;
        }
        Log.guard(TAG, "menu", () -> XposedBridge.hookAllConstructors(menuType,
            new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    menu = new WeakReference<>(param.thisObject);
                }
            }));
        // Every focal length the menu is asked for passes here, a tap or this hook alike, which
        // makes it the one place that knows where the lens was sent.
        Log.guard(TAG, "tap", () -> XposedBridge.hookMethod(
            XposedHelpers.findMethodExact(menuType, "Y", float.class, boolean.class),
            new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    taken = (Float) param.args[0];
                    // A pinch reaches this method once per gesture frame; only a new focal length
                    // is worth a line, and logcat is on the frame path here.
                    if (lastTold >= 0 && Math.abs(taken - lastTold) < MOVED) return;
                    lastTold = taken;
                    Log.i(TAG, "focal length " + param.args[0] + " asked for, taken: " + param.getResult());
                }
            }));
    }

    /** Take the suggestion's focal length in the mode that cannot reach the lens on its own. */
    static void follow(float zoom) {
        if (!FOCAL_ONLY.equals(mode)) return;
        main.post(() -> {
            try {
                float target = snap(zoom);
                if (Math.abs(target - taken) < MOVED) return;
                Log.i(TAG, "composition asks for " + zoom + ", taking " + target);
                if (click(target)) main.postDelayed(CompositionZoom::reopen, REOPEN_MS);
            } catch (Throwable error) {
                Log.e(TAG, "zoom to the suggestion failed", error);
            }
        });
    }

    /** The zoom was a change of scene to the camera, which ends the round: start the next one. */
    private static void reopen() {
        try {
            View entry = CompositionEntryColumn.entry();
            if (entry == null || !entry.isShown() || !entry.isEnabled()) return;
            Log.i(TAG, "round ended by the zoom, entering composition again");
            entry.performClick();
        } catch (Throwable error) {
            Log.e(TAG, "re-entry failed", error);
        }
    }

    /** Tap a focal length through the zoom menu. */
    private static boolean click(float zoom) {
        Object target = menu.get();
        if (target == null) {
            if (!noMenu) {
                noMenu = true;
                Log.i(TAG, "no zoom menu on screen, suggestions keep the lens in use");
            }
            return false;
        }
        Object taken = XposedHelpers.callMethod(target, "Y", zoom, true);
        Log.i(TAG, "focal length " + zoom + " tapped, taken: " + taken);
        return Boolean.TRUE.equals(taken);
    }

    /** The nearest focal length this mode offers; the crop is built for it, so both agree. */
    static float snap(float zoom) {
        if (!FOCAL_ONLY.equals(mode)) return zoom;
        Float nearest = nearest(stops(), zoom);
        if (nearest == null) return zoom;
        if (!logged) {
            logged = true;
            Log.i(TAG, "no zoom ring here, suggestions go to the focal lengths " + stops());
        }
        return nearest;
    }

    /** The focal lengths the current mode offers. */
    private static List<Float> stops() {
        List<Float> out = new ArrayList<>();
        Object view = bar.get();
        if (view == null) return out;
        try {
            Object value = Symbols.get().get("Zoom.stops", view);
            if (value instanceof List) {
                for (Object stop : (List<?>) value) {
                    if (stop instanceof Number) out.add(((Number) stop).floatValue());
                }
            }
        } catch (Throwable error) {
            Log.e(TAG, "stop list unreadable", error);
        }
        return out;
    }

    private static Float nearest(List<Float> stops, float zoom) {
        Float best = null;
        float gap = Float.MAX_VALUE;
        for (float stop : stops) {
            if (stop < MIN_ZOOM) continue;
            float d = Math.abs(stop - zoom);
            if (d < gap) {
                gap = d;
                best = stop;
            }
        }
        return best;
    }
}
