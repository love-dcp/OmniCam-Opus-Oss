package local.jiege.hook.capture;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Props;
import local.jiege.hook.common.Symbols;

/**
 * The camera answers every shutter press with "memory or storage is not enough" while the device
 * reports less than {@code 648 MB} of free RAM.  On this 12 GB build the swap file already holds
 * 8 GB, so the figure sits at 460-620 MB for minutes at a time and captures are refused in bursts
 * even though the capture itself succeeds once it is let through (it only lands 24-154 s later).
 *
 * <p>{@code in.c.m(Activity, long)} is that verdict: it walks the runtime heap floor, the
 * {@code ActivityManager.MemoryInfo} avail/threshold pair and the storage floor, and returns true
 * only when all of them pass.  Answering true keeps the shutter usable.  The real out-of-memory
 * case is not hidden by this -- a capture that cannot fit still fails in the pipeline, it just no
 * longer fails at the button.
 *
 * <p>Ported from Muse r580 (there it is installed on every profile); the symbol is the same
 * {@code MemoryGateClass} fingerprint, resolved on PKJ110 7.006.352 as well.
 *
 * <p>Only the {@code boolean} verdict is taken over.  The class carries other {@code m} methods with
 * their own return types, and forcing {@code Boolean.TRUE} on those is at best a no-op and at worst
 * an exception inside the shutter path, so they are left alone and named in the log when skipped.
 *
 * <p>The install line names the method it hooked, and the first calls are logged with the stock
 * answer: without that, "the log never says opened" cannot be told apart from "the hook never ran",
 * because a device with enough free memory answers true and nothing is opened.
 *
 * <p>{@code persist.omnicam.memgate=0} restores the stock answer, {@code =2} only watches (logs the
 * verdict without changing it) -- both without a rebuild.
 */
public final class MemoryGate {
    private static final String TAG = "MemGate";
    private static final String METHOD = "m";
    private static final String PROP = "persist.omnicam.memgate";

    private static final AtomicInteger calls = new AtomicInteger();
    private static final AtomicInteger opened = new AtomicInteger();
    private static final Set<String> seen =
        Collections.synchronizedSet(new HashSet<String>());

    private MemoryGate() {}

