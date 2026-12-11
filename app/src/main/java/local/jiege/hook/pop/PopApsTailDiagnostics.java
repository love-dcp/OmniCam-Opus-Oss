package local.jiege.hook.pop;

import android.os.SystemClock;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodHook.MethodHookParam;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Props;

/**
 * Temporary trace for the final APS frame-merge stage behind the front POP capture.
 *
 * <p>The camera can receive all picture buffers and still lose onFinishAddFrame. These hooks
 * distinguish a missing frame, a frame-count mismatch, a failure inside processImages, and a lost
 * application callback without retaining image buffers or byte arrays.
 *
 * <p>Enable with {@code persist.omnicam.pop.apsdiag=1} before opening a fresh camera process.
 */
final class PopApsTailDiagnostics {
    private static final String TAG = "PopApsTail";
    private static final String SDK = "com.oplus.ocs.camera.";
    private static final String ADAPTER =
        SDK + "consumer.apsAdapter.adapter.ApsCaptureAdapterImpl";
    private static final String CLIENT = SDK + "consumer.apsAdapter.APSClient";
    private static final String PARAMETERS =
        SDK + "consumer.apsAdapter.adapter.ApsParameters";
    private static final String PROCESSOR = SDK + "consumer.ApsProcessor";
    private static final String CONSUMER = SDK + "consumer.ConsumerImpl";
    private static final int IMAGE = 1;
    private static final int META = 2;
    private static final int CATEGORY = 3;
    private static final int COUNT = 4;

    private PopApsTailDiagnostics() {}

    static void install(ClassLoader classLoader) {
        if (Props.getInt("persist.omnicam.pop.apsdiag", 0) == 0) {
            Log.i(TAG, "APS tail diagnostics off");
            return;
        }
        try {
            Class<?> keys = XposedHelpers.findClass(PARAMETERS, classLoader);
            final KeySet parameters = KeySet.load(keys);
            hookAdapter(classLoader, parameters);
            hookClient(classLoader, parameters);
            hookCallback(classLoader, PROCESSOR, parameters,
                "afterProcessImage", "onFirstCaptureFrameAdd", "notifyLastCaptureFrame",
                "afterAddFrame");
            hookCallback(classLoader, CONSUMER, parameters, "onFinishAddFrame");
            Log.i(TAG, "APS tail diagnostics installed");
        } catch (Throwable error) {
            Log.e(TAG, "APS tail diagnostics unavailable", error);
        }
    }

    private static void hookAdapter(ClassLoader classLoader, KeySet keys) {
        Class<?> adapter = XposedHelpers.findClass(ADAPTER, classLoader);
        XposedBridge.hookAllMethods(adapter, "addFrameAndProcessImage", new StageHook(
            "addFrameAndProcessImage", keys, CATEGORY));
        XposedBridge.hookAllMethods(adapter, "countAddFrame", new StageHook(
            "countAddFrame", keys, COUNT));
        XposedBridge.hookAllMethods(adapter, "addImage", new StageHook(
            "addImage", keys, IMAGE));
        XposedBridge.hookAllMethods(adapter, "addMetadata", new StageHook(
            "addMetadata", keys, META));
    }

    private static void hookClient(ClassLoader classLoader, KeySet keys) {
        Class<?> client = XposedHelpers.findClass(CLIENT, classLoader);
        XposedBridge.hookAllMethods(client, "processImages", new ProcessHook(keys));
    }

    private static void hookCallback(ClassLoader classLoader, String className, KeySet keys,
            String... names) {
        Class<?> target;
        try {
            target = XposedHelpers.findClass(className, classLoader);
        } catch (Throwable error) {
            Log.e(TAG, "callback class unavailable: " + className, error);
            return;
        }
        for (String name : names) {
            XposedBridge.hookAllMethods(target, name, new CallbackHook(name, keys));
        }
    }

    private static final class StageHook extends XC_MethodHook {
        private final String name;
        private final KeySet keys;
        private final int kind;

        StageHook(String name, KeySet keys, int kind) {
            this.name = name;
            this.keys = keys;
            this.kind = kind;
        }

        @Override protected void beforeHookedMethod(MethodHookParam param) {
            try {
                param.setObjectExtra("pop.aps.started", SystemClock.elapsedRealtime());
                Log.i(TAG, name + " begin " + describeArgs(param.args, kind, keys));
            } catch (Throwable error) {
                Log.e(TAG, name + " begin log failed", error);
            }
        }

