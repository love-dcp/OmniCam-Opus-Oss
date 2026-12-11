package local.jiege.hook.gr;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Props;

/**
 * Measures the GR page's parameter bar ({@code master_effect_menu_seekbar}) and can trace its own
 * touch path.
 *
 * <p>Why this exists: the bar draws its scale in a short band on the left (measured 168..384 of a
 * 864 px bar) and only takes the finger inside 120..432, so dragging anywhere else does nothing; the
 * mapping inside that band is also reversed (left increases). Both come out of {@code HSScaleBar}'s
 * private fields: overriding {@code getCollapsedScaleStartX/EndX} and
 * {@code getCollapsedTouchStartX/EndX} changes what the getters answer but not what is drawn or
 * touched, and {@code setUiState(1)} leaves the geometry untouched ({@code state} stays 2). So this
 * class stays a probe, and the numbers it prints are what a fix would have to work from.
 *
 * <p>{@code persist.omnicam.grbar}: 0 = off (default), 1 = measure only, 2 = measure, then ask the
 * bar for {@code setUiState(1)} and measure again (kept: that answer is the proof the state does not
 * drive the geometry).
 *
 * <p>{@code persist.omnicam.grbar.mode}: 0 = leave the geometry alone (default), 1 = widen the touch
 * band, 2 = widen and flip, 3 = widen the scale too, 4 = both flipped. All four are no-ops in
 * practice - see above - but the switch is kept so the measurement can be repeated against them.
 *
 * <p>{@code persist.omnicam.grtouch}: 1 = log every press the bar itself receives.
 */
final class GrScaleBar {
    private static final String TAG = "GrScaleBar";
    private static final String BAR_ID = "master_effect_menu_seekbar";
    private static final String BAR_CLASS = "com.oplus.camera.coui.seekbar.HSScaleBar";
    private static final String PROP = "persist.omnicam.grbar";
    private static final String MODE_PROP = "persist.omnicam.grbar.mode";
    /** 1 = log the bar's own touch path (short property: persist.* names are length limited). */
    private static final String TOUCH_PROP = "persist.omnicam.grtouch";
    private static final String[] GEOMETRY = {
        "getCollapsedScaleStartX", "getCollapsedScaleEndX",
        "getCollapsedTouchStartX", "getCollapsedTouchEndX",
    };
    private static final long TICK_MS = 600;

    private static Handler handler;
    private static boolean installed;
    private static String lastLine;
    /** BAR_ID's resource id, resolved once (0 = not resolved yet). */
    private static volatile int barId;

    /** The bar's view id, learnt from the GR page so the hooks can tell it from other bars. */
    private static volatile int grBarId;

    private GrScaleBar() {}

    static void install(final ClassLoader classLoader) {
        if (installed) return;
        boolean measure = "1".equals(Props.get(PROP, "0")) || "2".equals(Props.get(PROP, "0"));
        boolean geometry = Props.getInt(MODE_PROP, 0) > 0;
        boolean touch = "1".equals(Props.get(TOUCH_PROP, "0"));
        if (!measure && !geometry && !touch) {
            Log.i(TAG, "GR scale bar probe off");
            return;
        }
        installed = true;
        hookGeometry(classLoader);
        handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(GrScaleBar::tick, TICK_MS);
        Log.i(TAG, "GR scale bar probe installed");
    }

