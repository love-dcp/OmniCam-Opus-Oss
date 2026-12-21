package local.jiege.hook.guard;

import android.system.Os;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import local.jiege.hook.common.DataStore;
import local.jiege.hook.common.DeviceProfile;
import local.jiege.hook.common.Diagnostics;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Symbols;

/**
 * The camera or gallery without the module's /odm files: KernelSU 卸载模块 for the app, enforced for
 * every app when Zygisk Next's denylist is on (the 10007 ad-block module turns it on at each boot).
 * KernelSU also drops an app's profile when the app is reset (pm uninstall-system-updates).
 * The camera then reads its stock feature config and never builds the GR / POP mode UI; entering
 * those modes crashes or hangs (RetroCameraUIContainer.showUIInternal). ModuleEntry installs no
 * features then, and this guard keeps the camera out of GR / POP.
 */
public final class UnmountedGuard {
    private static final String TAG = "UnmountedGuard";
    /** Bind-mounted from /data by the KSU module, so it sits on another device than its directory. */
    private static final String FEATURE_CONFIG = "/odm/etc/camera/config/camera_unit_feature_config.protobuf";
    /** Bound over the Hybrid Mount overlay of /odm/lib64; the stock library sits on the same device as its directory. */
    private static final String ROUTED_LIBRARY = "/odm/lib64/libAlgoInterface.so";

    private static volatile Object modeKey;
    private static volatile boolean logged;

    private UnmountedGuard() {}

    /**
     * Files the module adds and the stock ROM does not have, for a VFS redirector that keeps the
     * directory's device.
     */
    private static final String MODULE_LUT = "/odm/etc/camera/meishe_lut/polaroid_sdr.mslut";
    /**
     * 第二个判据不能使用 libBasicTonePhotoX10.so：PKJ110 17.0.2.300 已使用原厂调色盘，模块会
     * 有意不部署这个旧后端；旧 PKJ110 也可能按开关保持原厂 BasicTone。鱼眼图层与 POP LUT 一样
     * 在所有机型和固件中都会部署，且原厂系统没有，适合作为 VFS 重定向的第二个独立见证。
     */
    private static final String MODULE_EFFECT_LAYER = "/odm/etc/camera/meishe_lut/fisheyelayer.rgba.bin";

    /**
     * The config binds under /odm/etc are there, and on the X9 Ultra also the library binds under
     * /odm/lib64. The Find X8 Ultra keeps its stock algorithm libraries (their builds are not
     * interchangeable with the X9 Ultra ones), so requiring a library bind there would switch every
     * feature off. When neither device differs - a VFS redirector keeps the directory's device - the
     * files only the module adds decide.
     */
    public static boolean filesMounted() {
        try {
            boolean configBound = Os.stat(FEATURE_CONFIG).st_dev != Os.stat("/odm/etc/camera/config").st_dev;
            if (configBound) {
                return DeviceProfile.isPkj110()
                    || Os.stat(ROUTED_LIBRARY).st_dev != Os.stat("/odm/lib64").st_dev;
            }
        } catch (Exception ignored) {
            // fall through to the module-only files
        }
        try {
            return Os.stat(MODULE_LUT).st_size > 0 && Os.stat(MODULE_EFFECT_LAYER).st_size > 0;
        } catch (Exception error) {
            return false;
        }
    }

    /**
     * The gallery's palette and filters read the module's basictone and LUT files; with the stock
     * ones the palette renders garbage, so the gallery features stay off.
     */
    public static void installGallery() {
        Diagnostics.setFilesMounted(false);
        Log.i(TAG, "module files not mounted in the gallery process, features off");
    }

    public static void installCamera(ClassLoader classLoader) {
        Diagnostics.setFilesMounted(false);
        Log.i(TAG, "module files not mounted in the camera process, features off");
        Log.guard(TAG, "photo mode in place of GR / POP", () -> install(classLoader));
    }

    /**
     * Every read of the camera mode (also the early ones before the activity, which reopen the
     * remembered mode) answers the photo mode in place of GR / POP.
     */
    private static void install(ClassLoader classLoader) {
        Symbols symbols = Symbols.get();
        XC_MethodHook photoMode = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                Object mode = param.getResult();
                if (!"gr".equals(mode) && !"retroCamera".equals(mode)) return;
                try {
                    if (modeKey == null) modeKey = DataStore.key(symbols, "Keys.cameraMode", "pref_camera_mode_key");
                } catch (Throwable error) {
                    Log.e(TAG, "camera mode key unavailable", error);
                    return;
                }
                if (param.args[0] != modeKey) return;
                param.setResult("common");
                if (!logged) Log.i(TAG, "camera mode " + mode + " -> common");
                logged = true;
            }
        };
        XposedBridge.hookMethod(symbols.method("DataManager.get"), photoMode);
        XposedBridge.hookMethod(symbols.method("DataManager.getOr"), photoMode);
    }
}
