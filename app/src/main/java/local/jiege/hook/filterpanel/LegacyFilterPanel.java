package local.jiege.hook.filterpanel;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Reflection;
import local.jiege.hook.common.Settings;
import local.jiege.hook.common.Symbols;
import local.jiege.hook.filters.FilterCore;
import local.jiege.hook.filters.FilterChoice;
import local.jiege.hook.filters.FilterChoices;
import local.jiege.hook.filters.FilterEntry;
import local.jiege.hook.filters.FilterScope;
import local.jiege.hook.filters.CameraFilterPresets;
import local.jiege.settings.ModuleSettings;

/**
 * A swipe up (default) or a long press on the right-hand enter button, as set in the settings app
 * (ModuleSettings.FILTER_PANEL_TRIGGER), opens the stock filter strip (the panel tilt-shift mode
 * opens with a tap) where a tap opens the master preset cards or the palette. The tap keeps its
 * stock behaviour.
 *
 * The cards and the palette pages are one stock list, the "style" pages of FilterPresenter
 * (styleMode: master mode, or a mode with the palette): in master mode the presets (custom ones
 * first, then one per visible filter), with the palette the palette's filters. The strip lists
 * these pages and picks one exactly as a swipe of the cards does (the page indicator's message 3:
 * clamp the page, store it, apply its filter, sync the palette, sync the pager), so a page brings
 * its own adjusted parameters, a custom preset its saved ones, a palette filter its remembered
 * palette and soft light values. While the strip scrolls, the selections of one frame are applied
 * once, for the page it ends on.
 *
 * Opening: the long press opens the menu the way tilt-shift mode's entry does, as the beauty menu's
 * filter menu (BeautyUi.openMenu = FaceBeautyUIManager.t(3) -> FaceBeautyBaseMenu -> BaseMode ->
 * FilterPresenter.showMenu), so the menu state, the hidden controls below and closing with a tap on
 * the preview are the camera's own. Master mode has no beauty feature, so no beauty menu: the beauty
 * menu is what hides the controls below (FaceBeautyUIManager.t ends with CameraUIManager.F9 ->
 * CameraControlUI.Wg(true)) and what makes a tap on the preview close the strip (TouchEventManager
 * d8 revokes the effect panel only while EffectPanelUIContainer.isExpanded(), which only the beauty
 * menu answers true; the filter menu neither answers it nor handles the revoke). In master mode the
 * menu shows its strip, the effect panel is told the filter menu expanded (EffectPanelUi.expand:
 * mode bar and entry buttons hidden) and the controls are hidden by Wg(true) after their visibility
 * is recorded. While the strip is open the panel answers isExpanded() true and a revoke hides the
 * strip (FilterMenu.hideAnimated). When the strip ends, the controls that were visible come back
 * through their own setters (main shutter, thumbnail, switch camera, side shutter) and the panel
 * collapses (EffectPanelUi.collapse, mode bar back). Only inside showMenu the palette (FilterPresenter.palette) and
 * the master cards (com.oplus.feature.effect.style.support) answer false, which leaves the strip.
 * The presenter's palette list flag is set while the strip is open, so its items are the style
 * list's filters. With the palette these are the pages; in master mode the items are built from
 * the preset list: a custom preset shows its preset name, a built-in one its filter's item. Every
 * strip build goes through FilterHelper.setImageResourceHorizontal. Names are the cards': catalog
 * filters by their catalog title, 无 as 标准 (FilterPresenter p3).
 *
 * Strip callbacks (FilterStripHost): current page, range check and selection answer for the
 * pages while the strip is open from a long press. The strip ends when its container fades out
 * (BottomEffectContainer.setVisibilityState), or when the camera shows the menu itself (a tap
 * opens the cards or the palette over the strip).
 */
public final class LegacyFilterPanel {
    private static final String TAG = "LegacyFilterPanel";
    private static final String MASTER = "professional";
    /** 哈苏超清's mode name, as the presenter reports it. */
    private static final String MODE = "highPixel";
    private static final String CAPTURE_PARAMS = "com.oplus.camera.feature.capture_params";
    private static final String EFFECT_STYLE = "com.oplus.feature.effect.style.support";
    private static final String FILTER_BEAN = "com.oplus.camera.filter.FilterBean";
    private static final String CAMERA = "com.oplus.camera";
    private static final String CONTAINER = "com.oplus.camera.common.view.BottomEffectContainer";
    private static final Map<Object, WeakReference<Object>> presenters = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, WeakReference<Object>> beautyUis = Collections.synchronizedMap(new WeakHashMap<>());
    private static final String FILTER_MENU = "pref_filter_menu";
    /** The presenter lifecycle dispatcher's "create" step (FeaturePresenter.Q). */
    private static final int CREATE = 30001;
    /** The presenter whose strip is open from a long press, or null. */
    private static volatile Object open;
    private static Object highPixelEntryMode;
    private static final String IMAGE_GATE_OWNER = "legacyFilterPanel.imageGateOwner";
    /**
     * The FilterPresenters built last, held strongly. The camera builds one for a mode it later drops (哈苏超清 gets
     * one from the factory and keeps no reference to it), and a weak reference is gone by the time the entry is
     * tapped - the object itself still works, so the last few are kept.
     */
    private static final java.util.List<Object> lastPresenters = new java.util.ArrayList<>();
    /** The camera id each presenter was built for (its constructor's first argument). */
    private static final Map<Object, Integer> cameraIds =
        Collections.synchronizedMap(new WeakHashMap<Object, Integer>());
    private static boolean openMaster;
    private static FilterChoices masterPages;
    private static boolean savedPaletteList;
    /** True while the long press runs the filter entry's tap. */
    private static boolean opening;
    /** True while FilterPresenter.showMenu runs for the long press. */
    private static boolean stripOnly;
    private static boolean shown;
    /** Things already logged once (presenters per mode, ...). */
    private static final java.util.Set<String> answered = Collections.synchronizedSet(new java.util.HashSet<>());
    private static final int ANSWER_LOG_LIMIT = 96;
    /** Custom preset items of the current strip, named by their preset names. */
    private static final java.util.Set<Object> ownItems = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static int pendingPage = -1;
    /** Uptime of the strip's last draw, 0 until it has drawn once in this process. */
    private static volatile long lastDrawn;

    private LegacyFilterPanel() {}

    public static void installCamera(ClassLoader classLoader) {
        final Symbols symbols = Symbols.get();
        Log.guard(TAG, "instances", () -> trackInstances(symbols));
        Log.guard(TAG, "activity cleanup", LegacyFilterPanel::hookActivityCleanup);
        Log.guard(TAG, "expanded menu", () -> ExpandedFilterMenu.install(symbols));
        Log.guard(TAG, "long press", () -> hookButton(classLoader));
        Log.guard(TAG, "strip only", () -> hookStripOnly(symbols, classLoader));
        Log.guard(TAG, "strip items", () -> hookItems(symbols, classLoader));
        Log.guard(TAG, "strip callbacks", () -> hookStrip(symbols));
        Log.guard(TAG, "menu hide", () -> hookHide(symbols, classLoader));
        Log.guard(TAG, "strip input tone", () -> hookStripTone(classLoader));
        Log.guard(TAG, "strip draw window", () -> hookDrawWindow(symbols, classLoader));
    }

