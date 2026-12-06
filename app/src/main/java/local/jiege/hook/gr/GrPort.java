package local.jiege.hook.gr;

import local.jiege.hook.common.Log;
import local.jiege.hook.common.Props;

/**
 * Ricoh GR port: the realme GR mode with GR image settings, focal-length zoom bar, snap focus and
 * the GR watermark (camera and gallery), GR shutter sounds. The native half is gr_basictone.cpp.
 */
public final class GrPort {
    private static final String TAG = "RicohGrPort";
    /**
     * Muse's self-drawn parameter dial ({@code GrPanel} + {@code PalettePanelView} driving the GR
     * rows). Muse keeps it behind {@code persist.omnicam.aura.grpalette}, off by default, and it is
     * off here as well: on this port the camera builds its own parameter bar
     * ({@code master_effect_menu_seekbar}), which is the thing to fix instead of drawing over it.
     * Kept behind the same kind of switch so the block can still be brought up if it is ever wanted.
     */
    private static final String PALETTE_PROP = "persist.omnicam.grpalette";

    private GrPort() {}

    public static void installCamera(ClassLoader classLoader) {
        try {
            // The other GR hooks assume the GR mode runs; without it they stay out.
            GrModeHooks.install(classLoader);
        } catch (Throwable error) {
            Log.e(TAG, "GR mode unavailable, GR port disabled", error);
            return;
        }
        install("parameter probe", () -> GrParamProbe.install(classLoader));
        install("tone transport", () -> GrToneParams.install(classLoader));
        install("effect transport", () -> GrEffectTransport.install(classLoader));
        // Off by default: this is Muse's dial, and Muse does not use it either.
        if ("1".equals(Props.get(PALETTE_PROP, "0"))) {
            install("parameter dial", () -> GrParamDock.install(classLoader));
        }
        install("scale bar", () -> GrScaleBar.install(classLoader));
        install("focal length", () -> GrFocalLength.install(classLoader));
        install("snap focus", () -> GrSnapFocus.install(classLoader));
        install("ratio guard", () -> GrRatioGuard.install(classLoader));
        install("shutter sounds", () -> GrShutterSound.install(classLoader));
    }

    private static void install(String part, Runnable installer) {
        try {
            installer.run();
        } catch (Throwable error) {
            Log.e(TAG, "GR " + part + " hooks failed", error);
        }
    }
}
