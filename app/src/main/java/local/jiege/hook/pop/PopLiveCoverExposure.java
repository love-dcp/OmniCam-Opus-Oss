package local.jiege.hook.pop;

import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.os.SystemClock;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import local.jiege.hook.common.DataStore;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Props;
import local.jiege.hook.common.Symbols;

/**
 * 防止 POP 实况照片的封面被保存成近黑画面。
 *
 * <p>暗光下，原厂 POP（retroCamera）会给静态封面请求写入约 -5.3 至 -7 EV 的曝光补偿，
 * 并期待自动闪光补足曝光。闪光没有真正触发时，静态封面会暗数档，而内嵌视频仍保持
 * 正常的预览曝光，相册就显示成“第一帧黑”。实测封面为 EV -7.0 / ISO 50 和
 * EV -5.33 / ISO 200，两者 Flash 都是 16（未触发）；闪光真正触发时封面为 EV 0.0。
 *
 * <p>修正范围刻意收窄：只在 POP 模式且实况开启，并检测到原厂准备了低于
 * {@link #TRIGGER_BELOW_UNITS}（-4 EV）的深负括号时生效。此时会同时抬升整组括号中的
 * 负 EV，并清掉配套的手动逐帧曝光时间，让 AE 按修正后的 EV 重新计算 ISO 和快门。
 * 真机日志进一步确认，原厂 APS 在预览决策阶段就生成并使用了这组括号；只在 takePicture
 * 修改 CameraRequestTag 会让 HAL 标准请求变成 0/-1 EV，但 APS 逐帧结果和最终静态封面
 * 仍携带原始的 -3.17/-6.33 EV。因此修正点必须前移到 APSClient 决策结果出口，并同步
 * 修正 {@code com.oplus.MFSRCaptureEVList}。普通预览、POP 静帧以及没有深负括号的请求
 * 都不受影响，不做数字提亮。
 *
 * <p>默认开启，曝光下限为 -1 EV。临时开关：
 * {@code persist.omnicam.pop.livecover=0} 可关闭修复；
 * {@code persist.omnicam.pop.livecoverev=<AE 单位>} 可调整下限（330 单位等于 1 EV）。
 */
final class PopLiveCoverExposure {
    private static final String TAG = "PopPort";
    private static final String POP_MODE = "retroCamera";
    private static final String ENABLED_PROPERTY = "persist.omnicam.pop.livecover";
    private static final String FLOOR_PROPERTY = "persist.omnicam.pop.livecoverev";
    private static final String LIVE_PHOTO_PREFERENCE = "pref_live_photo_key";
    private static final String APS_PROCESSOR =
        "com.oplus.ocs.camera.consumer.ApsProcessor";
    private static final String APS_CLIENT =
        "com.oplus.ocs.camera.consumer.apsAdapter.APSClient";
    private static final String APS_DECISION_RESULT =
        "com.oplus.ocs.camera.consumer.apsAdapter.adapter.ApsAdapterDecision$DecisionResult";
    private static final String APS_CAPTURE_RESULT =
        "com.oplus.ocs.camera.consumer.apsAdapter.adapter.ApsCaptureResult";
    private static final String CAMERA_METADATA_KEY =
        "com.oplus.ocs.camera.producer.device.CameraMetadataKey";
    private static final String MFSR_CAPTURE_EV_KEY = "com.oplus.MFSRCaptureEVList";
    private static final String CAMERA2_IMPL =
        "com.oplus.ocs.camera.producer.device.Camera2Impl";
    private static final String CAMERA_REQUEST_TAG =
        "com.oplus.ocs.camera.common.util.CameraRequestTag";
    private static final String CAPTURE_REQUEST_BUILDER_PROXY =
        "com.oplus.ocs.camera.metadata.parameter.CaptureRequestBuilderProxy";

    /** The camera's AE compensation uses 330 units per EV (same unit as LogLutDirect). */
    private static final int UNITS_PER_EV = 330;
    private static final int DEFAULT_FLOOR_UNITS = -1 * UNITS_PER_EV;
    /** Values at or below -4 EV are the stock night-flash strategy this guard repairs. */
    private static final int TRIGGER_BELOW_UNITS = -4 * UNITS_PER_EV;
    private static final int MAX_AE_EV_UNITS = 990;
    private static final int MIN_AE_EV_UNITS = -MAX_AE_EV_UNITS;
    private static final long LIVE_STATE_TTL_MS = 250L;

