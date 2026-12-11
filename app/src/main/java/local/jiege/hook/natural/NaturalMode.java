package local.jiege.hook.natural;

import android.hardware.camera2.CaptureRequest;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.settings.ModuleSettings;

/**
 * "Natural photo mode": keeps three files under files/jiege/natural in step with the settings, and
 * nothing else. The native side (natural_mode.cpp) reads them when the camera algorithms start a
 * capture, so a change applies to the next photo.
 *
 *   conf_tuning_params.json  stock tuning json with the selected features zeroed; absent = stock
 *   soften                   guided-filter eps of the normal-photo tone transfer; absent = stock
 *   sunset_off               present = sunset tuning off (sunset_off.cpp)
 *   gan_off                  present = stage-2 AI super-resolution off (gan_off.cpp)
 *   lce_off                  present = local contrast enhancement off (natural_lce.cpp)
 *
 * The LCE switch keeps its json edit for the devices whose tuning table does have lceStrength, and
 * additionally raises lce_off: on the Find X8 Ultra the strength is never read from the json, it is
 * a scalar argument of the OpenCL kernels, so the file is what actually switches it off there.
 */
public final class NaturalMode {
    private static final String TAG = "NaturalMode";
    /**
     * The stock tuning json, spelled with a redundant "." so the native remap does not recognise it.
     * pop_path_remap.cpp serves the edited copy in place of "/odm/etc/camera/conf_tuning_params.json"
     * for every open in this process; reading through that copy would re-apply the edits already in
     * it, so a switch turned off could never take its edit back out of the table. The kernel
     * resolves the "." for us, and deleting the copy first is not an option: the algorithms open the
     * table while this sync runs, and a copy-less window shows them the stock table.
     */
    private static final String STOCK_READ = "/odm/etc/camera/./conf_tuning_params.json";
    private static final File ROOT = new File("/data/user/0/com.oplus.camera/files/jiege/natural");
    private static final long CHECK_INTERVAL_MS = 500;
    /** eps range of the soften slider: 0 % is the stock value, 100 % the softest setting. */
    private static final double EPS_STOCK = 1e-7;
    private static final double EPS_SOFTEST = 1e-3;

    private static long checkedAt;
    // null, not "": with "" the first sync of a fresh process sees wanted == applied and returns
    // before deleting a conf_tuning_params.json left behind by an earlier run, so switching the
    // master off kept the edited tuning in force. The other three start as null for the same reason.
    private static String appliedConfig;
    private static String appliedSoften = "";
    private static Boolean appliedSunset;
    private static Boolean appliedTeleSr;
    private static Boolean appliedLce;
    private static Boolean appliedTeleContrast;
    private static native void setSoftenMode(boolean enabled);

    private NaturalMode() {}

