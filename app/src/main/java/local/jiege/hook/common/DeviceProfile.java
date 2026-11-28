package local.jiege.hook.common;

import android.os.Build;

import java.io.File;
import java.util.Locale;

/**
 * Which device this package is running on.
 *
 * <p>The module serves two cameras with one APK: the Find X9 Ultra (PMA110, camera 7.006.103) it was
 * written for, and the Find X8 Ultra (PKJ110, camera 7.006.123) that OmniCam Muse's port brought up.
 * Everything device specific keys on this: which /odm files post-fs-data.sh binds, which algorithm
 * libraries post-mount.sh replaces, and which features the hooks install.
 *
 * <p>The probe order mirrors the shell scripts on purpose. The model name is NOT in
 * {@code ro.product.device} on this platform: PKJ110 reports {@code OP5DD3L1} there, so probing the
 * device code first would fall through to the ISP fallback. Verified on PKJ110:
 * {@code ro.product.model=PKJ110}, {@code ro.product.device=OP5DD3L1}.
 */
public final class DeviceProfile {
    public static final String PMA110 = "PMA110";
    public static final String PKJ110 = "PKJ110";

    /** Stock ISP tuning file names; each exists on one device only. */
    private static final String X9U_TUNING = "/odm/lib64/camera/com.qti.tuned.lighthousemain.bin";
    private static final String X8U_TUNING = "/odm/lib64/camera/com.qti.tuned.zfmain.bin";

    private static volatile String cached;

    private DeviceProfile() {}

    public static String name() {
        String value = cached;
        if (value != null) return value;
        value = detect();
        cached = value;
        return value;
    }

    public static boolean isPma110() {
        return PMA110.equals(name());
    }

    public static boolean isPkj110() {
        return PKJ110.equals(name());
    }

    private static String detect() {
        String[] names = {Build.MODEL, Build.DEVICE, Build.PRODUCT, Build.DISPLAY};
        for (String candidate : names) {
            if (candidate == null) continue;
            String value = candidate.toUpperCase(Locale.ROOT);
            if (value.contains(PKJ110)) return PKJ110;
            if (value.contains(PMA110)) return PMA110;
        }
        // Fall back on the camera's own tuning files: device only, and unlike the module's own
        // files they cannot have been overlaid by the module itself.
        if (new File(X8U_TUNING).exists()) return PKJ110;
        if (new File(X9U_TUNING).exists()) return PMA110;
        // Unknown camera stack: the shell keeps the stock X8U resources in that case, so the hooks
        // must assume the conservative profile too rather than feed X9U files to it.
        return PKJ110;
    }
}
