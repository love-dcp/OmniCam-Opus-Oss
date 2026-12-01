package local.jiege.hook.master;

import android.app.Activity;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Symbols;

/**
 * Palette dial on the master ("professional") page, PKJ110.
 *
 * <p>The stock palette ships on common / portrait / night. Its gate is
 * {@code l0.h0(String)} -- {@code com.oplus.feature.color.palette.support} plus
 * common / portrait / night -- and it is asked from two places: {@code Lut3dDataManager.f(int, int,
 * String)} decides with it whether to stage {@code /odm/etc/camera/basictone/palette} and whether to
 * hand the APS array to {@code CombineLutHelper.process}, and {@code p()} decides with it whether a
 * rebuild is allowed to touch the palette at all. Answering it is <b>not</b> free: the palette
 * branch also needs {@code z(boolean)} to have been called first, because that is what sets the
 * {@code X} flag and the {@code m[5]} APS entry the native side parses into {@code iPaletteFlag}.
 * Answering the gate with the flag still clear is what turned the viewfinder grey in an earlier
 * attempt -- the branch ran with no table behind it. {@link #bindPalettePath} therefore does all
 * three together: the flag, then a forced {@code f(...)} so the palette table is staged, then the
 * rebuild. {@code persist.omnicam.palettepath} steps it back down (0 = today's behaviour,
 * 1 = flag only, 2 = flag and gate).
 *
 * <p>The layout is the one photo mode uses with its own palette open, measured on this device and
 * cross-checked against Muse's master-palette implementation: the control panel is lifted by
 * {@code dimen/palette_control_view_translation_4_3} (95dp), the mode strip, the zoom row, the
 * manual-parameter rows and the top bar step aside, the preview is masked into a 14dp-inset rounded
 * card, the app's own 影调/饱和度 readout takes the top edge, and the dial sits at control-panel-top
 * + 117dp at {@code dimen/palette_color_size}. The preview frame itself never moves -- what reads as
 * "the preview shrinks" is the hidden rows plus the lifted panel.
 *
 * <p>The values are written the way the stock callback writes them: {@code Lut3dDataManager.t} /
 * {@code A} with the value and a rebuild (the saturation setter was renamed from {@code z} on 352),
 * plus {@code DataManager} writes for {@code p9.f.P0} / {@code O0} plain and tagged with
 * "professional" -- that second half is what the still pipeline reads. Measured: the preview follows
 * every step and the capture carries the dial (ApsAdapter
 * {@code convertBundleToBasicToneParams tone/saturation}).
 *
 * <p>Disable with {@code setprop persist.omnicam.masterpalette 0}, then force-stop the camera.
 */
public final class MasterPalette {
    private static final String TAG = "MasterPalette";
    private static final String PROP = "persist.omnicam.masterpalette";
    /** {@code 0} sat/tone only, {@code 1} also the palette flag, {@code 2} also the palette gate. */
    private static final String PALETTE_PROP = "persist.omnicam.palettepath";

    /**
     * {@code persist.omnicam.paletteinject=0} restores the 3.1.16 behaviour, where the dial forced
     * the camera's own palette flag ({@code X} + {@code m[5]}).
     *
     * <p>That flag is read by more than the viewfinder: the still side asks the same entry through
     * {@code m_iPaletteFlag}, and with it on the saved frame gets the {@code SC16Lut} card of
     * whatever index the environment happens to hold -- at 0/0 one of the desaturating ones, which
     * is the grey frame that would not come back without a mode switch. Injecting the flag for the
     * length of {@code p()} and wiping it afterwards leaves every other reader on "0", so the dial
     * still builds its table while nothing else changes behaviour.
     */
    private static final String INJECT_PROP = "persist.omnicam.paletteinject";
    /** {@code 1} also pushes the dial into the still's BasicTone scalars (pre-3.1.16). */
    private static final String SCALAR_PROP = "persist.omnicam.palettescale";
    private static final String ACTIVITY = "com.oplus.camera.Camera";
    private static final String LUT_HOLDER = "com.oplus.camera.common.utils.Lut3dDataManager$b";
    private static final String LUT_MANAGER = "com.oplus.camera.common.utils.Lut3dDataManager";
    /** The native table builder; the dial reaches it straight from the two setters. */
    private static final String HELPER = "com.oplus.ocs.camera.CombineLutHelper";
    /** The build's own config helper; {@code h0(String)} is the palette gate. */
    private static final String CAP_MODES = "ka.l0";
    private static final String DATA_MANAGER = "com.oplus.camera.data.DataManager";
    private static final String DATA_KEYS = "p9.f";
    private static final String PANEL_VIEW =
            "com.oplus.ocs.camera.ipuapi.process.filter.palette.PalettePanelView";
    private static final String PANEL_COLORS =
            "com.oplus.ocs.camera.ipuapi.process.filter.palette.PaletteColors";
    private static final String PANEL_LISTENER =
            "com.oplus.ocs.camera.ipuapi.process.filter.palette.PalettePanelView$OnToneSaturationChangeListener";
    private static final String TAGGER = "androidx.activity.z";
    /** Holds the master preset the camera is editing; {@code c()} is its current key. */
    private static final String PRESET_REPO =
            "com.oplus.camera.feature.captureparam.preset.PresetDataRepository";
    private static final String READOUT_LAYOUT = "palette_value_panel";
    private static final String READOUT_LAYOUT_ALT = "palette_value_panel_multi_language";
    private static final String MASTER = "大师模式";
    private static final String TAG_PRO = "professional";
    /** The master presenter; {@code gf.s$b.a(int, DataKey)} is the stock apply in professional mode. */
    private static final String PRESENTER = "gf.s";
    private static final String PRESENTER_APPLY = "gf.s$b";
    /** {@code persist.omnicam.palnative=0} falls back to the direct {@code Lut3dDataManager} writes. */
    private static final String NATIVE_PROP = "persist.omnicam.palnative";

    /** How far the camera lifts the control panel for its own palette ({@code palette_control_view_translation_4_3}). */
    private static final int PANEL_LIFT_DP = 95;
    /** Dial drags rebuild the LUT; one rebuild per this many ms keeps the crosshair on the finger. */
    private static final long STEP_MS = 70;
    /** How often the pair is re-asserted while it is non-zero; see {@code keepAlive}. */
    private static final long KEEP_ALIVE_MS = 800;
    /** Dial top relative to the lifted panel top (photo mode: 1836 - 1485 = 351px at 3x). */
    private static final int DIAL_TOP_DP = 117;
    /** The preview card photo mode draws: 14dp inset, 16dp radius. */
    private static final int CARD_INSET_DP = 14;
    private static final int CARD_RADIUS_DP = 16;
    /** How far past the frame's bounds the mask reaches to cover the surface's bleed. */
    private static final int MASK_EXTRA_DP = 16;
    /** Views the camera hides while its own palette is up. */
    private static final String[] HIDE_IDS = {
        "headline_view", "headline_background",
        "zoom_seek_bar",
        "professional_params_bar_container", "professional_param_slide_bar_container",
        "oplus_setting_bar",
        // The dial takes the row under the shutter, which is where the mode strip lives.
        "headline_view", "headline_background",
        "basemode_display", "bottom_menu_page",
        // The shutter stays: photo mode keeps its own shutter live with the palette up.
    };
    private static final String[] CONTROL_IDS = {
        "bottom_bar", "control_panel_layout", "effect_style_bottom_control_view",
        "control_panel_button_layout", "bottom_control_bar",
    };
    /**
     * The mode strip: 大师 / POP / 视频 and the text that names the current mode.
     *
     * <p>{@code headline_view} / {@code headline_background} are the pair drawn under the shutter
     * (0,2121-1080,2241). {@code oplus_menu_bottom} is <b>not</b> part of it -- that is the ⋮ quick
     * menu's container, and forcing it visible left an empty panel behind with no icons in it.
     * The other two names belong to older builds.
     */
    private static final String[] MODE_STRIP_IDS = {
        "headline_view", "headline_background",
        "basemode_display", "bottom_menu_page",
    };

    private static ClassLoader loader;
    private static final Map<Activity, Session> SESSIONS = new WeakHashMap<>();
    /** The filter panel last shown, so the palette's 完成 can close it too. */
    private static WeakReference<Object> lastMenu = new WeakReference<>(null);
    private static String saturationSetter;
    /** The preset the page is currently on, as last read; only used to avoid repeating the log. */
    private static volatile String presetKey;
    /** {@code PresetDataRepository.c()}, resolved once. */
    private static volatile Method presetGetter;
    /** {@code Lut3dDataManager.z(boolean)}: sets {@code X} and the {@code m[5]} APS entry together. */
    private static Method paletteFlagSetter;
    /** {@link #PALETTE_PROP}, read once. */
    private static int palettePath = -1;

    /** {@link #SCALAR_PROP}, read once. */
    private static int stillScalar = -1;
    /** The dial has values the capture path has to keep, so the flag is on. */
    private static volatile boolean paletteArmed;
    /** The palette table has been staged since the flag went on / the mode changed. */
    private static volatile boolean paletteStaged;
    /** Last arguments of {@code Lut3dDataManager.f(int, int, String)}, replayed by the rebuild. */
    private static volatile int capArg1 = -1;
    private static volatile int capArg2 = -1;
    private static volatile String capMode;
    /** Last line {@link #bindPalettePath} logged; the drag path asks {@code p()} a hundred times. */
    private static volatile String lastToneEnv;
    /** {@link #INJECT_PROP}, read once. */
    private static int injectMode = -1;
    /** Live master presenters, newest last; the native apply runs on the current one. */
    private static final java.util.ArrayList<WeakReference<Object>> PRESENTERS =
            new java.util.ArrayList<>();
    /** {@link #NATIVE_PROP}, read once. */
    private static int nativeMode = -1;
    /** The dial values the write path last pushed; the mode exit clears them back to 0/0. */
    private static volatile int appliedTone;
    private static volatile int appliedSat;
    /** Whether the last mode switch landed in master (professional). */
    private static boolean inMasterMode;

    private MasterPalette() {}

    public static void installCamera(ClassLoader classLoader, Symbols symbols) {
        Log.guard(TAG, "master palette", () -> install(classLoader, symbols));
    }