    private static volatile String currentMode = "";
    private static volatile String lastReportedMode = "";
    private static volatile Object livePhotoKey;
    private static volatile boolean livePhotoOn;
    private static volatile long livePhotoCheckedAt;
    private static volatile String lastCorrection = "";
    private static volatile String lastRequestCorrection = "";
    private static volatile String lastDecisionCorrection = "";
    private static volatile String lastMfsrCorrection = "";
    private static volatile Object mfsrCaptureEvKey;
    private static final Set<String> EV_PROBES = ConcurrentHashMap.newKeySet();
    private static final Set<String> NEGATIVE_EV_PROBES = ConcurrentHashMap.newKeySet();
    private static final Set<String> EXPOSURE_TIME_PROBES =
        ConcurrentHashMap.newKeySet();
    private static final Set<String> APS_PROBES = ConcurrentHashMap.newKeySet();
    private static final Set<String> DECISION_PROBES = ConcurrentHashMap.newKeySet();
    private static final Set<String> MFSR_PROBES = ConcurrentHashMap.newKeySet();
    private static final Set<String> CAPTURE_RESULT_PROBES =
        ConcurrentHashMap.newKeySet();
    private static final int MAX_EV_PROBES = 64;
    private static final int MAX_NEGATIVE_EV_PROBES = 32;
    private static final int MAX_EXPOSURE_TIME_PROBES = 32;
    private static final int MAX_APS_PROBES = 32;
    private static final int MAX_DECISION_PROBES = 32;
    private static final int MAX_MFSR_PROBES = 16;
    private static final int MAX_CAPTURE_RESULT_PROBES = 64;
    private static ClassLoader classLoader;

    private PopLiveCoverExposure() {}

