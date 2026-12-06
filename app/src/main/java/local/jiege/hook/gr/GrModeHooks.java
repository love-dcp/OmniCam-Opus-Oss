package local.jiege.hook.gr;

import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.Method;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Reflection;
import local.jiege.hook.common.SuperCall;
import local.jiege.hook.common.Symbols;
import local.jiege.hook.softlight.StockSoftLight;

/**
 * GR port: makes the realme GR mode (app GrMode, SDK GRCapMode) run on PMA110.
 *
 * PMA110's camera ships the GR mode classes but not a working GR pipeline. The GR mode is run as
 * the professional (master) mode underneath: app and SDK methods that the GR classes lack or get
 * wrong are delegated to the professional implementations, and the UI is adjusted for GR.
 * App classes and members are symbols (assets/symbols.json); the SDK keeps its names.
 */
final class GrModeHooks {
    private static final String TAG = "RicohGrPort";
    private static final String STYLE_FEATURE = "com.oplus.feature.effect.style.support";
    private static final String SOFT_LIGHT_MENU = "pref_soft_light_menu_switch";
    private static final String SOFT_LIGHT_FUNCTION = "pref_soft_light_process_key";

    private GrModeHooks() {}

    static void install(ClassLoader classLoader) throws Throwable {
        Symbols symbols = Symbols.get();
        SuperCall.verify();
        hookModeEntry(symbols);
        hookAppModeInheritance(symbols);
        hookSdkModeInheritance(classLoader);
        GrState.init(symbols);
        Log.guard(TAG, "GR entrance buttons", () -> hookEntranceButtons(symbols, classLoader));
        Log.guard(TAG, "GR effect branch", () -> hookMasterEffectBranch(symbols));
        Log.guard(TAG, "GR effect panel lifecycle", () -> hookEffectPanelLifecycle(symbols));
        Log.guard(TAG, "Pro bar mode switch", () -> hookProBarSwitch(symbols));
        Log.guard(TAG, "master effect entry", () -> GrMasterEffectEntry.install(symbols));
        Log.guard(TAG, "GR style feature", () -> hookStyleFeature(classLoader));
        Log.guard(TAG, "GR mode arrangement", () -> GrModeArrange.install(symbols));
        Log.guard(TAG, "GR soft light lists", () -> StockSoftLight.installLists(symbols, "gr", "professional", () -> true));
        Log.guard(TAG, "GR soft light capture", () -> StockSoftLight.installCapture(symbols, "gr", () -> true));
        Log.guard(TAG, "GR soft light panel", () -> StockSoftLight.installPanel(symbols, "gr", "common"));
        Log.guard(TAG, "GR soft light icon", () -> GrSoftLightEntry.install(symbols, classLoader));
        Log.guard(TAG, "GR mode bar in 更多", () -> hookModeBarInMore(symbols));
        Log.guard(TAG, "GR mode title text", () -> hookModeTitleText(symbols));
        Log.i(TAG, "GR mode hooks installed");
    }


