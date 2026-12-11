package local.jiege.hook.pop;

import android.os.SystemClock;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.lang.ref.WeakReference;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.ModeName;
import local.jiege.hook.common.Props;

/**
 * Recover POP when CaptureProcessor leaves its foreground capture id behind.
 *
 * <p>On this port the POP capture can finish while its final foreground cleanup callback is lost.
 * The preview keeps running and shutter touches still reach CaptureProcessor, but every touch is
 * rejected at {@code CF_FOREGROUND_CAPTURE}. CaptureProcessor's own force reset cannot recover when
 * the capture object has already disappeared, because it returns before clearing the id.
 *
 * <p>This guard clears only the foreground id. It never removes a capture object and never runs the
 * heavy force-reset path, so an active save/job is left untouched. A capture that is still active
 * is left alone until it has been foreground for {@link #FOREGROUND_TIMEOUT_MS}; this keeps normal
 * slow shots working while making a lost completion self-heal on the next shutter touch.
 *
 * <p>Enabled by default. {@code persist.omnicam.pop.capturestateguard=0} is a temporary diagnostic
 * escape hatch.
 */
final class PopCaptureStateGuard {
    private static final String TAG = "PopPort";
    private static final String PROCESSOR =
        "com.oplus.camera.module.processor.captureprocessor.CaptureProcessor";
    private static final String BASE_MODE = "com.oplus.camera.module.BaseMode";
    private static final String POP_MODE = "retroCamera";
    private static final String FIX_PROPERTY = "persist.omnicam.pop.capturestateguard";
    private static final long FOREGROUND_TIMEOUT_MS = 2600L;

    private static final Object STATE_LOCK = new Object();
    private static WeakReference<Object> trackedProcessor = new WeakReference<>(null);
    private static long trackedCaptureId = -1L;
    private static long trackedSinceMs;

    private PopCaptureStateGuard() {}

    static void install(ClassLoader classLoader) {
        if (Props.getInt(FIX_PROPERTY, 1) == 0) {
            Log.i(TAG, "POP capture state guard disabled");
            return;
        }

        Class<?> processor = XposedHelpers.findClass(PROCESSOR, classLoader);
        Class<?> baseMode = XposedHelpers.findClass(BASE_MODE, classLoader);
        XposedHelpers.findAndHookMethod(processor, "S", baseMode,
            boolean.class, boolean.class, boolean.class, int.class, new ReadyHook());
        XposedHelpers.findAndHookMethod(processor, "e0", long.class, new ForegroundHook());
        Log.i(TAG, "POP capture state guard installed");
    }

    private static void recoverStaleForeground(Object processor) {
        long captureId = XposedHelpers.getLongField(processor, "o");
        if (captureId == -1L) {
            clearTracking(processor);
            return;
        }

        Object captures = XposedHelpers.getStaticObjectField(processor.getClass(), "J0");
        Object capture;
        synchronized (captures) {
            capture = XposedHelpers.callMethod(captures, "get", captureId);
        }

        long now = SystemClock.elapsedRealtime();
        if (capture == null) {
            clearForeground(processor, captureId, now, "capture object missing", capture);
            return;
        }

        if (Boolean.TRUE.equals(XposedHelpers.callMethod(capture, "d"))) {
            clearForeground(processor, captureId, now, "capture already complete", capture);
            return;
        }

        if (!foregroundTimedOut(processor, captureId, now)) return;
        clearForeground(processor, captureId, now, "foreground timeout", capture);
    }

    private static boolean foregroundTimedOut(Object processor, long captureId, long now) {
        synchronized (STATE_LOCK) {
            Object owner = trackedProcessor.get();
            if (owner != processor || trackedCaptureId != captureId) {
                trackedProcessor = new WeakReference<>(processor);
                trackedCaptureId = captureId;
                trackedSinceMs = now;
                return false;
            }
            return now - trackedSinceMs >= FOREGROUND_TIMEOUT_MS;
        }
    }

    private static void clearForeground(
            Object processor, long captureId, long now, String reason, Object capture) {
        long current = XposedHelpers.getLongField(processor, "o");
        if (current != captureId) return;

        long age = foregroundAge(processor, captureId, now);
        String state = captureState(capture);
        try {
            XposedHelpers.callMethod(processor, "e0", -1L);
        } catch (Throwable error) {
            // Keep the recovery useful if a future build changes the helper method but leaves the
            // foreground field intact.
            XposedHelpers.setLongField(processor, "o", -1L);
            Log.e(TAG, "POP capture state clear via e0 failed", error);
        }
        clearTracking(processor);
        Log.i(TAG, "POP stale foreground cleared id=" + captureId + ", reason=" + reason
            + ", ageMs=" + age + state);
    }

    private static long foregroundAge(Object processor, long captureId, long now) {
        synchronized (STATE_LOCK) {
            Object owner = trackedProcessor.get();
            if (owner == processor && trackedCaptureId == captureId) {
                return Math.max(0L, now - trackedSinceMs);
            }
        }
        return -1L;
    }

    private static String captureState(Object capture) {
        if (capture == null) return "";
        try {
            return ", stateX=" + XposedHelpers.getIntField(capture, "X")
                + ", pending=" + XposedHelpers.getIntField(capture, "y");
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static boolean isPopMode(Object mode) {
        if (mode == null) return false;
        String name = ModeName.of(mode);
        if (POP_MODE.equals(name)) return true;

        try {
            Object field = XposedHelpers.getObjectField(mode, "U0");
            if (field instanceof String) name = (String) field;
        } catch (Throwable ignored) {
            // ModeName is the primary path; the direct field lookup is only a fallback.
        }
        if (POP_MODE.equals(name)) return true;

        try {
            Object method = XposedHelpers.callMethod(mode, "p");
            return method instanceof String && POP_MODE.equals(method);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void noteForeground(Object processor, long captureId) {
        if (captureId == -1L) {
            clearTracking(processor);
            return;
        }
        synchronized (STATE_LOCK) {
            Object owner = trackedProcessor.get();
            if (owner != processor || trackedCaptureId != captureId) {
                trackedProcessor = new WeakReference<>(processor);
                trackedCaptureId = captureId;
                trackedSinceMs = SystemClock.elapsedRealtime();
            }
        }
    }

    private static void clearTracking(Object processor) {
        synchronized (STATE_LOCK) {
            if (trackedProcessor.get() != processor) return;
            trackedProcessor.clear();
            trackedCaptureId = -1L;
            trackedSinceMs = 0L;
        }
    }

    private static final class ReadyHook extends XC_MethodHook {
        @Override protected void beforeHookedMethod(MethodHookParam param) {
            try {
                if (!isPopMode(param.args[0])) return;
                recoverStaleForeground(param.thisObject);
            } catch (Throwable error) {
                Log.e(TAG, "POP capture state guard check failed", error);
            }
        }
    }

    private static final class ForegroundHook extends XC_MethodHook {
        @Override protected void afterHookedMethod(MethodHookParam param) {
            try {
                noteForeground(param.thisObject, (Long) param.args[0]);
            } catch (Throwable error) {
                Log.e(TAG, "POP foreground state tracking failed", error);
            }
        }
    }
}