    public static void installCamera(ClassLoader classLoader) {
        try {
            String mode = Props.get(PROP, "1");
            if ("0".equals(mode)) {
                Log.i(TAG, "left as stock, " + PROP + "=0");
                return;
            }
            final boolean watchOnly = "2".equals(mode);
            Class<?> gate = Symbols.get().cls("MemoryGateClass");
            int hooked = 0;
            int skipped = 0;
            for (Method method : verdicts(gate)) {
                if (!METHOD.equals(method.getName())) continue;
                if (method.getReturnType() != boolean.class) {
                    // Other same-named methods of the class: not the verdict, leave them as they are.
                    skipped++;
                    continue;
                }
                final String signature = signature(method);
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        boolean stock = Boolean.TRUE.equals(param.getResult());
                        int n = calls.incrementAndGet();
                        if (n <= 5) {
                            Activity activity = (Activity) param.args[0];
                            Log.i(TAG, "called " + signature + " -> " + stock
                                + " | " + readings(activity)
                                + " | memory short=" + memoryShort(activity)
                                + " | from " + callers());
                        }
                        if (watchOnly || stock) return;
                        // Only the memory part is taken over. On this build the verdict is memory-only (the
                        // storage figure is compared and logged, never returned), but answering true no matter
                        // why it said no would also open a storage refusal - here today or in a later build.
                        // So: keep the refusal unless one of the memory checks is the one that failed.
                        if (!memoryShort((Activity) param.args[0])) {                            if (seen.add("keptFalse")) {
                                Log.i(TAG, "kept the refusal: no memory check failed");
                            }
                            return;
                        }
                        param.setResult(Boolean.TRUE);
                        if (opened.incrementAndGet() <= 20) {
                            Log.i(TAG, "opened: memory said not enough (" + n + " calls so far)");
                        }
                    }
                });
                hooked++;
                Log.i(TAG, "hooked " + signature);
            }
            if (hooked == 0) {
                Log.e(TAG, "no boolean " + METHOD + " on " + gate.getName()
                    + ": the shutter gate is NOT covered on this build", null);
                return;
            }
            Log.i(TAG, "installed on " + hooked + " method(s) of " + gate.getName()
                + (skipped > 0 ? ", " + skipped + " same-named method(s) left alone" : "")
                + (watchOnly ? " (watch only)" : ""));
        } catch (Throwable error) {
            Log.e(TAG, "unavailable", error);
        }
    }

    /**
     * Every declared method of the class and of its superclasses, up to {@code Object}: the verdict may be
     * declared on a base class, and {@code getDeclaredMethods} on the resolved class alone would miss it and
     * report the gate as uncovered.
     */
    private static java.util.List<Method> verdicts(Class<?> type) {
        java.util.List<Method> methods = new java.util.ArrayList<>();
        java.util.Set<String> signatures = new java.util.HashSet<>();
        for (Class<?> at = type; at != null && at != Object.class; at = at.getSuperclass()) {
            for (Method method : at.getDeclaredMethods()) {
                if (!METHOD.equals(method.getName())) continue;
                if (!signatures.add(signature(method))) continue;
                methods.add(method);
            }
        }
        return methods;
    }

    /** The numbers the verdict looks at, for the log: heap used/max, and avail/threshold/lowMemory. */
    private static String readings(Activity activity) {
        Runtime runtime = Runtime.getRuntime();
        StringBuilder out = new StringBuilder();
        out.append("heap ").append(runtime.totalMemory() - runtime.freeMemory()).append('/')
            .append(runtime.maxMemory());
        if (activity == null) return out.append(", no activity").toString();
        try {
            ActivityManager manager = (ActivityManager) activity.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) return out.append(", no ActivityManager").toString();
            ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
            manager.getMemoryInfo(info);
            out.append(", avail ").append(info.availMem).append(", threshold ").append(info.threshold)
                .append(", low ").append(info.lowMemory);
        } catch (Throwable error) {
            out.append(", unreadable: ").append(error);
        }
        return out.toString();
    }

    /**
     * Whether one of the verdict's memory checks is the one that failed.
     *
     * <p>The stock method walks three things: the runtime heap (used bytes against {@code maxMemory}), and the
     * {@code ActivityManager.MemoryInfo} pair ({@code availMem} against {@code threshold}, plus {@code lowMemory}).
     * Both are re-run here, with the same comparisons, on the same inputs; true means the "not enough" is about
     * memory and the shutter may go ahead. A refusal for any other reason is left standing.
     *
     * <p>The storage figure the method also looks at is deliberately not part of this: the stock method only
     * logs it and returns the memory outcome, so a full disk has never been what closed this gate.
     */
    private static boolean memoryShort(Activity activity) {
        Runtime runtime = Runtime.getRuntime();
        if (runtime.totalMemory() - runtime.freeMemory() >= runtime.maxMemory()) return true;
        if (activity == null) return false;
        try {
            ActivityManager manager = (ActivityManager) activity.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) return false;
            ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
            manager.getMemoryInfo(info);
            return info.lowMemory || info.availMem <= info.threshold;
        } catch (Throwable error) {
            // Unreadable numbers: do not open the gate on a guess.
            return false;
        }
    }

    /**
     * Who asked for the verdict, outermost-last: the hook runs inside the camera's own call, so the frames above
     * this class name the shutter path. Logged for the first few calls only - it is how the verdict's other
     * callers (caches, memory pressure handling) are told apart from the shutter.
     */
    private static String callers() {
        StackTraceElement[] frames = new Throwable().getStackTrace();
        StringBuilder out = new StringBuilder();
        int shown = 0;
        for (StackTraceElement frame : frames) {
            String type = frame.getClassName();
            if (type.equals(MemoryGate.class.getName())) continue;
            if (type.startsWith("de.robv.android.xposed")) continue;
            if (shown++ == 6) break;
            if (out.length() > 0) out.append(" <- ");
            out.append(type).append('.').append(frame.getMethodName());
        }
        return out.toString();
    }

    private static String signature(Method method) {
        StringBuilder out = new StringBuilder(method.getName()).append('(');
        Class<?>[] params = method.getParameterTypes();
        for (int i = 0; i < params.length; i++) {
            if (i > 0) out.append(", ");
            out.append(params[i].getName());
        }
        return out.append("): ").append(method.getReturnType().getName()).toString();
    }
}
