package local.jiege.hook.highpixel;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.DeviceProfile;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.hook.x10.PaletteFeatureSwitch;
import local.jiege.settings.ModuleSettings;

/**
 * Brings the Hasselblad HI-RES entry ("哈苏超清", the {@code high_pixel_mode}) back on PKJ110.
 *
 * <p>Ported from OmniCam Muse's X8U profile. Installed on PKJ110 only: the X9 Ultra's
 * {@code oplus_camera_config} already answers this key true and nothing here is needed.
 *
 * <p>X8U ships the whole high-pixel path in its own config and only hides the entry:
 *
 * <ul>
 *   <li>{@code camera_unit_config} lists {@code high_pixel_mode} for rear_main/rear_wide/rear_tele/
 *       rear_ultra_tele, keeps its {@code mode_operation_mode} and 3dol entries, and carries
 *       {@code usecase_info.ai_high_pixel_case} = preview + {@code capture_raw10_fullsize} +
 *       {@code raw_output};</li>
 *   <li>the platform answers {@code com.oplus.high.picturesize} = <b>8192x6144</b> (50 MP, exactly
 *       the sensor's full size in {@code CameraHWConfiguration.config}) and
 *       {@code com.oplus.feature.high.pixel.support} / {@code ...highpixel.merge.support} true;</li>
 *   <li>the only gate that answers false is
 *       {@code com.oplus.camera.hasselblad.super.definition.support} - the key
 *       {@code CameraEntry.b("highPixel")} maps the mode to, and what {@code CameraInfoCursor}
 *       filters its tile by. Measured on device with the diagnostic probe: answering just this one
 *       key puts 哈苏超清 back in the mode grid and a shutter press writes a 6144x8192 JPEG.</li>
 * </ul>
 *
 * <p>Only the 50 MP half comes back. 200 MP stays off on purpose: X9U's
 * {@code com.oplus.200m.supported.picturesize} (16320x12256) and
 * {@code com.oplus.camera.high_pixel.200m.support} are both absent here, and the sensor tops out at
 * 50 MP, so the mode's own size list offers 5000 万像素 and nothing larger. Answering the 200m keys
 * true as well was measured to be pointless - the size to capture into does not exist.
 *
 * <p>Answering this key is the same shape as {@link PaletteFeatureSwitch}: {@code CameraConfig}
 * caches every answered boolean in its own map and its vendor-tag fallback is dead on this
 * platform, so the switch has to be answered at {@code CameraConfig} itself. Devices that ship
 * their own feature container (X10 and friends) already answer it and are left alone.
 *
 * <p>The rest of the mode - its filter row, palette and soft light - is Opus's own
 * {@link HighPixelEffects}, which installs on both devices. It goes live here because
 * {@code Lut3dDataManager.paletteMode()} finally answers true (see {@link PaletteFeatureSwitch}).
 *
 * <p>Disable with {@code setprop persist.omnicam.hires 0} (then force-stop the camera).
 */
public final class HighPixelSupport {
    private static final String TAG = "HighPixel";
    private static final String PROP = "persist.omnicam.hires";
    private static final String CAMERA_CONFIG = "com.oplus.camera.configure.CameraConfig";
    private static final String HASSELBLAD_HI_RES =
            "com.oplus.camera.hasselblad.super.definition.support";

    /**
     * Keys X9U's {@code oplus_camera_config} defines and X8U's does not (the two files were compared key
     * by key). They are what the palette side of the effect panel is built on: the palette feature
     * itself, its IPU texture, the preview list in the high-pixel page and the global EV bar. X8U leaves
     * them out, so the panel for 哈苏超清 is never assembled even though the mode answers the filter
     * keys true.
     */
    private static final String[] X9U_ONLY = {
        "com.oplus.feature.color.palette.support",
        "com.oplus.ipu.color.palette.texture.support",
        "com.oplus.feature.high.pixel.preevlist.support",
        "com.oplus.high_pixel.global.ev.support",
    };