    /**
     * GR kept in "更多" shows its title capsule ("理光 GR ×") instead of the bottom mode bar. The GR photo
     * feature's resume shows the whole bar again (headline_view) whatever the mode, so the bar sat under the
     * capsule and its touches were dropped (it is centred on photo while the mode is GR). When the capsule is
     * showing, the bar goes back to hidden, as it was hidden before.
     */
    private static void hookModeBarInMore(Symbols symbols) {
        XposedBridge.hookMethod(symbols.method("GrHeadline.show"), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!Boolean.TRUE.equals(param.args[0])) return;
                android.app.Activity activity = activityOf(param.thisObject);
                if (activity == null) return;
                View title = activity.findViewById(activity.getResources().getIdentifier("mode_title_layout", "id", activity.getPackageName()));
                View bar = activity.findViewById(activity.getResources().getIdentifier("headline_view", "id", activity.getPackageName()));
                if (title != null && bar != null && title.getVisibility() == View.VISIBLE) bar.setVisibility(View.INVISIBLE);
            }
        });
    }

    /** The Activity a camera UI helper object holds (its first Activity-typed field). */
    private static android.app.Activity activityOf(Object owner) {
        for (java.lang.reflect.Field field : owner.getClass().getDeclaredFields()) {
            if (field.getType() != android.app.Activity.class) continue;
            field.setAccessible(true);
            try { return (android.app.Activity) field.get(owner); } catch (IllegalAccessException ignored) { return null; }
        }
        return null;
    }

    /**
     * The title capsule ("理光 GR ×") needs its text set by the camera's mode-title UI (ModeTitleUi.setTitle, which also
     * lays the capsule out) before it is shown. The mode switch does that; a quick-key launch of GR into an already
     * running camera resumes GR without it, and the Pro parameter bar then shows an untitled capsule: no mode name,
     * sitting on the shutter button. When the capsule is shown in GR without a text, the camera's own title step runs.
     */
    private static void hookModeTitleText(Symbols symbols) {
        final Method setTitle = symbols.method("ModeTitleUi.setTitle");
        XposedBridge.hookMethod(symbols.method("ModeTitleUi.showAction"), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                Object ui = null;
                int visibility = -1;
                for (java.lang.reflect.Field field : param.thisObject.getClass().getDeclaredFields()) {
                    field.setAccessible(true);
                    if (field.getType() == setTitle.getDeclaringClass()) ui = field.get(param.thisObject);
                    else if (field.getType() == int.class) visibility = field.getInt(param.thisObject);
                }
                if (ui == null || visibility != View.VISIBLE || !GrState.isGrMode()) return;
                android.app.Activity activity = activityOf(param.args[0]);
                if (activity == null) return;
                String pkg = activity.getPackageName();
                View name = activity.findViewById(activity.getResources().getIdentifier("mode_name", "id", pkg));
                int title = activity.getResources().getIdentifier("camera_mode_gr_mode", "string", pkg);
                if (!(name instanceof android.widget.TextView) || ((android.widget.TextView) name).length() > 0 || title == 0) return;
                setTitle.invoke(ui, activity.getString(title));
            }
        });
    }

    /** CameraEntry's mode entry has no GR case; enter as professional and restore the argument. */
    private static void hookModeEntry(Symbols symbols) {
        XposedBridge.hookMethod(symbols.method("CameraEntry.enter"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if ("gr".equals(param.args[0])) {
                    param.setObjectExtra("grEntry", Boolean.TRUE);
                    param.args[0] = "professional";
                }
            }

            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(param.getObjectExtra("grEntry"))) param.args[0] = "gr";
            }
        });
    }

    /** App side: GrMode borrows professional, photo-mode and BaseMode implementations. */
    private static void hookAppModeInheritance(Symbols symbols) throws Throwable {
        // Enter GR through BaseMode without changing either watermark switch.
        SuperCall.inherit(symbols.cls("GrMode").getDeclaredMethod("onStart"),
            symbols.cls("BaseMode").getDeclaredMethod("onStart"));
        SuperCall.inherit(symbols.method("GrMode.zoomConfig"), symbols.method("ProMode.zoomConfig"));
        SuperCall.inherit(symbols.method("GrMode.modeId"), symbols.method("PhotoMode.modeId"));
        SuperCall.inherit(symbols.method("GrMode.zoomDefault"), symbols.method("Mode.zoomDefault"));
        SuperCall.inherit(symbols.method("GrMode.rawMenu"), symbols.method("ProMode.rawMenu"));
        SuperCall.inherit(symbols.method("GrMode.baseRawMenu"), symbols.method("Mode.rawMenu"));

        // Both watermark controls use the professional mode's menu availability.
        final Method professionalSwitch = SuperCall.pin(symbols.method("ProMode.menuSwitch"));
        XposedBridge.hookMethod(symbols.method("GrMode.menuSwitch"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                String key = (String) param.args[0];
                if ("pref_watermark_capture_switch_key".equals(key) || "pref_watermark_gr_capture_switch_key".equals(key)) {
                    param.setResult(XposedBridge.invokeOriginalMethod(professionalSwitch, param.thisObject,
                        new Object[] {"pref_watermark_capture_switch_key"}));
                } else if (SOFT_LIGHT_MENU.equals(key)) {
                    // The professional mode hides the pull-down soft light entry; GR shows it where the camera supports soft light.
                    param.setResult(XposedHelpers.callMethod(param.thisObject, "getSupportFunction", SOFT_LIGHT_FUNCTION));
                }
            }
        });

        Class<?> grMode = symbols.cls("GrMode");
        final Method professionalSupport = SuperCall.pin(symbols.cls("ProMode"), "getSupportFunction", String.class);
        XposedHelpers.findAndHookMethod(grMode, "getSupportFunction", String.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                if (GrState.currentMode != param.thisObject) {
                    GrState.currentMode = param.thisObject;
                    GrSnapFocus.onModeAttached(param.thisObject);
                }
                String key = (String) param.args[0];
                if ("pref_none_sat_tele_angle_key".equals(key) || "pref_support_switch_camera".equals(key)) {
                    param.setResult(XposedBridge.invokeOriginalMethod(professionalSupport, param.thisObject, param.args));
                } else if ("pref_filter_process_key".equals(key) || "pref_support_switch_camera_button".equals(key)) {
                    param.setResult(Boolean.TRUE);
                }
            }
        });
    }

    /** SDK side: GRCapMode configures sessions like ProfessionalMode. */
    private static void hookSdkModeInheritance(ClassLoader classLoader) throws Throwable {
        Class<?> grCapMode = XposedHelpers.findClass("com.oplus.ocs.camera.producer.mode.GRCapMode", classLoader);
        Class<?> professional = XposedHelpers.findClass("com.oplus.ocs.camera.producer.mode.ProfessionalMode", classLoader);
        SuperCall.inherit(grCapMode, professional, "getModeName");
        SuperCall.inherit(grCapMode, professional, "onConfigure",
            XposedHelpers.findClass("com.oplus.ocs.camera.producer.device.CameraSessionEntity", classLoader),
            XposedHelpers.findClass("com.oplus.ocs.camera.common.parameter.SdkCameraDeviceConfig", classLoader),
            String.class,
            XposedHelpers.findClass("com.oplus.ocs.camera.common.util.ApsRequestTag", classLoader));
        SuperCall.inherit(grCapMode, professional, "getSurfaceUseCase", String.class, Boolean.TYPE, Float.class);
    }

    /**
     * Keeps the "风格" (style) and camera-switch buttons visible in GR unless the style chips are
     * open, hides the right-side menu entrances, and drops the GR immersive preview button, whose
     * layout does not fit PMA110.
     */
    private static void hookEntranceButtons(final Symbols symbols, ClassLoader classLoader) {
        XposedHelpers.findAndHookMethod("com.oplus.camera.control.ShutterButton", classLoader, "setVisibility", Integer.TYPE,
            new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    View view = (View) param.thisObject;
                    if (view.getId() <= 0 || !"switch_camera_button".equals(view.getResources().getResourceEntryName(view.getId()))) return;
                    int visibility = (Integer) param.args[0];
                    if ((visibility == View.INVISIBLE || visibility == View.GONE) && GrState.isGrMode() && !styleChipsOpen(symbols)) {
                        param.args[0] = View.VISIBLE;
                    }
                }
            });
        XposedBridge.hookMethod(symbols.method("ControlUi.switchVisibility"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                int visibility = (Integer) param.args[0];
                if ((visibility == View.INVISIBLE || visibility == View.GONE) && GrState.isGrMode() && !styleChipsOpen(symbols)) {
                    param.args[0] = View.VISIBLE;
                }
            }
        });
        XposedHelpers.findAndHookMethod("com.oplus.camera.ui.effectcontainer.MenuRightButton", classLoader, "setVisibility", Integer.TYPE,
            new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    View view = (View) param.thisObject;
                    if ((Integer) param.args[0] != View.VISIBLE || !GrState.isGrMode() || view.getId() <= 0) return;
                    String name = view.getResources().getResourceEntryName(view.getId());
                    if ("camera_menu_right_enter_button".equals(name) || "camera_menu_right_enter_button_filter".equals(name)) {
                        param.args[0] = View.GONE;
                    }
                }
            });
        XposedBridge.hookMethod(symbols.method("GrViewManager.immersiveButton"), XC_MethodReplacement.returnConstant(null));
    }

    /** The capture-params presenter of the activity hosting the current GR mode, or null. */
    static Object captureParams(Symbols symbols) throws Throwable {
        Object activity = modeActivity(GrState.currentMode);
        if (activity == null) return null;
        Object features = symbols.call("FeatureManager.of", null, activity);
        return features == null ? null : symbols.call("FeatureManager.captureParams", features);
    }

    /** True while the GR style chip panel is shown and expanded. */
    private static boolean styleChipsOpen(Symbols symbols) {
        try {
            Object presenter = captureParams(symbols);
            Object chips = Reflection.findFieldByType(presenter, symbols.cls("GrStylePanel").getName());
            if (chips == null || !symbols.cls("GrChips").isInstance(chips)) return false;
            View view = (View) symbols.get("GrStylePanel.view", chips);
            return view != null && view.isShown() && Boolean.TRUE.equals(XposedHelpers.callMethod(chips, "isExpanded"));
        } catch (Throwable error) {
            return false;
        }
    }

    /** The activity hosting a camera mode instance (BaseMode keeps it in an Activity field). */
    static Object modeActivity(Object mode) throws Throwable {
        if (mode == null) return null;
        return Reflection.findFieldByType(mode, "android.app.Activity");
    }

    /**
     * CaptureParams.restoreEffects() restores effect axes and picks the GR branch from
     * GrSupport.supported(), not from the current mode. With GR enabled, master mode would
     * otherwise restore the GR effect values into its BasicTone axes, so outside GR, supported()
     * answers false for the duration of restoreEffects().
     */
    private static void hookMasterEffectBranch(final Symbols symbols) {
        final ThreadLocal<Boolean> restoringOutsideGr = new ThreadLocal<>();
        XposedBridge.hookMethod(symbols.method("GrSupport.supported"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(restoringOutsideGr.get())) param.setResult(Boolean.FALSE);
            }
        });
        XposedBridge.hookMethod(symbols.method("CaptureParams.restoreEffects"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                if (!"gr".equals(symbols.get("FeaturePresenter.modeName", param.thisObject))) restoringOutsideGr.set(Boolean.TRUE);
            }

            @Override protected void afterHookedMethod(MethodHookParam param) {
                restoringOutsideGr.remove();
            }
        });
    }

    /**
     * The camera hides the Pro parameter bar with a fade-out when a mode switch starts (stage 0) and shows or hides it
     * for the entered mode when the switch is done (stage 3). A switch between master and GR is quick, so stage 3 comes
     * while the fade-out is still running; the fade-out then ends at alpha 0 and hides the bar for good, with its
     * controls intact and nothing drawn, and the Auto/Pro tap does not bring it back. Between these two modes the
     * stage 0 hide is skipped: the entered mode's own gear (the two modes keep it apart, see ModeStateSplit) decides
     * at stage 3 whether the bar is shown or hidden.
     */
    private static void hookProBarSwitch(final Symbols symbols) {
        XposedBridge.hookMethod(symbols.method("CaptureParams.onModeSwitch"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    Object stage = param.args[0];
                    if (stage == null || (Integer) symbols.get("ModeSwitchStage.stage", stage) != 0) return;
                    Object from = symbols.get("FeaturePresenter.modeName", param.thisObject);
                    Object to = symbols.get("ModeSwitchStage.toMode", stage);
                    if (!isProLike(from) || !isProLike(to) || from.equals(to)) return;
                    param.setResult(null);
                } catch (Throwable error) {
                    Log.e(TAG, "pro bar mode switch failed", error);
                }
            }
        });
    }

    private static boolean isProLike(Object mode) {
        return "gr".equals(mode) || "professional".equals(mode);
    }

    /** GR and professional share the presenter's cached effect panel; release it when switching into either. */
    private static void hookEffectPanelLifecycle(final Symbols symbols) {
        XposedBridge.hookMethod(symbols.method("CaptureParams.onModeSwitch"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    Object stage = param.args[0];
                    if (stage == null || (Integer) symbols.get("ModeSwitchStage.stage", stage) != 2) return;
                    Object target = symbols.get("ModeSwitchStage.toMode", stage);
                    if (!"gr".equals(target) && !"professional".equals(target)) return;
                    if (symbols.get("CaptureParams.panel", param.thisObject) != null) {
                        symbols.call("CaptureParams.releasePanel", param.thisObject);
                    }
                } catch (Throwable error) {
                    Log.e(TAG, "effect panel release failed", error);
                }
            }
        });
    }

    /** GR has its own style panel; the generic effect-style feature is off while in GR. */
    private static void hookStyleFeature(ClassLoader classLoader) {
        XposedHelpers.findAndHookMethod("com.oplus.camera.configure.CameraConfig", classLoader, "getConfigBooleanValue", String.class,
            new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (STYLE_FEATURE.equals(param.args[0]) && GrState.isGrMode()) param.setResult(Boolean.FALSE);
                }
            });
    }
}
