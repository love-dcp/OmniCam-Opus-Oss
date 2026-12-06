package local.jiege.hook.tilt;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.Log;

/**
 * The tilt-shift geometry the preview is using right now, so the still gets the same band.
 *
 * <p>The preview hands its state to the GL renderer through {@code TexturePreviewRequest}: the open
 * flag, the level, and a small parameter object that the renderer fills with the band's centre,
 * radius, angle and rotation while the user drags and pinches. That object is the only place these
 * numbers exist outside the native preview library, so they are read here when the request is set -
 * the capture runs a few hundred milliseconds later on another thread and only needs the last value.
 *
 * <p>Units are not documented anywhere: the values are kept as they come and only used when they sit
 * in the range a normalised centre/radius would. When they do not (a pixel coordinate, a radius in
 * preview pixels), the shape falls back to the middle of the frame and is logged, and
 * {@code persist.omnicam.tiltshift.geo} overrides everything for a quick experiment:
 * {@code setprop persist.omnicam.tiltshift.geo "0.5,0.45,0.10,0.20,0,1.0"}
 * (centre x, centre y, half band, feather, angle in degrees, strength).
 */
final class TiltShiftGeometry {
    private static final String TAG = "TiltShift";
    private static final String REQUEST =
        "com.oplus.camera.filter.texturepreview.TexturePreviewRequest";
    private static final String PROP = "persist.omnicam.tiltshift.geo";
    /** The level the slider starts at; 70 is what this camera reports for the default band. */
    private static final float DEFAULT_LEVEL = 70f;
    /** A value older than this is from an earlier visit to the mode; ignore it. */
    private static final long FRESH_MS = 15_000L;

    private static volatile float centreX = 0.5f;
    private static volatile float centreY = 0.5f;
    private static volatile float radius = -1f;
    private static volatile float degree = Float.NaN;
    private static volatile float rotation = Float.NaN;
    private static volatile float level = DEFAULT_LEVEL;
    private static volatile boolean open;
    private static volatile long stamp;
    private static volatile long logged;

    private TiltShiftGeometry() {}

    static void install(ClassLoader classLoader) {
        try {
            Class<?> request = XposedHelpers.findClass(REQUEST, classLoader);
            XposedBridge.hookAllMethods(request, "setTiltShiftEffect", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    open = Boolean.TRUE.equals(param.args[0]);
                    stamp = System.currentTimeMillis();
                }
            });
            XposedBridge.hookAllMethods(request, "setTiltShiftLevel", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args.length == 1 && param.args[0] instanceof Float) {
                        level = (Float) param.args[0];
                        stamp = System.currentTimeMillis();
                    }
                }
            });
            XposedBridge.hookAllMethods(request, "setTiltShiftParam", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    read(param.args.length == 1 ? param.args[0] : null);
                }
            });
            Log.i(TAG, "tilt geometry hooks installed on " + REQUEST);
        } catch (Throwable error) {
            Log.e(TAG, "tilt geometry unavailable", error);
        }
    }

    /** Pulls the numbers the renderer keeps on its parameter object. */
    private static void read(Object params) {
        if (params == null) return;
        try {
            centreX = floatField(params, "mCurrentTiltShiftCenterX", centreX);
            centreY = floatField(params, "mCurrentTiltShiftCenterY", centreY);
            radius = floatField(params, "mCurrentTiltShiftRadius", radius);
            degree = floatField(params, "mCurrentTiltShiftDegree", degree);
            rotation = floatField(params, "mCurrentTiltShiftRotation", rotation);
            stamp = System.currentTimeMillis();
            // once every half minute is enough to learn the units without flooding the log
            long now = stamp;
            if (now - logged > 30_000L) {
                logged = now;
                Log.i(TAG, "preview tilt params " + params.getClass().getName()
                    + " centre " + centreX + "," + centreY + " radius " + radius
                    + " degree " + degree + " rotation " + rotation + " level " + level);
            }
        } catch (Throwable error) {
            Log.e(TAG, "tilt param read failed", error);
        }
    }

    private static float floatField(Object target, String name, float fallback) {
        try {
            return XposedHelpers.getFloatField(target, name);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    /** The band to blur with: the property if it is set, else the preview's own numbers. */
    static TiltShiftBlur.Shape shape() {
        TiltShiftBlur.Shape shape = fromProperty();
        if (shape != null) {
            Log.i(TAG, "geo from property: " + shape);
            return shape;
        }
        shape = new TiltShiftBlur.Shape();
        boolean fresh = stamp > 0 && System.currentTimeMillis() - stamp < FRESH_MS;
        if (fresh) {
            // only what is plausibly normalised; anything else is a unit this code has not met
            if (inRange(centreX) && inRange(centreY)) {
                shape.cx = centreX;
                shape.cy = centreY;
            }
            if (radius > 0f && radius <= 0.5f) {
                // the preview reports ~0.21 at its default level, which as a band half-height is a
                // third of the frame - wider than the mode reads on screen, so it is capped
                shape.half = Math.min(0.14f, radius);
                shape.feather = Math.min(0.20f, shape.half * 1.4f);
            }
            // The band's rotation is left level: the preview reports it in its own GL space
            // (degree and rotation disagreed by a quarter turn when this was written), and a band
            // that is a few degrees off is far less wrong than one rotated by 90. The property
            // takes an angle in degrees when a turned band matters.
        } else {
            Log.i(TAG, "no fresh preview params, using the middle of the frame");
        }
        shape.strength = strength(level);
        Log.i(TAG, "band " + shape + (fresh ? " (preview)" : " (default)"));
        return shape;
    }

    /** The level the camera reports (around 70 by default) mapped onto 0.35 .. 1.35. */
    private static float strength(float level) {
        float value = level <= 0f ? DEFAULT_LEVEL : level;
        return Math.max(0.35f, Math.min(1.35f, value / DEFAULT_LEVEL));
    }

    private static boolean inRange(float value) {
        return value >= 0f && value <= 1f;
    }

    /** {@code persist.omnicam.tiltshift.geo}, or null when it is not set. */
    private static TiltShiftBlur.Shape fromProperty() {
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            Object value = properties.getMethod("get", String.class, String.class)
                .invoke(null, PROP, "");
            String text = String.valueOf(value).trim();
            if (text.isEmpty()) return null;
            String[] parts = text.split("[,;\\s]+");
            if (parts.length < 3) {
                Log.i(TAG, PROP + " needs at least cx,cy,half: " + text);
                return null;
            }
            TiltShiftBlur.Shape shape = new TiltShiftBlur.Shape();
            shape.cx = Float.parseFloat(parts[0]);
            shape.cy = Float.parseFloat(parts[1]);
            shape.half = Float.parseFloat(parts[2]);
            if (parts.length > 3) shape.feather = Float.parseFloat(parts[3]);
            if (parts.length > 4) shape.angle = (float) Math.toRadians(Float.parseFloat(parts[4]));
            if (parts.length > 5) shape.strength = Float.parseFloat(parts[5]);
            return shape;
        } catch (Throwable error) {
            return null;
        }
    }
}
