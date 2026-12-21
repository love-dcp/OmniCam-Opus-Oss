package local.jiege.hook.pop;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Symbols;

/**
 * Keeps the POP fish-eye entry out of the "more" panel on PKJ110.
 *
 * <p>The button itself is stock: {@code op.e} adds a {@code fishEye} tile to the mode panel whenever
 * {@code CameraConfig.getConfigBooleanValue("com.oplus.feature.fish.eye.support")} answers true. X8U
 * has none of the machinery behind it - no {@code fisheye_case} in {@code camera_unit_config}, and no
 * {@code CNvFishEyeEdgeBlur} in {@code /odm/lib64/libmsnativefilter.so} - so tapping the tile asks
 * {@code BaseMode.getUseCaseValues} for a use case that is not configured and then blocks for ~28 s
 * before the session gives up. Measured 2026-11-01 10:01: after the wait the camera ended up in
 * whatever mode it had been sitting in, which reads as "the fish-eye button switches to Hasselblad
 * high resolution".
 *
 * <p>So the mode-panel key ({@code com.oplus.feature.fish.eye.support}) is answered <em>false</em>
 * on every path - including while the POP lens is opted in - because the panel tile and the POP
 * lens are two different features that happen to share one config gate. With the key false
 * {@code op.e} never appends the tile and {@code dm.p3} never builds the mode object; the POP lens
 * keeps working because its own switch ({@code com.oplus.camera.retro.fisheye.enable}) is answered
 * separately.
 *
 * <p>Opt in with {@code setprop persist.omnicam.aura.fisheye 1} (then force-stop the camera): the
 * class then answers the POP lens keys true and carries the lens into the still. That path also needs
 * the full Meishe renderer (the one with {@code CNvFishEyeEdgeBlur}) bound over
 * {@code /odm/lib64/libmsnativefilter.so}; the stock X8U build has no fish-eye code at all, so on this
 * device the enabled path only ever produced a preview that never started.
 *
 * <p>The still half, kept for that future device: the preview applies the effect through the texture
 * request, while the saved frame is produced by APS from the capture metadata, so
 * {@link #installCapture} writes {@code KEY_RETRO_FILTER_FISH_EYE_ENALE} into the metadata of a
 * retroCamera capture while the lens is on.
 */
public final class PopFisheyeSupport {
    private static final String TAG = "PopFisheye";
    private static final String PROP = "persist.omnicam.aura.fisheye";
    /** {@code 1} keeps the panel entry but leaves every capture-side signal to the camera. */
    private static final String PROBE_PROP = "persist.omnicam.feprobe";
    /** Per-call tracing of the renderer and the IPU frame path; off by default. */
    private static final String DEBUG_PROP = "persist.omnicam.fedebug";
    private static final String CAMERA_CONFIG = "com.oplus.camera.configure.CameraConfig";
    private static final String SDK = "com.oplus.ocs.camera.";
    private static final String RETRO_MODE = "retroCamera";
    private static final String FISH_KEY = "KEY_RETRO_FILTER_FISH_EYE_ENALE";
    /**
     * The one APS parameter the capture engine reads for the lens, verbatim from
     * {@code libAlgoInterface}.
     *
     * <p>It sits next to {@code retroFilterLightflowTimeStep} in the engine's string table, i.e. in
     * the same block of filter parameters, and the engine logs the value it read as
     * {@code retroFishEyeEnable: %d, frameScale: %s} right before it hands the frame to Meishe. That
     * log line is the only place the still half can be confirmed from outside, so it is what the
     * device test looks for.
     */
    private static final String ENGINE_FLAG = "retro_fish_eye_enable";
    /** The APS parameter map itself: the engine compares names as strings, so this is the channel. */
    private static final String APS_PARAMETERS =
        "com.oplus.ocs.camera.consumer.apsAdapter.adapter.ApsParameters";
    /** The SDK client that owns the still request; {@code beforeCapture} is its first step. */
    private static final String APS_CLIENT =
        "com.oplus.ocs.camera.consumer.apsAdapter.APSClient";
    /** The mode panel's persistence, owned by the camera process this class is running in. */
    private static final String DB_PATH = "/data/user/0/com.oplus.camera/databases/mode_data.db";

    /**
     * The stock mode-panel gate. {@code op.e} appends the {@code fishEye} tile (mode_id 29) to the
     * "more" panel whenever this answers true, and X8U has nothing behind the tile: no
     * {@code fisheye_case}, no fish-eye code in the stock renderer. So it is answered false on both
     * paths, opt-in or not - the POP page's lens has its own switch below.
     */
    private static final String PANEL_KEY = "com.oplus.feature.fish.eye.support";

