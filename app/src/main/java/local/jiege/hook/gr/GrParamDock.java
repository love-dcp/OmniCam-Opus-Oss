package local.jiege.hook.gr;

import android.app.Activity;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Props;

/**
 * Hosts the GR parameter dial over the camera's own GR page.
 *
 * The camera's GR menu is where the effect rows are built, and those rows are the only place the
 * parameters live: preview and capture both read them (GrStylePanel.effect() walks the rows into
 * the 63-byte struct the engine consumes). The menu's own parameter section is not usable on this
 * port, so the dial is drawn by {@link GrPanel} and drives the rows through {@link GrEffectValues},
 * which moves them exactly the way a finger would.
 *
 * The block follows the camera's menu: it is docked while {@code gr_effect_menu_layout} is on
 * screen and taken down with it. It is added straight to the decor, so nothing in the camera's own
 * layout is touched.
 */
final class GrParamDock {
    private static final String TAG = "GrParam";
    /** The camera's GR menu container: the ground truth for "the GR panel is on screen". */
    private static final String MENU_VIEW = "gr_effect_menu_layout";
    /** Where the block is anchored: just above the shutter row. */
    private static final String SHUTTER = "shutter_button";
    /** 1 = on (default), 0 = off. */
    private static final String ENABLE = "persist.omnicam.grdial";
    /** 1 = keep the block up in GR whether or not the camera's menu is on screen (debugging). */
    private static final String FORCE = "persist.omnicam.grdial.force";
    /** The dial is a fraction of the screen width, capped so it stays clear of both edges. */
    private static final float DIAL_WIDTH_RATIO = 0.42f;
    private static final int DIAL_MAX_DP = 120;
    private static final int MARGIN_DP = 8;
    private static final int BOTTOM_DP = 24;
    private static final long TICK_MS = 350;
    /** Outside GR there is nothing to dock; a slower check still notices the next mode switch. */
    private static final long IDLE_TICK_MS = 2000;
    private static final long OFF_TICK_MS = 5000;
    /** How often a detached block is put back before it is rebuilt from scratch. */
    private static final int MAX_REATTACH = 3;

    private static Handler handler;
    private static FrameLayout held;
    private static Activity heldActivity;
    private static int reattached;
    private static int buildFailures;
    private static long retryAfter;
    private static long dumpAfter;
    private static boolean missingPanelLogged;
    private static boolean installed;

    private GrParamDock() {}

    static void install(final ClassLoader classLoader) {
        if (installed) return;
        installed = true;
        GrEffectValues.install(classLoader);
        handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(GrParamDock::tick, TICK_MS);
        Log.i(TAG, "GR parameter dial installed");
    }

    private static void tick() {
        long next = TICK_MS;
        try {
            if ("0".equals(Props.get(ENABLE, "1"))) {
                remove();
                next = OFF_TICK_MS;
            } else if (!GrState.isGrMode()) {
                remove();
                next = IDLE_TICK_MS;
            } else {
                sync();
            }
        } catch (Throwable error) {
            Log.e(TAG, "dial tick failed", error);
        } finally {
            Handler h = handler;
            if (h != null) h.postDelayed(GrParamDock::tick, next);
        }
    }

    /** Docks the block while the camera's GR menu is up, takes it down otherwise. */
    private static void sync() throws Throwable {
        if (!GrState.isGrMode()) {
            remove();
            return;
        }
        Activity activity = (Activity) GrModeHooks.modeActivity(GrState.currentMode());
        if (activity == null || activity.isFinishing()) {
            remove();
            return;
        }
        if (activity != heldActivity) {
            remove();
            heldActivity = activity;
        }
        View decor = activity.getWindow().getDecorView();
        if (!(decor instanceof ViewGroup)) return;
        ViewGroup root = (ViewGroup) decor;
        View menu = idView(activity, root, MENU_VIEW);
        boolean menuUp = menu != null && menu.isShown() && menu.getHeight() > 0;
        // Debug aid: with the menu check in doubt, the block can be pinned on for a session.
        if (!menuUp && "1".equals(Props.get(FORCE, "0"))) menuUp = true;
        if (!menuUp) {
            remove();
            if (GrEffectValues.available()) dumpGrViews(activity, root);
            return;
        }
        if (!GrEffectValues.available()) {
            dumpGrViews(activity, root);
            if (!missingPanelLogged) {
                missingPanelLogged = true;
                Log.i(TAG, "GR menu up, waiting for the effect rows");
            }
            return;
        }
        missingPanelLogged = false;
        if (held != null) {
            // The camera re-lays out its decor on menu changes; put the block back on top of it.
            if (held.getParent() == null) {
                if (++reattached > MAX_REATTACH) {
                    remove();
                    return;
                }
                root.addView(held, layoutParams(activity, root));
                Log.i(TAG, "dial re-attached");
            } else if (root.indexOfChild(held) != root.getChildCount() - 1) {
                root.bringChildToFront(held);
            }
            return;
        }
        if (System.currentTimeMillis() < retryAfter) return;
        try {
            build(activity, root);
            buildFailures = 0;
        } catch (Throwable error) {
            // A dial that cannot be built is retried slowly instead of on every tick: the camera
            // may still be laying the menu out, and the failure repeats identically.
            buildFailures++;
            retryAfter = System.currentTimeMillis() + Math.min(15000, 1000L * buildFailures);
            Log.e(TAG, "dial build failed (" + buildFailures + ")", error);
        }
    }