    /** The name of the activity's current mode ("professional" for master, "gr" for Ricoh), or null when unknown. */
    public static String modeName(Activity activity) {
        try {
            Object presenter = of(presenters, activity);
            return presenter == null ? null : (String) Symbols.get().get("FeaturePresenter.modeName", presenter);
        } catch (Throwable error) {
            return null;
        }
    }

    /** True while the activity's current mode is the master mode. */
    public static boolean masterMode(Activity activity) {
        return MASTER.equals(modeName(activity));
    }

    /** FilterPresenter and the beauty menu UI per activity. */
    private static void trackInstances(Symbols symbols) {
        trackByActivity(symbols.cls("FilterPresenter"), presenters);
        trackByActivity(symbols.cls("BeautyUi"), beautyUis);
        // The activity a presenter was built for is not always reachable from its constructor, so the latest one
        // is kept as well: one camera activity at a time, and the mode-entry tap only needs the current presenter.
        XposedBridge.hookAllConstructors(symbols.cls("FilterPresenter"), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                synchronized (lastPresenters) {
                    lastPresenters.remove(param.thisObject);
                    lastPresenters.add(param.thisObject);
                    while (lastPresenters.size() > 3) lastPresenters.remove(0);
                }
                // The create call needs the camera id, which the constructor is given first (int cameraId, ...).
                if (param.args.length > 0 && param.args[0] instanceof Integer) {
                    cameraIds.put(param.thisObject, (Integer) param.args[0]);
                }
                if (note("built=" + param.args[param.args.length - 1])) {
                    Log.i(TAG, "filter presenter built for " + param.args[param.args.length - 1]);
                }
            }
        });
    }

    /**
     * The two or three presenters kept for the mode-entry path hold their camera Activity. Keep that cache alive only
     * while the Activity is alive: after its final destroy, no presenter from it can be selected again.
     */
    private static void hookActivityCleanup() {
        XposedHelpers.findAndHookMethod(Activity.class, "onDestroy", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Activity activity = (Activity) param.thisObject;
                if (!CAMERA.equals(activity.getPackageName())) return;
                presenters.remove(activity);
                beautyUis.remove(activity);
                synchronized (lastPresenters) {
                    lastPresenters.removeIf(presenter -> holdsActivity(
                        presenter, activity, new java.util.IdentityHashMap<>(), 0));
                }
                Object active = open;
                if (active != null && holdsActivity(active, activity, new java.util.IdentityHashMap<>(), 0)) {
                    open = null;
                    highPixelEntryMode = null;
                    masterPages = null;
                    pendingPage = -1;
                }
            }
        });
    }

    /** A bounded graph walk from a presenter to the camera Activity it keeps. */
    private static boolean holdsActivity(Object value, Activity wanted, java.util.IdentityHashMap<Object, Boolean> seen,
                                         int depth) {
        if (value == null || depth > 5 || seen.put(value, Boolean.TRUE) != null) return false;
        if (value == wanted) return true;
        Class<?> type = value.getClass();
        if (type.isPrimitive() || value instanceof String || value instanceof Number || value instanceof Class
            || type.isArray() || value instanceof java.util.Collection || value instanceof Map) return false;
        for (Class<?> owner = type; owner != null && owner != Object.class; owner = owner.getSuperclass()) {
            for (Field field : owner.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                try {
                    field.setAccessible(true);
                    if (holdsActivity(field.get(value), wanted, seen, depth + 1)) return true;
                } catch (Throwable ignored) {
                    // inaccessible vendor internals are not part of the ownership check
                }
            }
        }
        return false;
    }

    private static void trackByActivity(Class<?> type, final Map<Object, WeakReference<Object>> instances) {
        XposedBridge.hookAllConstructors(type, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                // The beauty menu UI gets the application context and its presenter, which holds the activity.
                for (Object arg : param.args) {
                    Activity activity = arg instanceof Context ? activityOf((Context) arg) : null;
                    if (activity == null && arg != null && !(arg instanceof Context)) {
                        try {
                            activity = (Activity) Reflection.findFieldByType(arg, "android.app.Activity");
                        } catch (Throwable ignored) {
                            // not a presenter
                        }
                    }
                    if (activity != null) {
                        instances.put(activity, new WeakReference<>(param.thisObject));
                        return;
                    }
                }
            }
        });
    }

    /**
     * The presenter's create step when the mode registered it too late for its own entry (哈苏超清 gets its filter
     * presenter while the mode is already up, so the lifecycle never ran on it: no menu holder, no filter group, no
     * soft light controller - its own showMenu throws on the last one). The presenter's lifecycle is one dispatcher,
     * {@code Q(int what, Bundle, boolean)}, where 30001 is create; it is called by signature, since the name is
     * obfuscated and the signature is what the app keeps.
     */
    private static void ensureCreated(Symbols symbols, Object presenter) {
        try {
            Object listener = listenerOf(symbols, presenter);
            Log.i(TAG, "entry tap: create check, listener " + (listener != null));
            if (listener != null) return;
            Integer cameraId = cameraIds.get(presenter);
            String made = "";
            outer:
            for (Class<?> type = presenter.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
                for (java.lang.reflect.Method method : type.getDeclaredMethods()) {
                    Class<?>[] types = method.getParameterTypes();
                    if (method.getReturnType() != void.class || types.length != 3
                        || types[0] != int.class || types[1] != android.os.Bundle.class || types[2] != boolean.class) continue;
                    method.setAccessible(true);
                    method.invoke(presenter, CREATE, new android.os.Bundle(), Boolean.FALSE);
                    made = " (" + type.getSimpleName() + "." + method.getName() + ")";
                    break outer;
                }
            }
            Log.i(TAG, "entry tap: presenter created" + made + ", camera " + cameraId + ", listener "
                + (listenerOf(symbols, presenter) != null));
        } catch (Throwable error) {
            Log.e(TAG, "entry tap: presenter create failed at " + frame(error), error);
        }
    }

    /** The presenter's menu listener, which its create step builds and attaches; null until then. */
    private static Object listenerOf(Symbols symbols, Object presenter) {
        try {
            Class<?> listener = symbols.cls("FilterMenuListener");
            for (Class<?> type = presenter.getClass(); type != null; type = type.getSuperclass()) {
                for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                    if (!listener.isAssignableFrom(field.getType())) continue;
                    field.setAccessible(true);
                    Object value = field.get(presenter);
                    if (value != null) return value;
                }
            }
        } catch (Throwable error) {
            // no listener field on this build
        }
        return null;
    }

    /** The first stack frames of an error, for a one line log. */
    private static String frame(Throwable error) {
        StackTraceElement[] trace = error.getStackTrace();
        return (error.getClass().getSimpleName() + ": " + error.getMessage())
            + (trace.length == 0 ? "" : " at " + trace[0]);
    }

    /** The presenter's menu, or null when it has none yet (the holder itself may be missing). */
    private static Object menuOrNull(Symbols symbols, Object presenter) {
        try {
            return menuOf(symbols, presenter);
        } catch (Throwable error) {
            return null;
        }
    }

    /**
     * The filter presenter the mode's feature manager holds (FilterManager.y(activity).r()): the instance the mode
     * itself created and entered with. Null when the mode has no filter feature.
     */
    private static Object cameraPresenter(Activity activity) {
        try {
            Symbols symbols = Symbols.get();
            Object manager = XposedHelpers.callStaticMethod(symbols.cls("FeatureManager"), "y", activity);
            return manager == null ? null : XposedHelpers.callMethod(manager, "r");
        } catch (Throwable error) {
            Log.i(TAG, "entry tap: mode features unreadable (" + error + ")");
            return null;
        }
    }

    /**
     * The presenter built for exactly this mode instance, with its create step run when the camera never ran it:
     * 哈苏超清 gets its filter presenter after the mode is already up, so nothing built its menu, its group or its
     * soft light controller, and its own calls throw on those. Null when the mode has none.
     *
     * <p>The camera builds one filter presenter per process and re-points it at the mode on screen
     * ({@code FeaturePresenter.R(cameraId, modeName)}) when it enters a mode that has the filter feature. Leaving
     * 哈苏超清 points that presenter at the mode entered next, and coming back does not point it here again - the
     * mode's own feature list is the module's doing, not the camera's - so the entry went dead after one round
     * trip. When no presenter is bound to this mode instance, the camera's is pointed here the same way it points
     * it itself, and only then used. Driven by the mode that is on screen, never another mode's.
     */
    static Object readyPresenter(Activity activity, Object mode) {
        Object presenter = matching(of(presenters, activity), mode);
        if (presenter == null) presenter = matching(cameraPresenter(activity), mode);
        Symbols symbols = Symbols.get();
        if (presenter == null) {
            Object shared = cameraPresenter(activity);
            if (shared == null) {
                synchronized (lastPresenters) {
                    shared = lastPresenters.isEmpty() ? null : lastPresenters.get(lastPresenters.size() - 1);
                }
            }
            if (shared == null) return null;
            try {
                Integer cameraId = cameraIds.get(shared);
                if (cameraId == null) cameraId = XposedHelpers.getIntField(shared, "m");
                XposedHelpers.callMethod(shared, "R", cameraId, MODE);
                presenter = shared;
                Log.i(TAG, "row presenter: re-pointed to " + MODE + " (camera " + cameraId + ", was "
                    + symbols.get("FeaturePresenter.modeName", shared) + ")");
            } catch (Throwable error) {
                Log.i(TAG, "row presenter: re-point failed (" + error + ")");
                return null;
            }
        }
        if (listenerOf(symbols, presenter) == null) ensureCreated(symbols, presenter);
        return presenter;
    }

    /** The menu classes whose soft light page switch is already taken over. */
    private static final java.util.Set<Class<?>> softLightPages =
        Collections.synchronizedSet(new java.util.HashSet<Class<?>>());

    /**
     * The menu has two pages: the filter cards and the soft light cards. The mode's own soft light state turns the
     * second one on while the filter entry opens (the presenter applies it as it builds the menu), so the switch is
     * taken over while the filter entry runs: 哈苏超清's filter tap shows the filter page. The mode's own soft light
     * entry does not go through here ({@link #opening} is false), so that entry keeps its own page.
     */
    private static void hookSoftLightPage(Object menu) {
        final Class<?> type = menu.getClass();
        if (!softLightPages.add(type)) return;
        XposedBridge.hookAllMethods(type, "setIsSoftLight", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args.length != 1) return;
                Object presenter = open;
                try {
                    if (presenter != null && note("softLightCall=" + param.args[0])) {
                        Log.i(TAG, "soft light page called with " + param.args[0]);
                    }
                    if (presenter == null || !Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)) return;
                    if (!MODE.equalsIgnoreCase((String) Symbols.get().get("FeaturePresenter.modeName", presenter))) return;
                    if (!Boolean.TRUE.equals(param.args[0])) return;
                    param.args[0] = Boolean.FALSE;
                    if (note("softLightPageOff")) Log.i(TAG, "soft light page: kept off for the filter tap");
                } catch (Throwable ignored) {
                    // leave the call as it is
                }
            }
        });
        // The same for the palette page: this mode answers "palette supported", so the menu would open on the
        // palette instead of the cards. The palette card itself is among the cards, and opens it from there.
        XposedBridge.hookAllMethods(type, "setPaletteMode", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args.length != 1) return;
                Object presenter = open;
                try {
                    if (presenter != null && note("paletteCall=" + param.args[0])) {
                        Log.i(TAG, "palette page called with " + param.args[0]);
                    }
                    if (presenter == null || !Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)) return;
                    if (!MODE.equalsIgnoreCase((String) Symbols.get().get("FeaturePresenter.modeName", presenter))) return;
                    if (!Boolean.TRUE.equals(param.args[0])) return;
                    param.args[0] = Boolean.FALSE;
                    if (note("palettePageOff")) Log.i(TAG, "palette page: kept off for the filter tap");
                } catch (Throwable ignored) {
                    // leave the call as it is
                }
            }
        });
        Log.i(TAG, "soft light page: switch taken over on " + type.getName());
    }

    /** The mode the presenter was built for (its {@code ah.a}), by identity: the same object the button's mode is. */
    private static Object modeOf(Object presenter) {
        try {
            return Reflection.findFieldByType(presenter, "ah.a");
        } catch (Throwable error) {
            return null;
        }
    }

    /** The presenter, when it was built for exactly this mode instance; null otherwise. */
    private static Object matching(Object presenter, Object mode) {
        if (presenter == null || mode == null) return null;
        return modeOf(presenter) == mode ? presenter : null;
    }

    /** 仅放行 PKJ110 相机 7.006.352 的超清短按回调，不补跑 presenter 的进入生命周期。 */
    private static void hookHighPixelImageReady(Symbols symbols, Activity activity, Object presenter) {
        if (activity == null || !local.jiege.hook.common.DeviceProfile.PKJ110.equals(android.os.Build.MODEL)
            || !"cg.v".equals(presenter.getClass().getName()) || answered.contains("highPixelImageHook")) return;
        Log.guard(TAG, "highPixel imageReady", () -> {
            if (!"7.006.352".equals(activity.getPackageManager().getPackageInfo(CAMERA, 0).versionName)) return;
            ClassLoader loader = symbols.loader();
            Class<?> ownerType = symbols.cls("FilterPresenter");
            Class<?> modelType = XposedHelpers.findClass("com.oplus.camera.filter.GLModelParam", loader);
            Class<?> callbackType = XposedHelpers.findClass("cg.v$a", loader);
            Class<?> callbackInterface = XposedHelpers.findClass("com.oplus.camera.filter.FilterHelper$ImageCallback", loader);
            Field gate = ownerType.getDeclaredField("X");
            Field stockCallback = ownerType.getDeclaredField("H1");
            Field owner = callbackType.getDeclaredField("a");
            Method imageReady = callbackType.getDeclaredMethod("imageReady", modelType);
            if (presenter.getClass() != ownerType || !callbackInterface.isAssignableFrom(callbackType)
                || owner.getType() != ownerType || !owner.isSynthetic() || !Modifier.isFinal(owner.getModifiers())
                || stockCallback.getType() != callbackType || Modifier.isStatic(stockCallback.getModifiers())
                || gate.getType() != boolean.class || Modifier.isStatic(gate.getModifiers())
                || imageReady.getReturnType() != void.class || !Modifier.isFinal(imageReady.getModifiers())) return;
            gate.setAccessible(true);
            stockCallback.setAccessible(true);
            owner.setAccessible(true);
            XposedBridge.hookMethod(imageReady, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    Object active = open;
                    Object mode = highPixelEntryMode;
                    if (active == null || mode == null || Looper.myLooper() != Looper.getMainLooper()
                        || owner.get(param.thisObject) != active || stockCallback.get(active) != param.thisObject
                        || modeOf(active) != mode || !Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)
                        || param.args[0] == null || !MODE.equals(XposedHelpers.callMethod(param.args[0], "getCameraModeName"))
                        || !MODE.equals(symbols.get("FeaturePresenter.modeName", active))
                        || Boolean.TRUE.equals(symbols.get("FilterPresenter.softLightMenu", active))) return;
                    boolean wasReady = gate.getBoolean(active);
                    if (note("highPixelImageReady=" + wasReady)) {
                        Log.i(TAG, "highPixel imageReady: X=" + wasReady + ", branch=normal, fromSurface="
                            + XposedHelpers.callMethod(param.args[0], "isFromSurfaceTexture"));
                    }
                    if (wasReady) return;
                    param.setObjectExtra(IMAGE_GATE_OWNER, active);
                    gate.setBoolean(active, true);
                }

                @Override protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    Object active = param.getObjectExtra(IMAGE_GATE_OWNER);
                    if (active != null) gate.setBoolean(active, false);
                }
            });
            note("highPixelImageHook");
            Log.guard(TAG, "highPixel renderer observation", () -> {
                Class<?> horizontal = XposedHelpers.findClass("com.oplus.camera.filter.GLProducerRender2DHorizontal", loader);
                XposedHelpers.findAndHookMethod(horizontal, "createTextures", modelType, boolean.class, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        Object active = open;
                        // The renderer builds its textures on the first frame after the panel shows; the model the
                        // presenter pushed before that never reaches it, so the first tap shows the empty page. The
                        // reload below is what fills the strip on that first tap.
                        if (active != null && highPixelEntryMode != null && lastDrawn == 0 && note("rendererRetry")) {
                            final Object retry = active;
                            main.post(() -> {
                                if (open != retry) return;
                                try {
                                    Symbols.get().call("FilterPresenter.reloadStrip", retry);
                                    Log.i(TAG, "renderer ready: strip reloaded before the first draw");
                                } catch (Throwable error) {
                                    Log.e(TAG, "renderer reload", error);
                                }
                            });
                        }
                        if (active == null || highPixelEntryMode == null || answered.contains("highPixelRenderer")) return;
                        try {
                            Object strip = symbols.get("FilterMenu.strip", menuOf(symbols, active));
                            Object model = param.args[0];
                            if (param.thisObject != Reflection.findFieldByType(strip, horizontal.getName())
                                || !MODE.equals(XposedHelpers.callMethod(model, "getCameraModeName"))) return;
                            if (note("highPixelRenderer")) {
                                Log.i(TAG, "highPixel renderer: model=" + (model == XposedHelpers.getObjectField(param.thisObject, "mGLModelParam"))
                                    + ", surfaceChanged=" + XposedHelpers.getBooleanField(param.thisObject, "mbSurfaceChanged")
                                    + ", texture=" + (XposedHelpers.getObjectField(param.thisObject, "mFilterTexture") != null)
                                    + ", failed=" + param.hasThrowable());
                            }
                        } catch (Throwable error) {
                            if (note("highPixelRendererError")) Log.e(TAG, "highPixel renderer observation", error);
                        }
                    }
                });
            });
        });
    }

    /** The list source of the presenter's strip: the stock normal-filter builder, next to the soft light one. */
    private static boolean listSourceHooked;

    /**
     * The presenter fills its strip from one of two stock lists, picked by its own soft light flag: the soft light
     * list (无/柔美/朦胧) or the normal filters. 哈苏超清's presenter carries the soft light flag, so the strip would
     * show that list. Its own soft light entry keeps that path; the filter tap asks for the normal list here, with
     * the very same call the camera makes for photo mode (same camera, context and mode), so the beans, their mType
     * and the filter index all come from the one place.
     */
    private static void hookListSource(final Symbols symbols, Object presenter) {
        if (listSourceHooked) return;
        Class<?> groups = null;
        java.lang.reflect.Field holder = null;
        for (Class<?> type = presenter.getClass(); type != null && type != Object.class && groups == null; type = type.getSuperclass()) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                if (hasStatic(field.getType(), "q", int.class, Context.class, String.class, boolean.class)) {
                    groups = field.getType();
                    holder = field;
                    break;
                }
            }
        }
        if (groups == null) {
            Log.i(TAG, "list source: not found on " + presenter.getClass().getName());
            return;
        }
        listSourceHooked = true;
        final Class<?> cls = groups;
        final java.lang.reflect.Field source = holder;
        source.setAccessible(true);
        XposedBridge.hookAllMethods(cls, "q", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                Object presenter = open;
                if (presenter == null) return;
                try {
                    String name = (String) symbols.get("FeaturePresenter.modeName", presenter);
                    if (!MODE.equalsIgnoreCase(name)) return;
                    if (!Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)) {
                        Log.i(TAG, "list source: soft light branch kept (feature off)");
                        return;
                    }
                    Object mode = modeOf(presenter);
                    Object lists = mode == null ? null : source.get(presenter);
                    if (lists == null) return;
                    Object list = XposedHelpers.callMethod(lists, "k",
                        param.args[0], param.args[1], mode, param.args[2], param.args[3]);
                    param.setResult(list);
                    if (note("filterList")) Log.i(TAG, "list source: normal filters -> " + typesOf(list));
                } catch (Throwable error) {
                    Log.e(TAG, "list source", error);
                }
            }
        });
        Log.i(TAG, "list source: hooked on " + cls.getName() + " via " + source.getName());
    }

    /** True when the class declares that static method. */
    private static boolean hasStatic(Class<?> type, String name, Class<?>... params) {
        for (java.lang.reflect.Method method : type.getDeclaredMethods()) {
            if (!java.lang.reflect.Modifier.isStatic(method.getModifiers())) continue;
            if (!method.getName().equals(name) || !java.util.Arrays.equals(method.getParameterTypes(), params)) continue;
            return true;
        }
        return false;
    }

    /** The mType of the first beans of a filter list, for the log. */
    private static String typesOf(Object list) {
        if (!(list instanceof List)) return String.valueOf(list);
        List<?> beans = (List<?>) list;
        StringBuilder line = new StringBuilder(beans.size() + " beans:");
        for (int i = 0; i < Math.min(8, beans.size()); i++) {
            try {
                line.append(' ').append(XposedHelpers.getObjectField(beans.get(i), "mType"));
            } catch (Throwable error) {
                line.append(" ?");
            }
        }
        return line.toString();
    }

    private static Object of(Map<Object, WeakReference<Object>> instances, Activity activity) {        WeakReference<Object> reference = activity == null ? null : instances.get(activity);
        return reference == null ? null : reference.get();
    }

    private static void hookButton(ClassLoader classLoader) {
        XposedHelpers.findAndHookMethod("com.oplus.camera.ui.effectcontainer.MenuRightButton", classLoader, "onAttachedToWindow", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                View button = (View) param.thisObject;
                if (button.getId() == View.NO_ID
                        || !"camera_menu_right_enter_button".equals(button.getResources().getResourceEntryName(button.getId()))) return;
                button.setOnLongClickListener(view -> trigger() == ModuleSettings.FILTER_PANEL_LONG_PRESS && open(view));
                button.setOnTouchListener(new SwipeUp());
            }
        });
    }

    /** How the strip is opened (ModuleSettings.FILTER_PANEL_TRIGGER). */
    private static int trigger() {
        return Settings.getInt(ModuleSettings.FILTER_PANEL_TRIGGER);
    }

    /** Swipe distance that opens the strip, in dp. */
    private static final float SWIPE_UP_DP = 24f;

    /**
     * A swipe toward the top of the phone along its long side, whatever way the screen is turned,
     * opens the strip. The button then gets a cancel, so neither its tap nor its long press
     * follows; touches that do not swipe that way reach the button unchanged.
     */
    private static final class SwipeUp implements View.OnTouchListener {
        private float downX, downY;
        private boolean opened;

        @Override public boolean onTouch(View button, android.view.MotionEvent event) {
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    downX = event.getRawX();
                    downY = event.getRawY();
                    opened = false;
                    return false;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (opened) return true;
                    if (towardTop(button, event.getRawX() - downX, event.getRawY() - downY) < SWIPE_UP_DP * button.getResources().getDisplayMetrics().density) return false;
                    if (trigger() != ModuleSettings.FILTER_PANEL_SWIPE_UP || !open(button)) return false;
                    opened = true;
                    android.view.MotionEvent cancel = android.view.MotionEvent.obtain(event);
                    cancel.setAction(android.view.MotionEvent.ACTION_CANCEL);
                    button.onTouchEvent(cancel);
                    cancel.recycle();
                    return true;
                case android.view.MotionEvent.ACTION_UP:
                    return opened;
                default:
                    return opened;
            }
        }

        /** The movement toward the phone's top edge (its natural orientation), from a screen movement. */
        private static float towardTop(View button, float dx, float dy) {
            android.view.Display display = button.getDisplay();
            switch (display == null ? android.view.Surface.ROTATION_0 : display.getRotation()) {
                case android.view.Surface.ROTATION_90: return -dx;
                case android.view.Surface.ROTATION_180: return dy;
                case android.view.Surface.ROTATION_270: return dx;
                default: return -dy;
            }
        }
    }

    /**
     * Open the filter cards for the mode whose button was tapped. Only a presenter built for that very mode is
     * taken: the button is one object shared by every mode, and the presenters left behind by the mode before it
     * answer their own mode name for a while - opening one of those shows another mode's filters (or its soft light
     * list) in this mode.
     */
    public static boolean openEntry(View button, Object mode) {
        final long tapped = android.os.SystemClock.uptimeMillis();
        try {
            Activity activity = activityOf(button.getContext());
            String source = "of this activity";
            Object found = matching(of(presenters, activity), mode);
            if (found == null) {
                // The camera's own lookup: the mode's feature manager keeps its presenters by feature name, and the
                // filter one is what the mode entered with (the constructor may not have been seen by the map above).
                found = matching(cameraPresenter(activity), mode);
                source = "from the mode's features";
            }
            final Object presenter = found;
            if (presenter == null) {
                Log.i(TAG, "entry tap: no presenter built for " + (mode == null ? "?" : mode.getClass().getName()));
                return false;
            }
            Symbols symbols = Symbols.get();
            Log.i(TAG, "entry tap: presenter " + source + ", mode "
                + symbols.get("FeaturePresenter.modeName", presenter));
            ensureCreated(symbols, presenter);
            final long created = android.os.SystemClock.uptimeMillis();
            Log.i(TAG, "entry tap: create took " + (created - tapped) + " ms");
            final Object menu = menuOrNull(symbols, presenter);
            if (menu == null || listenerOf(symbols, presenter) == null) {
                // Without its create step the presenter has no menu to show, and its own showMenu would throw.
                Log.i(TAG, "entry tap: no menu to show");
                return false;
            }
            if (!Boolean.TRUE.equals(symbols.call("FilterPresenter.styleMode", presenter))) {
                Log.i(TAG, "entry tap: no style list in this mode");
                return false;
            }
            // The mode builds no beauty menu, which is what the long press opens the strip through. The strip
            // itself is the presenter's own menu - the same one photo mode's entry opens: its cards are the
            // filters, the palette among them. paletteList stays off so the cards are the plain filter list.
            if (open == null) savedPaletteList = (Boolean) symbols.get("FilterPresenter.paletteList", presenter);
            hookHighPixelImageReady(symbols, activity, presenter);
            highPixelEntryMode = mode;
            open = presenter;
            openMaster = false;
            masterPages = null;
            symbols.set("FilterPresenter.paletteList", presenter, Boolean.FALSE);
            // The presenter's soft light flag decides both the list source and the page; the filter tap wants neither.
            symbols.set("FilterPresenter.softLightMenu", presenter, Boolean.FALSE);
            try {
                XposedHelpers.callMethod(menu, "setIsSoftLight", Boolean.FALSE);
            } catch (Throwable error) {
                Log.i(TAG, "entry tap: soft light page " + error);
            }
            Log.i(TAG, "entry tap: soft light " + symbols.get("FilterPresenter.softLightMenu", presenter)
                + ", group " + symbols.call("FilterPresenter.groupIndex", presenter));
            // The menu carries both the filter cards and the soft light ones. 哈苏超清's own entry leaves it on the
            // soft light page (无/柔美/朦胧); the presenter's list source is put on the filter branch in
            // hookListSource, so the cards here are the filters.
            hookSoftLightPage(menu);
            shown = false;
            opening = true;
            try {
                hookListSource(symbols, presenter);
                final long showing = android.os.SystemClock.uptimeMillis();
                symbols.call("FilterPresenter.showMenu", presenter, Boolean.TRUE);
                final long shownAt = android.os.SystemClock.uptimeMillis();
                Log.i(TAG, "entry tap: showMenu took " + (shownAt - showing) + " ms");
                // The menu was just built (or rebuilt on demand) and its strip has nothing in it yet; the presenter's
                // own reload fills it - through the list source above, which is where the filter branch is taken.
                symbols.call("FilterPresenter.reloadStrip", presenter);
                Log.i(TAG, "entry tap: reloadStrip took " + (android.os.SystemClock.uptimeMillis() - shownAt) + " ms");
            } finally {
                opening = false;
            }
            if (!shown) {
                // The presenter's menu did not take (no beauty path in this mode): draw it here.
                XposedHelpers.callMethod(menu, "setPaletteMode", Boolean.FALSE);
                symbols.call("FilterMenu.show", menu, "common", Boolean.TRUE);
                symbols.call("FilterPresenter.reloadStrip", presenter);
                shown = true;
            }
            ExpandedFilterMenu.expand(symbols, activity, FILTER_MENU, () -> hideStrip(symbols, presenter));
            shown = true;
            scheduleFirstDraw(symbols, presenter);
            button.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            Log.i(TAG, "entry tap: total " + (android.os.SystemClock.uptimeMillis() - tapped) + " ms");
            Log.i(TAG, "strip opened from the entry tap (" + symbols.call("FilterPresenter.styleCount", presenter)
                + " filters, current " + currentPage(symbols, presenter) + ")");
            return true;
        } catch (Throwable error) {
            Log.e(TAG, "entry tap failed", error);
            return false;
        }
    }

    /**
     * The strip's GL surface comes up a few frames after the panel shows. On a cold camera the presenter's own model
     * push lands before that, so the first tap leaves the page empty and the cards only appear on the next tap. Reload
     * the strip once the surface has had time to come up, unless the strip has drawn by then. Two tries: the first
     * lands right after the panel animation, the second covers a slower cold start.
     */
    private static void scheduleFirstDraw(final Symbols symbols, final Object presenter) {
        Runnable retry = new Runnable() {
            @Override public void run() {
                if (open != presenter || lastDrawn != 0) return;
                try {
                    symbols.call("FilterPresenter.reloadStrip", presenter);
                    Log.i(TAG, "first open: strip reloaded after the panel came up");
                } catch (Throwable error) {
                    Log.e(TAG, "first open reload", error);
                }
            }
        };
        main.postDelayed(retry, 500);
        main.postDelayed(retry, 1500);
    }

    private static boolean open(View button) {
        try {
            Activity activity = activityOf(button.getContext());
            Object presenter = of(presenters, activity);
            Object beautyUi = of(beautyUis, activity);
            Object effectPanel = ExpandedFilterMenu.effectPanel(activity);
            if (presenter == null) {
                Log.i(TAG, "no filter presenter for " + (activity == null ? "?" : activity.getClass().getSimpleName()));
                return false;
            }
            Symbols symbols = Symbols.get();
            boolean master = MASTER.equals(symbols.get("FeaturePresenter.modeName", presenter));
            // The beauty menu object of an earlier mode may outlive that mode: the path follows the mode.
            if (master) beautyUi = null;
            if (master ? effectPanel == null : beautyUi == null) {
                Log.i(TAG, "long press ignored: " + (master ? "effect panel" : "beauty menu") + " unknown");
                return false;
            }
            if (master && CameraFilterPresets.visibleCount() <= 0) return false;
            if (!master && !Boolean.TRUE.equals(symbols.call("FilterPresenter.palette", presenter))) {
                Log.i(TAG, "entry tap: palette off in this mode");
                return false;
            }
            if (!Boolean.TRUE.equals(symbols.call("FilterPresenter.styleMode", presenter))) {
                Log.i(TAG, "entry tap: no style list in this mode");
                return false;
            }
            if (!show(symbols, activity, presenter, beautyUi, master)) return false;
            button.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            return true;
        } catch (Throwable error) {
            Log.e(TAG, "long press failed", error);
            return false;
        }
    }

    private static boolean show(Symbols symbols, Activity activity, Object presenter, Object beautyUi, boolean master) throws Throwable {
        if (open == null) savedPaletteList = (Boolean) symbols.get("FilterPresenter.paletteList", presenter);
        highPixelEntryMode = null;
        open = presenter;
        openMaster = master;
        masterPages = null;
        symbols.set("FilterPresenter.paletteList", presenter, Boolean.TRUE);
        shown = false;
        opening = true;
        try {
            if (!master) {
                // the filter entry's tap past its beauty checks: menu type 3, animated
                symbols.call("BeautyUi.openMenu", beautyUi, 3, Boolean.TRUE, Boolean.TRUE, Boolean.FALSE);
            } else {
                // master mode has no beauty menu: the strip, then the effect panel's own expand
                Object menu = menuOf(symbols, presenter);
                XposedHelpers.callMethod(menu, "setPaletteMode", Boolean.FALSE);
                symbols.call("FilterMenu.show", menu, "common", Boolean.TRUE);
                symbols.call("FilterPresenter.reloadStrip", presenter);
                ExpandedFilterMenu.expand(symbols, activity, FILTER_MENU, () -> hideStrip(symbols, presenter));
                shown = true;
            }
        } finally {
            opening = false;
        }
        if (!shown) {
            close(menuOf(symbols, presenter));
            Log.i(TAG, "strip not opened, the filter entry refused");
            return false;
        }
        Log.i(TAG, "strip opened (" + (master ? "master presets" : "palette filters") + ", "
            + symbols.call("FilterPresenter.styleCount", presenter) + " pages, current " + currentPage(symbols, presenter) + ")");
        return true;
    }

    /** Inside showMenu for the long press, neither the palette nor the master cards take the menu. */
    private static void hookStripOnly(Symbols symbols, ClassLoader classLoader) {
        XposedBridge.hookMethod(symbols.method("FilterPresenter.showMenu"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (opening && param.thisObject == open) stripOnly = true;
            }

            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!stripOnly) return;
                stripOnly = false;
                shown = !param.hasThrowable();
            }
        });
        XposedBridge.hookMethod(symbols.method("FilterPresenter.palette"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (stripOnly) param.setResult(Boolean.FALSE);
            }
        });
        XposedHelpers.findAndHookMethod("com.oplus.camera.configure.CameraConfig", classLoader, "getConfigBooleanValue", String.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (stripOnly && EFFECT_STYLE.equals(param.args[0])) param.setResult(Boolean.FALSE);
            }
        });
    }

    /**
     * The strip's items are drawn from the preview stream. In master mode that stream is the HDR
     * frame before the master look, so the items came out grey and every one took the menu SDK's
     * HDR path (MeisheFilterSdk.isHdrTexture) each frame. As the camera does for XPAN
     * (FilterPresenter's ImageCallback), the strip model asks for the basic tone conversion
     * (FilterMenuCanvas2D: the mode's basic tone LUT into a 2D texture) before the items are drawn.
     * GLModelParam is made only by the strip builds (FilterHelper.setImageResource*), before
     * imageReady hands it to the GL thread.
     */
    private static void hookStripTone(ClassLoader classLoader) {
        XposedBridge.hookAllConstructors(XposedHelpers.findClass("com.oplus.camera.filter.GLModelParam", classLoader), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (open != null && openMaster) XposedHelpers.callMethod(param.thisObject, "setNeedBasicToneConvert", Boolean.TRUE);
            }
        });
    }

    /** Items drawn on each side of the centre item while the long-press strip is open. */
    private static final int DRAWN_AROUND_CENTRE = 4;

    /**
     * The menu SDK draws every strip item on every preview frame; with the long-press strip's 52
     * pages that cost the preview a third of its frames in master mode. The renderer can draw just
     * an index range (MeisheRender.drawFiltersFrame start / end; -1, -1 draws all) and the SDK
     * fills it from its own window (MeisheFilterSdk.mFilterItemDrawCount), but that window finds
     * the centre item along rect.top while this strip lays its items out along x with one top, so
     * it would stay at the first items. While the long-press strip is open the range is the items
     * around the one at the strip's scroll position (FilterStrip.indexAt of the position passed to
     * the SDK's draw). The list itself stays whole: the renderer keys its per-item caches and the
     * corner radius on it, and redraws everything whenever its content changes.
     */
    private static void hookDrawWindow(final Symbols symbols, ClassLoader classLoader) {
        final int[] window = new int[2];
        final ThreadLocal<int[]> pending = new ThreadLocal<>();
        XposedBridge.hookAllMethods(XposedHelpers.findClass("com.oplus.ocs.camera.ipusdk.processunit.filter.vendorsdk.meicam.MeisheFilterSdk", classLoader),
            "drawFiltersFrame", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    Object presenter = open;
                    if (presenter == null || param.args.length < 5 || !(param.args[0] instanceof List) || !(param.args[4] instanceof Float)) return;
                    lastDrawn = android.os.SystemClock.uptimeMillis();
                    try {
                        int size = ((List<?>) param.args[0]).size();
                        if (note("drawWindow")) Log.i(TAG, "strip draw window called, " + size + " items");
                        if (size <= 2 * DRAWN_AROUND_CENTRE + 1) return;
                        Object strip = symbols.get("FilterMenu.strip", menuOf(symbols, presenter));
                        int centre = Math.max(0, Math.min(size - 1, (Integer) symbols.call("FilterStrip.indexAt", strip, param.args[4])));
                        window[0] = Math.max(0, centre - DRAWN_AROUND_CENTRE);
                        window[1] = Math.min(size - 1, centre + DRAWN_AROUND_CENTRE);
                        pending.set(window);
                    } catch (Throwable error) {
                        Log.e(TAG, "strip draw window failed", error);
                    }
                }

                @Override protected void afterHookedMethod(MethodHookParam param) {
                    pending.remove();
                }
            });
        for (java.lang.reflect.Method method : XposedHelpers.findClass("com.meicam.effect.oppo.MeisheRender", classLoader).getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            // drawFiltersFrame(items, in, out, width, height, padding, start, end, is2d); the 8-argument one calls it
            if (!"drawFiltersFrame".equals(method.getName()) || types.length != 9) continue;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    int[] range = pending.get();
                    if (range == null) return;
                    param.args[6] = range[0];
                    param.args[7] = range[1];
                }
            });
        }
    }

    /** A revoke (a tap on the preview) hides the strip as a tap above the menu does. */
    private static void hideStrip(Symbols symbols, Object presenter) {
        try {
            symbols.call("FilterMenu.hideAnimated", menuOf(symbols, presenter), Boolean.TRUE);
        } catch (Throwable error) {
            Log.e(TAG, "strip revoke failed", error);
        }
    }

    private static Object menuOf(Symbols symbols, Object presenter) throws Throwable {
        return symbols.call("FilterMenuHolder.menu", symbols.get("FilterPresenter.menus", presenter));
    }

    /** Ends with the strip's container fading out (every hide: the presenter's, a tap on the preview, ...). */
    private static void hookHide(Symbols symbols, ClassLoader classLoader) {
        XposedHelpers.findAndHookMethod(CONTAINER, classLoader, "setVisibilityState", XposedHelpers.findClass(CONTAINER + "$VisibilityState", classLoader), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Object presenter = open;
                if (presenter == null || opening) return;
                String state = String.valueOf(param.args[0]);
                if (!"FADING_OUT".equals(state) && !"HIDDEN".equals(state)) return;
                try {
                    Object menu = menuOf(Symbols.get(), presenter);
                    if (Reflection.findFieldByType(menu, CONTAINER) == param.thisObject) close(menu);
                } catch (Throwable error) {
                    Log.e(TAG, "strip close check failed", error);
                }
            }
        });
        XposedBridge.hookMethod(symbols.method("FilterMenu.show"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (!opening) close(param.thisObject);
            }
        });
    }

    private static void close(Object menu) {
        Object presenter = open;
        if (presenter == null) return;
        try {
            if (menuOf(Symbols.get(), presenter) != menu) return;
            Symbols.get().set("FilterPresenter.paletteList", presenter, savedPaletteList);
        } catch (Throwable error) {
            Log.e(TAG, "strip close failed", error);
        }
        highPixelEntryMode = null;
        open = null;
        masterPages = null;
        pendingPage = -1;
        ownItems.clear();
        ExpandedFilterMenu.collapse(Symbols.get());
        Log.i(TAG, "strip closed");
    }

    /**
     * The strip's renderer redraws its name texture only when the current item changes
     * (FilterNameMarquee.updateMarqueeParams), so names of the list it showed before would stay.
     */
    private static void forgetNames(Symbols symbols, Object presenter) throws Throwable {
        Object strip = symbols.get("FilterMenu.strip", menuOf(symbols, presenter));
        Object renderer = Reflection.findFieldByType(strip, "com.oplus.camera.filter.GLProducerRender2DHorizontal");
        Object marquee = renderer == null ? null : XposedHelpers.getObjectField(renderer, "mFilterNameMarquee");
        if (marquee != null) XposedHelpers.setIntField(marquee, "mCurFilterIndex", -1);
    }

    /** The strip items: one per page. */
    private static void hookItems(final Symbols symbols, ClassLoader classLoader) {
        XposedBridge.hookAllMethods(XposedHelpers.findClass("com.oplus.camera.filter.FilterHelper", classLoader), "setImageResourceHorizontal", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                Object presenter = open;
                if (presenter == null) return;
                try {
                    forgetNames(symbols, presenter);
                    int listArg = -1;
                    for (int i = 0; i < param.args.length; i++) {
                        if (param.args[i] instanceof List) { listArg = i; break; }
                    }
                    if (listArg < 0 || !(param.args[2] instanceof Integer)) return;
                    List<?> items = (List<?>) param.args[listArg];
                    ArrayList<Object> pages;
                    if (openMaster) {
                        pages = presetItems(symbols, presenter, items, classLoader);
                        // the stock list arrives reversed where the strip runs right to left
                        if (Boolean.TRUE.equals(param.args[listArg - 1])) Collections.reverse(pages);
                    } else {
                        pages = new ArrayList<>(items);
                    }
                    cardNames(pages, openMaster ? FilterScope.MASTER : FilterScope.NORMAL, (android.content.res.Resources) param.args[0], classLoader);
                    if (note("stripItems")) {
                        StringBuilder line = new StringBuilder("strip items (" + pages.size() + "):");
                        for (int i = 0; i < Math.min(6, pages.size()); i++) line.append(' ').append(pages.get(i));
                        Log.i(TAG, line.toString());
                    }
                    if (pages.size() < 12 && note("stripWho")) {
                        StringBuilder who = new StringBuilder("strip caller:");
                        StackTraceElement[] frames = new Throwable().getStackTrace();
                        for (int i = 1; i < Math.min(8, frames.length); i++) who.append(' ').append(frames[i].getClassName()).append('.').append(frames[i].getMethodName());
                        Log.i(TAG, who.toString());
                    }
                    param.args[listArg] = pages;
                    param.args[2] = currentPage(symbols, presenter);
                } catch (Throwable error) {
                    Log.e(TAG, "strip items failed", error);
                }
            }
        });
    }

    /** One item per preset page: custom presets by preset name, built-in ones as the filter's strip item. */
    private static ArrayList<Object> presetItems(Symbols symbols, Object presenter, List<?> filterItems, ClassLoader classLoader) throws Throwable {
        ownItems.clear();
        int total = (Integer) symbols.call("FilterPresenter.styleCount", presenter);
        masterPages = CameraFilterPresets.choices(total);
        Map<String, Object> byType = new HashMap<>();
        for (Object item : filterItems) byType.put((String) XposedHelpers.getObjectField(item, "mType"), item);
        ArrayList<Object> pages = new ArrayList<>(total);
        for (FilterChoice choice : masterPages.entries()) {
            String type = choice.filterType;
            Object item = byType.get(type);
            String name = choice.kind == FilterChoice.Kind.CUSTOM ? choice.title : null;
            if (name != null) {
                item = item(classLoader, type, name);
                ownItems.add(item);
            } else if (item == null) {
                item = item(classLoader, type, type);
            }
            pages.add(item);
        }
        return pages;
    }

    /**
     * The names the cards show: a catalog filter's title, 标准 (effect_style_standard) for 无
     * (camera_filter_none). Renamed items are copies; custom preset names are kept.
     */
    private static void cardNames(List<Object> items, FilterScope scope, android.content.res.Resources resources, ClassLoader classLoader) throws Throwable {
        int none = resources.getIdentifier("camera_filter_none", "string", CAMERA);
        int standard = resources.getIdentifier("effect_style_standard", "string", CAMERA);
        String noneName = none == 0 ? null : resources.getString(none);
        for (int i = 0; i < items.size(); i++) {
            Object item = items.get(i);
            if (ownItems.contains(item)) continue;
            String type = (String) XposedHelpers.getObjectField(item, "mType");
            FilterEntry entry = type == null ? null : FilterCore.get(scope).find(type);
            String name = entry != null && entry.title != null ? entry.title
                : standard != 0 && noneName != null && noneName.equals(XposedHelpers.getObjectField(item, "mName")) ? resources.getString(standard) : null;
            if (name != null) items.set(i, item(classLoader, type, name));
        }
    }

    private static Object item(ClassLoader classLoader, String type, Object name) throws Throwable {
        Object item = XposedHelpers.findClass(FILTER_BEAN, classLoader).getDeclaredConstructor().newInstance();
        XposedHelpers.setObjectField(item, "mType", type);
        XposedHelpers.setObjectField(item, "mName", name);
        return item;
    }

    private static void hookStrip(final Symbols symbols) {
        XposedBridge.hookMethod(symbols.method("FilterStripHost.current"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                Object presenter = open;
                if (presenter != null) param.setResult(pendingPage >= 0 ? pendingPage : currentPage(symbols, presenter));
            }
        });
        XposedBridge.hookMethod(symbols.method("FilterStripHost.inRange"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                Object presenter = open;
                if (presenter == null) return;
                int page = (Integer) param.args[0];
                param.setResult(page >= 0 && page < (Integer) symbols.call("FilterPresenter.styleCount", presenter));
            }
        });
        XposedBridge.hookMethod(symbols.method("FilterStripHost.select"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                final Object presenter = open;
                if (presenter == null) return;
                param.setResult(null);
                boolean posted = pendingPage >= 0;
                pendingPage = (Integer) param.args[0];
                if (posted) return;
                main.post(() -> {
                    int page = pendingPage;
                    pendingPage = -1;
                    if (page < 0 || open != presenter) return;
                    try {
                        selectPage(symbols, presenter, page);
                    } catch (Throwable error) {
                        Log.e(TAG, "page selection failed", error);
                    }
                });
            }
        });
    }

    /** The current page; read with the palette answering as it is (styleCurrent asks it). */
    private static int currentPage(Symbols symbols, Object presenter) throws Throwable {
        boolean forced = stripOnly;
        stripOnly = false;
        try {
            int cameraIndex = (Integer) symbols.call("FilterPresenter.styleCurrent", presenter);
            // A hidden custom preset has no page; the strip then starts at 标准.
            return openMaster && masterPages != null ? Math.max(0, masterPages.pageOf(cameraIndex)) : cameraIndex;
        } finally {
            stripOnly = forced;
        }
    }

    /** The page indicator's selection (EffectStylePageIndicator, message 3), for one page. */
    private static void selectPage(Symbols symbols, Object presenter, int page) throws Throwable {
        if (!Boolean.TRUE.equals(symbols.call("FilterPresenter.styleMode", presenter))) return;
        if (Boolean.TRUE.equals(query(symbols, presenter, "isEffectMenuSeekBarOpen", Boolean.FALSE))) {
            Log.i(TAG, "page " + page + " not selected, adjustment bar open");
            return;
        }
        int total = (Integer) symbols.call("FilterPresenter.styleCount", presenter);
        int cameraIndex = openMaster && masterPages != null ? masterPages.at(page).cameraIndex : page;
        if (!Boolean.TRUE.equals(symbols.call("FilterPresenter.clampStyle", presenter, cameraIndex, total))) return;
        Object request = symbols.call("FilterPresenter.previewRequest", presenter);
        XposedHelpers.callMethod(request, "beginPresetSwitch");
        int target = (Integer) symbols.get("FilterPresenter.styleTarget", presenter);
        symbols.call("FilterPresenter.storeStyle", presenter, target);
        symbols.call("FilterPresenter.applyFilter", presenter, symbols.call("FilterPresenter.styleFilter", presenter));
        symbols.call("FilterPresenter.syncPalette", presenter);
        query(symbols, presenter, "onFilterScrolling", Boolean.FALSE);
        XposedHelpers.callMethod(request, "markPresetSwitchReady");
        symbols.call("StylePager.sync", symbols.get("FilterPresenter.pager", presenter), 1, target, total, Boolean.TRUE);
    }

    private static final Map<String, Object> keys = new HashMap<>();

    /** FeaturePresenter.feature on the capture parameter feature with the key of that name. */
    private static Object query(Symbols symbols, Object presenter, String keyName, Object fallback) throws Throwable {
        return symbols.call("FeaturePresenter.feature", presenter, CAPTURE_PARAMS, key(symbols, keyName), fallback);
    }

    private static Object key(Symbols symbols, String name) throws Throwable {
        synchronized (keys) {
            Object key = keys.get(name);
            if (key == null) {
                key = Reflection.findFeatureKey(symbols.cls("FeatureKeys"), symbols.cls("FeatureKey"), name);
                keys.put(name, key);
            }
            return key;
        }
    }

    /** One-time diagnostics must not become an unbounded process-lifetime string cache. */
    private static boolean note(String value) {
        synchronized (answered) {
            if (answered.contains(value)) return false;
            if (answered.size() >= ANSWER_LOG_LIMIT) return false;
            return answered.add(value);
        }
    }

    private static Activity activityOf(Context context) {
        return ExpandedFilterMenu.activityOf(context);
    }
}
