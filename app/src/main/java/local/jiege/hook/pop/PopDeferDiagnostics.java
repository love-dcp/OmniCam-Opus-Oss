package local.jiege.hook.pop;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import local.jiege.hook.common.Log;

/**
 * Temporary APS defer-job tracing used while diagnosing the front POP shutter freeze.
 *
 * <p>The command call is synchronous. A stuck command therefore keeps its caller parked in native
 * code, so the normal completion hook never runs. A single daemon watchdog reports such calls and
 * captures the blocked Java thread's stack without creating a thread per command.
 *
 * <p>Enable with {@code persist.omnicam.deferdiag=1} before restarting the camera. The watchdog and
 * all per-call bookkeeping stay uninstalled when the property is off.
 */
final class PopDeferDiagnostics {
    private static final String TAG = "PopDeferDiagnostics";
    private static final String CLIENT = "com.oplus.ocs.camera.CameraUnitClient";
    private static final String EVENT_CODE = "com.oplus.camera.feature.defer.state.EventCode";
    private static final String TRIGGER_ACTION = "sf.a";
    private static final long SLOW_MS = 750;
    private static final String PENDING = "pop.defer.pending";

    private static final AtomicLong SEQUENCE = new AtomicLong();
    private static final ConcurrentHashMap<Long, Pending> ACTIVE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> LAST_LOG = new ConcurrentHashMap<>();
    private static volatile ScheduledExecutorService watchdog;

    private PopDeferDiagnostics() {}