    /**
     * The bar lays its collapsed scale out in a short band on the left (measured 168..384 of 864)
     * and maps the finger the other way round. Both come from these four numbers, so they are the
     * only place to change: the touch band is widened to the whole bar and, for the flipped modes,
     * start and end trade places.
     *
     * <p>{@code persist.omnicam.grbar.mode}: 0 = leave alone, 1 = touch band whole bar, 2 = whole bar
     * with the direction flipped, 3 = also draw the scale whole, 4 = whole scale and flipped.
     */
    private static void hookGeometry(ClassLoader classLoader) {
        Class<?> bar;
        try {
            bar = XposedHelpers.findClass(BAR_CLASS, classLoader);
        } catch (Throwable error) {
            Log.i(TAG, "no scale bar class: " + error);
            return;
        }
        // Whether the bar receives the gesture at all: the GR page puts it inside its own effect
        // menu, which may intercept. One line per press says it outright.
        try {
            XposedHelpers.findAndHookMethod(bar, "onTouchEvent", android.view.MotionEvent.class,
                new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        traceTouch(param, "onTouchEvent");
                    }

                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        if (!"1".equals(Props.get(TOUCH_PROP, "0"))) return;
                        if (!(param.thisObject instanceof View)) return;
                        if (grBarId == 0 || ((View) param.thisObject).getId() != grBarId) return;
                        Log.i(TAG, "  handled=" + param.getResult()
                            + " progress=" + call((View) param.thisObject, "getProgress"));
                    }
                });
        } catch (Throwable error) {
            Log.i(TAG, "touch hook not available: " + error);
        }
        for (final String name : GEOMETRY) {
            try {
                XposedHelpers.findAndHookMethod(bar, name, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            override(param, name);
                        } catch (Throwable error) {
                            Log.e(TAG, "geometry override failed", error);
                        }
                    }
                });
            } catch (Throwable error) {
                Log.i(TAG, "hook " + name + " not available: " + error);
            }
        }
    }

    private static final ThreadLocal<Boolean> tracedNow = new ThreadLocal<>();

    /** Logs a press on the GR bar's own touch path: where the finger is and what the bar has. */
    private static void traceTouch(XC_MethodHook.MethodHookParam param, String where) {
        tracedNow.remove();
        if (!(param.thisObject instanceof View)) return;
        View bar = (View) param.thisObject;
        if (grBarId == 0 || bar.getId() != grBarId) return;
        if (!"1".equals(Props.get(TOUCH_PROP, "0"))) return;
        android.view.MotionEvent event = (android.view.MotionEvent) param.args[0];
        int action = event.getActionMasked();
        if (action != android.view.MotionEvent.ACTION_DOWN
            && action != android.view.MotionEvent.ACTION_MOVE
            && action != android.view.MotionEvent.ACTION_UP) return;
        // MOVE is the noisiest: only the first of each gesture is worth a line.
        if (action == android.view.MotionEvent.ACTION_MOVE && tracedNow.get() != null) return;
        tracedNow.set(Boolean.TRUE);
        Log.i(TAG, where + " action=" + action + " x=" + (int) event.getX() + " y=" + (int) event.getY()
            + " progress=" + call(bar, "getProgress") + " w=" + bar.getWidth());
    }

    private static void override(XC_MethodHook.MethodHookParam param, String name) {
        if (!(param.thisObject instanceof View)) return;
        View bar = (View) param.thisObject;
        if (grBarId == 0 || bar.getId() != grBarId) return;
        int mode = Props.getInt(MODE_PROP, 0);
        if (mode <= 0) return;
        int width = bar.getWidth();
        if (width <= 0) return;
        boolean touch = name.startsWith("getCollapsedTouch");
        boolean start = name.endsWith("StartX");
        if (!touch && mode < 3) return;
        boolean flip = mode >= 2;
        param.setResult(start == flip ? width : 0);
    }

    private static void tick() {
        try {
            look();
        } catch (Throwable error) {
            Log.e(TAG, "bar probe failed", error);
        } finally {
            Handler h = handler;
            if (h != null) h.postDelayed(GrScaleBar::tick, TICK_MS);
        }
    }

    private static void look() throws Throwable {
        if (!GrState.isGrMode()) return;
        Activity activity = (Activity) GrModeHooks.modeActivity(GrState.currentMode());
        if (activity == null || activity.isFinishing()) return;
        View decor = activity.getWindow().getDecorView();
        if (!(decor instanceof ViewGroup)) return;
        // Resolved once while the diagnostic probe is enabled.
        int id = barId;
        if (id == 0) barId = id = activity.getResources().getIdentifier(BAR_ID, "id", activity.getPackageName());
        if (id == 0) return;
        grBarId = id;
        View bar = decor.findViewById(id);
        if (bar == null || !bar.isShown()) return;

        String line = measure(bar);
        if (!line.equals(lastLine)) {
            lastLine = line;
            Log.i(TAG, line);
        }
        if (!"2".equals(Props.get(PROP, "1"))) return;
        // Ask for the expanded state and report what the bar then says about itself.
        try {
            XposedHelpers.callMethod(bar, "setUiState", 1);
        } catch (Throwable error) {
            Log.i(TAG, "setUiState(1) not available: " + error);
            return;
        }
        bar.post(() -> {
            String after = measure(bar);
            Log.i(TAG, "after setUiState(1): " + after);
        });
    }

    /** Everything the bar uses to place its scale, read off the view itself. */
    private static String measure(View bar) {
        return "bar w=" + bar.getWidth() + " h=" + bar.getHeight()
            + " x=" + (int) bar.getX() + " pad=" + bar.getPaddingLeft() + "/" + bar.getPaddingRight()
            + " dir=" + (bar.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? "rtl" : "ltr")
            + " state=" + call(bar, "getDefaultUIState")
            + " scaleWidth=" + call(bar, "getScaleWidth")
            + " collapsedScale=" + call(bar, "getCollapsedScaleStartX") + ".."
            + call(bar, "getCollapsedScaleEndX")
            + " collapsedTouch=" + call(bar, "getCollapsedTouchStartX") + ".."
            + call(bar, "getCollapsedTouchEndX")
            + " collapsedMargin=" + call(bar, "getCollapsedContainerMargin")
            + " collapsedWidth=" + call(bar, "getCollapsedContainerWidth")
            + " collapsedScaleMarginStart=" + call(bar, "getCollapsedScaleMarginStart")
            + " scaleMargin=" + call(bar, "getScaleMargin");
    }

    private static String call(View bar, String method) {
        try {
            Object value = XposedHelpers.callMethod(bar, method);
            return String.valueOf(value);
        } catch (Throwable error) {
            return "?";
        }
    }
}
