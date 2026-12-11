package local.jiege.hook.pop;

import android.os.SystemClock;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Map;
import local.jiege.hook.common.Log;

/**
 * Front POP must not enter APS capture-defer START.
 *
 * <p>The ported front pipeline creates the capture request while the defer strategy thread is
 * still dispatching FIRST_CANCELABLE_DEFER_JOB. APS waits for a defer job id while holding the
 * defer governor lock. The preview manager then blocks on that lock, its command queue fills, and
 * the shutter permanently freezes the preview. The capture metadata's defer-support flag does not
 * gate this strategy call, so the START transition itself has to be answered locally for front
 * POP.
 *
 * <p>A capture identity is remembered after the front POP request starts. Every later START for
 * that same identity must also be answered locally: opening the thumbnail or leaving and re-entering
 * the camera can otherwise submit another START for the capture after its first START was skipped.
 * Rear POP and every ordinary mode continue to execute the real APS defer commands.
 */
final class PopFrontDeferGuard {
    private static final String TAG = "PopPort";
    private static final String TRIGGER_ACTION = "sf.a";
    private static final String FIRST_CANCELABLE_DEFER_JOB = "FIRST_CANCELABLE_DEFER_JOB";
    private static final String RETURN_CODE = "resultinfo_defer_job_execute_return_code";
    private static final String EXECUTE_RESULT = "resultinfo_defer_job_execute_result";
    private static final long FRONT_CAPTURE_WINDOW_MS = 2000;
    private static final long FRONT_IDENTITY_TTL_MS = 10 * 60 * 1000;
    private static final int MAX_FRONT_IDENTITIES = 8;

    private static volatile long frontPopRequestMs;
    private static final LinkedHashMap<String, Long> FRONT_IDENTITIES = new LinkedHashMap<>();

    private PopFrontDeferGuard() {}

    static void install(ClassLoader classLoader) {
        Class<?> trigger = XposedHelpers.findClass(TRIGGER_ACTION, classLoader);
        Class<?> eventCode = XposedHelpers.findClass(
            "com.oplus.camera.feature.defer.state.EventCode", classLoader);
        XposedHelpers.findAndHookMethod(trigger, "a",
            String.class, eventCode, Map.class, new StartHook());
        Log.i(TAG, "front POP defer START guard installed");
    }

    static synchronized void markFrontPopRequest() {
        frontPopRequestMs = SystemClock.elapsedRealtime();
        pruneFrontIdentities();
    }

    static synchronized void clearFrontPopRequest() {
        frontPopRequestMs = 0L;
        FRONT_IDENTITIES.clear();
    }

    private static boolean frontPopRequestRecent() {
        long started = frontPopRequestMs;
        return started != 0L
            && SystemClock.elapsedRealtime() - started <= FRONT_CAPTURE_WINDOW_MS;
    }

    private static synchronized boolean shouldSkipStart(String trigger, String identity) {
        long now = SystemClock.elapsedRealtime();
        pruneFrontIdentities(now);

        if (FIRST_CANCELABLE_DEFER_JOB.equals(trigger)
            && frontPopRequestRecent() && !identity.isEmpty()) {
            FRONT_IDENTITIES.put(identity, now);
            return true;
        }
        if (identity.isEmpty() || !FRONT_IDENTITIES.containsKey(identity)) return false;

        FRONT_IDENTITIES.put(identity, now);
        return true;
    }

    private static void pruneFrontIdentities() {
        pruneFrontIdentities(SystemClock.elapsedRealtime());
    }

    private static void pruneFrontIdentities(long now) {
        Iterator<Map.Entry<String, Long>> iterator = FRONT_IDENTITIES.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Long> entry = iterator.next();
            if (now - entry.getValue() > FRONT_IDENTITY_TTL_MS) iterator.remove();
        }
        while (FRONT_IDENTITIES.size() > MAX_FRONT_IDENTITIES) {
            Iterator<String> oldest = FRONT_IDENTITIES.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
    }

    private static final class StartHook extends XC_MethodHook {
        @Override protected void beforeHookedMethod(MethodHookParam param) {
            if (!isStartEvent(param.args[1])) return;

            String trigger = String.valueOf(param.args[0]);
            Object payload = param.args[2];
            String identity = "";
            if (payload instanceof Map) {
                Object value = ((Map<?, ?>) payload).get("identity");
                if (value != null) identity = String.valueOf(value);
            }
            if (!shouldSkipStart(trigger, identity)) return;

            Map<String, String> result = new HashMap<>();
            if (!identity.isEmpty()) result.put("identity", identity);
            // The state machine only checks these two fields after TriggerAction returns.
            result.put(RETURN_CODE, "0");
            result.put(EXECUTE_RESULT, "1");
            param.setResult(result);
            Log.i(TAG, "front POP defer START skipped trigger=" + trigger
                + " identity=" + identity);
        }
    }

    private static boolean isStartEvent(Object eventCode) {
        try {
            Object event = XposedHelpers.callMethod(eventCode, "getEvent");
            return event instanceof Integer && (Integer) event == 0;
        } catch (Throwable error) {
            Log.e(TAG, "front POP defer event lookup failed", error);
            return false;
        }
    }
}