    static void install(ClassLoader classLoader) {
        if (!enabled()) {
            Log.i(TAG, "APS defer diagnostics off (persist.omnicam.deferdiag)");
            return;
        }
        synchronized (PopDeferDiagnostics.class) {
            if (watchdog != null) return;
            XposedHelpers.findAndHookMethod(CLIENT, classLoader, "executeDeferJob",
                int.class, Map.class, new ClientHook());
            watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "opus-defer-watch");
                thread.setDaemon(true);
                return thread;
            });
            watchdog.scheduleWithFixedDelay(PopDeferDiagnostics::scan,
                250, 250, TimeUnit.MILLISECONDS);
        }
        try {
            Class<?> eventCode = XposedHelpers.findClass(EVENT_CODE, classLoader);
            Class<?> trigger = XposedHelpers.findClass(TRIGGER_ACTION, classLoader);
            Method method = trigger.getDeclaredMethod("a", String.class, eventCode, Map.class);
            method.setAccessible(true);
            XposedBridge.hookMethod(method, new TriggerHook());
            Log.i(TAG, "APS defer trigger hook installed");
        } catch (Throwable error) {
            Log.e(TAG, "APS defer trigger hook unavailable", error);
        }
        Log.i(TAG, "APS defer diagnostics installed");
    }

    private static final class ClientHook extends XC_MethodHook {
        @Override protected void beforeHookedMethod(MethodHookParam param) {
            int command = (Integer) param.args[0];
            Map<?, ?> payload = param.args[1] instanceof Map ? (Map<?, ?>) param.args[1] : null;
            long id = SEQUENCE.incrementAndGet();
            Thread thread = Thread.currentThread();
            Pending pending = new Pending(id, command, thread,
                android.os.SystemClock.elapsedRealtime(), describeMap(payload));
            ACTIVE.put(id, pending);
            param.setObjectExtra(PENDING, pending);
            if (shouldLog(thread.getId() + ":command:" + command, 1000)) {
                Log.i(TAG, "#" + id + " APS begin cmd=" + commandName(command)
                    + " thread=" + thread.getName() + " tid=" + thread.getId()
                    + " map=" + pending.payload);
            }
        }

        @Override protected void afterHookedMethod(MethodHookParam param) {
            Object value = param.getObjectExtra(PENDING);
            if (!(value instanceof Pending)) return;
            Pending pending = (Pending) value;
            ACTIVE.remove(pending.id, pending);
            long elapsed = android.os.SystemClock.elapsedRealtime() - pending.startedMs;
            Throwable error = param.getThrowable();
            if (error != null) {
                Log.e(TAG, "#" + pending.id + " APS failed cmd=" + commandName(pending.command)
                    + " after " + elapsed + " ms thread=" + pending.thread.getName(), error);
            } else if (pending.slowLogged || elapsed >= 100 || pending.command != 9) {
                Object result = param.getResult();
                Log.i(TAG, "#" + pending.id + " APS done cmd=" + commandName(pending.command)
                    + " after " + elapsed + " ms result=" + describeObject(result));
            }
        }
    }

    private static final class TriggerHook extends XC_MethodHook {
        @Override protected void beforeHookedMethod(MethodHookParam param) {
            String trigger = describeObject(param.args[0]);
            String event = describeEvent(param.args[1]);
            Map<?, ?> payload = param.args[2] instanceof Map ? (Map<?, ?>) param.args[2] : null;
            Thread thread = Thread.currentThread();
            if (!shouldLog(thread.getId() + ":trigger:" + trigger, 500)) return;
            Log.i(TAG, "APS trigger=" + trigger + " event=" + event
                + " thread=" + thread.getName() + " tid=" + thread.getId()
                + " map=" + describeMap(payload));
        }
    }

    private static void scan() {
        long now = android.os.SystemClock.elapsedRealtime();
        for (Pending pending : ACTIVE.values()) {
            long elapsed = now - pending.startedMs;
            if (elapsed < SLOW_MS || pending.slowLogged) continue;
            pending.slowLogged = true;
            Log.i(TAG, "#" + pending.id + " APS STUCK cmd=" + commandName(pending.command)
                + " " + elapsed + " ms thread=" + pending.thread.getName()
                + " tid=" + pending.thread.getId() + " map=" + pending.payload
                + " javaStack=" + stack(pending.thread));
        }
    }

    private static boolean enabled() {
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            String value = (String) properties.getMethod("get", String.class, String.class)
                .invoke(null, "persist.omnicam.deferdiag", "0");
            return "1".equals(value) || "true".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean shouldLog(String key, long intervalMs) {
        long now = android.os.SystemClock.elapsedRealtime();
        Long previous = LAST_LOG.put(key, now);
        if (previous != null && now - previous < intervalMs) return false;
        if (LAST_LOG.size() > 128) {
            LAST_LOG.entrySet().removeIf(entry -> now - entry.getValue() > 10_000);
            while (LAST_LOG.size() > 128) {
                String oldestKey = null;
                long oldestAt = Long.MAX_VALUE;
                for (Map.Entry<String, Long> entry : LAST_LOG.entrySet()) {
                    if (entry.getValue() < oldestAt) {
                        oldestAt = entry.getValue();
                        oldestKey = entry.getKey();
                    }
                }
                if (oldestKey == null) break;
                LAST_LOG.remove(oldestKey, oldestAt);
            }
        }
        return true;
    }

    private static String commandName(int command) {
        switch (command) {
            case 0: return "0/START";
            case 1: return "1/PAUSE";
            case 2: return "2/RESUME";
            case 3: return "3/FORCE_STOP";
            case 4: return "4/CANCEL";
            case 5: return "5/FINISH";
            case 8: return "8/IDENTITY";
            case 9: return "9/QUERY";
            case 11: return "11/QUERY_STRICT";
            case 18: return "18/QUERY_ALT";
            case 19: return "19/QUERY_LAST";
            default: return Integer.toString(command);
        }
    }

    private static String describeMap(Map<?, ?> map) {
        if (map == null) return "null";
        if (map.isEmpty()) return "{}";
        List<String> entries = new ArrayList<>();
        try {
            int count = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (count++ >= 12) {
                    entries.add("…");
                    break;
                }
                entries.add(describeObject(entry.getKey()) + "=" + describeObject(entry.getValue()));
            }
            return "{" + String.join(", ", entries) + "}";
        } catch (Throwable error) {
            return "<" + map.getClass().getName() + ">";
        }
    }

    private static String describeObject(Object value) {
        if (value == null) return "null";
        try {
            String text = String.valueOf(value);
            if (text.length() > 180) text = text.substring(0, 180) + "…(" + text.length() + ")";
            return text.replace('\n', ' ').replace('\r', ' ');
        } catch (Throwable error) {
            return "<" + value.getClass().getName() + ">";
        }
    }

    private static String describeEvent(Object value) {
        if (value == null) return "null";
        try {
            return describeObject(XposedHelpers.callMethod(value, "getEvent"));
        } catch (Throwable error) {
            return describeObject(value);
        }
    }

    private static String stack(Thread thread) {
        try {
            StackTraceElement[] frames = thread.getStackTrace();
            StringBuilder out = new StringBuilder();
            int limit = Math.min(frames.length, 32);
            for (int i = 0; i < limit; i++) {
                if (i > 0) out.append(" <- ");
                out.append(frames[i]);
            }
            if (frames.length > limit) out.append(" <- …");
            return out.toString();
        } catch (Throwable error) {
            return "<unavailable " + error + ">";
        }
    }

    private static final class Pending {
        final long id;
        final int command;
        final Thread thread;
        final long startedMs;
        final String payload;
        volatile boolean slowLogged;

        Pending(long id, int command, Thread thread, long startedMs, String payload) {
            this.id = id;
            this.command = command;
            this.thread = thread;
            this.startedMs = startedMs;
            this.payload = payload;
        }
    }
}