    public static void installCamera(ClassLoader classLoader) {
        ROOT.mkdirs();
        Log.guard(TAG, "soften mode isolation", () -> XposedBridge.hookMethod(
            local.jiege.hook.common.Symbols.get().method("ModeSwitch.switch"), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    String to = (String) param.args[1];
                    if (to != null && !to.isEmpty())
                        setSoftenMode(!"professional".equals(to) && !"gr".equals(to));
                }
            }));
        Log.guard(TAG, "settings sync", () -> XposedBridge.hookAllMethods(CaptureRequest.Builder.class, "build",
            new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    sync();
                }
            }));
        Log.i(TAG, "installed");
    }

    /** Brings the files up to date with the settings; cheap, at most twice a second. */
    private static synchronized void sync() {
        long now = System.currentTimeMillis();
        if (now - checkedAt < CHECK_INTERVAL_MS) return;
        checkedAt = now;
        boolean on = Settings.get(ModuleSettings.NATURAL_MODE);
        syncConfig(on && Settings.get(ModuleSettings.NATURAL_NO_AI_DETAIL), on && Settings.get(ModuleSettings.NATURAL_NO_LCE),
            on && Settings.get(ModuleSettings.NATURAL_NO_TELE_CONTRAST));
        syncSoften(on ? Settings.getInt(ModuleSettings.NATURAL_SOFTEN) : 0);
        syncSunset(on && Settings.get(ModuleSettings.NATURAL_NO_SUNSET));
        syncTeleSr(on && Settings.get(ModuleSettings.NATURAL_NO_TELE_SR));
        syncLce(on && Settings.get(ModuleSettings.NATURAL_NO_LCE));
        syncTeleContrast(on && Settings.get(ModuleSettings.NATURAL_NO_TELE_CONTRAST));
    }

    private static void syncLce(boolean off) {
        if (Boolean.valueOf(off).equals(appliedLce)) return;
        File target = new File(ROOT, "lce_off");
        try {
            if (off) write(target, "1"); else target.delete();
            appliedLce = off;
            Log.i(TAG, "local contrast enhancement " + (off ? "off" : "stock"));
        } catch (IOException error) {
            Log.e(TAG, "local contrast enhancement", error);
            target.delete();
            appliedLce = null;
        }
    }

    /**
     * The high-zoom half of the same strength (native: natural_mode.cpp, applied from 10x up). The X8 Ultra
     * tuning table has no highZoomLceContrastParam, so this file is what switches it off there.
     */
    private static void syncTeleContrast(boolean off) {
        if (Boolean.valueOf(off).equals(appliedTeleContrast)) return;
        File target = new File(ROOT, "tele_contrast_off");
        try {
            if (off) write(target, "1"); else target.delete();
            appliedTeleContrast = off;
            Log.i(TAG, "high-zoom contrast " + (off ? "off" : "stock"));
        } catch (IOException error) {
            Log.e(TAG, "high-zoom contrast", error);
            target.delete();
            appliedTeleContrast = null;
        }
    }

    private static void syncTeleSr(boolean off) {
        if (Boolean.valueOf(off).equals(appliedTeleSr)) return;
        File target = new File(ROOT, "gan_off");
        try {
            if (off) write(target, "1"); else target.delete();
            appliedTeleSr = off;
            Log.i(TAG, "stage-2 AI super-resolution " + (off ? "off" : "stock"));
        } catch (IOException error) {
            Log.e(TAG, "stage-2 AI super-resolution", error);
            target.delete();
            appliedTeleSr = null;
        }
    }

    private static void syncSunset(boolean off) {
        if (Boolean.valueOf(off).equals(appliedSunset)) return;
        File target = new File(ROOT, "sunset_off");
        try {
            if (off) write(target, "1"); else target.delete();
            appliedSunset = off;
            Log.i(TAG, "sunset tuning " + (off ? "off" : "stock"));
        } catch (IOException error) {
            Log.e(TAG, "sunset tuning", error);
            target.delete();
            appliedSunset = null;
        }
    }

    private static void syncConfig(boolean noAiDetail, boolean noLce, boolean noTeleContrast) {
        String wanted = noAiDetail || noLce || noTeleContrast
            ? "ai=" + noAiDetail + ",lce=" + noLce + ",tele=" + noTeleContrast : "";
        if (wanted.equals(appliedConfig)) return;
        File target = new File(ROOT, "conf_tuning_params.json");
        try {
            if (wanted.isEmpty()) {
                target.delete();
            } else {
                write(target, NaturalConfig.apply(read(new File(STOCK_READ)), noAiDetail, noLce, noTeleContrast));
            }
            appliedConfig = wanted;
            Log.i(TAG, "tuning json: " + (wanted.isEmpty() ? "stock" : wanted));
        } catch (Exception error) {
            Log.e(TAG, "tuning json", error);
            target.delete();
            appliedConfig = null;
        }
    }

    private static void syncSoften(int percent) {
        String wanted = percent <= 0 ? "" : String.format(Locale.ROOT, "%.3e", epsFor(percent));
        if (wanted.equals(appliedSoften)) return;
        File target = new File(ROOT, "soften");
        try {
            if (wanted.isEmpty()) {
                target.delete();
            } else {
                write(target, wanted);
            }
            appliedSoften = wanted;
            Log.i(TAG, "soften " + percent + "%, eps " + (wanted.isEmpty() ? "stock" : wanted));
        } catch (IOException error) {
            Log.e(TAG, "soften", error);
            target.delete();
            appliedSoften = "";
        }
    }

    /** Log-interpolated eps for 1..100 %. */
    private static double epsFor(int percent) {
        double t = Math.min(100, percent) / 100.0;
        double logStock = Math.log10(EPS_STOCK);
        return Math.pow(10, logStock + t * (Math.log10(EPS_SOFTEST) - logStock));
    }

    private static String read(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) {
                out.write(buffer, 0, count);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** Replaces the file atomically so the native reader never sees a partial write. */
    private static void write(File target, String content) throws IOException {
        File tmp = new File(target.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(target)) throw new IOException("rename " + tmp);
    }
}
