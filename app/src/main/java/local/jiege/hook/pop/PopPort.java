package local.jiege.hook.pop;

import local.jiege.hook.common.Log;
import local.jiege.hook.common.Props;

/**
 * POP port: the retro camera (POP) mode. Its settings, LUTs and Polaroid assets are staged by the
 * KSU module; the native half (pop_path_remap.cpp) redirects ODM reads to them.
 */
public final class PopPort {
    private static final String TAG = "PopPort";

    private PopPort() {}

    /** @param mainProcess resources are only needed in the camera's main process */
    public static void installCamera(ClassLoader classLoader, boolean mainProcess) {
        if (mainProcess) {
            try {
                PopResources.install(classLoader);
            } catch (Throwable error) {
                Log.e(TAG, "POP resource hooks unavailable", error);
            }
            try {
                PopDeferDiagnostics.install(classLoader);
            } catch (Throwable error) {
                Log.e(TAG, "POP defer diagnostics unavailable", error);
            }
            try {
                PopApsTailDiagnostics.install(classLoader);
            } catch (Throwable error) {
                Log.e(TAG, "POP APS tail diagnostics unavailable", error);
            }
        }
        if (Props.getInt("persist.omnicam.pop.frontdeferguard", 0) != 0) {
            try {
                PopFrontDeferGuard.install(classLoader);
            } catch (Throwable error) {
                Log.e(TAG, "POP front defer guard unavailable", error);
            }
        }
        try {
            PopShutterGeometry.install(classLoader);
        } catch (Throwable error) {
            Log.e(TAG, "POP shutter geometry fix unavailable", error);
        }
        try {
            PopCaptureStateGuard.install(classLoader);
        } catch (Throwable error) {
            Log.e(TAG, "POP capture state guard unavailable", error);
        }
        try {
            PopLiveCoverExposure.install(classLoader);
        } catch (Throwable error) {
            Log.e(TAG, "POP live cover exposure guard unavailable", error);
        }
        try {
            PopFrontCapturePath.install(classLoader);
        } catch (Throwable error) {
            Log.e(TAG, "POP front capture path fix unavailable", error);
        }
        if (Props.getInt("persist.omnicam.pop.frontfaceguard", 1) != 0) {
            try {
                PopFaceRetouchGuard.install(classLoader);
            } catch (Throwable error) {
                Log.e(TAG, "POP face retouch guard unavailable", error);
            }
        }
        try {
            PopHighPixel.install(classLoader);
        } catch (Throwable error) {
            Log.e(TAG, "POP high pixel hook unavailable", error);
        }
        try {
            PopSdrStyle.install(classLoader);
        } catch (Throwable error) {
            Log.e(TAG, "POP SDR style hook unavailable", error);
        }
        try {
            PopSdrJpegCompat.install(classLoader);
        } catch (Throwable error) {
            Log.e(TAG, "POP P010 save compat unavailable", error);
        }
        try {
            PopSoftFocusTemperature.install(classLoader);
        } catch (Throwable error) {
            Log.e(TAG, "POP soft focus temperature hook unavailable", error);
        }
        // PKJ110 has no fish-eye pipeline behind the stock tile: tapping it blocks ~28 s and then
        // leaves the camera in whatever mode it was in. Answering the support keys false keeps the
        // tile out of the panel; persist.omnicam.aura.fisheye=1 opts back in.
        try {
            PopFisheyeSupport.install(classLoader);
        } catch (Throwable error) {
            Log.e(TAG, "POP fish-eye guard unavailable", error);
        }
        // The lens only ever reaches the preview on this device; the saved frame is warped here.
        try {
            PopStillFisheye.install(classLoader);
        } catch (Throwable error) {
            Log.e(TAG, "POP still fish-eye unavailable", error);
        }
    }
}