    /**
     * The two entries above that exist only for the palette. They are answered true so the hi-res
     * effect panel has a palette page, which means they answer for 照片 and 人像 too -- that is
     * where the stock palette entry comes from on this platform. With 调色盘 switched off they keep
     * their stock (false) answer, so the palette entry is gone from all three modes; the hi-res
     * filter row is Opus's own and does not read them.
     */
    private static final String PALETTE_SUPPORT = "com.oplus.feature.color.palette.support";
    private static final String PALETTE_TEXTURE = "com.oplus.ipu.color.palette.texture.support";

    private static final java.util.Set<String> answeredOnce =
        java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /**
     * The 调色盘 switch, read once when the hooks go in. {@code CameraConfig} asks these keys on
     * every mode rebuild, and {@link Settings#get} takes a lock and stats the prefs file each time;
     * the switch itself only takes effect on the next camera launch, so one read is the same answer
     * without the per-call cost.
     */
    private static volatile boolean paletteOn = true;
    /** 300 的官方容器可能已经带调色盘，但它仍不一定开放哈苏超清入口。 */
    private static volatile boolean officialPalette;

    private HighPixelSupport() {}

    public static void installCamera(ClassLoader classLoader) {
        Log.guard(TAG, "hi-res entry", () -> install(classLoader));
    }

    private static void install(ClassLoader classLoader) throws Throwable {
        if ("0".equals(readProp())) {
            Log.i(TAG, "off (" + PROP + "=0)");
            return;
        }
        officialPalette = DeviceProfile.usesOfficialPalette();
        if (PaletteFeatureSwitch.hasOwnContainer(classLoader) && !officialPalette) {
            Log.i(TAG, "hi-res entry: platform has its own config container, left alone");
            return;
        }
        Class<?> config = XposedHelpers.findClass(CAMERA_CONFIG, classLoader);
        paletteOn = Settings.get(ModuleSettings.PALETTE);
        XC_MethodHook hook = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (!isHiResKey(param)) return;
                param.setResult(Boolean.TRUE);
            }
        };
        // CameraConfig caches its answers, so both entry points have to be covered: the photo path
        // asks getConfigBooleanValue, the entry list and the capture path ask d(key, false, false).
        XposedBridge.hookAllMethods(config, "getConfigBooleanValue", hook);
        XposedBridge.hookAllMethods(config, "d", hook);
        Log.i(TAG, "hi-res entry installed: answering " + HASSELBLAD_HI_RES + " = true");
    }

    /** True when this call is the Hasselblad HI-RES switch, whatever the overload. */
    private static boolean isHiResKey(XC_MethodHook.MethodHookParam param) {
        if (param.args == null || param.args.length == 0) return false;
        Object key = param.args[0];
        if (!(key instanceof String)) return false;
        if (!HASSELBLAD_HI_RES.equals(key) && java.util.Arrays.asList(X9U_ONLY).indexOf(key) < 0) return false;
        if (officialPalette && (PALETTE_SUPPORT.equals(key) || PALETTE_TEXTURE.equals(key))) {
            // 300 原厂配置决定官方调色盘能力；模块不能再用一个笼统的 true
            // 把原厂原本关闭或分模式控制的条目强制打开。
            return false;
        }
        if ((PALETTE_SUPPORT.equals(key) || PALETTE_TEXTURE.equals(key))
                && !paletteOn) {
            if (answeredOnce.add("off:" + key)) Log.i(TAG, "调色盘 off, " + key + " keeps its stock answer");
            return false;
        }
        if (answeredOnce.add(String.valueOf(key))) {
            Log.i(TAG, "answering " + key + " = true");
        }
        return true;
    }

    private static String readProp() {
        try {
            Class<?> type = Class.forName("android.os.SystemProperties");
            return String.valueOf(type.getMethod("get", String.class, String.class)
                .invoke(null, PROP, "1"));
        } catch (Throwable error) {
            return "1";
        }
    }
}
