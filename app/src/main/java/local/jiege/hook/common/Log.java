package local.jiege.hook.common;

import de.robv.android.xposed.XposedBridge;

/** LSPosed log lines, prefixed with the feature tag; also kept for the exported log (Diagnostics). */
public final class Log {
    private Log() {}

    public static void i(String tag, String message) {
        String line = tag + ": " + message;
        XposedBridge.log(line);
        Diagnostics.record("I", line);
    }

    public static void e(String tag, String message, Throwable error) {
        String line = tag + ": " + message + " " + error;
        XposedBridge.log(line);
        Diagnostics.record("E", line + "\n" + android.util.Log.getStackTraceString(error));
    }

    /**
     * Runs one hook installer. A failure, typically a symbol that did not resolve on this app
     * build, turns off only that part; it is logged once with the reason.
     *
     * <p>{@code persist.omnicam.off} (read once) lists part names to skip entirely, comma or space
     * separated, case-insensitive -- the A/B switch when a resident hook has to be ruled out
     * without rebuilding ({@code setprop persist.omnicam.off "MasterColor,PopPort"} then restart
     * the camera process).
     */
    public static void guard(String tag, String part, Installer installer) {
        if (isOff(part)) {
            i(tag, part + " skipped (persist.omnicam.off)");
            return;
        }
        try {
            installer.install();
        } catch (Throwable error) {
            e(tag, part + " unavailable", error);
        }
    }

    /** {@code persist.omnicam.off} value, read once per process. */
    private static volatile String offList;

    private static boolean isOff(String part) {
        if (offList == null) {
            String value = null;
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                value = (String) sp.getMethod("get", String.class, String.class)
                        .invoke(null, "persist.omnicam.off", "");
            } catch (Throwable ignored) {
                value = "";
            }
            offList = value == null ? "" : value.toLowerCase();
        }
        if (offList.isEmpty()) return false;
        if (offList.contains("all")) return true;
        String wanted = part.toLowerCase();
        for (String name : offList.split("[,\\s]+")) {
            if (!name.isEmpty() && wanted.contains(name)) return true;
        }
        return false;
    }

    public interface Installer {
        void install() throws Throwable;
    }
}