    /**
     * Keys the retro page asks before it lays its lens button out. The first one is a new-style UI
     * capability, the other three are the camera's own switches; all are answered true while the
     * lens is opted in so the request is never gated on a value this port cannot fill in.
     */
    private static final String[] LENS_KEYS = {
        "com.oplus.fisheye.new.style.support",
        "com.oplus.camera.retro.fisheye.enable",
        "com.oplus.camera.retro.filter.fisheye.enable",
        "com.oplus.support.fish.eye.process.after.filter",
    };

    /** Everything this class answers, for the one-line install log. */
    private static final String[] KEYS = {
        PANEL_KEY,
        LENS_KEYS[0],
        LENS_KEYS[1],
        LENS_KEYS[2],
        LENS_KEYS[3],
    };

    private static final java.util.Set<String> answeredOnce =
        java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private static final java.util.Set<String> traced =
        java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());
    private static final int MAX_TRACED = 600;
    private static volatile boolean on;
    /** Last known state of the POP lens toggle (the presenter's f1), kept for the capture hook. */
    private static volatile boolean lensOn;
    /**
     * 当前真正建立的相机模式。鱼眼偏好保存在 retroCamera 自己的持久化配置里，不能单独
     * 用来判断“现在是否仍在 POP”；否则从 POP 切到大师、人像等模式后，旧偏好仍会让鱼眼
     * 预览和成片处理继续作用在新模式上。
     */
    private static volatile String activeMode = "";
    /** Every Meishe effect context the camera has set a value on (preview, capture, ...). */
    private static final java.util.Set<Object> effectContexts =
        java.util.Collections.newSetFromMap(new java.util.WeakHashMap<Object, Boolean>());
    /** The renderer's own id for the fish-eye switch, read from the SDK. */
    private static volatile String fishEyeId;
    /** Last value logged from the still unit, so the log only carries changes. */
    private static volatile Boolean lastDrawFlag;
    /** The camera's loader, kept so the preference read can resolve obfuscated names later. */
    private static volatile ClassLoader hookLoader;

    private PopFisheyeSupport() {}

    public static void install(ClassLoader classLoader) {
        hookLoader = classLoader;
        Log.guard(TAG, "fish-eye lens", () -> installHooks(classLoader));
    }

    /** True while the module answers the fish-eye keys (the capture hook follows it). */
    public static boolean enabled() {
        return on;
    }

    private static void installHooks(ClassLoader classLoader) throws Throwable {
        Class<?> config = XposedHelpers.findClass(CAMERA_CONFIG, classLoader);
        // The panel reads a persisted row before it ever asks the config, so the row goes first.
        dropStalePanelEntry();
        final boolean lens = optIn();
        trackActiveMode();
        XC_MethodHook hook = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                traceKey(param);
                // Only boolean-returning methods are touched: `d` is an obfuscated overload name
                // and other shapes of it exist on the same class.
                if (!(param.method instanceof java.lang.reflect.Method)) return;
                if (((java.lang.reflect.Method) param.method).getReturnType() != boolean.class) return;
                if (isPanelKey(param)) {
                    // The stock mode tile, never wanted: X8U has no fisheye_case and no renderer
                    // for it, so tapping it blocks the session for ~28 s.
                    if (remember(answeredOnce, "panel:" + param.args[0], 64)) {
                        Log.i(TAG, "answering " + param.args[0] + " = false (stock fish-eye mode tile stays out)");
                    }
                    param.setResult(Boolean.FALSE);
                    return;
                }
                if (!isFishKey(param)) return;
                if (remember(answeredOnce, (lens ? "on:" : "off:") + param.args[0], 64)) {
                    Log.i(TAG, "answering " + param.args[0] + " = " + lens);
                }
                param.setResult(lens ? Boolean.TRUE : Boolean.FALSE);
            }
        };
        XposedBridge.hookAllMethods(config, "getConfigBooleanValue", hook);
        XposedBridge.hookAllMethods(config, "d", hook);
        on = lens;
        Log.i(TAG, "fish-eye mode tile hidden; POP lens " + (lens ? "on" : "off")
            + ": answering " + String.join(", ", LENS_KEYS) + " = " + lens);
        if (!lens) return;
        // 即使处于只观察的 probe 模式，也要记录真正发生在 POP 鱼眼状态下的快门。
        // PopStillFisheye 只能处理这些带拍摄事件标记的文件，不能在切回 POP 后把之前
        // 在大师、人像等模式拍下的普通照片误当成鱼眼成片。
        installCaptureWindowTracking(classLoader);
        if (probeOnly()) {
            // The 104 build for this device shipped nothing but the renderer library, so the
            // camera's own still path is assumed to carry the lens on its own. This mode leaves it
            // alone - only the panel keys are answered and the lens state is tracked - so a still
            // taken now shows whether that assumption holds or the module's own guesses are what
            // stand in the way.
            installLensTracking(classLoader);
            dumpMaps();
            Log.i(TAG, "probe mode: no capture-side rewriting");
            return;
        }
        installEffectBridge(classLoader);
        installCapture(classLoader);
        installStillLens(classLoader);
        installMetaProbe(classLoader);
        installApsParameter(classLoader);
    }

    /** 只记录 POP 鱼眼拍摄时刻，不修改任何拍摄参数；probe 模式也必须安装。 */
    private static void installCaptureWindowTracking(ClassLoader classLoader) {
        try {
            Class<?> processor = XposedHelpers.findClass(SDK + "consumer.ApsProcessor", classLoader);
            XposedBridge.hookAllMethods(processor, "createRequestTag", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (param.getResult() == null || !lensRequested()) return;
                    PopStillFisheye.noteCapture();
                }
            });
            Log.i(TAG, "fish-eye capture window tracking hooked");
        } catch (Throwable error) {
            Log.i(TAG, "fish-eye capture window tracking unavailable: " + error);
        }
    }


    /**
     * The mode panel is not built from the config key alone: once a tile has been persisted, {@code
     * op.g} serves it straight out of {@code mode_data.db} / {@code mode_info} and never asks again.
     * The row for fish-eye ({@code mode_id 29}) was written while this class still answered the keys
     * true, so the tile survived even with the config key forced false - measured 2026-11-01: the
     * panel kept showing 150 degrees after the key was false, and dropping the row removed it.
     *
     * <p>The row cannot come back on its own: the insert in {@code op.e} sits inside the same config
     * check, so with the key false a rebuilt database never writes it again. Deleting it here keeps
     * that true for cameras that already carry the row, and re-runs harmlessly once it is gone.
     */
    private static void dropStalePanelEntry() {
        java.io.File file = new java.io.File(DB_PATH);
        if (!file.exists()) return;
        android.database.sqlite.SQLiteDatabase database = null;
        try {
            database = android.database.sqlite.SQLiteDatabase.openDatabase(
                DB_PATH, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE);
            int rows = database.delete("mode_info", "mode_id = '29'", null);
            if (rows > 0) {
                Log.i(TAG, "dropped " + rows + " stale fishEye row from mode_info");
            }
        } catch (Throwable error) {
            Log.i(TAG, "mode_info cleanup skipped: " + error);
        } finally {
            if (database != null) {
                try {
                    database.close();
                } catch (Throwable ignored) {
                    // nothing to do
                }
            }
        }
    }

    /**
     * 冷启动可以直接进入 POP，不经过 {@code ModeSwitch.switch}；因此同时观察模式切换和
     * {@code BaseMode.buildSession}。后者在真正建立采集会话时给出当前模式，覆盖进程重启和
     * 相机内切换两条路径。
     */
    private static void trackActiveMode() {
        try {
            Symbols symbols = Symbols.get();
            XposedBridge.hookMethod(symbols.method("ModeSwitch.switch"), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length >= 2 && param.args[1] instanceof String) {
                        updateActiveMode((String) param.args[1]);
                    }
                }
            });
            XposedBridge.hookAllMethods(
                symbols.cls("BaseMode"), symbols.name("BaseMode.buildSession"),
                new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object mode = XposedHelpers.getObjectField(param.thisObject, "U0");
                            updateActiveMode(mode == null ? "" : String.valueOf(mode));
                        } catch (Throwable error) {
                            Log.e(TAG, "fish-eye active mode unavailable", error);
                        }
                    }
                });
        } catch (Throwable error) {
            Log.i(TAG, "fish-eye active mode tracker unavailable: " + error);
        }
    }

    private static void updateActiveMode(String mode) {
        if (mode == null || mode.isEmpty()) return;
        if (mode.equals(activeMode)) return;
        activeMode = mode;
        // 原生预览开关只看状态文件，不会自己理解当前模式。离开 POP 时先把原生状态
        // 清掉，避免相机尚未回调 setRetroFishEyeOpen(false) 的短暂窗口里继续套鱼眼。
        writeLensState(RETRO_MODE.equals(mode) && (lensOn || lensFromPreference()));
        Log.i(TAG, "fish-eye active mode=" + mode);
    }

    /**
     * The saved frame is warped by the IPU filter unit, not by the Meishe renderer the preview uses.
     *
     * <p>The X8U camera already carries the still half end to end:
     * {@code IpuFilterSdk.drawFrame()} reads its own {@code mRetroFishEyeOpen} field and passes it to
     * {@code FilterIpuAdapter.drawFrame(...)}, which builds a
     * {@code process.filter.entity.FilterProcessParameter} and calls
     * {@code setRetroCcdFisheyeOpen(boolean)}; {@code FilterProcessUnit.setParam} copies that into
     * {@code FilterProcessKey.RETRO_CCD_FISHEYE_OPEN} and hands it to the native filter with the
     * matching {@code _ZOOM} value. What X8U lacks is only the caller that flips the field for a
     * still: the field is set from {@code AbstractFilterSdk.setRetroFishEyeOpen}, which the POP page
     * drives for the live view only, so the capture-time unit reads whatever its instance happens to
     * carry.
     *
     * <p>So the flag is forced where the value is consumed rather than where it is produced: every
     * {@code setRetroCcdFisheyeOpen} call is answered {@code true} while the lens is on. The field
     * read at {@code drawFrame} is logged so a device that never reaches the still unit shows up as
     * a missing line instead of a silent no-op.
     */
    private static void installStillLens(ClassLoader classLoader) {
        try {
            Class<?> parameter = XposedHelpers.findClass(
                "com.oplus.ocs.camera.ipuapi.process.filter.entity.FilterProcessParameter",
                classLoader);
            XposedBridge.hookAllMethods(parameter, "setRetroCcdFisheyeOpen", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length != 1) return;
                    if (!lensRequested()) return;
                    Object was = param.args[0];
                    param.args[0] = Boolean.TRUE;
                    if (remember(traced, "stillFlag:" + was, MAX_TRACED)) {
                        Log.i(TAG, "IPU still fish-eye flag " + was + " -> true");
                    }
                }
            });
            Log.i(TAG, "IPU still fish-eye flag hooked");
        } catch (Throwable error) {
            Log.i(TAG, "IPU still fish-eye hook unavailable: " + error);
        }
        try {
            // Debug-only: a reflective field read per preview frame. The still flag above is the
            // functional half; this probe only logs what drawFrame would read.
            if (debug()) {
                Class<?> sdk = XposedHelpers.findClass(
                    "com.oplus.camera.filter.ipu.IpuFilterSdk", classLoader);
                XposedBridge.hookAllMethods(sdk, "drawFrame", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        Boolean flag;
                        try {
                            flag = (Boolean) XposedHelpers.getObjectField(param.thisObject,
                                "mRetroFishEyeOpen");
                        } catch (Throwable missing) {
                            return;
                        }
                        if (flag.equals(lastDrawFlag)) return;
                        lastDrawFlag = flag;
                        Log.i(TAG, "IPU drawFrame mRetroFishEyeOpen=" + flag
                            + " lens=" + lensOn);
                    }
                });
            }
        } catch (Throwable error) {
            Log.i(TAG, "IPU drawFrame probe unavailable: " + error);
        }
    }

    /** The lens toggle as the capture side should see it: either signal counts. */
    static boolean lensRequested() {
        return RETRO_MODE.equals(activeMode) && (lensOn || lensFromPreference());
    }

    /**
     * Reads the capture metadata channel the camera writes the lens into.
     *
     * <p>{@code hh.z2.r(ImageData)} fills {@code meta_retro_ccd_fisheye_open} from
     * {@code hh.p1.A0}, and that field is only ever true when {@code hh.e2.x} agrees: the lens
     * preference, {@code ka.l0.C()} and {@code com.oplus.camera.retro.fisheye.enable}. Watching the
     * channel shows whether the camera's own still path ran at all, which is what the module needs
     * to know before it fakes anything: a capture that writes no {@code meta_*} line at all is not
     * the path the effect takes.
     */
    private static void installMetaProbe(ClassLoader classLoader) {
        try {
            Class<?> meta = XposedHelpers.findClass("ch.n", classLoader);
            XposedBridge.hookAllMethods(meta, "k", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length != 2) return;
                    if (!(param.args[0] instanceof String)) return;
                    String key = (String) param.args[0];
                    if (!key.contains("fisheye") && !key.contains("retro")) return;
                    if (remember(traced, "meta:" + key + '=' + param.args[1], MAX_TRACED)) {
                        Log.i(TAG, "meta " + key + " = " + param.args[1]);
                    }
                    if (key.contains("fisheye") && lensRequested()) {
                        param.args[1] = Boolean.TRUE;
                    }
                }
            });
        } catch (Throwable error) {
            Log.i(TAG, "meta probe unavailable: " + error);
        }
    }

    /**
     * Puts the lens flag into the APS parameter map handed to {@code APSClient.beforeCapture}.
     *
     * <p>{@code libAlgoInterface} receives a flat {@code String[]} of {@code name, value} pairs and
     * compares the names as strings, which is why nothing in the camera dex mentions
     * {@code retro_fish_eye_enable}: the still half of the lens has never run on this build, so no
     * constant was ever generated for it. The map is the same one the camera fills with
     * {@code filter_grain_size} and the other POP params, so a name the engine knows but the camera
     * does not needs no further plumbing.
     *
     * <p>{@code beforeCapture} is the request the still is built from (as opposed to the per-frame
     * path), so the flag is written there and only there: the preview already warps through the
     * renderer, and a second switch on the same map would apply the effect twice. Each call is
     * logged with the map size, because that number tells apart "the still never reaches APS" from
     * "it does, but the engine ignores the flag".
     */
    private static void installApsParameter(ClassLoader classLoader) {
        try {
            Class<?> parameters = XposedHelpers.findClass(APS_PARAMETERS, classLoader);
            Class<?> client = XposedHelpers.findClass(APS_CLIENT, classLoader);
            XposedBridge.hookAllMethods(client, "beforeCapture", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length != 1) return;
                    Object map = param.args[0];
                    if (!parameters.isInstance(map)) return;
                    int size = mapSize(map);
                    if (remember(traced, "before:" + size, MAX_TRACED)) {
                        Log.i(TAG, "APS beforeCapture, " + size + " parameters, lens="
                            + lensRequested());
                    }
                    if (!lensRequested()) return;
                    try {
                        XposedHelpers.callMethod(map, "set", ENGINE_FLAG, "1");
                        if (remember(traced, "apsFlag", MAX_TRACED)) {
                            Log.i(TAG, "APS parameter " + ENGINE_FLAG + " = 1");
                        }
                    } catch (Throwable error) {
                        if (remember(traced, "apsFlagError", MAX_TRACED)) {
                            Log.i(TAG, "APS parameter failed: " + error);
                        }
                    }
                }
            });
            Log.i(TAG, "APS capture parameters hooked");
        } catch (Throwable error) {
            Log.i(TAG, "APS parameter hook unavailable: " + error);
        }
    }

    /** The map behind {@code ApsParameters}, read only for the log line. */
    private static int mapSize(Object parameters) {
        try {
            Object map = XposedHelpers.getObjectField(parameters, "mMap");
            if (map instanceof java.util.Map) return ((java.util.Map<?, ?>) map).size();
        } catch (Throwable ignored) {
            // a missing field only costs the log line
        }
        return -1;
    }

    /**
     * The Meishe SDK's own switch: {@code MsEffectSdkContextUtils.MsSetEffectBooleanValue(id, value)}
     * reaches {@code nativeMsSetEffectBooleanValue}, which is what the reference module calls "set the
     * fish flag through the renderer API". The camera calls it for grain and the other toggles, so the
     * live context is picked up from there and reused at capture; writing the renderer struct by hand
     * was measured to crash the preview thread.
     */
    private static void installEffectBridge(ClassLoader classLoader) {
        try {
            Class<?> utils = XposedHelpers.findClass("com.meicam.effect.sdk.MsEffectSdkContextUtils",
                classLoader);
            XposedBridge.hookAllMethods(utils, "MsSetEffectBooleanValue", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length == 2) {
                        effectContexts.add(param.thisObject);
                    }
                }
            });
            Object id = XposedHelpers.getStaticObjectField(
                XposedHelpers.findClass("com.meicam.effect.sdk.SMsEffectParam", classLoader),
                "MS_EFFECT_PARAM_ID_FISH_EYE_ENABLE");
            if (id instanceof String) fishEyeId = (String) id;
            Log.i(TAG, "renderer switch id = " + fishEyeId);
            installRendererProbe(classLoader, utils);
        } catch (Throwable error) {
            Log.i(TAG, "renderer bridge unavailable: " + error);
        }
    }

    /**
     * Lists what the Meishe SDK offers for the still pass, once per process.
     *
     * <p>The SDK ships outside the camera dex (a plugin container), so the capture-side parameter
     * names cannot be read statically: they are enumerated here instead. Every {@code MsSetEffect*}
     * method is also wrapped to log the parameter ids the camera actually uses, which is what tells
     * apart "the still never reaches the renderer" from "it does, but without the fish-eye id".
     *
     * <p>Debug-only ({@code persist.omnicam.fedebug=1}): the wrappers run on every setter call the
     * camera makes, building a log key each time, which is dead weight -- and log noise -- once
     * the pipeline is verified.
     */
    private static void installRendererProbe(ClassLoader classLoader, Class<?> utils) {
        if (!debug()) return;
        if (!remember(traced, "probe", MAX_TRACED)) return;
        try {
            StringBuilder names = new StringBuilder();
            int count = 0;
            for (java.lang.reflect.Method method : utils.getDeclaredMethods()) {
                if (!method.getName().startsWith("MsSetEffect")) continue;
                if (count++ > 40) break;
                names.append(method.getName()).append(' ');
            }
            Log.i(TAG, "SDK setters: " + names);
        } catch (Throwable error) {
            Log.i(TAG, "SDK setter list failed: " + error);
        }
        try {
            StringBuilder ids = new StringBuilder();
            Class<?> params = XposedHelpers.findClass("com.meicam.effect.sdk.SMsEffectParam",
                classLoader);
            for (java.lang.reflect.Field field : params.getDeclaredFields()) {
                String name = field.getName();
                String upper = name.toUpperCase(java.util.Locale.ROOT);
                if (!upper.contains("FISH") && !upper.contains("EYE")) continue;
                try {
                    field.setAccessible(true);
                    ids.append(name).append('=').append(field.get(null)).append(' ');
                } catch (Throwable ignored) {
                    // static read only
                }
            }
            Log.i(TAG, "SDK fish-eye ids: " + ids);
        } catch (Throwable error) {
            Log.i(TAG, "SDK id list failed: " + error);
        }
        XC_MethodHook log = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args == null || param.args.length < 2) return;
                String key = param.method.getName().replace("MsSetEffect", "")
                    + ':' + param.args[0] + '=' + param.args[1]
                    + '@' + Integer.toHexString(System.identityHashCode(param.thisObject));
                if (remember(traced, key, MAX_TRACED)) Log.i(TAG, "SDK " + key);
            }
        };
        for (java.lang.reflect.Method method : utils.getDeclaredMethods()) {
            if (!method.getName().startsWith("MsSetEffect")) continue;
            try {
                XposedBridge.hookMethod(method, log);
            } catch (Throwable ignored) {
                // a method that cannot be hooked is not interesting
            }
        }
    }

    /** Turns the Meishe fish-eye pass on for every context the camera has used so far. */
    private static void applyEffectFishEye() {
        String id = fishEyeId;
        if (id == null) return;
        int applied = 0;
        for (Object context : new java.util.ArrayList<>(effectContexts)) {
            try {
                Object result = XposedHelpers.callMethod(context, "MsSetEffectBooleanValue", id,
                    Boolean.TRUE);
                if (Boolean.TRUE.equals(result)) applied++;
            } catch (Throwable error) {
                if (remember(traced, "effectError", MAX_TRACED)) Log.i(TAG, "renderer fish-eye failed: " + error);
            }
        }
        if (remember(traced, "effect", MAX_TRACED)) {
            Log.i(TAG, "renderer fish-eye -> " + applied + "/" + effectContexts.size() + " contexts");
        }
    }

    /**
     * Writes the fish-eye flag into the capture metadata of a retroCamera shot. The presenter puts it
     * on the preview tag only, which is why the picture on screen had the effect and the saved frame
     * did not.
     */
    private static void installCapture(ClassLoader classLoader) {
        // The tag is built before the metadata is derived from it, and the APS fish-eye node reads
        // the flag from that tag, so it has to be set as early as possible.
        try {
            Class<?> processor = XposedHelpers.findClass(SDK + "consumer.ApsProcessor", classLoader);
            XposedBridge.hookAllMethods(processor, "createRequestTag", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    Object tag = param.getResult();
                    if (tag == null) return;
                    try {
                        if (!lensRequested()) return;
                        XposedHelpers.setBooleanField(tag, "mRetroFilterFishEyeEnable", true);
                        XposedHelpers.setBooleanField(tag, "mbFishEyeEnable", true);
                        writeCaptureStamp();
                        if (remember(traced, "tagEarly", MAX_TRACED)) {
                            Log.i(TAG, "request tag fish-eye flags set at createRequestTag");
                        }
                    } catch (Throwable error) {
                        if (remember(traced, "tagEarlyError", MAX_TRACED)) Log.i(TAG, "early tag failed: " + error);
                    }
                }
            });
        } catch (Throwable error) {
            Log.i(TAG, "createRequestTag hook unavailable: " + error);
        }
        try {
            XposedHelpers.findAndHookMethod(SDK + "consumer.ApsProcessor", classLoader,
                "createMetaItemInfo", SDK + "common.util.CameraRequestTag", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        // The tag carries the lens as two plain booleans and the capture pipeline
                        // reads them before the metadata is built, so they have to be set first.
                        try {
                            if (!lensRequested()) return;
                            Object tag = param.args[0];
                            XposedHelpers.setBooleanField(tag, "mRetroFilterFishEyeEnable", true);
                            XposedHelpers.setBooleanField(tag, "mbFishEyeEnable", true);
                            // The renderer is the half that actually draws the frame.
                            applyEffectFishEye();
                            if (remember(traced, "tag", MAX_TRACED)) {
                                Log.i(TAG, "capture tag carries mRetroFilterFishEyeEnable/mbFishEyeEnable");
                            }
                        } catch (Throwable error) {
                            if (remember(traced, "tagError", MAX_TRACED)) Log.i(TAG, "capture tag flag failed: " + error);
                        }
                    }

                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        if (param.hasThrowable() || param.getResult() == null) return;
                        try {
                            Object tag = param.args[0];
                            Object request = XposedHelpers.getObjectField(tag, "mApsRequestTag");
                            if (request == null) return;
                            Object mode = XposedHelpers.getObjectField(request, "mModeName");
                            if (remember(traced, "mode:" + mode, MAX_TRACED)) Log.i(TAG, "capture mode=" + mode);
                            // POP captures through the common config, so the request is not named
                            // retroCamera; the lens signal is what makes this a POP fish-eye shot.
                            if (!lensRequested()) return;
                            Object key = XposedHelpers.getStaticObjectField(
                                XposedHelpers.findClass("com.oplus.ocs.camera.common.util.ParameterKeys",
                                    classLoader),
                                "KEY_RETRO_FISH_EYE_ENABLE");
                            // MetaItemInfo inherits setParameter(ApsParameters$Key, Object); the
                            // key is a PreviewKey, so resolve the method by its declared types
                            // instead of letting the runtime pick by the argument's classes.
                            Class<?> keyBase = XposedHelpers.findClass(
                                "com.oplus.ocs.camera.consumer.apsAdapter.adapter.ApsParameters$Key",
                                classLoader);
                            java.lang.reflect.Method set = param.getResult().getClass()
                                .getMethod("setParameter", keyBase, Object.class);
                            set.invoke(param.getResult(), key, Boolean.TRUE);

                            // The capture engine (libAlgoInterface) carries the renderer's
                            // "Fish Eye Enable" name too, so it reads the request key the CCD
                            // styles use for the same lens. Live photos play back with the effect,
                            // which is the path that fills this key in; the still needs it too.
                            try {
                                Object ccdKey = XposedHelpers.getStaticObjectField(
                                    XposedHelpers.findClass(SDK + "ipusdk.processunit.filter.key"
                                        + ".FilterProcessKeySDK", classLoader),
                                    "RETRO_CCD_FISHEYE_OPEN");
                                XposedHelpers.callMethod(request, "setParameter", ccdKey, Boolean.TRUE);
                                if (remember(traced, "ccd:" + mode, MAX_TRACED)) {
                                    Log.i(TAG, "capture request carries RETRO_CCD_FISHEYE_OPEN = true");
                                }
                            } catch (Throwable ccdError) {
                                if (remember(traced, "ccdError", MAX_TRACED)) {
                                    Log.i(TAG, "ccd fisheye key failed: " + ccdError);
                                }
                            }
                            if (remember(traced, "capture:" + mode, MAX_TRACED)) {
                                Log.i(TAG, "capture metadata carries " + FISH_KEY + " = true");
                            }
                        } catch (Throwable error) {
                            if (remember(traced, "captureError", MAX_TRACED)) Log.i(TAG, "capture flag failed: " + error);
                        }
                    }
                });
        } catch (Throwable error) {
            Log.i(TAG, "capture hook unavailable: " + error);
        }
        installLensTracking(classLoader);
    }

    /**
     * Tracks the lens toggle so the capture hook knows whether the user has it on.
     *
     * <p>The texture request is the object the lens button drives, and it is also re-seeded from the
     * saved preference when the page is built, so it is the most reliable signal.
     */
    private static void installLensTracking(ClassLoader classLoader) {
        try {
            Class<?> request = XposedHelpers.findClass(
                "com.oplus.camera.filter.texturepreview.TexturePreviewRequest", classLoader);
            XposedBridge.hookAllMethods(request, "setRetroFishEyeOpen", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args.length == 1 && param.args[0] instanceof Boolean) {
                        lensOn = (Boolean) param.args[0];
                        writeLensState(lensOn);
                        Log.i(TAG, "lens toggled " + lensOn);
                    }
                }
            });
        } catch (Throwable error) {
            Log.i(TAG, "texture request hook unavailable: " + error);
        }
    }

    /**
     * Records which of the two native halves the camera process has actually mapped.
     *
     * <p>Both are replaced by binding a file over them, and a bind that the app never opens looks
     * exactly like a patch that does not work. {@code /proc/self/maps} is readable from inside the
     * process even when the shell cannot read it, so the resolved paths are written next to the
     * lens state file and logged in one line.
     */
    private static void dumpMaps() {
        StringBuilder hits = new StringBuilder();
        try {
            java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.FileReader(
                "/proc/self/maps"));
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.contains("AlgoInterface") && !line.contains("msnativefilter")) continue;
                    int space = line.indexOf(' ');
                    String path = space < 0 ? line : line.substring(space).trim();
                    if (hits.indexOf(path) >= 0) continue;
                    hits.append(path).append('\n');
                }
            } finally {
                reader.close();
            }
        } catch (Throwable error) {
            hits.append("maps failed: ").append(error);
        }
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(
                "/data/user/0/com.oplus.camera/files/fisheye_maps", false);
            out.write(hits.toString().getBytes("UTF-8"));
            out.close();
        } catch (Throwable error) {
            Log.i(TAG, "maps write failed: " + error);
        }
        Log.i(TAG, "native halves mapped: " + hits.toString().replace('\n', ' '));
    }

    /**
     * The APS fish-eye node is only wanted for the shot, not for the preview that shares the same
     * engine, so the capture window is stamped here and the native getEnable hook stays quiet
     * outside it.
     */
    private static void writeCaptureStamp() {
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(
                "/data/user/0/com.oplus.camera/files/fisheye_capture", false);
            out.write(String.valueOf(System.currentTimeMillis()).getBytes("UTF-8"));
            out.close();
        } catch (Throwable error) {
            Log.i(TAG, "capture stamp write failed: " + error);
        }
    }

    /**
     * The native half (pop_fisheye.cpp) has no JNI handle of its own, so the lens state is handed
     * over as a one-byte file in the app's private directory, which this process owns.
     */
    private static void writeLensState(boolean on) {
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(
                "/data/user/0/com.oplus.camera/files/fisheye_lens", false);
            out.write(on ? '1' : '0');
            out.close();
        } catch (Throwable error) {
            Log.i(TAG, "lens state write failed: " + error);
        }
    }

    /**
     * The toggle is persisted per mode; ask the same preference the presenter reads.
     *
     * <p>{@code ka.l1.e(String)} on the X8U build (7.006.352) is the whole read: it answers true only
     * for {@code retroCamera} and returns {@code DataManager.b(p9/e.x0, false)}, the same key the
     * presenter's {@code h(String, boolean)} writes when the lens is tapped. {@code ia.s1} is the
     * name this call had in the build the class was ported from, kept as a fallback so the lens state
     * still resolves if the obfuscated name moves.
     */
    private static boolean lensFromPreference() {
        ClassLoader loader = hookLoader;
        if (loader == null) return false;
        for (String owner : new String[] {"ka.l1", "ia.s1"}) {
            try {
                Class<?> prefs = XposedHelpers.findClass(owner, loader);
                Object value = XposedHelpers.callStaticMethod(prefs, "e", RETRO_MODE);
                if (value instanceof Boolean) return (Boolean) value;
            } catch (Throwable missing) {
                // next candidate
            }
        }
        return false;
    }

    /**
     * Logs the capability keys the retro page asks for while the lens button is being laid out, so
     * the next device can see which gate answered false. Only keys that look related are logged.
     */
    private static void traceKey(XC_MethodHook.MethodHookParam param) {
        if (param.args == null || param.args.length == 0) return;
        Object key = param.args[0];
        if (!(key instanceof String)) return;
        String text = (String) key;
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        if (!lower.contains("fish") && !lower.contains("lens") && !lower.contains("retro")) return;
        if (remember(traced, text, MAX_TRACED)) Log.i(TAG, "asked " + text + " = " + param.getResult());
    }

    /** Debug-only deduplication with a hard cap, including a stream of vendor-generated keys. */
    private static boolean remember(java.util.Set<String> values, String value, int limit) {
        synchronized (values) {
            if (!values.add(value)) return false;
            while (values.size() > limit) {
                java.util.Iterator<String> iterator = values.iterator();
                if (!iterator.hasNext()) break;
                iterator.next();
                iterator.remove();
            }
            return true;
        }
    }

    /** The stock mode-panel gate: the tile it turns on is never shown. */
    private static boolean isPanelKey(XC_MethodHook.MethodHookParam param) {
        return PANEL_KEY.equals(keyOf(param));
    }

    /** The POP page's lens switches: answered true only while the lens is opted in. */
    private static boolean isFishKey(XC_MethodHook.MethodHookParam param) {
        String key = keyOf(param);
        return key != null && java.util.Arrays.asList(LENS_KEYS).indexOf(key) >= 0;
    }

    private static String keyOf(XC_MethodHook.MethodHookParam param) {
        if (param.args == null || param.args.length == 0) return null;
        Object key = param.args[0];
        return key instanceof String ? (String) key : null;
    }

    /**
     * {@code persist.omnicam.aura.fisheye} has to be an explicit opt-in now: absent, empty, 0 and
     * anything else all mean "hide". Only 1 / on / true bring the old answering-true behaviour back.
     */
    private static boolean optIn() {
        String value = readProp();
        return "1".equals(value) || "on".equalsIgnoreCase(value) || "true".equalsIgnoreCase(value);
    }

    /**
     * The probe switch: answer the panel keys, track the lens, but rewrite nothing on the capture
     * side. Used to tell the camera's own still path apart from the module's guesses.
     */
    private static boolean probeOnly() {
        return "1".equals(readProp(PROBE_PROP));
    }

    /** Diagnostics the verified pipeline no longer needs; {@code persist.omnicam.fedebug=1}. */
    private static boolean debug() {
        return "1".equals(readProp(DEBUG_PROP));
    }

    private static String readProp() {
        return readProp(PROP);
    }

    private static String readProp(String name) {
        try {
            Class<?> type = Class.forName("android.os.SystemProperties");
            return String.valueOf(type.getMethod("get", String.class, String.class)
                .invoke(null, name, ""));
        } catch (Throwable error) {
            return "";
        }
    }
}