    private static void install(ClassLoader classLoader, Symbols symbols) {
        if ("0".equals(readProp())) {
            Log.i(TAG, "off (" + PROP + "=0)");
            return;
        }
        loader = classLoader;
        XposedBridge.hookAllConstructors(XposedHelpers.findClass(PRESENTER, classLoader),
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam x) {
                        synchronized (PRESENTERS) {
                            PRESENTERS.add(new WeakReference<>(x.thisObject));
                            while (PRESENTERS.size() > 8) PRESENTERS.remove(0);
                        }
                    }
                });
        XposedBridge.hookAllMethods(Activity.class, "onResume", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam x) {
                Object target = x.thisObject;
                if (!(target instanceof Activity)) return;
                Activity activity = (Activity) target;
                if (!ACTIVITY.equals(activity.getClass().getName())) return;
                attach(activity);
            }
        });
        XposedBridge.hookAllMethods(Activity.class, "onPause", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam x) {
                Object target = x.thisObject;
                if (!(target instanceof Activity)) return;
                Session session = SESSIONS.remove((Activity) target);
                if (session != null) session.close();
            }
        });
        bindToFilterMenu(symbols);
        bindPalettePath();
        bindModeSwitch(symbols);
        LutProbe.install(classLoader);
        MasterStill.install(classLoader);
        Log.i(TAG, "installed (palette path " + palettePath() + ")");
    }

        private static void attach(Activity activity) {
            if (SESSIONS.containsKey(activity)) return;
            try {
                Session session = new Session(activity);
                SESSIONS.put(activity, session);
                session.start();
                Log.i(TAG, "session attached (" + activity.getClass().getName() + ")");
            } catch (Throwable error) {
                Log.e(TAG, "attach failed", error);
            }
        }

    /**
     * Photo mode shows the palette together with the filter panel -- one tap on the filter entry and
     * both come up. Master mode's filter panel goes through the same {@code FilterMenu.show}
     * ({@code FilterPresenter.showMenu} is its only caller) and leaves through
     * {@code hideAnimated}, so those two are the places to follow instead of asking for a second tap.
     */
    private static void bindToFilterMenu(Symbols symbols) {
        try {
            XposedBridge.hookMethod(symbols.method("FilterMenu.show"), new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam x) {
                    lastMenu = new WeakReference<>(x.thisObject);
                    for (Session session : sessions()) session.openWithFilter();
                    Log.i(TAG, "filter panel shown");
                }
            });
            XposedBridge.hookMethod(symbols.method("FilterMenu.hideAnimated"), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam x) {
                    for (Session session : sessions()) session.closeWithFilter();
                    Log.i(TAG, "filter panel hidden");
                }
            });
            Log.i(TAG, "bound to the filter panel (FilterMenu.show / FilterMenu.hideAnimated)");
        } catch (Throwable error) {
            Log.e(TAG, "filter panel binding failed", error);
        }
    }

    private static Session[] sessions() {
        return SESSIONS.values().toArray(new Session[0]);
    }

    /** Closes the app's filter panel with the palette, the way the two leave photo mode together. */
    private static void hideFilterMenu() {
        Object menu = lastMenu.get();
        if (menu == null) return;
        try {
            // The signature differs between builds (352 takes none, an int or a boolean), so the
            // method is resolved by name here instead of by argument type.
            for (Method method : menu.getClass().getMethods()) {
                if (!"hideAnimated".equals(method.getName())) continue;
                method.setAccessible(true);
                Class<?>[] types = method.getParameterTypes();
                if (types.length == 0) {
                    method.invoke(menu);
                } else if (types.length == 1 && (types[0] == boolean.class || types[0] == Boolean.class)) {
                    method.invoke(menu, Boolean.FALSE);
                } else if (types.length == 1 && types[0] == int.class) {
                    method.invoke(menu, 0);
                } else {
                    continue;
                }
                return;
            }
        } catch (Throwable error) {
            Log.e(TAG, "closing the filter panel failed", error);
        }
    }

    // --- the dial ------------------------------------------------------------------------------

    private static final class Session {
        final Activity activity;
        final FrameLayout decor;
        final ImageView button;
        final Runnable tick;
        final Map<View, Integer> hidden = new HashMap<>();
        View overlay;
        View scrimView;
        View controlBar;
        FrameLayout holderView;
        TextView resetView;
        /** How far the shutter row has already been lifted out of the dial's way (portrait: up). */
        int lifted;
        /** Landscape: how far the shutter row was pushed right (landscape); see {@code liftRowX}. */
        int liftedX;
        /** Whether that push went through translationY (the rotated subtree swaps the axes). */
        boolean liftedXSwapped;
        /** True once the entry wears the camera's own circle background instead of the fallback. */
        boolean borrowedBackground;
        /** Frames the master page has been up in a row; the entry shows on the second. */
        int masterFrames;
        /** Frames another page has been up in a row; the entry leaves on the second. */
        int awayFrames;
        /** True while the entry is on screen, so the hide path is not re-run every frame. */
        boolean entryShown;
        /** True while the mode strip is down because the filter panel is up. */
        boolean modeStripHidden;
        /** Last decision the strip sync took, so the log only speaks when it changes. */
        boolean stripWant;
        /** Last master verdict logged, so the page-probe diagnostic speaks once per flip. */
        Boolean lastMasterLog;
        /** Heartbeat counters: pre-draws since the last heartbeat, and ticks so far. */
        int preDrawCount;
        int ticks;
        /** Pair-presence hysteresis: the answer must hold this many frames before a re-dock. */
        int pairFrames;
        /** The last pair-presence verdict, so a flip starts a fresh stability count. */
        boolean pairPresent;
        /** Last settled dial top, so the tick only re-lays out (and logs) when it actually moved. */
        int dialTop = -1;
        View previewMask;
        View readoutPill;
        /** Orientation the scrim and readout were built for; a flip while the dial is open rebuilds both. */
        Boolean dialLand;
        TextView toneValue;
        TextView saturationValue;
        TextView fallbackReadout;
        boolean stopped;
        /** The ↑ exit chip, hidden whenever the camera's own back arrow is on screen. */
        View arrowView;
        /** True while the camera's filter panel is up; the palette must not outlive it. */
        boolean panelOpen;
        /** Whether the filter panel was opened from 大师模式, taken at show time. */
        boolean panelMaster;
        /** The 滤镜 entry is pushed down by this much while the entry sits between the two. */
        int filterNudge;
        /** Landscape: how far 滤镜 was pushed left for the entry; see {@code restoreFilterNudgeX}. */
        int filterNudgeX;
        /** Which instance wore the push -- the camera keeps several views under the one id. */
        View nudgedFilterX;
        /** The signed translation the push applied, and whether it went through translationY. */
        float nudgedFilterXAmount;
        boolean nudgedFilterXAxisY;
        /** The push the previous frame applied (screen-left pixels); undoes itself in the reading. */
        int lastNudgeX;
        /** The matching push on 灵感构图 (screen-right pixels), kept so it can be undone. */
        View nudgedCompose;
        float nudgedComposeAmount;
        boolean nudgedComposeAxisY;
        int lastPushComposeX;
        /** True when the filter panel opened this dial, false when the entry button did. */
        boolean openedWithFilter;
        long openedAt;
        final Runnable pin = this::pinRow;
        int shownTone;
        int shownSaturation;
        /** One rebuild per this many ms while the dial is being dragged; see {@link #apply}. */
        long lastStep;
        long lastKeepAlive;
        int pendingTone;
        int pendingSaturation;
        boolean pending;
        final Runnable flush = this::flushPending;

        Session(Activity activity) {
            this.activity = activity;
            this.decor = (FrameLayout) activity.getWindow().getDecorView();
            this.button = new ImageView(activity);
            this.tick = this::refresh;
        }

        void start() {
            Resources res = activity.getResources();
            int icon = res.getIdentifier("filter_palette", "drawable", activity.getPackageName());
            if (icon != 0) button.setImageResource(icon);
            else button.setImageResource(android.R.drawable.ic_menu_edit);
            button.setContentDescription("大师调色盘");
            button.setScaleType(ImageView.ScaleType.FIT_CENTER);
            button.setPadding(dp(7), dp(7), dp(7), dp(7));
            // Same round entry the camera draws for 滤镜 / 灵感构图, not a square chip.
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            // Same scrim weight the camera's own round entries use (measured off 灵感构图/滤镜 on
            // this build: about 15% black), so the three read as one column.
            bg.setColor(0x33000000);
            button.setBackground(bg);
            button.setVisibility(View.GONE);
            button.setOnClickListener(v -> {
                openedWithFilter = false;
                open();
            });
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(32), dp(32));
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.rightMargin = dp(16);
            lp.topMargin = dp(700);
            decor.addView(button, lp);
            // The row it belongs to is laid out after onResume; until then this only parks it.
            decor.post(this::bindColumn);
            decor.post(tick);
        }

        /** Hooks the pre-draw pass of the window once the view tree exists. */
        private void bindColumn() {
            if (stopped) return;
            ViewTreeObserver observer = decor.getViewTreeObserver();
            if (!observer.isAlive()) {
                decor.post(this::bindColumn);
                return;
            }
            observer.addOnPreDrawListener(preDraw);
        }

        void close() {
            stopped = true;
            decor.removeCallbacks(tick);
            try {
                ViewTreeObserver observer = decor.getViewTreeObserver();
                if (observer.isAlive()) observer.removeOnPreDrawListener(preDraw);
            } catch (Throwable ignored) {
                // window already gone
            }
            dismissOverlay();
            restoreFilterNudge();
            if (modeStripHidden) restoreModeStrip();
            if (paletteArmed) disarmPalette();
            // The docked landscape entry may live in the camera's row container, not on the
            // decor -- take it off whichever parent holds it right now.
            detachEntry();
        }

        /** Keeps the entry visible only on the master page; the camera reuses one window for all of them. */
        private void refresh() {
            if (stopped) return;
            findGen++;
            try {
                // The window's observer is recreated when the camera re configures (rotation,
                // mode swaps) and a listener attached once dies with it -- the entry then froze
                // at whatever position it had when the loss happened. Re-seat it every tick;
                // remove+add keeps the list free of duplicates.
                ViewTreeObserver observer = decor.getViewTreeObserver();
                if (observer.isAlive()) {
                    observer.removeOnPreDrawListener(preDraw);
                    observer.addOnPreDrawListener(preDraw);
                }
                if (overlay != null) keepDialLayout();
                keepAlive();
                syncReadoutChrome();
                // Heartbeat: every ~6 s say whether this loop is alive, whether the pre-draw
                // listener is firing, and what the window looks like. A silent stretch with a
                // frozen page is what the entry-missing bug looks like from the outside.
                if (++ticks % 50 == 0) {
                    // Stable builds keep the heartbeat lean: the full geometry probes and the
                    // mask dump speak only when persist.omnicam.paldebug=1 asks for them.
                    boolean debug = "1".equals(prop("persist.omnicam.paldebug", "0"));
                    View current = activity.getWindow().getDecorView();
                    View f = debug ? findOnScreen("camera_menu_right_enter_button") : null;
                    View c = debug ? findOnScreen("ai_composition_switch_button") : null;
                    String geom = "";
                    if (debug && f != null && c != null) {
                        ViewParent fp = f.getParent();
                        ViewParent cp = c.getParent();
                    View s = findShutter();
                    String sInfo = s == null ? " shutter=null"
                            : " shutter=" + probe(s) + " sTrue=" + truePos(s)[0] + "," + truePos(s)[1]
                                    + chain(s, "s");
                    geom = " GEOM f rot=" + f.getRotation() + " tx=" + f.getTranslationX()
                            + " ty=" + f.getTranslationY() + " @" + screenPos(f)[0] + "," + screenPos(f)[1]
                            + " pRot=" + (fp instanceof View ? ((View) fp).getRotation() : -1f)
                            + " c rot=" + c.getRotation() + " tx=" + c.getTranslationX()
                            + " ty=" + c.getTranslationY() + " @" + screenPos(c)[0] + "," + screenPos(c)[1]
                            + " pcRot=" + (cp instanceof View ? ((View) cp).getRotation() : -1f)
                            + " trueF=" + truePos(f)[0] + "," + truePos(f)[1]
                            + " trueC=" + truePos(c)[0] + "," + truePos(c)[1]
                            + sInfo
                            + chain(f, "f") + chain(c, "c");
                    }
                    Log.i(TAG, "tick #" + ticks + " land=" + landscape()
                            + " masterFrames=" + masterFrames + " entryShown=" + entryShown
                            + " preDraw=" + preDrawCount + " stopped=" + stopped
                            + " decor=" + decor.getWidth() + "x" + decor.getHeight()
                            + (current == decor ? "" : " DECOR-REPLACED " + current.getWidth() + "x" + current.getHeight())
                            + " filter=" + probe(f) + " compose=" + probe(c)
                            + " btn=" + (button.getVisibility() == View.VISIBLE ? "vis" : "hidden")
                            + "@" + button.getLeft() + "," + button.getTop()
                            + " " + button.getWidth() + "x" + button.getHeight()
                            + " a=" + button.getAlpha()
                            + (button.getParent() == decor ? "" : " PARENT-CHANGED")
                            + geom);
                    if (debug && overlay != null) {
                        // Corner-seam diagnosis: the filter panel grows the preview card, and
                        // whatever junction the two frames leave shows as a sliver of raw
                        // preview below the mask's rounded corner.
                        View frame = find("frame_layout");
                        Log.i(TAG, "tick #" + ticks + " MASK frame=" + probe(frame)
                                + (frame == null ? "" : " fTrue=" + truePos(frame)[0] + "," + truePos(frame)[1]
                                + " parent=" + frame.getParent().getClass().getSimpleName())
                                + " mask=" + (previewMask == null ? "null" : probe(previewMask)
                                + " mParent=" + (previewMask.getParent() == null ? "null"
                                : previewMask.getParent().getClass().getSimpleName()))
                                + " panel=" + filterPanelUp());
                    }
                    preDrawCount = 0;
                }
            } catch (Throwable error) {
                // A tick that throws must not end the chain: the page would keep its rows.
                Log.e(TAG, "tick failed", error);
            }
            decor.postDelayed(tick, 120);
        }

        /**
         * Re-asserts the dial's pair every so often while it is non-zero.
         *
         * <p>Measured on this device: a shot taken right after the dial moved shows the palette on
         * the thumbnail the camera puts up, and the file that lands in the album has none of it.
         * The camera rebuilds its tone tables somewhere between the two -- the preview follows the
         * rebuild, the still has already been cut from the old one -- so the value is put back
         * before the next save can read it.
         */
        private void keepAlive() {
            // The mode exit clears the dial; re-asserting it here would tint whatever mode the
            // user went to (POP films read the same Lut3d state), so master only.
            if (!inMasterMode) return;
            long now = SystemClock.uptimeMillis();
            if (now - lastKeepAlive < KEEP_ALIVE_MS) return;
            lastKeepAlive = now;
            // The manager is the source of truth now that writes go through the stock apply: the
            // camera keeps the dial per filter (photo mode's own palette behaves the same) and
            // restores the new filter's pair on a switch. Re-asserting the panel's last shown
            // pair here used to overwrite that restore -- the value carried across filters and
            // outlived the mode. Follow the manager; only re-assert what it already holds.
            int tone = lutValue("tone");
            int saturation = lutValue("saturation");
            if (tone != shownTone || saturation != shownSaturation) {
                shownTone = tone;
                shownSaturation = saturation;
                updateReadout();
                return;
            }
            if (tone == 0 && saturation == 0) return;
            write(tone, saturation);
        }

        /**
         * Re-applies everything the open arranged. The page re-shows its mode strip and its
         * parameter chips on every layout pass, and moves the shutter row under the filter panel,
         * so this is not a one-shot.
         */
        private void keepDialLayout() {
            for (String id : HIDE_IDS) hideView(findCached(id));
            hideView(findParamRow());
            // Rotation while the dial is open: the wheel re-places itself in placeDial and the
            // mask tracks the frame below, but the scrim and the readout were built for the
            // other orientation's geometry -- rebuild them on the flip. The wheel's first
            // landscape frame still shows the old portrait margins (top=1311 in a 1080-tall
            // decor reads as parked at the bottom centre), so this runs as early as possible.
            boolean landNow = landscape();
            if (dialLand == null) {
                dialLand = landNow;
            } else if (dialLand != landNow) {
                dialLand = landNow;
                relayoutScrimAndReadout();
                View[] landHide = {find("camera_menu_right_enter_button"),
                        find("ai_composition_switch_button"), find("exposure_seekbar_container")};
                if (landNow) {
                    for (View v : landHide) hideView(v);
                } else {
                    for (View v : landHide) {
                        Integer previous = v == null ? null : hidden.remove(v);
                        if (previous != null) v.setVisibility(previous);
                    }
                }
            }
            placeDial();
            // The filter panel grows the preview card in place; the mask was cut to the
            // old size and the strip of card it no longer covers shows as a raw corner.
            if (previewMask != null && previewMask.getParent() instanceof ViewGroup) {
                View frame = findCached("frame_layout");
                ViewGroup mp = (ViewGroup) previewMask.getParent();
                ViewGroup.LayoutParams mlp = previewMask.getLayoutParams();
                if (frame != null && (previewMask.getWidth() != frame.getWidth()
                        || previewMask.getHeight() != frame.getHeight())) {
                    mlp.width = frame.getWidth();
                    mlp.height = frame.getHeight();
                    previewMask.setLayoutParams(mlp);
                    Log.i(TAG, "mask re-cut to " + frame.getWidth() + "x" + frame.getHeight()
                            + " frame@" + frame.getLeft() + "," + frame.getTop());
                }
                if (frame != null && mlp instanceof ViewGroup.MarginLayoutParams) {
                    int wantLeft = frame.getLeft() - mp.getPaddingLeft();
                    int wantTop = frame.getTop() - mp.getPaddingTop();
                    ViewGroup.MarginLayoutParams mmlp = (ViewGroup.MarginLayoutParams) mlp;
                    if (mmlp.leftMargin != wantLeft || mmlp.topMargin != wantTop) {
                        mmlp.leftMargin = wantLeft;
                        mmlp.topMargin = wantTop;
                        previewMask.setLayoutParams(mmlp);
                        Log.i(TAG, "mask re-placed to margins " + wantLeft + "," + wantTop);
                    }
                }
            }
            // Opened by the filter panel: once that panel is gone the dial has no business staying.
            if (openedWithFilter && SystemClock.uptimeMillis() - openedAt > 1200 && !filterPanelUp()) {
                Log.i(TAG, "filter panel gone, closing the dial");
                dismissOverlay();
            }
        }

        /** The filter panel's own name bubble, the one thing it leaves on the page while it is up. */
        private boolean filterPanelUp() {
            View bubble = findCached("effect_style_bottom_control_view");
            return bubble != null && bubble.isShown();
        }

        /**
         * Rebuilds the two overlay pieces that {@link #open} builds once and {@code placeDial}
         * never touches: the tap-catcher scrim and the readout. The scrim's landscape form lives
         * inside the frame's parent at the frame's bounds, its portrait form in the overlay layer
         * with margins derived from the preview and shutter; the portrait readout pill and the
         * landscape wrapper (arrow chip + vertical column) are different view trees, so the old
         * one is detached and {@link #buildReadout} builds whichever the new orientation wants.
         */
        private void relayoutScrimAndReadout() {
            if (scrimView != null) {
                ViewGroup parent = (ViewGroup) scrimView.getParent();
                if (parent != null) parent.removeView(scrimView);
                scrimView = null;
            }
            View scrim = new View(activity);
            View frame = findCached("frame_layout");
            if (landscape() && frame != null && frame.getParent() instanceof ViewGroup) {
                ViewGroup fp = (ViewGroup) frame.getParent();
                ViewGroup.LayoutParams flp;
                if (fp instanceof RelativeLayout) {
                    flp = new RelativeLayout.LayoutParams(frame.getWidth(), frame.getHeight());
                } else if (fp instanceof FrameLayout) {
                    flp = new FrameLayout.LayoutParams(frame.getWidth(), frame.getHeight());
                } else {
                    flp = new ViewGroup.MarginLayoutParams(frame.getWidth(), frame.getHeight());
                }
                if (flp instanceof ViewGroup.MarginLayoutParams) {
                    ((ViewGroup.MarginLayoutParams) flp).leftMargin =
                            frame.getLeft() - fp.getPaddingLeft();
                    ((ViewGroup.MarginLayoutParams) flp).topMargin =
                            frame.getTop() - fp.getPaddingTop();
                }
                fp.addView(scrim, Math.min(fp.indexOfChild(frame) + 1, fp.getChildCount()), flp);
                scrimView = scrim;
            }
            if (scrimView == null) {
                View preview = findCached("preview_talkback");
                int scrimTop = preview == null ? dp(96) : screenTop(preview);
                int scrimHeight = preview == null
                        ? decor.getHeight() - dp(96) : preview.getHeight();
                View shutterNow = findShutter();
                if (shutterNow != null) {
                    int shutterTop = screenTop(shutterNow) - dp(8);
                    if (shutterTop > scrimTop) {
                        scrimHeight = Math.min(scrimHeight, shutterTop - scrimTop);
                    }
                }
                FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(scrimHeight, 0));
                sp.topMargin = Math.max(scrimTop, 0);
                ((ViewGroup) overlay).addView(scrim, sp);
                scrimView = scrim;
            }
            scrim.setOnClickListener(v -> {
                dismissOverlay();
                if (openedWithFilter) hideFilterMenu();
            });
            if (readoutPill != null) {
                ViewGroup parent = (ViewGroup) readoutPill.getParent();
                if (parent != null) parent.removeView(readoutPill);
            }
            readoutPill = null;
            arrowView = null;
            toneValue = null;
            saturationValue = null;
            fallbackReadout = null;
            buildReadout();
            Log.i(TAG, "dial relaid out for " + (landscape() ? "landscape" : "portrait"));
        }

        /**
         * Keeps the exit chip and the readout column in step with the camera.
         *
         * <p>The camera draws its own back arrow while the filter panel is up; ours next to it
         * reads as two ways out of one page, so ours only shows on the entry-button path. The
         * readout centers on the column the camera's arrow lives in -- the same one as the flash
         * and menu icons -- because the wrapper's width changes with the chip's visibility and a
         * fixed margin would drift off that column in one of the two states.
         */
        private void syncReadoutChrome() {
            if (overlay == null) return;
            boolean panel = filterPanelUp();
            if (arrowView != null) {
                int wantVis = panel ? View.GONE : View.VISIBLE;
                if (arrowView.getVisibility() != wantVis) arrowView.setVisibility(wantVis);
            }
            if (!(readoutPill instanceof LinearLayout)) return; // landscape wrapper only
            ViewGroup.LayoutParams lp = readoutPill.getLayoutParams();
            if (!(lp instanceof FrameLayout.LayoutParams)) return;
            FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) lp;
            int width = readoutPill.getWidth();
            if (width <= 0) return;
            int wantMargin;
            View flash = findCached("flash_mode");
            if (flash != null && flash.getWidth() > 0) {
                // In the rotated subtree the on-screen reading is the pre-rotation top-left
                // (true left + width), so the column center sits half a width back from it.
                int center = screenPos(flash)[0] - flash.getWidth() / 2;
                wantMargin = decor.getWidth() - center - width / 2;
            } else {
                wantMargin = dp(50);
            }
            if (flp.rightMargin != wantMargin && Math.abs(flp.rightMargin - wantMargin) > 4) {
                // Dead-band: during page transitions the flash column wobbles a few px, and
                // re-laying the decor child for each px of that reads as churn.
                flp.rightMargin = wantMargin;
                readoutPill.setLayoutParams(lp);
                Log.i(TAG, "readout column -> margin " + wantMargin
                        + " flashCenter=" + (flash == null ? -1 : screenPos(flash)[0] - flash.getWidth() / 2));
            }
        }

        /** Keeps the lift applied every frame: the page resets the row whenever it re-lays out. */
        private void pinRow() {
            if (stopped || overlay == null) return;
            if (controlBar != null) {
                if (lifted != 0 && controlBar.getTranslationY() != -lifted) {
                    controlBar.setTranslationY(-lifted);
                }
                if (liftedX != 0) {
                    // The landscape push went through the axis the row's rotation demands --
                    // hold that same axis, or the portrait hold would undo it every frame.
                    if (liftedXSwapped) {
                        if (Math.round(controlBar.getTranslationY()) != -liftedX) {
                            controlBar.setTranslationY(-liftedX);
                        }
                    } else if (Math.round(controlBar.getTranslationX()) != liftedX) {
                        controlBar.setTranslationX(liftedX);
                    }
                }
            }
            decor.postOnAnimation(pin);
        }

        /**
         * Keeps the palette entry in the camera's own right-hand column, between 滤镜 and 灵感构图.
         *
         * <p>This runs from a pre-draw pass, not a timer: the positions are read from the camera's
         * layout and written back before the frame is drawn, so the entry is in place on the same
         * frame the camera puts its own entries up. A timer left it a frame or two behind, which is
         * what made the three look crowded and then spread out.
         *
         * <p>Nothing on the camera's side is written -- no translation, no layout params, no
         * visibility. Measured on this build, 灵感构图 ends at y=1572 and 滤镜 starts at y=1686:
         * the camera already leaves 114px between its two entries, which holds the 96px circle with
         * 9px of air either side. Everything the earlier versions did instead (pulling 灵感构图 up,
         * pushing 滤镜 down) collided with the camera's own page transitions and read as the
         * column twitching for a few frames -- and {@code up} was always 10px anyway, because
         * 滤镜 already ends 15px below the preview frame, so the clamp was saturated from the
         * start and bought nothing.
         */
        private void updateColumn() {
            if (stopped) return;
            boolean master = isMasterPage();
            // Diagnostics: the entry's absence has to be explained by the page probe or by the
            // hook never firing -- this speaks once per flip so the log stays readable.
            if (lastMasterLog == null || lastMasterLog != master) {
                lastMasterLog = master;
                View left = findCached("camera_menu_left_switch_button");
                View strip = findCached("master_effect_menu_layout");
                View preview = findCached("preview_talkback");
                Log.i(TAG, "page master=" + master
                        + " left=" + (left != null && left.isShown())
                        + " strip=" + (strip != null && strip.isShown())
                        + " desc=" + (preview == null ? "null" : preview.getContentDescription())
                        + " land=" + landscape());
            }
            syncModeStrip(master);
            if (!master) {
                masterFrames = 0;
                // Two stable frames: the preview keeps the old label for a frame while the page
                // swaps over, and the entry would blink on that frame.
                if (++awayFrames < 2) return;
                // The palette flag is only ours while the master page is: leaving it has to hand
                // the tone environment back, or the {@code m[5]} entry the dial writes would
                // follow it into photo mode.
                if (paletteArmed) disarmPalette();
                hideEntry();
                restoreFilterNudge();
                return;
            }
            awayFrames = 0;
            // Two passes, for the same reason: act once the page has really settled.
            if (++masterFrames < 2) return;
            if (landscape()) {
                // The landscape layout lays 滤镜 and 灵感构图 out as a horizontal row on the
                // preview's bottom-left corner. The entry docks between them, and 滤镜 is
                // pushed left as far as the icon needs -- the same move portrait makes, rotated.
                // On the Pro page (parameter column up) the pair does not exist; there the entry
                // hides, portrait-style, and the palette is reached through the filter panel.
                if (overlay != null) {
                    hideEntry();
                    return;
                }
                View[] pair = reuseLandscapePair();
                boolean present = pair != null;
                if (present != pairPresent) {
                    // The row's presence flickers between frames while the camera settles it
                    // (its own visibility/position toggles); re-deciding every frame is what
                    // made the entry flash between the dock and the park. A new verdict only
                    // counts once it has held steady for a stretch of frames.
                    pairPresent = present;
                    pairFrames = 0;
                    return;
                }
                if (pairFrames < 8) {
                    pairFrames++;
                    return;
                }
                if (!present) {
                    // 灵感构图 off (or the camera parked the pair off-screen): when 滤镜 itself
                    // is still on screen the entry docks just right of it -- the fixed park
                    // slot below was measured for the row-less page and lands the button on
                    // top of 滤镜 here. With no row at all (Pro page) the park applies.
                    View solo = findCached("camera_menu_right_enter_button");
                    if (solo != null && solo.isShown() && solo.getWidth() > 0 && nearScreen(solo)) {
                        dockEntryRightOf(solo);
                    } else {
                        parkEntryLandscape();
                    }
                    return;
                }
                View filter = pair[0];
                View compose = pair[1];
                int iconSize = filter.getWidth() > 0 ? filter.getWidth() : dp(32);
                if (!borrowedBackground) {
                    Drawable theirs = filter.getBackground();
                    if (theirs != null && theirs.getConstantState() != null) {
                        button.setBackground(theirs.getConstantState().newDrawable(activity.getResources()).mutate());
                        borrowedBackground = true;
                    }
                }
                int gap = dp(4);
                // The row lives in a 90°-rotated subtree, where getLocationOnScreen reads x a
                // constant 96px off (see truePos) -- so the geometry comes from truePos, with the
                // pushes this module applied last frame undone: the reading then holds still
                // instead of chasing itself.
                int[] fp = truePos(filter);
                int[] cp = truePos(compose);
                int filterRestRight = fp[0] + filter.getWidth() + lastNudgeX;
                int composeRestLeft = cp[0] - lastPushComposeX;
                // Split the opening between the two icons: pushing only 滤镜 left carried it
                // past the preview's edge, which the user called out.
                int total = (iconSize + gap * 2) - (composeRestLeft - filterRestRight);
                if (total < 0) total = 0;
                if (total > iconSize * 2) {
                    // The real spacing this page leaves between the icons is under one icon
                    // wide. A push this large is a bogus reading (mid-slide, half-docked) --
                    // chasing it is what flew the whole row 83k px off screen. Undo whatever
                    // the last frame pushed and park the entry in the pair's usual slot.
                    Log.i(TAG, "entry push looked bogus (" + total + "px), parking instead");
                    restoreFilterNudgeX();
                    parkEntryLandscape();
                    return;
                }
                int pushF = total / 2;
                int pushC = total - pushF;
                // Which local axis moves a view LEFT on screen? Measured on this page: the row
                // is the portrait column reused under a 90°-rotated ancestor -- writing
                // translationX there moved the icon 54px UP the screen instead. Sum the
                // ancestors' rotations: an odd multiple of 90° swaps the axes.
                float rotation = 0f;
                for (ViewParent p = filter.getParent(); p instanceof View && p != decor; p = ((View) p).getParent()) {
                    rotation += ((View) p).getRotation();
                }
                boolean axisSwapped = ((Math.round(rotation) / 90) % 2) != 0;
                if (axisSwapped) {
                    // Local +Y maps to screen -X: +pushF moves 滤镜 left, -pushC moves
                    // 灵感构图 right.
                    if (Math.round(filter.getTranslationY()) != pushF) filter.setTranslationY(pushF);
                    if (Math.round(compose.getTranslationY()) != -pushC) compose.setTranslationY(-pushC);
                } else {
                    if (Math.round(filter.getTranslationX()) != -pushF) filter.setTranslationX(-pushF);
                    if (Math.round(compose.getTranslationX()) != pushC) compose.setTranslationX(pushC);
                }
                nudgedFilterX = filter;
                nudgedFilterXAmount = axisSwapped ? pushF : -pushF;
                nudgedFilterXAxisY = axisSwapped;
                nudgedCompose = compose;
                nudgedComposeAmount = axisSwapped ? -pushC : pushC;
                nudgedComposeAxisY = axisSwapped;
                filterNudgeX = -pushF;
                lastNudgeX = pushF;
                lastPushComposeX = pushC;
                // Dock the entry INSIDE the row's own container, as a sibling of the two icons.
                // The subtree is rotated, and every screen-coordinate reading of it (both
                // getLocationOnScreen and a full transform walk) comes out 96px right of what
                // actually renders -- decor margins can never hit the gap. As a sibling the
                // entry inherits the row's exact transform, so local layout coordinates land it
                // precisely between the two icons no matter what that transform is.
                ViewGroup row = (ViewGroup) filter.getParent();
                if (row != null && button.getParent() != row) {
                    detachEntry();
                    // The row is drawn rotated; counter-rotate the glyph so it reads upright.
                    button.setRotation(axisSwapped ? -rotation : 0f);
                    row.addView(button, rowParamsFor(row, filter, iconSize));
                    Log.i(TAG, "entry moved into the row container (" + axisSwapped + ")");
                }
                ViewGroup.MarginLayoutParams mlp =
                        (ViewGroup.MarginLayoutParams) button.getLayoutParams();
                int wantLeft = filter.getLeft() - row.getPaddingLeft();
                int wantTop = compose.getBottom() + Math.round(compose.getTranslationY())
                        + gap - row.getPaddingTop();
                if (mlp.width != iconSize || mlp.height != iconSize
                        || mlp.leftMargin != wantLeft || mlp.topMargin != wantTop) {
                    mlp.width = iconSize;
                    mlp.height = iconSize;
                    mlp.leftMargin = wantLeft;
                    mlp.topMargin = wantTop;
                    button.setLayoutParams(mlp);
                    Log.i(TAG, "entry docked (landscape pair) local=" + wantLeft + "," + wantTop
                            + " push=" + pushF + "/" + pushC);
                }
                entryShown = true;
                if (button.getVisibility() != View.VISIBLE) button.setVisibility(View.VISIBLE);
                if (button.getAlpha() != 1f) button.setAlpha(1f);
                return;
            }
            View filter = find("camera_menu_right_enter_button");
            View compose = find("ai_composition_switch_button");
            // The docked landscape entry lives in the row's own container, and the parked one
            // carries landscape margins and a START gravity; the portrait values below are
            // decor-relative, so the entry comes home before any anchor check. Anchoring first
            // is what stranded it with stale margins whenever 灵感构图 was off -- the entry
            // then floated mid-preview after an orientation flip.
            attachEntryToDecor();
            int size = filter != null ? filter.getWidth() : 0;
            if (filter == null || size == 0 || filter.getHeight() == 0 || !filter.isShown()) {
                // No column anchor on screen (the filter panel is up, or the column is gone):
                // take the entry off instead of leaving it wherever the last orientation left it.
                hideEntry();
                restoreFilterNudge();
                return;
            }
            if (compose == null || compose.getHeight() == 0) {
                // AI灵感构图 is off in settings: the column keeps 滤镜 but the dock loses its
                // upper anchor. Park the entry in the slot 灵感构图 would occupy -- directly
                // above 滤镜 -- so it still has a fixed home; an early return here is what
                // left it floating mid-preview after an orientation flip.
                restoreFilterNudge();
                if (!borrowedBackground) {
                    Drawable theirs = filter.getBackground();
                    if (theirs != null && theirs.getConstantState() != null) {
                        button.setBackground(theirs.getConstantState().newDrawable(activity.getResources()).mutate());
                        borrowedBackground = true;
                    }
                }
                int gap = dp(6);
                // Below 滤镜, not above: above it sits the EV block's label, and this page
                // leaves less than one icon of room there -- docking up is what pressed the
                // entry against the EV label.
                int top = filter.getBottom() + gap;
                int right = decor.getWidth() - (filter.getLeft() + filter.getWidth());
                FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) button.getLayoutParams();
                params.gravity = Gravity.TOP | Gravity.END;
                if (params.gravity != (Gravity.TOP | Gravity.END) || params.width != size
                        || params.height != size || params.topMargin != top
                        || params.rightMargin != right) {
                    params.width = size;
                    params.height = size;
                    params.rightMargin = Math.max(right, 0);
                    params.topMargin = top;
                    button.setLayoutParams(params);
                }
                entryShown = true;
                if (button.getVisibility() != View.VISIBLE) button.setVisibility(View.VISIBLE);
                if (button.getAlpha() != 1f) button.setAlpha(1f);
                return;
            }
            if (!compose.isShown()) {
                // The filter panel takes this column away and parks its own hint icon in the same
                // spot; an entry left on the old one would sit right on top of it.
                hideEntry();
                return;
            }

            if (!borrowedBackground) {
                // Wear the camera's own circle rather than guessing at its scrim.
                Drawable theirs = filter.getBackground();
                if (theirs != null && theirs.getConstantState() != null) {
                    button.setBackground(theirs.getConstantState().newDrawable(activity.getResources()).mutate());
                    borrowedBackground = true;
                }
            }

            // 灵感构图 is never touched: writing its translation was what made it twitch on POP.
            // 滤镜 is only pushed down, and only by as much as the entry needs -- measured on this
            // page the camera leaves 66px between the two entries, so a 96px circle has to borrow
            // the difference from below. Layout coordinates, so the two are read where they rest
            // rather than wherever a transition has them this frame.
            int gap = dp(6);
            int top = compose.getTop() + compose.getHeight() + gap;
            int nudge = top + size + gap - filter.getTop();
            if (Math.round(filter.getTranslationY()) != nudge) filter.setTranslationY(nudge);
            filterNudge = nudge;

            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) button.getLayoutParams();
            int right = decor.getWidth() - (filter.getLeft() + filter.getWidth());
            // The landscape park writes START gravity + leftMargin; this path positions by
            // END + rightMargin, so the gravity has to come back with the margins or a
            // rotation from the parked state keeps the stale leftMargin.
            if (params.gravity != (Gravity.TOP | Gravity.END) || params.width != size
                    || params.height != size || params.topMargin != top
                    || params.rightMargin != right) {
                params.gravity = Gravity.TOP | Gravity.END;
                params.width = size;
                params.height = size;
                params.rightMargin = Math.max(right, 0);
                params.topMargin = top;
                button.setLayoutParams(params);
            }
            entryShown = true;
            if (button.getVisibility() != View.VISIBLE) button.setVisibility(View.VISIBLE);
            if (button.getAlpha() != 1f) button.setAlpha(1f);
        }

        /** Takes the entry off whichever container currently holds it. */
        private void detachEntry() {
            ViewParent parent = button.getParent();
            if (parent instanceof ViewGroup) {
                try {
                    ((ViewGroup) parent).removeView(button);
                } catch (Throwable ignored) {
                    // container already tearing down
                }
            }
        }

        /** Puts the entry back on the decor with its starting FrameLayout parameters. */
        private void attachEntryToDecor() {
            if (button.getParent() == decor) return;
            detachEntry();
            button.setRotation(0f);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(32), dp(32));
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.rightMargin = dp(16);
            lp.topMargin = dp(700);
            decor.addView(button, lp);
        }

        /**
         * Parameters placing a view where {@code like} sits in {@code row}'s coordinate space
         * (same column, same top): the icons' own container may pad its content, and the entry
         * starts without rules, so its margins are read off the sibling's laid-out position.
         */
        private ViewGroup.LayoutParams rowParamsFor(View row, View like, int size) {
            int left = like.getLeft() - ((ViewGroup) row).getPaddingLeft();
            int top = like.getTop() - ((ViewGroup) row).getPaddingTop();
            ViewGroup.LayoutParams src = like.getLayoutParams();
            if (src instanceof RelativeLayout.LayoutParams) {
                RelativeLayout.LayoutParams p = new RelativeLayout.LayoutParams(size, size);
                p.leftMargin = left;
                p.topMargin = top;
                return p;
            }
            if (src instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(size, size);
                p.leftMargin = left;
                p.topMargin = top;
                return p;
            }
            ViewGroup.MarginLayoutParams p = new ViewGroup.MarginLayoutParams(size, size);
            p.leftMargin = left;
            p.topMargin = top;
            return p;
        }

        /**
         * Docks the entry as 滤镜's right-hand sibling when 灵感构图 is off and the row keeps a
         * single icon: the park slot was measured for the row-less page and lands the button on
         * top of 滤镜 here. Decor margins from {@link #truePos} -- the row's subtree is rotated,
         * so plain screen readings are offset. Nothing is pushed: the preview's left edge has no
         * room to give, and the row's open right side already holds the entry.
         */
        private void dockEntryRightOf(View filter) {
            int iconSize = filter.getWidth();
            if (iconSize <= 0) {
                parkEntryLandscape();
                return;
            }
            if (!borrowedBackground) {
                Drawable theirs = filter.getBackground();
                if (theirs != null && theirs.getConstantState() != null) {
                    button.setBackground(theirs.getConstantState().newDrawable(activity.getResources()).mutate());
                    borrowedBackground = true;
                }
            }
            attachEntryToDecor();
            int[] fp = truePos(filter);
            int left = fp[0] + iconSize + dp(4);
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) button.getLayoutParams();
            params.gravity = Gravity.TOP | Gravity.START;
            if (params.gravity != (Gravity.TOP | Gravity.START) || params.width != iconSize
                    || params.height != iconSize || params.leftMargin != left
                    || params.topMargin != fp[1]) {
                params.width = iconSize;
                params.height = iconSize;
                params.leftMargin = left;
                params.topMargin = fp[1];
                button.setLayoutParams(params);
            }
            entryShown = true;
            if (button.getVisibility() != View.VISIBLE) button.setVisibility(View.VISIBLE);
            if (button.getAlpha() != 1f) button.setAlpha(1f);
        }

        /** True when the view rests within the decor plus the usual off-screen parking slack. */
        private boolean nearScreen(View v) {
            int slack = dp(48);
            int[] p = screenPos(v);
            return p[0] > -slack && p[0] < decor.getWidth() + slack
                    && p[1] > -slack && p[1] < decor.getHeight() + slack;
        }

        /**
         * Parks the entry where the 滤镜 / 灵感构图 pair usually sits, for every landscape
         * sub-state that takes the row away (Pro page, the camera's own off-screen parking).
         */
        private void parkEntryLandscape() {
            restoreFilterNudgeX();
            attachEntryToDecor();
            int iconSize = dp(32);
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) button.getLayoutParams();
            params.gravity = Gravity.TOP | Gravity.START;
            int left = dp(230);
            int top = decor.getHeight() - iconSize - dp(16);
            if (params.width != iconSize || params.height != iconSize
                    || params.topMargin != top || params.leftMargin != left) {
                params.width = iconSize;
                params.height = iconSize;
                params.leftMargin = left;
                params.topMargin = top;
                button.setLayoutParams(params);
                Log.i(TAG, "entry parked (landscape fallback) left=" + left + " top=" + top
                        + " decor=" + decor.getWidth() + "x" + decor.getHeight());
            }
            entryShown = true;
            if (button.getVisibility() != View.VISIBLE) button.setVisibility(View.VISIBLE);
            if (button.getAlpha() != 1f) button.setAlpha(1f);
        }

        /** Takes the entry off the page without touching anything the camera owns. */
        private void hideEntry() {
            if (!entryShown) return;
            entryShown = false;
            button.setAlpha(0f);
            button.setVisibility(View.GONE);
        }

        /** Undoes the one offset this page writes on the camera: the 滤镜 entry pushed down. */
        private void restoreFilterNudge() {
            if (filterNudge == 0) return;
            View filter = find("camera_menu_right_enter_button");
            if (filter != null && Math.round(filter.getTranslationY()) == filterNudge) {
                filter.setTranslationY(0f);
            }
            filterNudge = 0;
        }

        /** Landscape twin of {@link #restoreFilterNudge}: undoes the pushes on 滤镜/灵感构图. */
        private void restoreFilterNudgeX() {
            if (nudgedFilterX != null) {
                if (nudgedFilterXAxisY) {
                    if (Math.round(nudgedFilterX.getTranslationY()) == Math.round(nudgedFilterXAmount)) {
                        nudgedFilterX.setTranslationY(0f);
                    }
                } else if (Math.round(nudgedFilterX.getTranslationX()) == Math.round(nudgedFilterXAmount)) {
                    nudgedFilterX.setTranslationX(0f);
                }
            }
            if (nudgedCompose != null) {
                if (nudgedComposeAxisY) {
                    if (Math.round(nudgedCompose.getTranslationY()) == Math.round(nudgedComposeAmount)) {
                        nudgedCompose.setTranslationY(0f);
                    }
                } else if (Math.round(nudgedCompose.getTranslationX()) == Math.round(nudgedComposeAmount)) {
                    nudgedCompose.setTranslationX(0f);
                }
            }
            nudgedFilterX = null;
            nudgedCompose = null;
            filterNudgeX = 0;
            lastNudgeX = 0;
            lastPushComposeX = 0;
        }

        /**
         * Takes the mode strip (大师 / POP / 视频) off the page while the filter panel is up.
         *
         * <p>The filter panel lifts the control panel and the shutter comes with it, but the strip
         * stays where it was -- which puts 大师 / POP right under the shutter. Photo mode hides the
         * strip for its own panel; this page does not, so it is done here, for as long as the panel
         * is up, driven from the same pre-draw pass so it leaves before the frame that shows it.
         *
         * <p>Only the camera's own pages ask for this: 照片 / POP keep their own behaviour. The
         * palette overlay counts as "panel up" too, since it opens together with the panel and
         * outlives it when the entry button opened it alone.
         */
        private void syncModeStrip(boolean masterPage) {
            // The panel can also leave through the back arrow, which never reaches
            // {@code hideAnimated}; asking the page where the panel actually is keeps a missed
            // signal from pinning the strip down for good.
            if (overlay == null && !filterPanelUp()) panelOpen = false;
            boolean want = (panelMaster || masterPage)
                    && (panelOpen || overlay != null || filterPanelUp());
            if (want != stripWant) {
                stripWant = want;
                Log.i(TAG, "mode strip " + (want ? "down" : "up")
                        + " master=" + masterPage + " panelMaster=" + panelMaster
                        + " panelOpen=" + panelOpen + " overlay=" + (overlay != null)
                        + " panelUp=" + filterPanelUp());
            }
            if (want) {
                for (String id : MODE_STRIP_IDS) hideById(id);
                modeStripHidden = true;
                return;
            }
            if (!modeStripHidden) return;
            restoreModeStrip();
        }

        /** Puts the mode strip back. */
        private void restoreModeStrip() {
            modeStripHidden = false;
            for (String id : MODE_STRIP_IDS) {
                View view = find(id);
                if (view != null) view.setVisibility(View.VISIBLE);
            }
        }

        private void hideById(String id) {
            View view = find(id);
            if (view != null && view.getVisibility() == View.VISIBLE) view.setVisibility(View.GONE);
        }

        /** One-line probe for the heartbeat: presence, shown-ness and bounds of a camera view. */
        private String probe(View view) {
            if (view == null) return "null";
            return (view.isShown() ? "shown" : "hidden")
                    + "@" + view.getLeft() + "," + view.getTop()
                    + " " + view.getWidth() + "x" + view.getHeight();
        }

        /** The ancestor chain of a view: each level's class hint, layout, translation and rotation. */
        private String chain(View view, String tag) {
            StringBuilder builder = new StringBuilder();
            ViewParent parent = view.getParent();
            int level = 0;
            while (parent instanceof View && level < 6) {
                View node = (View) parent;
                builder.append(' ').append(tag).append(level).append('=')
                        .append(node.getClass().getSimpleName())
                        .append(" L").append(node.getLeft()).append(',').append(node.getTop())
                        .append(" T").append(Math.round(node.getTranslationX())).append(',')
                        .append(Math.round(node.getTranslationY()))
                        .append(" R").append(Math.round(node.getRotation()));
                parent = node.getParent();
                level++;
            }
            return builder.toString();
        }

        final ViewTreeObserver.OnPreDrawListener preDraw = this::onPreDraw;

        /** Pre-draw is where this belongs: it is the last point before the frame the user sees. */
        private boolean onPreDraw() {
            preDrawCount++;
            findGen++;
            try {
                updateColumn();
            } catch (Throwable error) {
                Log.e(TAG, "column layout failed", error);
            }
            return true;
        }

        /**
         * Whether this page is 大师模式.
         *
         * <p>The preview's content description is not enough on its own: with 哈苏超清 on it reads
         * "哈苏超清模式后置摄像头预览", and once the filter panel is up the page hides its own left
         * entry, so every label-based check goes blank exactly when the answer is needed most. The
         * left entry (拍摄参数 自动/Pro -- photo mode has 美颜 there instead) and the master filter
         * strip are the two things only this page carries.
         */
        private boolean isMasterPage() {
            try {
                View left = findCached("camera_menu_left_switch_button");
                if (left != null && left.isShown()) return true;
                View strip = findCached("master_effect_menu_layout");
                if (strip != null && strip.isShown()) return true;
                View preview = findCached("preview_talkback");
                CharSequence desc = preview == null ? null : preview.getContentDescription();
                return desc != null && desc.toString().contains(MASTER);
            } catch (Throwable error) {
                return false;
            }
        }

        /** Called when the app put its filter panel up: the palette comes with it. */
        void openWithFilter() {
            panelOpen = true;
            // Taken now, while the page is still whole: the panel hides the labels this would
            // otherwise be read from, and 哈苏超清 already changes the preview's own one.
            panelMaster = isMasterPage();
            openedWithFilter = true;
            if (stopped || overlay != null) return;
            if (!panelMaster) return;
            decor.post(() -> {
                // The panel can come and go inside one animation frame; opening must not outlive it.
                if (stopped || overlay != null || !panelOpen) return;
                open();
            });
        }

        /** Called when the filter panel leaves: the palette leaves with it. */
        void closeWithFilter() {
            panelOpen = false;
            if (overlay != null) dismissOverlay();
        }

        private void open() {
            if (overlay != null) {
                dismissOverlay();
                return;
            }
            try {
                restore();  // clear anything a previous open/close left behind
                // Drop the remembered preset so the next write logs the name it actually follows.
                presetKey = null;

                Class<?> panelClass = XposedHelpers.findClass(PANEL_VIEW, loader);
                Class<?> colorsClass = XposedHelpers.findClass(PANEL_COLORS, loader);
                Class<?> listenerClass = XposedHelpers.findClass(PANEL_LISTENER, loader);
                View panel = (View) XposedHelpers.newInstance(panelClass, activity);
                XposedHelpers.callMethod(panel, "setColorRecipe", paletteRecipe(colorsClass));
                int tone = lutValue("tone");
                int saturation = lutValue("saturation");
                shownTone = tone;
                shownSaturation = saturation;
                XposedHelpers.callMethod(panel, "setCurrentToneAndSaturation", tone, saturation);

                for (String id : HIDE_IDS) hideView(find(id));
                // Photo mode drops its filter sliders while its palette is up; this page keeps its
                // parameter chips in that same strip, and they would sit where the dial goes.
                hideView(findParamRow());
                boolean land = landscape();
                if (land) {
                    // 滤镜/灵感构图 plus the exposure scale would sit under the dial and the
                    // tap-catcher. Photo mode leaves its own equivalents out while the palette
                    // is up, and so does this page -- but the last-shot thumbnail stays: it
                    // lives in the left band clear of the picture, and the user asked it back.
                    hideView(find("camera_menu_right_enter_button"));
                    hideView(find("ai_composition_switch_button"));
                    hideView(find("exposure_seekbar_container"));
                }
                int size = dial();
                // Provisional; {@link #placeDial} settles it against the shutter once the filter
                // panel has finished sliding the shutter row down. Landscape has no shutter under
                // the picture: the dial docks at the preview's left edge, vertically centred.
                int top = land ? (decor.getHeight() - size) / 2 : decor.getHeight() - size - dp(12);

                FrameLayout layer = new FrameLayout(activity);
                layer.setClipChildren(true);

                // Tap on the picture puts the palette away, like photo mode's own palette. Only the
                // picture is intercepted, so the shutter and the rows underneath stay usable.
                View preview = find("preview_talkback");
                int scrimTop = preview == null ? dp(96) : screenTop(preview);
                int scrimHeight = preview == null ? decor.getHeight() - dp(96) : preview.getHeight();
                // Stop above the shutter: the picture is what closes the palette, the shutter has to
                // stay live underneath, and with the filter panel up the two overlap.
                View shutterNow = findShutter();
                if (shutterNow != null) {
                    int shutterTop = screenTop(shutterNow) - dp(8);
                    if (shutterTop > scrimTop) {
                        scrimHeight = Math.min(scrimHeight, shutterTop - scrimTop);
                    }
                }
                View scrim = new View(activity);
                FrameLayout.LayoutParams scrimParams = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(scrimHeight, 0));
                scrimParams.topMargin = Math.max(scrimTop, 0);
                if (land) {
                    // Landscape: the shutter sits in the left column, not under the picture, so
                    // the tap-catcher covers exactly the preview and leaves the rest of the page
                    // (shutter, parameter column) live. It is attached INSIDE the frame's own
                    // parent at the frame's layout bounds: screen-coordinate readings of this
                    // page's rotated subtree are unreliable (they once parked the catcher on a
                    // 330px strip on the far right, where taps on the picture landed on
                    // nothing), while a sibling of the frame inherits the exact transform.
                    View frame = find("frame_layout");
                    if (frame != null && frame.getParent() instanceof ViewGroup) {
                        ViewGroup fp = (ViewGroup) frame.getParent();
                        ViewGroup.LayoutParams flp;
                        if (fp instanceof RelativeLayout) {
                            flp = new RelativeLayout.LayoutParams(frame.getWidth(), frame.getHeight());
                        } else if (fp instanceof FrameLayout) {
                            flp = new FrameLayout.LayoutParams(frame.getWidth(), frame.getHeight());
                        } else {
                            flp = new ViewGroup.MarginLayoutParams(frame.getWidth(), frame.getHeight());
                        }
                        if (flp instanceof ViewGroup.MarginLayoutParams) {
                            ((ViewGroup.MarginLayoutParams) flp).leftMargin =
                                    frame.getLeft() - fp.getPaddingLeft();
                            ((ViewGroup.MarginLayoutParams) flp).topMargin =
                                    frame.getTop() - fp.getPaddingTop();
                        }
                        // One level above the frame: over the picture, under anything the page
                        // stacks on it (the zoom rail keeps working while the palette is up).
                        fp.addView(scrim, Math.min(fp.indexOfChild(frame) + 1, fp.getChildCount()), flp);
                        scrimView = scrim;
                    }
                }
                scrim.setOnClickListener(v -> {
                    dismissOverlay();
                    if (openedWithFilter) hideFilterMenu();
                });
                if (scrimView == null) {
                    layer.addView(scrim, scrimParams);
                    scrimView = scrim;
                }

                FrameLayout holder = new FrameLayout(activity);
                holder.setClipChildren(true);
                holder.setClipToPadding(true);
                holder.addView(panel, new FrameLayout.LayoutParams(size, size));
                FrameLayout.LayoutParams holderParams = new FrameLayout.LayoutParams(size, size);
                holderParams.gravity = land ? Gravity.TOP | Gravity.START
                        : Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                // Provisional dock; {@link #placeDial} settles it against the preview.
                if (land) holderParams.leftMargin = dp(8);
                holderParams.topMargin = top;
                layer.addView(holder, holderParams);
                holderView = holder;

                TextView reset = text(14, 0xFFFFD24A);
                reset.setText("重置");
                reset.setPadding(dp(6), dp(12), dp(6), dp(12));
                reset.setOnClickListener(v -> {
                    shownTone = 0;
                    shownSaturation = 0;
                    XposedHelpers.callMethod(panel, "setCurrentToneAndSaturation", 0, 0);
                    write(0, 0);
                    updateReadout();
                });
                FrameLayout.LayoutParams resetParams = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                resetParams.gravity = Gravity.TOP | Gravity.START;
                resetParams.leftMargin = dp(34);
                resetParams.topMargin = top + (size - dp(40)) / 2;
                layer.addView(reset, resetParams);
                resetView = reset;

                Object listener = Proxy.newProxyInstance(loader, new Class<?>[] {listenerClass},
                        (proxy, method, args) -> {
                            switch (method.getName()) {
                                case "onToneSaturationChanged":
                                    if (args != null && args.length >= 2) {
                                        int t = ((Number) args[0]).intValue();
                                        int s = ((Number) args[1]).intValue();
                                        apply(t, s);
                                    }
                                    return null;
                                case "hashCode":
                                    return System.identityHashCode(proxy);
                                case "equals":
                                    return proxy == (args == null ? null : args[0]);
                                case "toString":
                                    return "MasterPaletteListener";
                                default:
                                    return null;
                            }
                        });
                XposedHelpers.callMethod(panel, "setOnToneSaturationChangeListener", listener);

                decor.addView(layer, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                overlay = layer;
                openedAt = SystemClock.uptimeMillis();
                // The filter panel slides the shutter row down as it comes in, so the dial is placed
                // again a few times while that settles; measuring once put it on top of the shutter.
                placeDial();
                for (int delay : new int[] {110, 240, 420, 700}) decor.postDelayed(this::placeDial, delay);
                decor.post(pin);

                // The readout has to be added after the preview mask, or the mask's inset strip
                // paints a black band straight through the pill on the landscape layout.
                maskPreview();
                buildReadout();
                Log.i(TAG, "dial opened tone=" + tone + " saturation=" + saturation
                        + " top=" + top + " size=" + size);
            } catch (Throwable error) {
                Log.e(TAG, "open failed", error);
            }
        }

        /** The app's own 影调/饱和度 readout, in the pill photo mode frames it with. */
        private void buildReadout() {
            if (landscape()) {
                // Photo mode's landscape palette carries the readout as a tall rounded column
                // on the right margin: 影调 / value / 饱和度 / value stacked top to bottom, each
                // character upright (vertical text, not rotated). Added after the preview mask
                // (see the open() order) so the mask's inset strip cannot cut through it.
                LinearLayout column = new LinearLayout(activity);
                column.setOrientation(LinearLayout.VERTICAL);
                column.setGravity(Gravity.CENTER_HORIZONTAL);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xFF262626);
                bg.setCornerRadius(dp(24));
                column.setBackground(bg);
                column.setPadding(dp(10), dp(18), dp(10), dp(18));
                toneValue = text(11, Color.WHITE);
                toneValue.setTypeface(Typeface.DEFAULT_BOLD);
                saturationValue = text(11, Color.WHITE);
                saturationValue.setTypeface(Typeface.DEFAULT_BOLD);
                column.addView(verticalLabel("影调"));
                column.addView(toneValue);
                LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                gap.topMargin = dp(14);
                column.addView(verticalLabel("饱和度"), gap);
                column.addView(saturationValue);
                // The exit chip above the readout, photo mode's own affordance.
                TextView arrow = text(16, Color.WHITE);
                arrow.setText("↑");
                arrow.setGravity(Gravity.CENTER);
                GradientDrawable arrowBg = new GradientDrawable();
                arrowBg.setShape(GradientDrawable.OVAL);
                arrowBg.setColor(0xFF262626);
                arrow.setBackground(arrowBg);
                arrow.setOnClickListener(v -> {
                    dismissOverlay();
                    if (openedWithFilter) hideFilterMenu();
                });
                arrowView = arrow;
                LinearLayout wrapper = new LinearLayout(activity);
                wrapper.setOrientation(LinearLayout.VERTICAL);
                wrapper.setGravity(Gravity.CENTER_HORIZONTAL);
                wrapper.addView(arrow, new LinearLayout.LayoutParams(dp(40), dp(40)));
                LinearLayout.LayoutParams arrowGap = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                arrowGap.topMargin = dp(14);
                wrapper.addView(column, arrowGap);
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER_VERTICAL | Gravity.END);
                // Same column as the camera's own back arrow (and the flash / menu icons above
                // it): measured on device, that column centers at x=2164, and 50dp of air puts
                // the wrapper's center on it exactly.
                lp.rightMargin = dp(50);
                decor.addView(wrapper, lp);
                readoutPill = wrapper;
                updateReadout();
                return;
            }
            int layout = activity.getResources().getIdentifier(READOUT_LAYOUT, "layout", activity.getPackageName());
            if (layout == 0) {
                layout = activity.getResources().getIdentifier(READOUT_LAYOUT_ALT, "layout", activity.getPackageName());
            }
            if (layout != 0) {
                View content = activity.getLayoutInflater().inflate(layout, decor, false);
                for (String gone : new String[] {"palette_soft_light_group", "palette_filter_strength_group"}) {
                    View group = findIn(content, gone);
                    if (group != null) group.setVisibility(View.GONE);
                }
                FrameLayout pill = new FrameLayout(activity);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xFF262626);
                bg.setCornerRadius(dp(24));
                pill.setBackground(bg);
                pill.setPadding(dp(20), dp(6), dp(20), dp(6));
                pill.addView(content, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                lp.topMargin = dp(40);
                decor.addView(pill, lp);
                readoutPill = pill;
                View toneView = findIn(content, "palette_tone_value");
                View saturationView = findIn(content, "palette_saturation_value");
                toneValue = toneView instanceof TextView ? (TextView) toneView : null;
                saturationValue = saturationView instanceof TextView ? (TextView) saturationView : null;
                if (toneValue == null || saturationValue == null) {
                    // Layout changed shape on this build: fall back to the plain text pill.
                    decor.removeView(pill);
                    readoutPill = null;
                    toneValue = null;
                    saturationValue = null;
                }
            }
            if (readoutPill == null) {
                LinearLayout pill = new LinearLayout(activity);
                pill.setOrientation(LinearLayout.HORIZONTAL);
                pill.setGravity(Gravity.CENTER_VERTICAL);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xFF262626);
                bg.setCornerRadius(dp(24));
                pill.setBackground(bg);
                pill.setPadding(dp(20), dp(8), dp(20), dp(8));
                fallbackReadout = text(15, Color.WHITE);
                pill.addView(fallbackReadout);
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                lp.topMargin = dp(40);
                decor.addView(pill, lp);
                readoutPill = pill;
            }
            updateReadout();
        }

        /** A label written one character per line -- photo mode's vertical readout style. */
        private TextView verticalLabel(String title) {
            TextView label = text(9, 0xFFAAAAAA);
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < title.length(); i++) {
                if (i > 0) builder.append('\n');
                builder.append(title.charAt(i));
            }
            label.setText(builder.toString());
            label.setGravity(Gravity.CENTER);
            label.setIncludeFontPadding(false);
            return label;
        }

        /** Photo mode rounds the preview into a card; the image comes from a GL surface, so paint the corners. */
        private void maskPreview() {
            View frame = find("frame_layout");
            if (frame == null || frame.getWidth() <= 0 || frame.getHeight() <= 0) return;
            // Bleed margin: the surface draws ~38 px past the frame's top edge in landscape
            // (read on device as a raw sliver at the card's screen-right corner), so the mask
            // reaches that far past the bounds it mirrors and cuts the card inside itself.
            int extra = dp(MASK_EXTRA_DP);
            PreviewCardMask mask = new PreviewCardMask(activity,
                    dp(CARD_INSET_DP), dp(CARD_RADIUS_DP), extra);
            // Attached INSIDE the frame's own parent at the frame's layout bounds -- the same
            // trick as the tap-catcher. Screen-coordinate readings of this page's rotated
            // subtree are unreliable (they once painted the mask's black inset strip as a
            // floating band beside the preview's right edge), while a sibling of the frame
            // inherits the exact transform and lands the mask on the real edges.
            if (frame.getParent() instanceof ViewGroup) {
                ViewGroup fp = (ViewGroup) frame.getParent();
                // The mask paints past its own bounds (see the bleed note above); RelativeLayout
                // also shrinks a negatively-margined child back to its own width, so the view
                // keeps the frame's exact bounds and only the drawn black reaches further.
                fp.setClipChildren(false);
                fp.setClipToPadding(false);
                ViewGroup.LayoutParams flp;
                if (fp instanceof RelativeLayout) {
                    flp = new RelativeLayout.LayoutParams(frame.getWidth(), frame.getHeight());
                } else if (fp instanceof FrameLayout) {
                    flp = new FrameLayout.LayoutParams(frame.getWidth(), frame.getHeight());
                } else {
                    flp = new ViewGroup.MarginLayoutParams(frame.getWidth(), frame.getHeight());
                }
                if (flp instanceof ViewGroup.MarginLayoutParams) {
                    ((ViewGroup.MarginLayoutParams) flp).leftMargin =
                            frame.getLeft() - fp.getPaddingLeft();
                    ((ViewGroup.MarginLayoutParams) flp).topMargin =
                            frame.getTop() - fp.getPaddingTop();
                }
                fp.addView(mask, Math.min(fp.indexOfChild(frame) + 1, fp.getChildCount()), flp);
                previewMask = mask;
                return;
            }
            int[] pos = screenPos(frame);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    frame.getWidth() + 2 * extra, frame.getHeight() + 2 * extra);
            lp.leftMargin = pos[0];
            lp.topMargin = pos[1];
            decor.addView(mask, lp);
            previewMask = mask;
        }

        /**
         * Each dial step: preview through the LUT manager, capture through the data store.
         *
         * <p>The rebuild behind {@code Lut3dDataManager.t/A} costs more than one frame, so writing
         * every touch sample makes the dial's own crosshair trail the finger. Steps are coalesced
         * to one rebuild per {@link #STEP_MS} and the last value is always written afterwards.
         */
        private void apply(int tone, int saturation) {
            if (tone == shownTone && saturation == shownSaturation) return;
            shownTone = tone;
            shownSaturation = saturation;
            updateReadout();
            long now = SystemClock.uptimeMillis();
            if (now - lastStep >= STEP_MS) {
                lastStep = now;
                pending = false;
                pendingTone = tone;
                pendingSaturation = saturation;
                write(tone, saturation);
                return;
            }
            pendingTone = tone;
            pendingSaturation = saturation;
            if (!pending) {
                pending = true;
                decor.postDelayed(flush, STEP_MS);
            }
        }

        /** Writes the value the finger stopped on when the last step landed inside a throttle window. */
        private void flushPending() {
            if (!pending) return;
            pending = false;
            lastStep = SystemClock.uptimeMillis();
            write(pendingTone, pendingSaturation);
        }

        private void updateReadout() {
            if (toneValue != null) toneValue.setText(String.valueOf(shownTone));
            if (saturationValue != null) saturationValue.setText(String.valueOf(shownSaturation));
            if (fallbackReadout != null) {
                fallbackReadout.setText("影调 " + shownTone + "   饱和度 " + shownSaturation);
            }
        }

        /** The pipeline was cleared on the mode exit; the dial reads 0 the next time it comes up. */
        private void resetValues() {
            pending = false;
            shownTone = 0;
            shownSaturation = 0;
            updateReadout();
        }

        private void dismissOverlay() {
            flushPending();
            final int tone = shownTone;
            final int saturation = shownSaturation;
            restore();
            decor.removeCallbacks(pin);
            if (overlay == null) return;
            try {
                decor.removeView(overlay);
            } catch (Throwable ignored) {
                // window already gone
            }
            overlay = null;
            Log.i(TAG, "dial dismissed tone=" + tone + " saturation=" + saturation);
            // Taking the panel away makes the camera rebuild its tables, and the dial's values go
            // back to zero with them -- which is why a shot taken after closing the palette came
            // out untouched while the dial was clearly moving the preview. The pair is written
            // again once the rebuild has settled.
            if (tone != 0 || saturation != 0) {
                for (int delay : new int[] {350, 900}) {
                    decor.postDelayed(() -> {
                        // A mode switch cleared the dial on the way out; only master keeps the
                        // effect alive, otherwise the rewrite would tint the mode it landed in.
                        if (!stopped && inMasterMode) write(tone, saturation);
                    }, delay);
                }
            }
        }

        /** Puts back everything the open rearranged: panel lift, hidden views, mask and readout. */
        private void restore() {
            if (controlBar != null) {
                controlBar.setTranslationY(0f);
                controlBar.setTranslationX(0f);
                controlBar = null;
            }
            // The landscape tap-catcher lives in the camera's own container, not in the layer --
            // take it off whichever parent holds it, or it would stay behind on the page.
            if (scrimView != null && scrimView.getParent() instanceof ViewGroup) {
                try {
                    ((ViewGroup) scrimView.getParent()).removeView(scrimView);
                } catch (Throwable ignored) {
                    // container already tearing down
                }
            }
            scrimView = null;
            holderView = null;
            resetView = null;
            lifted = 0;
            for (Map.Entry<View, Integer> entry : hidden.entrySet()) {
                try {
                    // The mode strip is not this method's to put back: {@link #syncModeStrip} owns
                    // it and re-decides every frame, so restoring it here only made it flash on its
                    // way to being hidden again.
                    if (isModeStrip(entry.getKey())) continue;
                    entry.getKey().setVisibility(entry.getValue());
                } catch (Throwable ignored) {
                    // view went away with the window
                }
            }
            hidden.clear();
            if (previewMask != null) {
                try {
                    // The landscape mask lives in the frame's own container, not on the decor.
                    if (previewMask.getParent() instanceof ViewGroup) {
                        ((ViewGroup) previewMask.getParent()).removeView(previewMask);
                    }
                } catch (Throwable ignored) {
                    // window already gone
                }
                previewMask = null;
            }
            if (readoutPill != null) {
                try {
                    decor.removeView(readoutPill);
                } catch (Throwable ignored) {
                    // window already gone
                }
                readoutPill = null;
                arrowView = null;
                toneValue = null;
                saturationValue = null;
                fallbackReadout = null;
            }
            dialLand = null;
        }

        /** True for the bottom mode strip (大师 / POP / 视频 ...), which the camera manages itself. */
        private boolean isModeStrip(View view) {
            if (view == null) return false;
            for (String id : MODE_STRIP_IDS) {
                if (view.getId() == activity.getResources().getIdentifier(
                        id, "id", activity.getPackageName())) return true;
            }
            return false;
        }

        private void hideView(View view) {
            if (view == null || view.getVisibility() != View.VISIBLE) return;
            hidden.put(view, view.getVisibility());
            view.setVisibility(View.GONE);
        }

        /** The dial is exactly the size photo mode gives it: {@code dimen/palette_color_size} = 96dp. */
        private int dial() {
            int id = activity.getResources().getIdentifier(
                    "palette_color_size", "dimen", activity.getPackageName());
            int px = id == 0 ? 0 : activity.getResources().getDimensionPixelSize(id);
            return px > 0 ? px : dp(96);
        }

        /** Puts a side label on the dial's vertical centre line, measured once the label has laid out. */
        private void centreOnDial(View view, int top, int size) {
            if (view == null) return;
            view.post(() -> {
                if (!(view.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
                FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) view.getLayoutParams();
                int height = view.getHeight() > 0 ? view.getHeight() : dp(40);
                params.topMargin = top + (size - height) / 2;
                view.setLayoutParams(params);
            });
        }

        /**
         * Settles the dial against the shutter: underneath it, and never on top of it.
         *
         * <p>The shutter row moves under this page's own layout changes (the filter panel slides it
         * down, hiding the parameter chips lets it settle again), so every pass measures from rest:
         * the previous lift is dropped, the shutter is read where it really sits, and only then is
         * the lift put back. Called when the dial opens and on every tick afterwards.
         */
        private void placeDial() {
            if (overlay == null || holderView == null) return;
            resetLift();
            int size = holderView.getWidth() > 0 ? holderView.getWidth() : dial();
            if (landscape()) {
                // The dial docks against the very left window edge (8dp, Muse's POP value):
                // the user asked for the left edge after the 84dp column covered the shutter.
                // The control panel is only pushed as far as the dial's column needs -- on the
                // fresh page the shutter already clears it, on the Pro page the push stays
                // inside the band so the shutter never slides under the GL preview.
                View frame = find("frame_layout");
                int dialLeft = dp(8);
                int wideTop = Math.max((decor.getHeight() - size) / 2, dp(24));
                setHolderPos(dialLeft, wideTop);
                View shutter = findShutter();
                int shift = 0;
                if (shutter != null && shutter.getWidth() > 0) {
                    // The row subtree is rotated 90°: the location readings report where the
                    // unrotated top-left corner lands, which is the screen top-RIGHT of the
                    // rendered box -- the real left edge is the reading minus the view's width
                    // (measured: shutter reading 537, real left 339 = 537-198).
                    int realShutterLeft = rowRotated(shutter)
                            ? truePos(shutter)[0] - shutter.getWidth()
                            : screenPos(shutter)[0];
                    shift = Math.max(0, dialLeft + size + dp(12) - realShutterLeft);
                }
                liftRowX(shift);
                centreOnDialX(resetView, dialLeft, wideTop, size, false);
                if (wideTop != dialTop || shift != liftedX) {
                    dialTop = wideTop;
                    Log.i(TAG, "dial placed (landscape) top=" + wideTop + " left=" + dialLeft
                            + " size=" + size + " push=" + shift);
                }
                return;
            }
            int limit = decor.getHeight() - dp(10);
            int top = limit - size;
            View shutter = findShutter();
            if (shutter != null) {
                int restTop = screenTop(shutter);
                int restBottom = restTop + shutter.getHeight();
                int need = restBottom + dp(8) + size - limit;
                if (need > 0) liftRow(Math.min(need, Math.max(0, restTop - dp(150))));
                int bottom = screenTop(shutter) + shutter.getHeight();
                if (bottom + dp(8) + size <= limit) {
                    top = bottom + dp(8);
                } else {
                    // Not enough room even after lifting the row: sit above the shutter, which is
                    // what takes the shot, rather than over it.
                    top = screenTop(shutter) - dp(8) - size;
                }
            }
            top = Math.min(Math.max(top, dp(130)), limit - size);
            applyTop(top, size);
            if (top != dialTop) {
                dialTop = top;
                String which = shutter == null ? "none"
                        : activity.getResources().getResourceEntryName(shutter.getId());
                Log.i(TAG, "dial placed top=" + top + " size=" + size + " lift=" + lifted
                        + " shutter=" + which);
            }
        }

        /** Drops any lift this page applied, so the shutter can be measured where it really sits. */
        private void resetLift() {
            if (controlBar != null) {
                controlBar.setTranslationY(0f);
                controlBar.setTranslationX(0f);
            }
            controlBar = null;
            lifted = 0;
            liftedX = 0;
        }

        /** Landscape: pushes the shutter row right, so the dial's column stays clear. */
        private void liftRowX(int px) {
            if (px < 0) return;
            // The shutter's own parent is a wrapper the camera re-lays out; the panel container
            // is the view whose translation actually survives (same reasoning as {@link #liftRow}).
            View row = findByIds(new String[] {"control_panel_button_layout", "control_panel_layout"});
            if (row == null) {
                View shutter = findShutter();
                row = shutter == null || !(shutter.getParent() instanceof View)
                        ? null : (View) shutter.getParent();
            }
            if (row == null) return;
            // The push moves the shutter past the container's layout edge; without this the
            // shifted part would be clipped instead of drawn.
            if (row instanceof ViewGroup) ((ViewGroup) row).setClipChildren(false);
            if (row.getParent() instanceof ViewGroup) {
                ((ViewGroup) row.getParent()).setClipChildren(false);
            }
            boolean swapped = rowRotated(row);
            if (swapped) {
                // The row sits in the 90°-rotated subtree, where local +Y moves a view LEFT on
                // screen -- right is local -Y. Writing translationX here moved it vertically.
                row.setTranslationY(-px);
            } else {
                row.setTranslationX(px);
            }
            liftedX = px;
            liftedXSwapped = swapped;
            controlBar = row;
        }

        /** True when the view sits under an odd multiple of 90° of ancestor rotation. */
        private boolean rowRotated(View view) {
            float rotation = 0f;
            for (ViewParent p = view.getParent(); p instanceof View && p != decor; p = ((View) p).getParent()) {
                rotation += ((View) p).getRotation();
            }
            return ((Math.round(rotation) / 90) % 2) != 0;
        }

        /** The shutter actually on screen: master mode swaps {@code shutter_button} for a stand-in. */
        private View findShutter() {
            for (String id : new String[] {"shutter_button", "fake_shutter_btn", "xpan_textured_shutter_btn"}) {
                View view = find(id);
                if (view != null && view.isShown() && view.getHeight() > 0) return view;
            }
            return null;
        }

        /** The row of filter parameter chips (无 / 0 / 0 / … 开) inside {@code master_effect_menu_layout}. */
        private View findParamRow() {
            View menu = find("master_effect_menu_layout");
            if (!(menu instanceof ViewGroup)) return null;
            ViewGroup group = (ViewGroup) menu;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child instanceof android.widget.HorizontalScrollView) return child;
            }
            return null;
        }

        /** Raises the row holding the shutter by an absolute amount, so the dial fits underneath. */
        private void liftRow(int px) {
            if (px <= lifted) return;
            // The shutter's own parent is a wrapper the camera re-lays out; the panel container is
            // the view whose translation actually survives.
            View row = findByIds(new String[] {"control_panel_button_layout", "control_panel_layout"});
            if (row == null) {
                View shutter = findShutter();
                row = shutter == null || !(shutter.getParent() instanceof View)
                        ? null : (View) shutter.getParent();
            }
            if (row == null) return;
            row.setTranslationY(-px);
            lifted = px;
            controlBar = row;
        }

        private void applyTop(int top, int size) {
            if (holderView == null || !(holderView.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) holderView.getLayoutParams();
            // Portrait centers through CENTER_HORIZONTAL; coming back from a landscape flip the
            // gravity is TOP | START with the landscape leftMargin still in it -- restore the
            // centering gravity or the dial stays pinned near the left edge.
            if (params.gravity != (Gravity.TOP | Gravity.CENTER_HORIZONTAL)) {
                params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                params.leftMargin = 0;
                holderView.setLayoutParams(params);
            }
            if (params.topMargin != top) {
                params.topMargin = top;
                holderView.setLayoutParams(params);
            }
            centreOnDial(resetView, top, size);
        }

        /** Landscape: pins the dial holder to an absolute position. */
        private void setHolderPos(int left, int top) {
            if (holderView == null
                    || !(holderView.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) holderView.getLayoutParams();
            // The dial opened in portrait carries CENTER_HORIZONTAL, under which leftMargin is
            // meaningless -- after a flip the holder would stay mid-screen no matter what this
            // writes (the drift). Absolute pinning needs TOP | START.
            if (params.gravity != (Gravity.TOP | Gravity.START)) {
                params.gravity = Gravity.TOP | Gravity.START;
            }
            if (params.leftMargin != left || params.topMargin != top) {
                params.leftMargin = left;
                params.topMargin = top;
                holderView.setLayoutParams(params);
            }
        }

        /**
         * Landscape: hangs a label off the dial's centre line -- 重置 under it ({@code above}
         * false) or, historically, 完成 above it. Measured once the label has laid out.
         */
        private void centreOnDialX(View view, int dialLeft, int top, int size, boolean above) {
            if (view == null) return;
            view.post(() -> {
                if (!(view.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
                FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) view.getLayoutParams();
                params.gravity = Gravity.TOP | Gravity.START;
                int height = view.getHeight() > 0 ? view.getHeight() : dp(46);
                int width = view.getWidth() > 0 ? view.getWidth() : dp(50);
                params.topMargin = above ? top - height - dp(10) : top + size + dp(10);
                params.leftMargin = dialLeft + Math.max(0, (size - width) / 2);
                view.setLayoutParams(params);
            });
        }

        /** True while the window is wider than tall: the camera's landscape layout. */
        private boolean landscape() {
            return decor.getWidth() > decor.getHeight();
        }

        private TextView text(int sp, int color) {
            TextView view = new TextView(activity);
            view.setTextSize(sp);
            view.setTextColor(color);
            view.setGravity(Gravity.CENTER);
            return view;
        }

        private int dp(int value) {
            return Math.round(value * activity.getResources().getDisplayMetrics().density);
        }

        private View find(String idName) {
            int id = idOf(idName);
            return id == 0 ? null : decor.findViewById(id);
        }

        /** Identifier lookups are string queries into the resources; the names never change. */
        final java.util.HashMap<String, Integer> idCache = new java.util.HashMap<>();

        private int idOf(String name) {
            Integer hit = idCache.get(name);
            if (hit == null) {
                int id = activity.getResources().getIdentifier(name, "id", activity.getPackageName());
                idCache.put(name, id);
                return id;
            }
            return hit;
        }

        /**
         * Find with a one-pass memo: the pre-draw and the tick each open a new generation, and
         * within one pass several hot paths ask for the same views (the page probe, the panel
         * bubble, the preview frame). {@code findViewById} is a tree walk, and at frame rate the
         * repeats read as jank. Only id-less views are ever added at runtime, so a memo cannot
         * go stale inside a single synchronous pass.
         */
        final java.util.HashMap<String, View> findMemo = new java.util.HashMap<>();
        long findGen;
        long memoGen = -1;

        private View findCached(String name) {
            if (memoGen != findGen) {
                findMemo.clear();
                memoGen = findGen;
            }
            if (findMemo.containsKey(name)) return findMemo.get(name);
            View view = find(name);
            findMemo.put(name, view);
            return view;
        }

        /**
         * The camera keeps several views under one id -- the parked portrait column sits
         * off-screen below the window while the landscape row is visible, and
         * {@code findViewById} answers the parked one first. Of all the instances under the id,
         * this returns the one actually inside the window, so the entry docks against what the
         * user sees rather than against a parked copy.
         */
        private View findOnScreen(String idName) {
            int id = idOf(idName);
            if (id == 0) return null;
            List<View> matches = new ArrayList<>();
            collectById(decor, id, matches);
            int slack = dp(48);
            for (View view : matches) {
                if (!view.isShown()) continue;
                int[] at = screenPos(view);
                if (at[0] > -slack && at[0] < decor.getWidth() + slack
                        && at[1] > -slack && at[1] < decor.getHeight() + slack) {
                    return view;
                }
            }
            return null;
        }

        /**
         * Finds the 滤镜 / 灵感构图 instances that form the visible landscape row: both on screen,
         * side by side on one line. The camera also keeps a parked portrait column under the same
         * ids, and its copies pass an on-screen check often enough that docking against them read
         * a vertical gap as a horizontal push (216px every other frame). Only a side-by-side pair
         * counts; anything else is answered with null and the entry parks instead.
         */
        private View[] findLandscapePair() {
            int filterId = idOf("camera_menu_right_enter_button");
            int composeId = idOf("ai_composition_switch_button");
            if (filterId == 0 || composeId == 0) return null;
            List<View> filters = new ArrayList<>();
            List<View> composes = new ArrayList<>();
            collectById(decor, filterId, filters);
            collectById(decor, composeId, composes);
            int slack = dp(48);
            for (View f : filters) {
                if (!f.isShown() || f.getWidth() <= 0) continue;
                int[] fp = screenPos(f);
                if (fp[0] < -slack || fp[0] > decor.getWidth() + slack
                        || fp[1] < -slack || fp[1] > decor.getHeight() + slack) {
                    continue;
                }
                for (View c : composes) {
                    if (!c.isShown() || c.getWidth() <= 0) continue;
                    int[] cp = screenPos(c);
                    if (cp[0] < -slack || cp[0] > decor.getWidth() + slack
                            || cp[1] < -slack || cp[1] > decor.getHeight() + slack) {
                        continue;
                    }
                    // Same line, compose to the right of filter, within one icon's reach.
                    if (Math.abs(cp[1] - fp[1]) > f.getHeight() / 2) continue;
                    int dx = cp[0] - (fp[0] + f.getWidth());
                    if (dx < 0 || dx > f.getWidth() * 3) continue;
                    return new View[] {f, c};
                }
            }
            return null;
        }

        /**
         * The pair from the last scan, reused while it stays valid: the pre-draw runs at frame
         * rate and a steady state that re-scans the whole tree twice per frame reads as jank.
         * The validity check is O(1) on the cached instances; the moment either icon stops
         * being the visible side-by-side pair the full scan runs again.
         */
        View[] lastPair;

        private View[] reuseLandscapePair() {
            if (lastPair != null) {
                View f = lastPair[0];
                View c = lastPair[1];
                if (f.getWidth() > 0 && f.isShown() && c.isShown() && f.getParent() == c.getParent()) {
                    int slack = dp(48);
                    int[] fp = screenPos(f);
                    int[] cp = screenPos(c);
                    boolean onScreen = fp[0] > -slack && fp[0] < decor.getWidth() + slack
                            && fp[1] > -slack && fp[1] < decor.getHeight() + slack
                            && cp[0] > -slack && cp[0] < decor.getWidth() + slack
                            && cp[1] > -slack && cp[1] < decor.getHeight() + slack;
                    int dx = cp[0] - (fp[0] + f.getWidth());
                    if (onScreen && Math.abs(cp[1] - fp[1]) <= f.getHeight() / 2
                            && dx >= 0 && dx <= f.getWidth() * 3) {
                        return lastPair;
                    }
                }
                lastPair = null;
            }
            lastPair = findLandscapePair();
            return lastPair;
        }

        /**
         * Exact position of a view's top-left corner in decor coordinates, accumulated through
         * every ancestor's layout offset, translation and rotation. The landscape row lives in a
         * 90°-rotated subtree, and {@code getLocationOnScreen} reads its x a constant 96px off
         * (checked against the bounds the system itself reports for the rendered icons) -- this
         * walk reproduces the render transform exactly instead.
         */
        private int[] truePos(View view) {
            float x = view.getLeft() + view.getTranslationX();
            float y = view.getTop() + view.getTranslationY();
            ViewParent p = view.getParent();
            while (p instanceof View && p != decor) {
                View node = (View) p;
                float rot = node.getRotation();
                if (rot != 0f) {
                    float pivotX = node.getPivotX();
                    float pivotY = node.getPivotY();
                    double rad = Math.toRadians(rot);
                    float cos = (float) Math.cos(rad);
                    float sin = (float) Math.sin(rad);
                    float px = x - pivotX;
                    float py = y - pivotY;
                    x = pivotX + px * cos - py * sin;
                    y = pivotY + px * sin + py * cos;
                }
                x += node.getLeft() + node.getTranslationX();
                y += node.getTop() + node.getTranslationY();
                p = node.getParent();
            }
            return new int[] {Math.round(x), Math.round(y)};
        }

        private void collectById(View view, int id, List<View> out) {
            if (view == null) return;
            if (view.getId() == id) out.add(view);
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    collectById(group.getChildAt(i), id, out);
                }
            }
        }

        private View findByIds(String[] ids) {
            for (String id : ids) {
                View view = find(id);
                if (view != null && view.getVisibility() == View.VISIBLE) return view;
            }
            return null;
        }

        private View findIn(View root, String idName) {
            int id = activity.getResources().getIdentifier(idName, "id", activity.getPackageName());
            return id == 0 || root == null ? null : root.findViewById(id);
        }

        /** View position in decor coordinates, which is what a decor child's margins mean. */
        private int[] screenPos(View view) {
            int[] point = new int[2];
            int[] anchor = new int[2];
            view.getLocationOnScreen(point);
            decor.getLocationOnScreen(anchor);
            return new int[] {point[0] - anchor[0], point[1] - anchor[1]};
        }

        private int screenTop(View view) {
            return screenPos(view)[1];
        }
    }

    /**
     * Black outside an inset rounded rectangle: the card photo mode draws over its own preview.
     *
     * <p>The card rectangle can sit inside a larger view: the camera's preview surface bleeds
     * past {@code frame_layout}'s own bounds (measured ~38 px past the top edge in landscape),
     * and that junction strip shows as raw corners unless the mask extends over it.
     */
    private static final class PreviewCardMask extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float inset;
        private final float radius;
        /** Black border around the frame's own bounds: covers the surface's bleed past them. */
        private final float extra;

        PreviewCardMask(Context context, float inset, float radius, float extra) {
            super(context);
            this.inset = inset;
            this.radius = radius;
            this.extra = extra;
            paint.setColor(0xFF000000);
            setClickable(false);
            setFocusable(false);
        }

        @Override protected void onDraw(Canvas canvas) {
            // The black border reaches MASK_EXTRA past the view's own bounds -- the surface
            // bleeds that far past the frame -- so the parent must not clip this view.
            Path path = new Path();
            path.setFillType(Path.FillType.EVEN_ODD);
            path.addRect(-extra, -extra, getWidth() + extra, getHeight() + extra, Path.Direction.CW);
            path.addRoundRect(inset, 0f, getWidth() - inset, getHeight(), radius, radius, Path.Direction.CW);
            canvas.drawPath(path, paint);
        }
    }

    // --- the write path ------------------------------------------------------------------------

    /**
     * The professional apply parks its tone/saturation in state that outlives the mode: the shared
     * Lut3d fusion (which POP films also read, so a dial left non-zero tinted every film) and the
     * still scalars. Leaving master hands it back -- the same end state as a manual reset, and the
     * dial reads 0 when master comes back.
     */
    private static void bindModeSwitch(Symbols symbols) {
        try {
            XposedBridge.hookMethod(symbols.method("ModeSwitch.switch"), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam x) {
                    if (x.args.length < 2 || !(x.args[1] instanceof String)) return;
                    boolean master = TAG_PRO.equals(x.args[1]);
                    if (master == inMasterMode) return;
                    boolean leaving = inMasterMode;
                    inMasterMode = master;
                    if (leaving) clearDialOnModeExit();
                }
            });
            Log.i(TAG, "bound to mode switch (dial clears on leaving master)");
        } catch (Throwable error) {
            Log.e(TAG, "mode switch binding failed", error);
        }
    }

    /** Pushes 0/0 through the same paths the write path used, so no mode inherits the dial. */
    private static void clearDialOnModeExit() {
        if (appliedTone == 0 && appliedSat == 0) return;
        appliedTone = 0;
        appliedSat = 0;
        if (nativeMode() && writeNative(0, 0)) {
            Log.i(TAG, "dial cleared on leaving master");
            return;
        }
        Object manager = null;
        try {
            manager = lut();
            if (manager != null) {
                XposedHelpers.callMethod(manager, "t", 0, true);
                XposedHelpers.callMethod(manager, saturationSetter(manager), 0, true);
                releasePalette();
            }
        } catch (Throwable error) {
            Log.e(TAG, "dial clear (lut) failed", error);
        }
        if (stillScalar()) {
            writeData("tone", 0);
            writeData("saturation", 0);
        }
        for (Session session : sessions()) session.resetValues();
        Log.i(TAG, "dial cleared on leaving master");
    }

    private static void write(int tone, int saturation) {
        if (nativeMode()) {
            // The stock professional apply -- what the native 参数栏 calls and what the reference
            // build drives: O0 -> Lut3dDataManager.A(v, true) plus the feature interface, P0 -> t(v,
            // true) plus the feature interface. The manual writes below are an impoverished subset
            // of this (they miss the feature half entirely), so it goes first.
            if (writeNative(tone, saturation)) return;
            Log.i(TAG, "native apply unavailable, falling back to lut writes");
        }
        Object manager = null;
        try {
            manager = lut();
            if (manager != null) {
                // Values first, rebuild last: p() is what asks CombineLutHelper for the table, and
                // it reads the pair off the manager. Arming used to rebuild on its own, which is the
                // only reason a dial step ever took effect -- and the setters do not rebuild at all.
                XposedHelpers.callMethod(manager, "t", tone, true);
                XposedHelpers.callMethod(manager, saturationSetter(manager), saturation, true);
                // 0/0 hands the tone environment back: the dial's table is identity there, and a
                // palette rebuild with nothing behind it is the grey viewfinder.
                if (tone == 0 && saturation == 0) {
                    releasePalette();
                } else {
                    armPalette();
                }
                appliedTone = tone;
                appliedSat = saturation;
            }
        } catch (Throwable error) {
            Log.e(TAG, "lut write failed", error);
        }
        Log.i(TAG, "write tone=" + tone + " saturation=" + saturation
                + " lut=" + (manager != null) + " dm=" + (dataManager() != null));
        if (stillScalar()) {
            writeData("tone", tone);
            writeData("saturation", saturation);
        }
    }

    /**
     * Pushes the dial through the stock apply: {@code gf.s$b.a(int, DataKey)} on the live master
     * presenter. In professional mode that lands on {@code Lut3dDataManager.t/A} <b>and</b> the
     * feature interface behind {@code mc/r.a}, with the preset suffix the camera itself chooses --
     * the same call the native parameter bar makes, so preview and still agree by construction.
     */
    private static boolean writeNative(int tone, int saturation) {
        try {
            Object presenter = livePresenter();
            if (presenter == null) return false;
            Class<?> keys = XposedHelpers.findClass(DATA_KEYS, loader);
            Object toneKey = XposedHelpers.getStaticObjectField(keys, "P0");  // master_mode_effect_contrast
            Object satKey = XposedHelpers.getStaticObjectField(keys, "O0");   // master_mode_effect_saturation
            Object apply = XposedHelpers.newInstance(XposedHelpers.findClass(PRESENTER_APPLY, loader), presenter);
            XposedHelpers.callMethod(apply, "a", tone, toneKey);
            XposedHelpers.callMethod(apply, "a", saturation, satKey);
            appliedTone = tone;
            appliedSat = saturation;
            Log.i(TAG, "native apply tone=" + tone + " saturation=" + saturation);
            return true;
        } catch (Throwable error) {
            Log.e(TAG, "native apply failed", error);
            return false;
        }
    }

    /** The newest live master presenter whose mode is professional, or null. */
    private static Object livePresenter() {
        synchronized (PRESENTERS) {
            for (int at = PRESENTERS.size() - 1; at >= 0; at--) {
                Object presenter = PRESENTERS.get(at).get();
                if (presenter == null) {
                    PRESENTERS.remove(at);
                    continue;
                }
                try {
                    if (TAG_PRO.equals(XposedHelpers.getObjectField(presenter, "q"))) return presenter;
                } catch (Throwable ignored) {
                    // field layout changed; trust the newest instance anyway
                    return presenter;
                }
            }
        }
        return null;
    }

    /** {@link #NATIVE_PROP} as a number: 0 keeps the direct {@code Lut3dDataManager} writes. */
    private static boolean nativeMode() {
        if (nativeMode < 0) {
            int value = 1;
            try {
                value = Integer.parseInt(prop(NATIVE_PROP, "1").trim());
            } catch (Throwable ignored) {
                // unset on a fresh install
            }
            nativeMode = value;
        }
        return nativeMode != 0;
    }

    /**
     * Whether the tone pair is also pushed into the data store.
     *
     * <p>{@code persist.omnicam.palettescale=1} restores the 3.1.15 behaviour. It is off by default
     * because that store is not "the preview's copy of the dial" -- it is what
     * {@code APSClient.convertBundleToBasicToneParams} turns into the <b>still</b>'s BasicTone
     * {@code tone} / {@code filterSaturation} scalars:
     *
     * <pre>convertBundleToBasicToneParams, filterIntensity=100, tone=100, filterSaturation=47</pre>
     *
     * <p>Those scalars are a different implementation of the same dial -- a one-dimensional curve,
     * not the 64^3 table the viewfinder samples -- and at 100/-72 they take the frame from
     * L=98.3/S=132.3 down to L=37.2/S=193.5, i.e. dark and oversaturated. The frame gets its colour
     * from {@link MasterStill} instead, which applies the exact table, so the scalars must stay at
     * zero or the look lands twice.
     */
    private static boolean stillScalar() {
        if (stillScalar < 0) {
            int value = 0;
            try {
                value = Integer.parseInt(prop(SCALAR_PROP, "0").trim());
            } catch (Throwable ignored) {
                // unset on a fresh install
            }
            stillScalar = value;
        }
        return stillScalar == 1;
    }

    /** The half the still pipeline reads ({@code DataManager.g}), plain and tagged with the mode. */
    private static void writeData(String name, int value) {
        try {
            Object key = dataKey(name);
            Object manager = dataManager();
            if (key == null || manager == null) return;
            // {@code h(DataKey, Object, boolean)} is the notify-on-write form: the tone pair is a
            // live value, and the capture path listens for the change rather than polling the
            // store, so the plain {@code g} write alone never reached it.
            boolean notified = false;
            try {
                XposedHelpers.callMethod(manager, "h", key, Integer.valueOf(value), Boolean.FALSE);
                notified = true;
            } catch (Throwable ignored) {
                // builds without the notify form fall through to the plain write
            }
            XposedHelpers.callMethod(manager, "g", key, Integer.valueOf(value));
            Object tagged = taggedKey(key);
            if (tagged != null && tagged != key) {
                if (!notified) {
                    try {
                        XposedHelpers.callMethod(manager, "h", tagged, Integer.valueOf(value), Boolean.FALSE);
                    } catch (Throwable ignored) {
                        // same fallback
                    }
                }
                XposedHelpers.callMethod(manager, "g", tagged, Integer.valueOf(value));
            }
        } catch (Throwable error) {
            Log.e(TAG, "data write " + name + " failed", error);
        }
    }

    // --- the palette path ----------------------------------------------------------------------

    /**
     * Follows the two decisions the tone environment makes about palette, and (see
     * {@link #PALETTE_PROP}) answers them for the master page.
     *
     * <p>{@code f(int, int, String)} is the only place that stages
     * {@code /odm/etc/camera/basictone/palette} and the only place that writes {@code m[5]} from the
     * flag, so the arguments are kept here: turning the dial on has to run it again with the flag
     * already set, and it answers "nothing changed" unless the pair it is handed differs from the
     * last one. {@code p()} is the rebuild, and its log line is what tells the two greys apart --
     * no process at all ({@code h0} answered no) versus a process with no table behind it.
     */
    private static void bindPalettePath() {
        try {
            Class<?> manager = XposedHelpers.findClass(LUT_MANAGER, loader);
            XposedBridge.hookAllMethods(manager, "f", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam x) {
                    if (x.args == null || x.args.length != 3 || !(x.args[2] instanceof String)) return;
                    String mode = (String) x.args[2];
                    if (!mode.equals(capMode)) paletteStaged = false;
                    if (x.args[0] instanceof Integer) capArg1 = (Integer) x.args[0];
                    if (x.args[1] instanceof Integer) capArg2 = (Integer) x.args[1];
                    capMode = mode;
                    note("f " + capArg1 + "_" + capArg2 + " cap=" + mode
                            + " -> " + x.getResult() + " " + state(x.thisObject));
                }
            });
            XposedBridge.hookAllMethods(manager, "p", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam x) {
                    note("p " + state(x.thisObject));
                }
            });
            // The dial does not go through p(): the two setters call CombineLutHelper.process on
            // the spot, which is why the entry is borrowed here, on the call that builds the table.
            try {
                Class<?> helper = XposedHelpers.findClass(HELPER, loader);
                XposedBridge.hookAllMethods(helper, "process", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam x) {
                        injectArgs(x.args);
                    }
                });
            } catch (Throwable error) {
                Log.e(TAG, "process inject failed", error);
            }
            if (palettePath() < 2) {
                Log.i(TAG, "palette gate left alone");
                return;
            }
            try {
                Class<?> modes = XposedHelpers.findClass(CAP_MODES, loader);
                XposedBridge.hookAllMethods(modes, "h0", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam x) {
                        if (!paletteArmed) return;
                        if (x.args == null || x.args.length != 1) return;
                        x.setResult(Boolean.TRUE);
                    }
                });
            } catch (Throwable error) {
                Log.e(TAG, "palette gate hook failed", error);
            }
        } catch (Throwable error) {
            Log.e(TAG, "palette path hook failed", error);
        }
    }

    /** Whether the borrowed-entry form is in use; off by default, see {@link #INJECT_PROP}. */
    private static boolean injectPalette() {
        if (injectMode < 0) {
            int value = 0;
            try {
                value = Integer.parseInt(prop(INJECT_PROP, "0").trim());
            } catch (Throwable ignored) {
                // unset on a fresh install
            }
            injectMode = value;
        }
        return injectMode != 0;
    }

    /**
     * Borrows the palette entry for one table build: the copy handed to the native helper says "1",
     * the array the manager keeps -- and every other reader of {@code m[5]} -- keeps "0".
     */
    private static void injectArgs(Object[] args) {
        if (!paletteArmed || !injectPalette() || args == null) return;
        for (int i = 0; i < args.length; i++) {
            if (!(args[i] instanceof String[])) continue;
            String[] entries = (String[]) args[i];
            if (entries.length <= 5 || "1".equals(entries[5])) return;
            String[] copy = entries.clone();
            copy[5] = "1";
            args[i] = copy;
            return;
        }
    }

    /**
     * The table the viewfinder should use for this dial position, or null to keep the camera's own.
     *
     * <p>Only while the dial is armed: outside that the camera's table is the plain look and there
     * is nothing to override. See {@link PaletteTable} for why the stock one cannot be used.
     */
    static float[] dialTable(int tone, int saturation) {
        if (!paletteArmed || palettePath() < 1) return null;
        return PaletteTable.build(tone, saturation);
    }

    /** The tone environment behind {@link #lut()}, for the probe's field listing. */
    static Object toneManager() {
        return lut();
    }

    /**
     * Turns the stock palette switch off again, mid-page.
     *
     * <p>{@link #disarmPalette} is the page-exit form and rebuilds on a worker thread because it
     * runs during a transition. This one is called from the dial itself, when the crosshair comes
     * back to the centre: the palette table is identity there, so keeping the flag on buys nothing
     * and costs the viewfinder -- a flag with no staged cards is grey.
     */
    private static void releasePalette() {
        if (palettePath() < 1) return;
        Object manager = lut();
        if (manager == null) return;
        paletteArmed = false;
        // z(boolean) answers "did it change", not "is it off", and the old code treated false as a
        // failure and returned before the rebuild -- so 重置 switched the flag off and left the grey
        // table on screen until a mode switch rebuilt it. The rebuild here is unconditional.
        if (!injectPalette()) setPaletteFlag(manager, false);
        rebuild(manager, "palette release");
    }

    /** One {@code p()} call, with its failure logged under the caller's name. */
    private static void rebuild(Object manager, String what) {
        try {
            XposedHelpers.callMethod(manager, "p");
        } catch (Throwable error) {
            Log.e(TAG, what + " failed", error);
        }
    }

    /**
     * Turns the stock palette switch on and makes sure the table behind it is staged.
     *
     * <p>The flag alone is not enough and answering the gate alone is worse: {@code f} will then
     * take its palette branch, write {@code m[5] = "0"} and process a table that was never
     * allocated, which is the grey viewfinder. So the first arm of a page also replays {@code f}.
     */
    private static void armPalette() {
        if (palettePath() < 1) return;
        Object manager = lut();
        if (manager == null) return;
        if (injectPalette()) {
            // No flag and no staged cards: the entry is borrowed for the length of process(), which
            // is all the viewfinder needs, and the still side never learns the dial exists. Every
            // step rebuilds -- the setters only store the pair, p() is what asks for the table.
            if (!paletteArmed) {
                paletteArmed = true;
                Log.i(TAG, "dial armed (borrowed entry)");
            }
            rebuild(manager, "palette rebuild");
            return;
        }
        // A mode or lens change re-initialises the manager and clears the flag, so the flag is
        // read back rather than remembered. z(boolean) answers "did it change", so its false return
        // means "already on" and must not skip the staging below.
        if (!paletteArmed || !paletteFlag(manager)) {
            setPaletteFlag(manager, true);
            paletteArmed = true;
        }
        if (palettePath() >= 2 && !paletteStaged && rebuildToneEnv(manager)) {
            paletteStaged = true;
        }
        rebuild(manager, "palette rebuild");
    }

    private static boolean paletteFlag(Object manager) {
        try {
            return XposedHelpers.getBooleanField(manager, "X");
        } catch (Throwable error) {
            return false;
        }
    }

    /** Logs only when the line changes: {@code p()} runs on every dial step. */
    private static void note(String line) {
        if (line.equals(lastToneEnv)) return;
        lastToneEnv = line;
        Log.i(TAG, "tone env " + line);
    }

    /** Hands the tone environment back when the master page is left, so photo mode keeps its own. */
    private static void disarmPalette() {
        boolean wasArmed = paletteArmed;
        paletteArmed = false;
        paletteStaged = false;
        LutProbe.reset();
        final Object manager = lut();
        if (manager == null) return;
        if (!injectPalette() && palettePath() >= 1) setPaletteFlag(manager, false);
        // The borrowed form never touched the manager, so a page that never armed the dial has
        // nothing to rebuild -- and rebuilding it would only re-run the same table.
        if (injectPalette() && !wasArmed) return;
        // This runs in the middle of a page transition, and the rebuild is the same worker call the
        // camera makes on its own: keep it off the frame path.
        Thread worker = new Thread(() -> {
            try {
                XposedHelpers.callMethod(manager, "p");
            } catch (Throwable error) {
                Log.e(TAG, "palette release failed", error);
            }
        }, "MasterPaletteRelease");
        worker.setDaemon(true);
        worker.start();
    }

    /** {@code z(boolean)}: {@code X = on; m[5] = on ? "1" : "0"}, and false when already there. */
    private static boolean setPaletteFlag(Object manager, boolean on) {
        try {
            if (paletteFlagSetter == null) {
                for (Method method : manager.getClass().getDeclaredMethods()) {
                    Class<?>[] types = method.getParameterTypes();
                    if (!"z".equals(method.getName()) || types.length != 1) continue;
                    if (types[0] != boolean.class || method.getReturnType() != boolean.class) continue;
                    method.setAccessible(true);
                    paletteFlagSetter = method;
                    break;
                }
            }
            if (paletteFlagSetter == null) {
                Log.i(TAG, "no palette flag setter on this build");
                return false;
            }
            Object changed = paletteFlagSetter.invoke(manager, on);
            Log.i(TAG, "palette flag <- " + on + " changed=" + changed + " " + state(manager));
            return true;
        } catch (Throwable error) {
            Log.e(TAG, "palette flag write failed", error);
            return false;
        }
    }

    /**
     * Runs {@code f} again with the palette staged. The pair it is handed is cleared first because
     * the method compares both against the last call and returns early when they match.
     */
    private static boolean rebuildToneEnv(Object manager) {
        String mode = capMode;
        if (mode == null || capArg1 == -1) {
            Log.i(TAG, "tone env not seen yet, leaving the table alone");
            return false;
        }
        try {
            XposedHelpers.setIntField(manager, "N", -1);
            XposedHelpers.setIntField(manager, "P", -1);
            Object result = XposedHelpers.callMethod(manager, "f", capArg1, capArg2, mode);
            Log.i(TAG, "tone env rebuilt cap=" + mode + " -> " + result + " " + state(manager));
            return Boolean.TRUE.equals(result) || Integer.valueOf(1).equals(result);
        } catch (Throwable error) {
            Log.e(TAG, "tone env rebuild failed", error);
            return false;
        }
    }

    /** The four fields the two decisions are made from, plus the APS entries they feed. */
    private static String state(Object manager) {
        try {
            Object aps = XposedHelpers.getObjectField(manager, "m");
            String[] entries = aps instanceof String[] ? (String[]) aps : null;
            return "cap=" + XposedHelpers.getObjectField(manager, "Q")
                    + " O=" + XposedHelpers.getBooleanField(manager, "O")
                    + " X=" + XposedHelpers.getBooleanField(manager, "X")
                    + " Y=" + XposedHelpers.getBooleanField(manager, "Y")
                    + " m5=" + (entries != null && entries.length > 5 ? entries[5] : "-")
                    + " m6=" + (entries != null && entries.length > 6 ? entries[6] : "-");
        } catch (Throwable error) {
            return "state unreadable";
        }
    }

    private static Object paletteRecipe(Class<?> colorsClass) {
        try {
            return XposedHelpers.callStaticMethod(colorsClass, "get", "default");
        } catch (Throwable error) {
            return null;
        }
    }

    private static Object lut() {
        try {
            Class<?> holder = XposedHelpers.findClass(LUT_HOLDER, loader);
            return XposedHelpers.getStaticObjectField(holder, "a");
        } catch (Throwable error) {
            return null;
        }
    }

    private static int lutValue(String name) {
        Object manager = lut();
        if (manager == null) return 0;
        try {
            return XposedHelpers.getIntField(manager, "tone".equals(name) ? "w" : "v");
        } catch (Throwable error) {
            return 0;
        }
    }


    /** 352 renamed the saturation setter from {@code z(IZ)V} to {@code A(IZ)V}; resolve by signature. */
    private static String saturationSetter(Object manager) {
        String cached = saturationSetter;
        if (cached != null) return cached;
        for (Method method : manager.getClass().getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (types.length != 2 || types[0] != int.class || types[1] != boolean.class) continue;
            if (method.getReturnType() != void.class) continue;
            if ("z".equals(method.getName()) || "A".equals(method.getName())) {
                saturationSetter = method.getName();
                return saturationSetter;
            }
        }
        saturationSetter = "z";
        return saturationSetter;
    }

    private static Object dataKey(String name) {
        try {
            Class<?> keys = XposedHelpers.findClass(DATA_KEYS, loader);
            return XposedHelpers.getStaticObjectField(keys, "tone".equals(name) ? "P0" : "O0");
        } catch (Throwable error) {
            return null;
        }
    }

    private static Object dataManager() {
        try {
            Class<?> type = XposedHelpers.findClass(DATA_MANAGER, loader);
            return XposedHelpers.callStaticMethod(type, "getInstance");
        } catch (Throwable error) {
            return null;
        }
    }

    /**
     * The preset-scoped copy of a master-effect key.
     *
     * <p>The camera stores the master effect parameters per preset: {@code androidx.activity.z.j}
     * appends {@code "_" + presetKey} to the key name unless the preset is one of the untagged ones
     * ({@code common} / {@code default} / {@code 0} / empty). The still request is built from that
     * per-preset copy while the preview follows the plain key, which is why a plain write alone
     * changed the viewfinder and left the JPEG untouched. PKJ110 ships a custom preset, so the
     * suffix is never empty here; the tag has to be the preset the page is actually on.
     */
    private static Object taggedKey(Object key) {
        try {
            String preset = presetKey();
            if (preset == null) return null;
            Class<?> tagger = XposedHelpers.findClass(TAGGER, loader);
            for (Method method : tagger.getDeclaredMethods()) {
                Class<?>[] types = method.getParameterTypes();
                if (!"j".equals(method.getName()) || types.length != 3) continue;
                method.setAccessible(true);
                return method.invoke(null, key, preset, Integer.class);
            }
        } catch (Throwable error) {
            Log.e(TAG, "preset key lookup failed", error);
        }
        return null;
    }

    /**
     * The master preset the camera is editing, or null when it has not built one yet.
     *
     * <p>Read on every write rather than cached: the preset is switched from the same page the
     * panel sits on, so a cached value goes stale mid-drag. {@code c()} is the same call
     * {@code gf.s.R2()} makes for the master page (it answers "" for master video), so following it
     * keeps the preset-scoped key identical to the one the still request is built from.
     */
    private static String presetKey() {
        try {
            Method getter = presetGetter;
            if (getter == null) {
                getter = XposedHelpers.findClass(PRESET_REPO, loader).getDeclaredMethod("c");
                getter.setAccessible(true);
                presetGetter = getter;
            }
            Object value = getter.invoke(null);
            if (!(value instanceof String)) return null;
            String current = (String) value;
            if (!current.equals(presetKey)) {
                presetKey = current;
                Log.i(TAG, "preset key " + current);
            }
            return current;
        } catch (Throwable error) {
            Log.i(TAG, "preset key unavailable: " + error);
            return null;
        }
    }

    private static String readProp() {
        return prop(PROP, "1");
    }

    /**
     * {@link #PALETTE_PROP} as a number: 0 the pre-3.1.10 behaviour, 1 flag, 2 flag and gate.
     *
     * <p>0 is the default because it is what the reference build does on this device: its master
     * shots carry {@code iPaletteFlag = 0} and take their look from {@code iSaturation} /
     * {@code iContrast} alone. Turning the palette LUT on as well would grade the frame twice, so
     * the flag stays off unless it is asked for -- 1 and 2 are kept for that experiment.
     */
    private static int palettePath() {
        int cached = palettePath;
        if (cached >= 0) return cached;
        int value;
        try {
            value = Integer.parseInt(prop(PALETTE_PROP, "2").trim());
        } catch (Throwable error) {
            value = 0;
        }
        palettePath = value;
        return value;
    }

    private static String prop(String name, String fallback) {
        try {
            Class<?> type = Class.forName("android.os.SystemProperties");
            return String.valueOf(type.getMethod("get", String.class, String.class)
                .invoke(null, name, fallback));
        } catch (Throwable error) {
            return fallback;
        }
    }
}
