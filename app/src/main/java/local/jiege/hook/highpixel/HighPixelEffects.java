package local.jiege.hook.highpixel;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import local.jiege.hook.common.DeviceProfile;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.hook.common.Symbols;
import local.jiege.hook.softlight.StockSoftLight;
import local.jiege.settings.ModuleSettings;

/**
 * 哈苏超清 (high pixel mode): the photo mode's filter, palette and soft light.
 *
 * The mode is built without them. The merged configs give it what the backend needs (the filter and beauty
 * features in the feature graph, the palette capture node in the algorithm switch config; capture already has a
 * filter node). What is left are the places in the app that decide by mode name, hooked here so the mode is
 * treated like photo mode, all behind the HIGH_PIXEL_EFFECTS switch except the beauty model (the graph adds its
 * feature unconditionally):
 * - the mode reports the filter menu, filter process and palette as supported;
 * - the hard-coded "modes that use the normal filter" list and the soft light lists include it;
 * - the right-hand enter button (BaseMode.Li) is shown, and its beauty UI manager can look the mode up;
 * - the viewfinder palette LUT: gate (Lut3dDataManager), texture engine flag and LUT texture request;
 * - soft light is opened in the capture request (the presenter only does it for a few mode names).
 */
public final class HighPixelEffects {
    private static final String TAG = "HighPixelEffects";
    private static final String MODE = "highPixel";
    private static final String FILTER_PROCESS = "pref_filter_process_key";
    private static final String FILTER_MENU = "pref_filter_menu";
    private static final String PALETTE = "key_support_palette";
    /** The feature the filter presenter is built for. */
    private static final String FILTER_FEATURE = "com.oplus.camera.feature.filter";
    /** The right-hand effect entry (filter and palette) button. */
    private static final String ENTRY = "camera_menu_right_enter_button";
    /** The drawable the layout gives that button (android:src). */
    private static final String ICON = "face_beauty_menu_effect_button";

    private static final Set<String> answered = Collections.synchronizedSet(new HashSet<>());
    private static final int ANSWER_LOG_LIMIT = 64;
    private static final Handler main = new Handler(Looper.getMainLooper());
    /** The right-hand effect entry button, kept from its constructor. */
    private static volatile WeakReference<View> entry = new WeakReference<>(null);
    /** The mode instance that last asked about the effect entry (any mode: the button is shared). */
    private static volatile WeakReference<Object> lastMode = new WeakReference<>(null);
    /** The 哈苏超清 mode class, the only mode the entry is taken over in. */
    private static volatile Class<?> highPixelClass;
    /** One pending show at a time, whatever number of condition calls arrive first. */
    private static volatile boolean showPending;
    /** Buttons whose tap was already taken over. */
    private static final java.util.Set<View> clickable =
        java.util.Collections.newSetFromMap(new java.util.WeakHashMap<View, Boolean>());
    /** Listeners we set ourselves, kept out of {@link #stockClicks}. */
    private static final java.util.Set<Object> ours =
        java.util.Collections.newSetFromMap(new java.util.WeakHashMap<Object, Boolean>());
    /** The camera's own tap for the button, kept from setOnClickListener. */
    private static final java.util.Map<View, WeakReference<View.OnClickListener>> stockClicks =
        java.util.Collections.synchronizedMap(
            new java.util.WeakHashMap<View, WeakReference<View.OnClickListener>>());

    private HighPixelEffects() {}