        @Override protected void afterHookedMethod(MethodHookParam param) {
            long started = extraLong(param, "pop.aps.started");
            long elapsed = started == 0L ? -1L : SystemClock.elapsedRealtime() - started;
            if (param.getThrowable() != null) {
                Log.e(TAG, name + " failed after " + elapsed + " ms", param.getThrowable());
                return;
            }
            Log.i(TAG, name + " done after " + elapsed + " ms result="
                + describeObject(param.getResult()) + state(param, kind, keys));
        }
    }

    private static final class ProcessHook extends XC_MethodHook {
        private final KeySet keys;

        ProcessHook(KeySet keys) {
            this.keys = keys;
        }

        @Override protected void beforeHookedMethod(MethodHookParam param) {
            param.setObjectExtra("pop.aps.started", SystemClock.elapsedRealtime());
            Log.i(TAG, "processImages begin args=" + describeArgs(param.args, 0, keys)
                + " thread=" + Thread.currentThread().getName());
        }

        @Override protected void afterHookedMethod(MethodHookParam param) {
            long started = extraLong(param, "pop.aps.started");
            long elapsed = started == 0L ? -1L : SystemClock.elapsedRealtime() - started;
            if (param.getThrowable() != null) {
                Log.e(TAG, "processImages failed after " + elapsed + " ms", param.getThrowable());
            } else {
                Log.i(TAG, "processImages done after " + elapsed + " ms result="
                    + describeObject(param.getResult()));
            }
        }
    }

    private static final class CallbackHook extends XC_MethodHook {
        private final String name;
        private final KeySet keys;

        CallbackHook(String name, KeySet keys) {
            this.name = name;
            this.keys = keys;
        }

        @Override protected void beforeHookedMethod(MethodHookParam param) {
            Log.i(TAG, name + " callback " + describeArgs(param.args, 0, keys)
                + " thread=" + Thread.currentThread().getName());
        }
    }