    private static void build(Activity activity, ViewGroup root) {
        int width = root.getWidth() > 0 ? root.getWidth()
            : activity.getResources().getDisplayMetrics().widthPixels;
        int dial = Math.min(dp(activity, DIAL_MAX_DP), Math.round(width * DIAL_WIDTH_RATIO));
        View block = GrPanel.build(activity, dial, null);
        if (block == null) {
            if (!missingPanelLogged) {
                missingPanelLogged = true;
                Log.i(TAG, "no GR parameters to show yet");
            }
            return;
        }
        FrameLayout container = new FrameLayout(activity);
        GradientDrawable plate = new GradientDrawable();
        plate.setColor(0xCC000000);
        plate.setCornerRadius(dp(activity, 14));
        container.setBackground(plate);
        int pad = dp(activity, 4);
        container.setPadding(pad, pad, pad, pad);
        container.addView(block, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        container.setElevation(dp(activity, 6));
        root.addView(container, layoutParams(activity, root));
        root.bringChildToFront(container);
        held = container;
        reattached = 0;
        Log.i(TAG, "dial docked: " + GrEffectValues.specs().size() + " parameters, dial " + dial
            + "px, block at " + container.getTop());
    }

    /** Sits above the shutter row, so the dial lands under the thumb and clear of the nav line. */
    private static FrameLayout.LayoutParams layoutParams(Activity activity, ViewGroup root) {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        params.leftMargin = dp(activity, MARGIN_DP);
        params.rightMargin = dp(activity, MARGIN_DP);
        params.bottomMargin = bottomMargin(activity, root);
        return params;
    }

    private static int bottomMargin(Activity activity, ViewGroup root) {
        View shutter = idView(activity, root, SHUTTER);
        if (shutter == null || !shutter.isShown() || shutter.getHeight() <= 0) {
            return dp(activity, BOTTOM_DP);
        }
        int[] loc = new int[2];
        int[] rootLoc = new int[2];
        shutter.getLocationOnScreen(loc);
        root.getLocationOnScreen(rootLoc);
        int shutterTop = loc[1] - rootLoc[1];
        int margin = root.getHeight() - shutterTop + dp(activity, MARGIN_DP);
        return Math.max(dp(activity, BOTTOM_DP), margin);
    }

    /** Resource ids cannot change without a reinstall: resolve each name once. */
    private static final java.util.Map<String, Integer> ids = new java.util.concurrent.ConcurrentHashMap<>();

    private static View idView(Activity activity, ViewGroup root, String name) {
        Integer cached = ids.get(name);
        if (cached != null) {
            return cached <= 0 ? null : root.findViewById(cached);
        }
        int id = activity.getResources().getIdentifier(name, "id", activity.getPackageName());
        ids.put(name, id);
        return id == 0 ? null : root.findViewById(id);
    }

    /**
     * Once in a while, names the views the GR page is actually built from. If the menu container
     * the dock waits for never shows up, this says what was on screen instead.
     */
    private static void dumpGrViews(Activity activity, ViewGroup root) {
        long now = System.currentTimeMillis();
        if (now < dumpAfter) return;
        dumpAfter = now + 8000;
        StringBuilder line = new StringBuilder("GR views:");
        collect(root, activity.getPackageName(), line, 0);
        Log.i(TAG, line.toString());
    }

    private static void collect(View view, String pkg, StringBuilder line, int depth) {
        if (depth > 24) return;
        if (view.getId() != View.NO_ID) {
            String name;
            try {
                name = view.getResources().getResourceEntryName(view.getId());
            } catch (Throwable error) {
                name = "";
            }
            if (name.startsWith("gr") || name.contains("effect") || name.contains("seekbar")
                || name.contains("filter")) {
                line.append(' ').append(name).append('[').append(view.getWidth()).append('x')
                    .append(view.getHeight()).append(" v=").append(view.getVisibility())
                    .append(" shown=").append(view.isShown()).append(']');
            }
        }
        if (!(view instanceof ViewGroup)) return;
        ViewGroup group = (ViewGroup) view;
        for (int i = 0; i < group.getChildCount(); i++) {
            collect(group.getChildAt(i), pkg, line, depth + 1);
        }
    }

    private static void remove() {
        FrameLayout view = held;
        held = null;
        reattached = 0;
        // Nothing of the dock is on screen any more, so the activity this class kept to rebuild it
        // is no longer needed: leaving it here pinned the closed camera's window for the rest of
        // the process's life (the dock is rebuilt from the live activity on the next sync).
        heldActivity = null;
        if (view == null) return;
        ViewGroup parent = view.getParent() instanceof ViewGroup ? (ViewGroup) view.getParent() : null;
        if (parent != null) parent.removeView(view);
        try {
            GrPanel.release();
        } catch (Throwable error) {
            Log.e(TAG, "dial release failed", error);
        }
    }

    private static int dp(Activity activity, int value) {
        return (int) (value * activity.getResources().getDisplayMetrics().density + 0.5f);
    }
}