    public static void installCamera(ClassLoader classLoader) {
        final Symbols symbols = Symbols.get();
        final boolean managePalette = !DeviceProfile.usesOfficialPalette();
        final Method paletteMode = managePalette
            ? symbols.method("Lut3dData.paletteMode") : null;
        Log.guard(TAG, "mode entries", () -> hookEntries(symbols.cls("HighPixelMode"), paletteMode, managePalette));
        if (managePalette) {
            Log.guard(TAG, "preview palette", () -> hookPreviewPalette(paletteMode));
        } else {
            Log.i(TAG, "PKJ300 官方调色盘：不接管 highPixel 的预览开关、LUT 纹理和调色盘入口");
        }
        Log.guard(TAG, "filter modes", () -> hookFilterModes(symbols.<Method>all("FilterModes.isFilterMode")));
        if (managePalette) {
            Log.guard(TAG, "preview palette engine", () -> hookPalettePreview(symbols.cls("PalettePreview"), symbols.field("PalettePreview.flag"),
                symbols.field("PalettePreview.request"), paletteMode));
            Log.guard(TAG, "preview lut texture", () -> hookLutTexture(symbols.method("Mode.needBasicToneLut"), symbols.cls("HighPixelMode")));
        }
        Log.guard(TAG, "soft light types", () -> StockSoftLight.installLists(symbols, MODE, "common", () -> Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)));
        Log.guard(TAG, "soft light capture", () -> StockSoftLight.installCapture(symbols, MODE, () -> Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)));
        Log.guard(TAG, "beauty model", () -> hookBeautyModel(symbols.cls("BeautyModel")));
        Log.guard(TAG, "entry button", () -> hookEntryButton(symbols.method("Mode.effectEntry"), symbols.cls("HighPixelMode")));
        Log.guard(TAG, "effect panel entry", () -> hookEffectPanelEntry(symbols.method("Mode.effectPanelEntry"), symbols.cls("HighPixelMode")));
        Log.guard(TAG, "filter row swipe guard", () -> local.jiege.hook.filterpanel.HighPixelFilterRow.install());
        Log.guard(TAG, "entry visibility", () -> hookEntryVisibility(classLoader));
        Log.guard(TAG, "request log", () -> HighPixelDiagnostics.install(classLoader));
        Log.guard(TAG, "capture filter", () -> HighPixelCaptureFilter.install(classLoader));
        Log.guard(TAG, "presenter gate", () -> hookPresenterGate(symbols.cls("FeatureFactory")));
        Log.guard(TAG, "presenter list", () -> hookPresenterList(symbols.cls("FeatureManager"), symbols.cls("FeatureFactory")));
    }

    /**
     * The gate the presenter factory asks before it builds one: {@code featureFactory.d(cameraId, mode, feature)}. Its
     * answer comes from a table of mode/feature pairs compiled into the app, and 哈苏超清 is not in it for the filter -
     * so even with the feature in the mode's config (module/payload_pkj110/camera_unit_feature_config.protobuf) no
     * filter presenter was ever built for the mode, which is why the effect entry had nothing to open. The answer is
     * taken for the filter alone; every other feature keeps the stock table's word.
     */
    private static void hookPresenterGate(Class<?> factory) {
        int hooked = 0;
        for (Method method : factory.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (method.getReturnType() != boolean.class || types.length != 3
                || types[0] != int.class || types[1] != String.class || types[2] != String.class) continue;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    String mode = (String) param.args[1];
                    String feature = (String) param.args[2];
                    if (!MODE.equals(mode)) return;
                    if (note("gate:" + feature + "=" + param.getResult())) {
                        Log.i(TAG, "presenter gate " + feature + " = " + param.getResult());
                    }
                    if (!FILTER_FEATURE.equals(feature) || !Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)) return;
                    if (Boolean.FALSE.equals(param.getResult())) {
                        param.setResult(Boolean.TRUE);
                        if (note("gateFilter")) Log.i(TAG, "filter presenter allowed for the mode");
                    }
                }
            });
            hooked++;
        }
        if (hooked == 0) throw new IllegalStateException("presenter gate: no method");
        Log.i(TAG, "presenter gate installed (" + hooked + ")");
    }

    /**
     * Diagnostic: what the mode's feature list actually holds and what the factory is asked to build. Logged once per
     * (mode, feature) pair, so it says both whether the config reaches the camera and whether the factory is called.
     */
    private static void hookPresenterList(Class<?> manager, Class<?> factory) {
        for (Method method : manager.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (method.getReturnType() != void.class || types.length != 2
                || !java.util.List.class.isAssignableFrom(types[1])) continue;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        java.util.List<?> list = (java.util.List<?>) param.args[1];
                        if (list == null) return;
                        StringBuilder line = new StringBuilder("feature list (" + list.size() + "):");
                        for (Object item : list) line.append(' ').append(String.valueOf(item));
                        if (note("list=" + line)) Log.i(TAG, line.toString());
                    } catch (Throwable error) {
                        Log.e(TAG, "feature list", error);
                    }
                }
            });
            Log.i(TAG, "presenter list installed on " + method.getName());
        }
        for (Method method : factory.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (types.length != 5 || types[0] != int.class || types[3] != String.class || types[4] != String.class) continue;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    String feature = (String) param.args[3];
                    String mode = (String) param.args[4];
                    if (note("build:" + mode + "/" + feature)) Log.i(TAG, "factory asked: " + mode + " / " + feature);
                }
            });
        }
    }

    /** The photo mode's answer to "palette supported" without the mode restriction (the config flag). */    private static boolean paletteConfigured(Method paletteMode) throws Throwable {
        return (Boolean) XposedBridge.invokeOriginalMethod(paletteMode, null, new Object[] {"common"});
    }

    private static void hookEntries(Class<?> mode, final Method paletteMode, final boolean managePalette) {
        XposedHelpers.findAndHookMethod(mode, "getSupportFunction", String.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                String key = (String) param.args[0];
                if (!FILTER_PROCESS.equals(key) && !FILTER_MENU.equals(key)
                        && !(managePalette && PALETTE.equals(key))) return;
                if (!Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)) return;
                Boolean answer = managePalette && PALETTE.equals(key)
                    ? paletteConfigured(paletteMode) : Boolean.TRUE;
                param.setResult(answer);
                if (note(key + "=" + answer)) Log.i(TAG, "mode answers " + key + " = " + answer);
            }
        });
        Log.i(TAG, "mode entries installed");
    }

    /**
     * The viewfinder texture engine that applies the palette LUT only runs for a fixed list of modes (its flag is set in
     * createEngine); the engine already sizes its texture for 哈苏超清. Switch the flag on for the mode.
     */
    private static void hookPalettePreview(Class<?> engine, final java.lang.reflect.Field flag, final java.lang.reflect.Field request,
            final Method paletteMode) throws Throwable {
        flag.setAccessible(true);
        request.setAccessible(true);
        XposedBridge.hookAllMethods(engine, "createEngine", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                Object owner = request.get(param.thisObject);
                if (owner == null || !MODE.equals(XposedHelpers.callMethod(owner, "getCapModeName"))) return;
                if (!Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS) || !paletteConfigured(paletteMode)) return;
                if (!flag.getBoolean(param.thisObject)) {
                    flag.setBoolean(param.thisObject, true);
                    if (note("previewEngine")) Log.i(TAG, "preview palette engine switched on for the mode");
                }
            }
        });
        Log.i(TAG, "preview palette engine installed");
    }

    /**
     * Whether the viewfinder needs the palette LUT texture: photo mode answers from the palette flag, but the 哈苏超清
     * class overrides it with false, so the palette never reached the preview (capture was fine). Where the mode class
     * declares its own override, it answers like the photo mode.
     */
    private static void hookLutTexture(Method base, Class<?> mode) {
        final Method own;
        try {
            own = mode.getDeclaredMethod(base.getName());
        } catch (NoSuchMethodException inherited) {
            Log.i(TAG, "preview lut texture: mode inherits " + base.getName() + ", nothing to do");
            return;
        }
        XposedBridge.hookMethod(own, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(param.getResult()) || !Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)) return;
                if (Boolean.TRUE.equals(XposedHelpers.callMethod(param.thisObject, "getSupportFunction", PALETTE))) {
                    param.setResult(Boolean.TRUE);
                    if (note("lutTexture")) Log.i(TAG, "preview lut texture enabled for the mode");
                }
            }
        });
        Log.i(TAG, "preview lut texture installed on " + own.getName());
    }

    /**
     * The face beauty model (its settings, keys and defaults) looks everything up by mode name and throws for a mode it
     * does not list. The feature graph gives 哈苏超清 the beauty feature (always, whatever the switch says), which uses photo
     * mode's settings, so every lookup with "highPixel" is answered as "common".
     */
    private static void hookBeautyModel(Class<?> model) {
        int hooked = 0;
        for (Method method : model.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            boolean hasString = false;
            for (Class<?> type : types) hasString |= type == String.class;
            if (!hasString || method.isSynthetic()) continue;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    for (int i = 0; i < param.args.length; i++) {
                        if (MODE.equals(param.args[i])) param.args[i] = "common";
                    }
                }
            });
            hooked++;
        }
        if (hooked == 0) throw new IllegalStateException("beauty model: no methods");
        Log.i(TAG, "beauty model: " + hooked + " methods answer highPixel as common");
    }

    /**
     * Mode.effectEntry is the switch behind the right-hand enter button (the filter / palette entry in photo mode; a
     * wrapper returns it). The base implementation needs a device check that the photo mode answers from the device but
     * 哈苏超清 answers false, so the button was never shown. The button and its panel are the ones photo mode uses.
     */
    private static void hookEntryButton(Method entry, final Class<?> mode) {
        XposedBridge.hookMethod(entry, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!mode.isInstance(param.thisObject) || !Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)) return;
                if (Boolean.TRUE.equals(param.getResult())) return;
                param.setResult(Boolean.TRUE);
                if (note("entryButton")) Log.i(TAG, "right-hand entry button enabled for the mode");
            }
        });
        Log.i(TAG, "entry button installed");
    }

    /**
     * The right-hand effect entry - the button that opens the filter and palette panel - is shown when the mode
     * answers one of five conditions (BaseMode.Hi). 哈苏超清 answers none of them: its filter condition also wants
     * the beauty presenter's filter menu state, which the mode never reaches, so the button stayed hidden and its
     * click was never wired (it only showed up when the previous mode had left it visible). Answering the whole
     * condition for this mode gives it the photo mode's button, and with the button its click.
     */
    private static void hookEffectPanelEntry(Method shown, final Class<?> mode) {
        highPixelClass = mode;
        XposedBridge.hookMethod(shown, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                // Every mode asks this when its controls are built, so the instance kept says which mode is up.
                lastMode = new WeakReference<>(param.thisObject);
                if (!mode.isInstance(param.thisObject) || !Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)) return;
                if (Boolean.TRUE.equals(param.getResult())) return;
                param.setResult(Boolean.TRUE);
                // Once the mode's frame is laid out: the mode bar is still building at this point.
                if (!showPending) {
                    showPending = true;
                    main.postDelayed(() -> {
                        showPending = false;
                        showEntry();
                    }, 500);
                }
                if (note("effectPanelEntry")) Log.i(TAG, "effect entry taken for the mode");
            }
        });
        Log.i(TAG, "effect panel entry installed");
    }

    /**
     * The button itself, not just the condition: even with the condition answered the button stayed hidden here,
     * because the mode has no beauty filter-menu state for the refresh to build it from, and a mode switch reuses
     * the same button instead of building a new one. The button is kept from its constructor and shown wherever the
     * condition is answered below (i.e. exactly where the camera decided against it).
     */
    private static void hookEntryVisibility(ClassLoader classLoader) {
        Class<?> button = XposedHelpers.findClass("com.oplus.camera.ui.effectcontainer.MenuRightButton", classLoader);
        XposedBridge.hookAllConstructors(button, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                View view = (View) param.thisObject;
                if (ENTRY.equals(nameOf(view))) entry = new WeakReference<>(view);
            }
        });
        // Closing the panel hides the button again; in this mode nothing shows it back.
        XposedBridge.hookAllMethods(button, "setVisibility", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                View view = (View) param.thisObject;
                if (!ENTRY.equals(nameOf(view)) || (Integer) param.args[0] != View.GONE) return;
                view.postDelayed(() -> showEntry(), 600);
            }
        });
        // The camera's own tap. It opens nothing while the mode has no filter presenter; with one it should open
        // the stock effect panel (filter cards, palette among them), so it is kept and tried first.
        XposedHelpers.findAndHookMethod(View.class, "setOnClickListener", View.OnClickListener.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                View view = (View) param.thisObject;
                if (!ENTRY.equals(nameOf(view))) return;
                Object listener = param.args[0];
                if (listener == null || ours.contains(listener)) return;
                stockClicks.put(view, new WeakReference<>((View.OnClickListener) listener));
                // The camera wires its own tap again on every mode entry, and that replaces the module's. The
                // button would keep the camera's tap for good (the module binds once), which is why the entry went
                // dead after leaving 哈苏超清 and coming back. The binding is redone right after this call.
                clickable.remove(view);
                if (note("stockClick")) Log.i(TAG, "camera tap kept: " + listener.getClass().getName());
            }

            @Override protected void afterHookedMethod(MethodHookParam param) {
                View view = (View) param.thisObject;
                if (!ENTRY.equals(nameOf(view))) return;
                Object listener = param.args[0];
                if (listener != null && ours.contains(listener)) return;
                view.post(HighPixelEffects::showEntry);
            }
        });
        Log.i(TAG, "entry visibility installed");
    }

    /**
     * Show the effect entry the camera left hidden, once the frame it belongs to is laid out - only while the mode
     * asking about it is 哈苏超清 (see {@link #lastMode}).
     */
    private static void showEntry() {
        main.post(() -> {
            try {
                View button = entry.get();
                if (button == null) return;
                if (!Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)) {
                    local.jiege.hook.filterpanel.HighPixelFilterRow.hide();
                    return;
                }
                Activity activity = activityOf(button.getContext());
                if (activity == null) return;
                // The button is one object for every mode, so it is only taken over while 哈苏超清 is the mode that
                // asked about it last. The presenter's mode name cannot stand in for that: the 哈苏超清 presenter is
                // the one the camera kept, and it answers "highPixel" long after another mode took the button.
                Object current = lastMode.get();
                boolean mine = current != null && (highPixelClass == null || highPixelClass.isInstance(current));
                if (!mine) {
                    // Leaving the mode takes the module's filter row with it: it sits on the activity's decor, not
                    // in the camera's layout, so nothing else would take it down.
                    local.jiege.hook.filterpanel.HighPixelFilterRow.hide();
                    if (note("otherMode=" + (current == null ? "none" : current.getClass().getName()))) {
                        Log.i(TAG, "entry left to the mode in charge (" + (current == null ? "none" : current.getClass().getName()) + ")");
                    }
                    return;
                }
                // While the effect panel is open the mode bar is away, and the button belongs hidden with it.
                if (!modeBarVisible(activity)) return;
                // Opened here rather than through the camera's own tap: that one runs the mode's effect panel, which
                // in this mode is the soft light one (its filter group holds no filters). This opens the filter
                // cards, the palette among them - the panel photo mode's entry opens.
                if (clickable.add(button)) {
                    WeakReference<View.OnClickListener> stockReference = stockClicks.get(button);
                    final View.OnClickListener stock =
                        stockReference == null ? null : stockReference.get();
                    View.OnClickListener listener = view -> {
                        try {
                            // The button is one object for every mode: once another mode took it, its own tap is
                            // what must run - this hook only owns the tap while 哈苏超清 is the mode in charge.
                            Object mode = lastMode.get();
                            if (highPixelClass == null || mode == null || !highPixelClass.isInstance(mode)) {
                                if (stock != null) stock.onClick(view);
                                return;
                            }
                            if (tapFallback(view)) return;
                            if (stock != null) stock.onClick(view);
                        } catch (Throwable error) {
                            Log.e(TAG, "entry tap", error);
                        }
                    };
                    ours.add(listener);
                    button.setOnClickListener(listener);
                    Log.i(TAG, "entry tap: module tap bound");
                }
                if (button.getVisibility() != View.VISIBLE) {
                    button.setAlpha(1f);
                    button.setVisibility(View.VISIBLE);
                    if (note("entryShown")) Log.i(TAG, "entry button shown for the mode");
                }
                if (button instanceof android.widget.ImageView) {
                    android.widget.ImageView icon = (android.widget.ImageView) button;
                    if (icon.getDrawable() == null) {
                        // The layout's own icon (android:src), which the camera keeps only for its own modes.
                        int id = button.getResources().getIdentifier(ICON, "drawable", "com.oplus.camera");
                        if (id != 0) icon.setImageResource(id);
                        if (note("entryIcon=" + (icon.getDrawable() != null))) {
                            Log.i(TAG, "entry icon " + (icon.getDrawable() != null ? "restored" : "missing")
                                + " (resource " + id + ")");
                        }
                    }
                }
            } catch (Throwable error) {
                Log.e(TAG, "entry button", error);
            }
        });
    }

    /**
     * Opens the filter row for the mode; false when the presenter had nothing to show. The row is this module's
     * own (photo mode's card and dots, swipes on the picture to switch) - the camera's strip in this mode is the
     * style/soft light page, whose GL surface comes up frames late, so its first tap opened an empty page. The
     * stock panel is only the fallback for a mode the row cannot drive.
     */
    private static boolean tapFallback(View view) {
        try {
            Object mode = lastMode.get();
            Activity activity = activityOf(view.getContext());
            if (activity != null
                && local.jiege.hook.filterpanel.HighPixelFilterRow.toggle(activity, mode)) {
                if (note("rowTap")) Log.i(TAG, "entry tap: filter row opened here");
                return true;
            }
            if (local.jiege.hook.filterpanel.LegacyFilterPanel.openEntry(view, mode)) {
                if (note("tapFallback")) Log.i(TAG, "entry tap: stock filter panel opened");
                return true;
            }
            Log.i(TAG, "entry tap opened nothing");
            return false;
        } catch (Throwable error) {
            Log.e(TAG, "entry tap", error);
            return false;
        }
    }

    /** The mode bar (hidden together with the controls while an effect panel is open). */
    private static boolean modeBarVisible(Activity activity) {
        int id = activity.getResources().getIdentifier("headline_view", "id", "com.oplus.camera");
        View bar = id == 0 ? null : activity.findViewById(id);
        return bar == null || bar.getVisibility() == View.VISIBLE;
    }

    private static Activity activityOf(Context context) {
        while (context instanceof android.content.ContextWrapper) {
            if (context instanceof Activity) return (Activity) context;
            Context base = ((android.content.ContextWrapper) context).getBaseContext();
            if (base == context) break;
            context = base;
        }
        return context instanceof Activity ? (Activity) context : null;
    }

    private static String nameOf(View view) {
        try {
            return view.getId() == View.NO_ID ? null : view.getResources().getResourceEntryName(view.getId());
        } catch (Throwable error) {
            return null;
        }
    }

    /** The hard-coded list of modes that use the normal filter (and its palette): photo mode's, plus 哈苏超清. */
    private static void hookFilterModes(java.util.List<Method> candidates) {
        int hooked = 0;
        for (Method method : candidates) {
            // The statistics helper has the same mode strings; only the filter class's method is meant.
            if (method.getDeclaringClass().getName().startsWith("com.oplus.camera.statistics.")) continue;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (MODE.equals(param.args[0]) && Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)) param.setResult(Boolean.TRUE);
                }
            });
            hooked++;
        }
        if (hooked != 1) throw new IllegalStateException("filter mode list: " + hooked + " candidates");
        Log.i(TAG, "filter modes installed");
    }

    private static void hookPreviewPalette(final Method paletteMode) {
        XposedBridge.hookMethod(paletteMode, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                if (!MODE.equals(param.args[0]) || !Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)) return;
                Boolean answer = paletteConfigured(paletteMode);
                param.setResult(answer);
                if (note("previewPalette=" + answer)) Log.i(TAG, "preview palette gate for highPixel = " + answer);
            }
        });
        Log.i(TAG, "preview palette installed");
    }

    private static boolean note(String value) {
        synchronized (answered) {
            if (answered.contains(value)) return false;
            if (answered.size() >= ANSWER_LOG_LIMIT) return false;
            return answered.add(value);
        }
    }
}