    private static String describeArgs(Object[] args, int kind, KeySet keys) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (i > 0) out.append(", ");
            Object value = args[i];
            if (value instanceof String[]) {
                out.append(Arrays.toString((String[]) value));
            } else if (kind == IMAGE && value != null) {
                out.append("image[").append(item(value, keys)).append(']');
            } else if (kind == META && value != null) {
                out.append("meta[").append(meta(value, keys)).append(']');
            } else if (kind == CATEGORY || kind == COUNT) {
                out.append(simple(value));
            } else {
                out.append(describeObject(value));
            }
        }
        return out.toString();
    }

    private static String item(Object item, KeySet keys) {
        return "frame=" + value(item, keys.frame)
            + ",timestamp=" + value(item, keys.timestamp)
            + ",role=" + value(item, keys.role)
            + ",burst=" + value(item, keys.burst);
    }

    private static String meta(Object meta, KeySet keys) {
        return "mergeIdentity=" + value(meta, keys.mergeIdentity)
            + ",mergeNumber=" + value(meta, keys.mergeNumber)
            + ",end=" + value(meta, keys.endOfCapture)
            + ",frame=" + value(meta, keys.frame)
            + ",streams=" + value(meta, keys.captureStreamNumber)
            + ",requestNum=" + value(meta, keys.requestNum)
            + ",useTuning=" + value(meta, keys.useTuningData)
            + ",mixedFormat=" + value(meta, keys.mixedFormat)
            + ",algorithms=" + describeObject(value(meta, keys.algorithms));
    }

    private static String state(MethodHookParam param, int kind, KeySet keys) {
        if (kind != IMAGE && kind != META) return "";
        try {
            Object item = param.args[0];
            Object timestamp = value(item, keys.timestamp);
            Object map = XposedHelpers.getObjectField(param.thisObject, "mImageProcessMap");
            if (!(map instanceof Map) || timestamp == null) return ", state=unavailable";
            Object category = ((Map<?, ?>) map).get(timestamp);
            if (category == null) return ", state=missing";
            Object images = XposedHelpers.getObjectField(category, "mImageItemList");
            Object meta = XposedHelpers.getObjectField(category, "mMetaItem");
            int imageCount = images instanceof List ? ((List<?>) images).size() : -1;
            int streamCount = meta == null ? -1
                : intValue(value(meta, keys.captureStreamNumber), -1);
            int requestNum = meta == null ? -1
                : intValue(value(meta, keys.requestNum), -1);
            Object needMeta = item == null ? null : value(item, keys.needMetaData);
            boolean valid = Boolean.TRUE.equals(
                XposedHelpers.callMethod(category, "isValid"));
            return ", state=images:" + imageCount + ",streams:" + streamCount
                + ",requestNum:" + requestNum + ",itemMeta:" + needMeta
                + ",valid:" + valid;
        } catch (Throwable error) {
            return ", state=error:" + error.getClass().getSimpleName();
        }
    }

    private static int intValue(Object value, int fallback) {
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private static Object value(Object target, Object key) {
        if (target == null || key == null) return null;
        try {
            return XposedHelpers.callMethod(target, "get", key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String simple(Object value) {
        if (value == null) return "null";
        try {
            Object list = XposedHelpers.getObjectField(value, "mImageItemList");
            Object meta = XposedHelpers.getObjectField(value, "mMetaItem");
            Object map = XposedHelpers.getObjectField(value, "mImageProcessMap");
            int size = list instanceof List ? ((List<?>) list).size() : -1;
            int active = map instanceof Map ? ((Map<?, ?>) map).size() : -1;
            return value.getClass().getSimpleName() + "(images=" + size
                + ",active=" + active + ",meta=" + describeObject(meta) + ")";
        } catch (Throwable ignored) {
            return describeObject(value);
        }
    }

    private static long extraLong(MethodHookParam param, String name) {
        Object value = param.getObjectExtra(name);
        return value instanceof Long ? (Long) value : 0L;
    }

    private static String describeObject(Object value) {
        if (value == null) return "null";
        if (value instanceof Object[]) return Arrays.deepToString((Object[]) value);
        try {
            String text = String.valueOf(value);
            if (text.length() > 260) text = text.substring(0, 260) + "…";
            return text.replace('\n', ' ').replace('\r', ' ');
        } catch (Throwable ignored) {
            return "<" + value.getClass().getName() + ">";
        }
    }

    private static final class KeySet {
        final Object mergeIdentity;
        final Object mergeNumber;
        final Object endOfCapture;
        final Object frame;
        final Object timestamp;
        final Object role;
        final Object burst;
        final Object algorithms;
        final Object needMetaData;
        final Object captureStreamNumber;
        final Object requestNum;
        final Object useTuningData;
        final Object mixedFormat;

        private KeySet(Object mergeIdentity, Object mergeNumber, Object endOfCapture,
                Object frame, Object timestamp, Object role, Object burst, Object algorithms,
                Object needMetaData, Object captureStreamNumber, Object requestNum,
                Object useTuningData, Object mixedFormat) {
            this.mergeIdentity = mergeIdentity;
            this.mergeNumber = mergeNumber;
            this.endOfCapture = endOfCapture;
            this.frame = frame;
            this.timestamp = timestamp;
            this.role = role;
            this.burst = burst;
            this.algorithms = algorithms;
            this.needMetaData = needMetaData;
            this.captureStreamNumber = captureStreamNumber;
            this.requestNum = requestNum;
            this.useTuningData = useTuningData;
            this.mixedFormat = mixedFormat;
        }

        static KeySet load(Class<?> keys) {
            return new KeySet(
                field(keys, "KEY_MERGE_IDENTITY"),
                field(keys, "KEY_MERGE_NUMBER"),
                field(keys, "KEY_END_OF_CAPTURE"),
                field(keys, "KEY_FRAME_NUMBER"),
                field(keys, "KEY_TIME_STAMP"),
                field(keys, "KEY_IMAGE_ROLE"),
                field(keys, "KEY_BURST_SHOT"),
                field(keys, "KEY_APS_PROCESS_ALGO_TYPE"),
                field(keys, "KEY_NEED_META_DATA"),
                field(keys, "KEY_CAPTURE_STREAM_NUMBER"),
                field(keys, "KEY_REQUEST_NUM"),
                field(keys, "KEY_USE_TUNING_DATA"),
                field(keys, "KEY_REQUEST_MIXED_FORMAT"));
        }

        private static Object field(Class<?> owner, String name) {
            try {
                return XposedHelpers.getStaticObjectField(owner, name);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }
}