    static void install(ClassLoader loader) {
        if (Props.getInt(ENABLED_PROPERTY, 1) == 0) {
            Log.i(TAG, "POP live cover exposure guard disabled");
            return;
        }
        classLoader = loader;
        Symbols symbols = Symbols.get();
        trackActiveMode(symbols);

        XposedBridge.hookMethod(symbols.method("ModeSwitch.switch"), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args.length < 2 || !(param.args[1] instanceof String)) return;
                String next = (String) param.args[1];
                updateMode(next);
            }
        });

        XC_MethodHook exposure = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                correct(param);
            }
        };
        Class<?> camera = symbols.cls("CameraImplementation");
        /*
         * XPAN 的同类修复已经证明：该相机版本存在多个“CaptureRequest.Key + Object”写入入口，
         * 只挂已知的 sink/ev 会漏掉最终封面请求。这里按参数结构枚举全部同类 setter，避免
         * 固件改名或某条路径复用其他入口时修复静默失效。
         */
        Set<String> setters = new HashSet<>();
        for (Method method : camera.getDeclaredMethods()) {
            boolean takesKey = false;
            boolean takesValue = false;
            for (Class<?> type : method.getParameterTypes()) {
                if (type == CaptureRequest.Key.class) takesKey = true;
                if (type == Object.class) takesValue = true;
            }
            if (takesKey && takesValue) setters.add(method.getName());
        }
        try {
            setters.add(symbols.name("CameraImplementation.sink"));
        } catch (Throwable error) {
            Log.e(TAG, "POP live cover sink symbol unavailable", error);
        }
        try {
            setters.add(symbols.name("CameraImplementation.ev"));
        } catch (Throwable error) {
            Log.e(TAG, "POP live cover ev symbol unavailable", error);
        }
        for (String setter : setters) {
            XposedBridge.hookAllMethods(camera, setter, exposure);
        }
        installCaptureTagSanitizer(loader);
        installApsDecisionSanitizer(loader);
        installRequestSinkHooks(loader, exposure);
        installApsProbe(loader);
        installApsCaptureResultProbe(loader);
        Log.i(TAG, "POP live cover exposure guard installed, floor="
            + Props.getInt(FLOOR_PROPERTY, DEFAULT_FLOOR_UNITS)
            + " units, setters=" + setters);
    }

    /**
     * Camera2Impl 同时维护两个名称只差大小写的 EV 数组：
     * {@code mCaptureEVList} 供 Camera2 和 APS 读取，{@code mCaptureEvList} 供部分请求路径读取。
     * 必须同步修正两者，否则 HAL 请求虽然变亮，APS 仍会从旧的大写数组写入 -6.3EV。
     */
    private static void installCaptureTagSanitizer(ClassLoader loader) {
        try {
            Class<?> camera2 = XposedHelpers.findClass(CAMERA2_IMPL, loader);
            int hooked = 0;
            for (Method method : camera2.getDeclaredMethods()) {
                if (!"takePicture".equals(method.getName())
                        || method.getParameterTypes().length != 5
                        || !method.getParameterTypes()[0].getName().equals(CAMERA_REQUEST_TAG)) {
                    continue;
                }
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            sanitizeCaptureTag(param.args[0]);
                        } catch (Throwable error) {
                            Log.e(TAG, "POP live cover capture tag correction failed", error);
                        }
                    }
                });
                hooked++;
            }
            /*
             * takePicture 入口之后仍可能通过这两个内部方法重建 CaptureRequest。
             * 在真正写请求前再执行一次同样的窄范围修正，避免后续覆盖把 EV 改回原值。
             */
            XC_MethodHook requestSanitizer = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object tag = findCameraRequestTag(param.args);
                        if (tag != null) sanitizeCaptureTag(tag);
                    } catch (Throwable error) {
                        Log.e(TAG, "POP live cover request tag correction failed", error);
                    }
                }
            };
            XposedBridge.hookAllMethods(camera2, "setCaptureEVList", requestSanitizer);
            XposedBridge.hookAllMethods(camera2, "updateEVListValue", requestSanitizer);
            if (hooked == 0) {
                throw new IllegalStateException("Camera2Impl.takePicture(CameraRequestTag, ...) not found");
            }
            Log.i(TAG, "POP live cover capture tag sanitizer installed, methods=" + hooked
                + ", requestSanitizers=setCaptureEVList,updateEVListValue");
        } catch (Throwable error) {
            Log.e(TAG, "POP live cover capture tag sanitizer unavailable", error);
        }
    }

    private static void sanitizeCaptureTag(Object tag) {
        if (tag == null || !POP_MODE.equals(currentMode) || !livePhotoOn()) return;
        int floor = clamp(
            Props.getInt(FLOOR_PROPERTY, DEFAULT_FLOOR_UNITS),
            MIN_AE_EV_UNITS, 0);
        String upperBefore = evListText(tag, "mCaptureEVList");
        String lowerBefore = evListText(tag, "mCaptureEvList");
        String exposureTimeBefore = arrayText(tag, "mCaptureEtList");
        boolean upperChanged = sanitizeEvListField(tag, "mCaptureEVList", floor);
        boolean lowerChanged = sanitizeEvListField(tag, "mCaptureEvList", floor);
        if (!upperChanged && !lowerChanged) return;
        boolean exposureTimeCleared = clearCaptureExposureTimes(tag);
        String signature = upperBefore + "/" + lowerBefore + "->"
            + evListText(tag, "mCaptureEVList") + "/" + evListText(tag, "mCaptureEvList")
            + ", exposureTimes=" + exposureTimeBefore + "->"
            + arrayText(tag, "mCaptureEtList");
        if (signature.equals(lastCorrection)) return;
        lastCorrection = signature;
        Log.i(TAG, "POP live cover capture tag EV lists corrected " + signature
            + ", exposureCompensation="
            + XposedHelpers.getIntField(tag, "mExposureCompensation")
            + ", manualExposureCleared=" + exposureTimeCleared
            + ", mode=" + currentMode);
    }

    /**
     * APS 在预览决策阶段就生成并缓存了实况的曝光括号。只在 takePicture 修改
     * CameraRequestTag 会晚于原生 APS 的决策，日志中表现为请求已改为 0/-1 EV，
     * 但逐帧结果和最终封面仍按原始的 0/-3.17/-6.33 EV 生成。
     *
     * <p>这里同时挂同步 previewDecision 的返回值和异步 fillDecisionResult 的输出，
     * 在括号第一次离开 APSClient 前修正。copyFrom 只兜底检查复制后的决策对象，
     * 防止其他入口绕过前两处。
     */
    private static void installApsDecisionSanitizer(ClassLoader loader) {
        try {
            Class<?> decision = XposedHelpers.findClass(APS_DECISION_RESULT, loader);
            XC_MethodHook sanitizer = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.getResult() != null
                                && decision.isInstance(param.getResult())) {
                            sanitizeDecisionResult(
                                param.getResult(), methodName(param.method));
                        }
                        if (param.args != null) {
                            for (Object arg : param.args) {
                                if (arg != null && decision.isInstance(arg)) {
                                    sanitizeDecisionResult(arg, methodName(param.method));
                                }
                            }
                        }
                        if (param.thisObject != null
                                && decision.isInstance(param.thisObject)) {
                            sanitizeDecisionResult(
                                param.thisObject, methodName(param.method));
                        }
                    } catch (Throwable error) {
                        Log.e(TAG, "POP live cover APS decision correction failed", error);
                    }
                }
            };

            Class<?> client = XposedHelpers.findClass(APS_CLIENT, loader);
            int hooked = 0;
            for (Method method : client.getDeclaredMethods()) {
                boolean fill = "fillDecisionResult".equals(method.getName());
                boolean preview = "previewDecision".equals(method.getName())
                    && !java.lang.reflect.Modifier.isNative(method.getModifiers())
                    && method.getParameterTypes().length == 1
                    && decision.isAssignableFrom(method.getReturnType());
                if (!fill && !preview) continue;
                XposedBridge.hookMethod(method, sanitizer);
                hooked++;
            }
            XposedBridge.hookAllMethods(decision, "copyFrom", sanitizer);
            if (hooked == 0) {
                throw new IllegalStateException(
                    "APSClient decision result entry points not found");
            }
            Log.i(TAG, "POP live cover APS decision sanitizer installed, clientHooks="
                + hooked + ", copyFrom=checked");
        } catch (Throwable error) {
            Log.e(TAG, "POP live cover APS decision sanitizer unavailable", error);
        }
    }

    private static String methodName(java.lang.reflect.Member method) {
        if (method == null) return "?";
        return method.getDeclaringClass().getSimpleName() + "." + method.getName();
    }

    private static void sanitizeDecisionResult(Object decision, String origin) {
        if (decision == null || !POP_MODE.equals(currentMode) || !livePhotoOn()) {
            return;
        }
        Object value;
        try {
            value = XposedHelpers.getObjectField(decision, "mCaptureEVList");
        } catch (Throwable ignored) {
            return;
        }
        if (!(value instanceof int[])) return;
        int[] evList = (int[]) value;
        if (!hasDeepNegative(evList)) return;

        String before = Arrays.toString(evList);
        int floor = clamp(
            Props.getInt(FLOOR_PROPERTY, DEFAULT_FLOOR_UNITS),
            MIN_AE_EV_UNITS, 0);
        if (!sanitizeEvArray(evList, floor)) return;
        String captureEtBefore = arrayText(decision, "mCaptureETList");
        boolean manualExposureCleared = clearDecisionExposureTimes(decision);

        String signature = origin + "|" + before + "->" + Arrays.toString(evList)
            + "|et=" + captureEtBefore + "->" + arrayText(decision, "mCaptureETList");
        if (DECISION_PROBES.size() < MAX_DECISION_PROBES
                && DECISION_PROBES.add(signature)) {
            Log.i(TAG, "POP live cover APS decision EV list corrected origin=" + origin
                + ", before=" + before + ", after=" + Arrays.toString(evList)
                + ", captureETList=" + captureEtBefore + "->"
                + arrayText(decision, "mCaptureETList")
                + ", manualExposureCleared=" + manualExposureCleared
                + ", mode=" + currentMode);
        }
        if (!signature.equals(lastDecisionCorrection)) {
            lastDecisionCorrection = signature;
        }
    }

    private static Object findCameraRequestTag(Object[] args) {
        if (args == null) return null;
        for (Object arg : args) {
            if (arg != null && arg.getClass().getName().equals(CAMERA_REQUEST_TAG)) {
                return arg;
            }
        }
        return null;
    }

    private static boolean sanitizeEvListField(Object tag, String fieldName, int floor) {
        Object value;
        try {
            value = XposedHelpers.getObjectField(tag, fieldName);
        } catch (Throwable ignored) {
            return false;
        }
        if (!(value instanceof int[])) return false;
        int[] evList = (int[]) value;
        if (!hasDeepNegative(evList)) return false;
        return sanitizeEvArray(evList, floor);
    }

    private static boolean hasDeepNegative(int[] evList) {
        for (int original : evList) {
            if (original <= TRIGGER_BELOW_UNITS) return true;
        }
        return false;
    }

    private static boolean sanitizeEvArray(int[] evList, int floor) {
        boolean changed = false;
        for (int i = 0; i < evList.length; i++) {
            int original = evList[i];
            int effective = Math.max(original, floor);
            if (effective != original) {
                evList[i] = effective;
                changed = true;
            }
        }
        return changed;
    }

    /**
     * APS 下发的曝光时间数组与原始括号一一对应。Camera2Impl.takePicture 在逐帧请求中会
     * 把 {@code mCaptureEtList[i]} 写成 SENSOR_EXPOSURE_TIME，即使前面的
     * CONTROL_AE_EXPOSURE_COMPENSATION 已改浅，这个手动快门仍会把画面压回原厂深负曝光。
     * 清空数组后该段逻辑不再写入手动快门，改由 HAL 的 AE 根据修正后的括号重新计算。
     */
    private static boolean clearCaptureExposureTimes(Object tag) {
        return clearLongArrayField(tag, "mCaptureEtList");
    }

    /**
     * CameraRequestTag 使用 mCaptureEtList，DecisionResult 使用 mCaptureETList；
     * 两者只差字段名中的大小写，必须分别清理，不能用同一个反射字段名。
     */
    private static boolean clearDecisionExposureTimes(Object decision) {
        return clearLongArrayField(decision, "mCaptureETList");
    }

    private static boolean clearLongArrayField(Object target, String fieldName) {
        Object value;
        try {
            value = XposedHelpers.getObjectField(target, fieldName);
        } catch (Throwable ignored) {
            return false;
        }
        if (!(value instanceof long[]) || ((long[]) value).length == 0) return false;
        try {
            XposedHelpers.setObjectField(target, fieldName, null);
            return true;
        } catch (Throwable error) {
            Log.e(TAG, "POP live cover manual exposure list clear failed", error);
            return false;
        }
    }

    private static String evListText(Object tag, String fieldName) {
        return arrayText(tag, fieldName);
    }

    private static String arrayText(Object tag, String fieldName) {
        try {
            Object value = XposedHelpers.getObjectField(tag, fieldName);
            if (value instanceof int[]) return Arrays.toString((int[]) value);
            if (value instanceof long[]) return Arrays.toString((long[]) value);
            return "null";
        } catch (Throwable ignored) {
            return "missing";
        }
    }

    /**
     * 部分封面请求绕过相机自己的 setter，经 OPlus 的 CaptureRequestBuilderProxy 汇总，再由代理写入
     * 不可变的 CaptureRequest.Builder。实际日志确认最终请求经过前者的
     * {@code setParameter(CaptureRequest.Key, Object)}，而模块原先只挂了后者，因此 HAL 仍收到
     * -7 EV。这里先挂代理入口，并保留 Builder 作为兜底；两者仍只在 POP 实况且低于 -4 EV 时修改。
     */
    private static void installRequestSinkHooks(
            ClassLoader loader, XC_MethodHook exposure) {
        try {
            Class<?> proxy = XposedHelpers.findClass(CAPTURE_REQUEST_BUILDER_PROXY, loader);
            XposedHelpers.findAndHookMethod(
                proxy, "setParameter", CaptureRequest.Key.class, Object.class, exposure);
            Log.i(TAG, "POP live cover CaptureRequestBuilderProxy hook installed");
        } catch (Throwable error) {
            Log.e(TAG, "POP live cover CaptureRequestBuilderProxy hook unavailable", error);
        }
        try {
            Class<?> builder = XposedHelpers.findClass(
                "android.hardware.camera2.CaptureRequest$Builder", loader);
            XposedHelpers.findAndHookMethod(
                builder, "set", CaptureRequest.Key.class, Object.class, exposure);
            Log.i(TAG, "POP live cover CaptureRequest.Builder fallback installed");
        } catch (Throwable error) {
            Log.e(TAG, "POP live cover CaptureRequest.Builder fallback unavailable", error);
        }
    }

    /**
     * APS 的静态封面由 addPictureMeta 汇总相机请求和结果。这里只记录 POP 实况下的 EV，
     * 并列出 CameraRequestTag 中名称与曝光相关的数值字段，用来区分 EV 来自请求、
     * CaptureResult，还是应用层请求标签。
     */
    private static void installApsProbe(ClassLoader loader) {
        try {
            Class<?> processor = XposedHelpers.findClass(APS_PROCESSOR, loader);
            XposedBridge.hookAllMethods(processor, "addPictureMeta", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        probeApsMeta(param);
                    } catch (Throwable error) {
                        Log.e(TAG, "POP live cover APS probe failed", error);
                    }
                }
            });
            Log.i(TAG, "POP live cover APS metadata probe installed");
        } catch (Throwable error) {
            Log.e(TAG, "POP live cover APS metadata probe unavailable", error);
        }
    }

    /**
     * 记录每个静态帧从 HAL 元数据构造出的 ApsCaptureResult。这样可以直接看到
     * 0/-3.17/-6.33 EV 是来自普通 CaptureResult 的逐帧结果，还是来自请求网格，
     * 也能确认 mIndex 与最终封面落点。
     */
    private static void installApsCaptureResultProbe(ClassLoader loader) {
        try {
            Class<?> result = XposedHelpers.findClass(APS_CAPTURE_RESULT, loader);
            Class<?> totalResult = XposedHelpers.findClass(
                "com.oplus.ocs.camera.consumer.apsAdapter.adapter.ApsTotalResult",
                loader);
            XC_MethodHook probe = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        probeApsCaptureResult(param);
                    } catch (Throwable error) {
                        Log.e(TAG, "POP live cover capture result probe failed", error);
                    }
                }
            };
            int hooked = 0;
            for (java.lang.reflect.Constructor<?> constructor
                    : result.getDeclaredConstructors()) {
                Class<?>[] types = constructor.getParameterTypes();
                if (types.length == 2 && types[0].isAssignableFrom(totalResult)) {
                    XposedBridge.hookMethod(constructor, probe);
                    hooked++;
                }
            }
            if (hooked == 0) {
                throw new IllegalStateException("ApsCaptureResult constructor not found");
            }
            Log.i(TAG, "POP live cover capture result probe installed, constructors="
                + hooked);
        } catch (Throwable error) {
            Log.e(TAG, "POP live cover capture result probe unavailable", error);
        }
    }

    private static void probeApsCaptureResult(XC_MethodHook.MethodHookParam param) {
        if (!POP_MODE.equals(currentMode) || !livePhotoOn()) return;
        Object result = param.thisObject;
        int index = XposedHelpers.getIntField(result, "mIndex");
        Object exposureTime = XposedHelpers.getObjectField(result, "mSensorExposureTime");
        Object sensitivity = XposedHelpers.getObjectField(result, "mSensorSensitivity");
        Object total = XposedHelpers.callMethod(result, "getTotalResult");
        Object resultEv = XposedHelpers.callMethod(
            total, "get", CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION);
        Object request = XposedHelpers.callMethod(total, "getRequest");
        Object requestEv = null;
        String mfsrEv = "null";
        if (request instanceof CaptureRequest) {
            CaptureRequest captureRequest = (CaptureRequest) request;
            requestEv = captureRequest.get(
                CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION);
            Object mfsrKey = mfsrCaptureEvKey();
            if (mfsrKey instanceof CaptureRequest.Key) {
                try {
                    @SuppressWarnings("unchecked")
                    CaptureRequest.Key<Object> key = (CaptureRequest.Key<Object>) mfsrKey;
                    Object value = captureRequest.get(key);
                    mfsrEv = value instanceof int[]
                        ? Arrays.toString((int[]) value) : String.valueOf(value);
                } catch (Throwable ignored) {
                }
            }
        }
        String signature = index + "|" + exposureTime + "|" + sensitivity + "|"
            + resultEv + "|" + requestEv + "|" + mfsrEv;
        if (CAPTURE_RESULT_PROBES.size() >= MAX_CAPTURE_RESULT_PROBES
                || !CAPTURE_RESULT_PROBES.add(signature)) {
            return;
        }
        Log.i(TAG, "POP live cover capture result index=" + index
            + ", exposureTime=" + exposureTime + ", iso=" + sensitivity
            + ", resultEv=" + resultEv + ", requestEv=" + requestEv
            + ", requestMfsrEv=" + mfsrEv + ", mode=" + currentMode);
    }

    private static Object mfsrCaptureEvKey() {
        Object key = mfsrCaptureEvKey;
        if (key != null) return key;
        try {
            Class<?> metadataKey = XposedHelpers.findClass(CAMERA_METADATA_KEY, classLoader);
            key = XposedHelpers.getStaticObjectField(
                metadataKey, "KEY_MFSR_CAPTURE_EV_LIST");
            mfsrCaptureEvKey = key;
        } catch (Throwable error) {
            Log.e(TAG, "POP live cover MFSR key unavailable", error);
        }
        return key;
    }

    private static void probeApsMeta(XC_MethodHook.MethodHookParam param) {
        if (!POP_MODE.equals(currentMode) || !livePhotoOn()) return;
        Object requestEv = null;
        Object resultEv = null;
        Object tag = null;
        Object captureResult = null;
        String upperEvList = "null";
        String lowerEvList = "null";
        String captureEtList = "null";
        int exposureCompensation = Integer.MIN_VALUE;
        for (Object arg : param.args) {
            if (arg instanceof CaptureRequest) {
                requestEv = ((CaptureRequest) arg).get(
                    CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION);
            } else if (arg instanceof android.hardware.camera2.CaptureResult) {
                resultEv = ((android.hardware.camera2.CaptureResult) arg).get(
                    CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION);
            } else if (arg != null
                    && arg.getClass().getName().endsWith(".CameraRequestTag")) {
                tag = arg;
                try {
                    upperEvList = evListText(arg, "mCaptureEVList");
                    lowerEvList = evListText(arg, "mCaptureEvList");
                    captureEtList = arrayText(arg, "mCaptureEtList");
                    exposureCompensation =
                        XposedHelpers.getIntField(arg, "mExposureCompensation");
                } catch (Throwable ignored) {
                }
            } else if (arg != null
                    && arg.getClass().getName().endsWith(".ApsCaptureResult")) {
                captureResult = arg;
                try {
                    Object total = XposedHelpers.callMethod(arg, "getTotalResult");
                    if (total != null) {
                        resultEv = XposedHelpers.callMethod(
                            total, "get", CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION);
                    }
                } catch (Throwable error) {
                    Log.e(TAG, "POP live cover APS result EV unavailable", error);
                }
            }
        }
        String tagEv = tagExposureFields(tag);
        String signature = String.valueOf(param.method) + "|" + requestEv + "|"
            + resultEv + "|" + tagEv + "|" + upperEvList + "|" + lowerEvList
            + "|" + captureEtList + "|" + exposureCompensation + "|" + captureResult;
        if (APS_PROBES.size() >= MAX_APS_PROBES || !APS_PROBES.add(signature)) return;
        Log.i(TAG, "POP live cover APS meta requestEv=" + requestEv
            + ", resultEv=" + resultEv + ", tag=" + tagEv
            + ", captureEVList=" + upperEvList
            + ", captureEvList=" + lowerEvList
            + ", captureEtList=" + captureEtList
            + ", exposureCompensation=" + exposureCompensation
            + ", method=" + param.method);
    }

    private static String tagExposureFields(Object tag) {
        if (tag == null) return "null";
        StringBuilder out = new StringBuilder("{");
        int count = 0;
        for (java.lang.reflect.Field field : tag.getClass().getDeclaredFields()) {
            String name = field.getName();
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            if (!lower.contains("exposure")
                    && !lower.contains("compens")
                    && !lower.equals("ev")
                    && !lower.endsWith("ev")
                    && !lower.contains("evvalue")) {
                continue;
            }
            try {
                field.setAccessible(true);
                Object value = field.get(tag);
                if (!(value instanceof Number) && !(value instanceof Boolean)
                        && !(value instanceof String)) {
                    continue;
                }
                if (count++ > 0) out.append(", ");
                out.append(name).append('=').append(value);
                if (count >= 16) break;
            } catch (Throwable ignored) {
            }
        }
        return out.append('}').toString();
    }

    /**
     * 冷启动可能直接进入 POP，不经过 ModeSwitch.switch。BaseMode 真正创建采集会话，
     * 其 U0 字段就是相机其余部分使用的模式名。观察这个边界可以保证进程重启后和手动
     * 切模式后都能正确限定修复范围。
     */
    private static void trackActiveMode(Symbols symbols) {
        XposedBridge.hookAllMethods(
            symbols.cls("BaseMode"), symbols.name("BaseMode.buildSession"),
            new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object mode = XposedHelpers.getObjectField(param.thisObject, "U0");
                        updateMode(mode == null ? "" : String.valueOf(mode));
                    } catch (Throwable error) {
                        Log.e(TAG, "POP live cover active mode unavailable", error);
                    }
                }
            });
    }

    private static void updateMode(String mode) {
        if (mode == null || mode.isEmpty() || mode.equals(currentMode)) return;
        currentMode = mode;
        if (!mode.equals(lastReportedMode)) {
            lastReportedMode = mode;
            Log.i(TAG, "POP live cover active mode=" + mode);
        }
    }

    private static void correct(XC_MethodHook.MethodHookParam param) {
        if (!POP_MODE.equals(currentMode) || param.args == null || param.args.length < 2) return;

        int keyIndex = -1;
        for (int i = 0; i < param.args.length; i++) {
            if (param.args[i] instanceof CaptureRequest.Key) {
                keyIndex = i;
                break;
            }
        }
        if (keyIndex < 0 || keyIndex + 1 >= param.args.length) {
            return;
        }

        Object rawValue = param.args[keyIndex + 1];
        boolean live = livePhotoOn();
        String entry = param.method == null ? "?"
            : param.method.getDeclaringClass().getName() + "." + param.method.getName();
        if (rawValue instanceof int[]) {
            correctEvListRequestValue(param, keyIndex, (int[]) rawValue, live, entry);
            return;
        }
        if (!(rawValue instanceof Number)) return;
        int original = ((Number) rawValue).intValue();
        if (param.args[keyIndex] == CaptureRequest.SENSOR_EXPOSURE_TIME && live) {
            long exposureTime = ((Number) rawValue).longValue();
            String probe = Thread.currentThread().getName() + "|" + entry + "|"
                + exposureTime;
            if (EXPOSURE_TIME_PROBES.size() < MAX_EXPOSURE_TIME_PROBES
                    && EXPOSURE_TIME_PROBES.add(probe)) {
                Log.i(TAG, "POP live cover sensor exposure time=" + exposureTime
                    + ", entry=" + entry + ", thread=" + Thread.currentThread().getName());
            }
            return;
        }
        if (param.args[keyIndex] != CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION) {
            return;
        }
        String probe = Thread.currentThread().getName() + "|" + entry + "|" + original + "|" + live;
        if (EV_PROBES.size() < MAX_EV_PROBES && EV_PROBES.add(probe)) {
            Log.i(TAG, "POP live cover EV probe original=" + original
                + " (" + (original / (double) UNITS_PER_EV) + " EV), live=" + live
                + ", entry=" + entry + ", thread=" + Thread.currentThread().getName());
        }
        if (original > TRIGGER_BELOW_UNITS || !live) return;
        String negativeProbe =
            Thread.currentThread().getName() + "|" + entry + "|" + original;
        if (NEGATIVE_EV_PROBES.size() < MAX_NEGATIVE_EV_PROBES
                && NEGATIVE_EV_PROBES.add(negativeProbe)) {
            Log.i(TAG, "POP live cover negative EV source original=" + original
                + " (" + (original / (double) UNITS_PER_EV) + " EV), entry=" + entry
                + stackSnippet());
        }

        int floor = clamp(
            Props.getInt(FLOOR_PROPERTY, DEFAULT_FLOOR_UNITS),
            MIN_AE_EV_UNITS, 0);
        int effective = Math.max(original, floor);
        if (effective == original) return;
        param.args[keyIndex + 1] = Integer.valueOf(effective);

        String signature = entry + "|" + original + "|" + effective;
        if (signature.equals(lastRequestCorrection)) return;
        lastRequestCorrection = signature;
        Log.i(TAG, "POP live cover exposure raised original=" + original
            + " (" + (original / (double) UNITS_PER_EV) + " EV), effective=" + effective
            + " (" + (effective / (double) UNITS_PER_EV) + " EV), mode=" + currentMode
            + ", entry=" + entry);
    }

    /**
     * Camera2Impl 还会把整组括号经私有键 com.oplus.MFSRCaptureEVList 写入 HAL。
     * 该键不是标准的 AE_EXPOSURE_COMPENSATION，原修复因此只观测和修正了单帧 EV，
     * 却可能把原始深负括号继续交给多帧合成器。这里对已知键和名称明确包含
     * CaptureEVList 的键执行同样的窄范围修正。
     */
    private static void correctEvListRequestValue(
            XC_MethodHook.MethodHookParam param,
            int keyIndex,
            int[] evList,
            boolean live,
            String entry) {
        Object keyObject = param.args[keyIndex];
        if (!(keyObject instanceof CaptureRequest.Key)) return;
        String keyName = ((CaptureRequest.Key<?>) keyObject).getName();
        if (!isCaptureEvListKey(keyName)) return;
        String before = Arrays.toString(evList);
        if (live && MFSR_PROBES.size() < MAX_MFSR_PROBES
                && MFSR_PROBES.add(entry + "|" + keyName + "|" + before)) {
            Log.i(TAG, "POP live cover MFSR EV request key=" + keyName
                + ", value=" + before + ", entry=" + entry
                + ", mode=" + currentMode);
        }
        if (!live || !hasDeepNegative(evList)) return;
        int floor = clamp(
            Props.getInt(FLOOR_PROPERTY, DEFAULT_FLOOR_UNITS),
            MIN_AE_EV_UNITS, 0);
        if (!sanitizeEvArray(evList, floor)) return;
        String after = Arrays.toString(evList);
        String signature = entry + "|" + keyName + "|" + before + "->" + after;
        if (signature.equals(lastMfsrCorrection)) return;
        lastMfsrCorrection = signature;
        Log.i(TAG, "POP live cover MFSR EV request corrected key=" + keyName
            + ", before=" + before + ", after=" + after
            + ", floor=" + floor + ", entry=" + entry);
    }

    private static boolean isCaptureEvListKey(String name) {
        if (name == null) return false;
        if (MFSR_CAPTURE_EV_KEY.equals(name)) return true;
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("mfsrcaptureevlist")
            || lower.contains("captureevlist")
            || lower.contains("capture_ev_list");
    }

    /**
     * 原厂切换模式时会把 POP 自己的实况值换入共享的 {@code pref_live_photo_key}，因此
     * 这里读到的是 POP 当前状态，而不是用户进入 POP 前那个模式的状态。短缓存避免每个
     * 曝光请求都访问一次数据仓库。
     */
    private static boolean livePhotoOn() {
        long now = SystemClock.elapsedRealtime();
        long checked = livePhotoCheckedAt;
        if (checked != 0L && now - checked < LIVE_STATE_TTL_MS) return livePhotoOn;
        try {
            Symbols symbols = Symbols.get();
            Object key = livePhotoKey;
            if (key == null) {
                key = symbols.call("DataKeys.prefs", null, String.class, LIVE_PHOTO_PREFERENCE);
                livePhotoKey = key;
            }
            Object value = DataStore.get(symbols, classLoader, key, "");
            livePhotoOn = Boolean.TRUE.equals(value)
                || "on".equals(value) || "auto".equals(value);
        } catch (Throwable error) {
            livePhotoOn = false;
            Log.e(TAG, "POP live cover state unavailable", error);
        } finally {
            livePhotoCheckedAt = now;
        }
        return livePhotoOn;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /** 记录负 EV 的写入者，定位最终封面请求到底从哪个 setter 进入。 */
    private static String stackSnippet() {
        StringBuilder text = new StringBuilder(", stack=");
        StackTraceElement[] frames = new Throwable().getStackTrace();
        int added = 0;
        for (StackTraceElement frame : frames) {
            String cls = frame.getClassName();
            if (cls.startsWith("local.jiege")
                    || cls.startsWith("de.robv")
                    || cls.startsWith("java.lang.reflect")
                    || cls.contains("XposedBridge")
                    || cls.contains("LSPosed")
                    || cls.contains(".k.") && frame.getMethodName().startsWith("proceed")
                    || frame.getMethodName().equals("intercept")) {
                continue;
            }
            if (added > 0) text.append(" <- ");
            text.append(cls).append('.').append(frame.getMethodName())
                .append(':').append(frame.getLineNumber());
            if (++added >= 14) break;
        }
        return text.toString();
    }
}
