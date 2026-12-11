package local.jiege.hook.mastercolor;

import android.opengl.GLES20;
import android.opengl.EGL14;
import android.opengl.EGLContext;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import local.jiege.hook.common.Log;

/**
 * Samples the preview's Leica AWB windows (M9 sparse lattice, M240 30 x 30 grid) inside the BasicTone program
 * (leica_preview_gl.cpp), 5 times a second.
 *
 * The BasicTone shader gets a Leica branch (inject): with uLeicaSample set it outputs the camera's windows of its own source sampler
 * instead of the graded pixel. Right after the stock BasicTone draw, the same draw is issued once more into a small target with that
 * uniform set, and read back asynchronously; the next BasicTone draw collects the result.
 */
final class LeicaAwbSampler {
    private static final String TAG = "LeicaAwbSampler";
    private static final long SAMPLE_INTERVAL_MS = 200;
    private static final String MAIN = "void main() {";

    // Source texture coordinates of the cameras' windows: the M9 lattice of the 2608 x 1736 firmware frame (R/G windows in target
    // columns 0..28, the B windows one column left in 29..57, 19 rows), 4 taps around each centre; the M240 grid of the 2992 x 2000
    // colour planes (30 x 30 windows of 8 x 8), 4 taps at the quarters of each window; the M10-R grid of 64 x 64 uniform blocks.
    private static final String GLSL =
        "uniform int uLeicaSample;\n" +
        "vec3 leicaTap(highp vec2 uv) {\n" +
        "    vec3 yuv = texture(uTextureSampler, uv).xyz;\n" +
        "    return clamp(bt601Ycc2Rgb * (yuv - vec3(0.0, 0.5, 0.5)), 0.0, 1.0);\n" +
        "}\n" +
        "vec4 leicaWindow() {\n" +
        "    ivec2 p = ivec2(gl_FragCoord.xy);\n" +
        "    highp vec2 c, d;\n" +
        "    if (uLeicaSample == 9) {\n" +
        "        c = vec2((float(p.x) + 0.5) / 29.0, (float(p.y) + 0.5) / 19.0);\n" +
        "        d = vec2(0.0);\n" +
        "    } else if (uLeicaSample == 1) {\n" +
        "        int i = clamp(p.y, 0, 18);\n" +
        "        bool isB = p.x >= 29;\n" +
        "        int j = clamp(isB ? (p.x - 29) : p.x, 0, 28);\n" +
        "        c = vec2(((isB ? -16.0 : -15.0) + 87.0 * float(j + 1) + 2.0) / 2608.0, (-17.0 + 87.0 * float(i + 1) + 2.0) / 1736.0);\n" +
        "        d = vec2(1.0 / 2608.0, 1.0 / 1736.0);\n" +
        "    } else if (uLeicaSample == 2) {\n" +
        "        int i = clamp(p.y, 0, 29), j = clamp(p.x, 0, 29);\n" +
        "        c = vec2((128.0 + 94.0 * float(j) + 4.0) / 2992.0, (183.0 + 56.0 * float(i) + 4.0) / 2000.0);\n" +
        "        d = vec2(2.0 / 2992.0, 2.0 / 2000.0);\n" +
        "    } else {\n" +
        "        int i = clamp(p.y, 0, 63), j = clamp(p.x, 0, 63);\n" +
        "        c = vec2((float(j) + 0.5) / 64.0, (float(i) + 0.5) / 64.0);\n" +
        "        d = vec2(0.25 / 64.0, 0.25 / 64.0);\n" +
        "    }\n" +
        "    highp vec3 sum = leicaTap(c + vec2(-d.x, -d.y)) + leicaTap(c + vec2(d.x, -d.y))\n" +
        "                   + leicaTap(c + vec2(-d.x, d.y)) + leicaTap(c + vec2(d.x, d.y));\n" +
        "    return vec4(clamp(sum * 0.25, 0.0, 1.0), 1.0);\n" +
        "}\n\n";

    private static volatile int model;   // 0 off, 1 M9, 2 M240, 3 M10-R
    /** Calibration: read a uniform grid of the source texture instead of a camera's windows. */
    private static volatile boolean calibrate;
    private static long lastGridLog;

    /** True while a pass can be issued: a camera model is active or the calibration grid is on. */
    static boolean armed() {
        return model != 0 || calibrate;
    }

    private static String prop(String name, String fallback) {
        try {
            Class<?> type = Class.forName("android.os.SystemProperties");
            return String.valueOf(type.getMethod("get", String.class, String.class).invoke(null, name, fallback)).trim();
        } catch (Throwable error) {
            return fallback;
        }
    }

    /**
     * Whether the shader should carry the sampling branch: one of the two opt-in switches is set. Read when the
     * shader source is patched, so turning a switch on later needs a camera restart.
     */
    static boolean injectWanted() {
        return "1".equals(prop("persist.omnicam.leicaawb", "0")) || "1".equals(prop("persist.omnicam.leicaawbcal", "0"));
    }

    static void setCalibrate(boolean on) {
        calibrate = on;
        lastGridLog = 0;
    }
    /**
     * BasicTone program and its uLeicaSample location, kept until its draw. Shared, not per thread: the hook that
     * sees the program and the draw itself did not always run on the same thread here, and a per-thread value then
     * never reached the draw.
     */
    private static volatile int[] pendingProgram;
    /** uLeicaSample's location per context and program: a driver name lookup per bind was one per draw. */
    private static final java.util.Map<ProgramKey, Integer> uniformLocations =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final ThreadLocal<Boolean> inPass = new ThreadLocal<>();
    private static long lastSampleMs;
    private static boolean logged;
    private static boolean loggedInject, loggedNoUniform, loggedPending, loggedMismatch, loggedPass, loggedDraw;

    private LeicaAwbSampler() {}

    static void setActive(int on) {
        if (model != on) Log.i(TAG, "model=" + on);
        model = on;
        if (on == 0) lastSampleMs = 0;
    }

    /** The Leica branch for a BasicTone shader source with a Y2Y source sampler; null for any other shader. */
    static String inject(String src) {
        if (src.contains("uLeicaSample") || !src.contains("bt601Ycc2Rgb")) {
            if (!loggedInject) { loggedInject = true; Log.i(TAG, "inject skipped: no bt601Ycc2Rgb or already injected"); }
            return null;
        }
        // The external Y2Y source sampler is not always called uTextureSampler: this build declares it as
        // uTextureOES, so the declaration is found by pattern and the injected taps use the name it has.
        java.util.regex.Matcher decl = java.util.regex.Pattern
            .compile("uniform\\s+__samplerExternal2DY2YEXT\\s+(\\w+)\\s*;").matcher(src);
        if (!decl.find()) {
            if (!loggedInject) { loggedInject = true; Log.i(TAG, "inject skipped: no Y2Y source sampler declaration"); }
            return null;
        }
        String sampler = decl.group(1);
        if (!loggedInject) { loggedInject = true; Log.i(TAG, "inject applied for sampler " + sampler); }
        int main = src.indexOf(MAIN);
        if (main < 0 || src.indexOf(MAIN, main + 1) >= 0) return null;
        String glsl = GLSL.replace("uTextureSampler", sampler);
        return src.substring(0, main) + glsl + MAIN + "\n    if (uLeicaSample > 0) { vFragColor = leicaWindow(); return; }"
            + src.substring(main + MAIN.length());
    }

    static void onShaderUse(int program, boolean basicTone) {
        if ((model == 0 && !calibrate) || !basicTone || program <= 0) {
            pendingProgram = null;
            return;
        }
        EGLContext context = EGL14.eglGetCurrentContext();
        long contextHandle = context == null || context == EGL14.EGL_NO_CONTEXT ? 0L : context.getNativeHandle();
        ProgramKey key = new ProgramKey(contextHandle, program);
        int loc = uniformLocations.getOrDefault(key, Integer.MIN_VALUE);
        if (loc == Integer.MIN_VALUE) {
            loc = GLES20.glGetUniformLocation(program, "uLeicaSample");
            if (uniformLocations.size() > 256) uniformLocations.clear();
            uniformLocations.put(key, loc);
        }
        if (loc < 0) {
            if (!loggedNoUniform) { loggedNoUniform = true; Log.i(TAG, "program " + program + " has no uLeicaSample"); }
            pendingProgram = null;
            return;
        }
        if (!loggedPending) { loggedPending = true; Log.i(TAG, "program " + program + " armed, uLeicaSample at " + loc); }
        pendingProgram = new int[] {program, loc};
    }

    private static final class ProgramKey {
        final long context;
        final int program;

        ProgramKey(long context, int program) {
            this.context = context;
            this.program = program;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof ProgramKey)) return false;
            ProgramKey key = (ProgramKey) other;
            return context == key.context && program == key.program;
        }

        @Override public int hashCode() {
            return 31 * Long.hashCode(context) + program;
        }
    }

    /** Hooks the GLES20 draws: after the BasicTone draw, collects the previous sample and issues the next one. */
    static void installCamera() {
        XC_MethodHook draw = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                final int m = calibrate ? 9 : model;
                if (m == 0 || inPass.get() != null) return;
                int[] p = pendingProgram;
                if (!loggedDraw) {
                    loggedDraw = true;
                    Log.i(TAG, "draw hook fired: model=" + m + ", armed=" + (p == null ? "none" : String.valueOf(p[0]))
                        + ", thread=" + Thread.currentThread().getId());
                }
                if (p == null) return;
                int[] current = new int[1];
                GLES20.glGetIntegerv(GLES20.GL_CURRENT_PROGRAM, current, 0);
                if (current[0] != p[0]) {
                    if (!loggedMismatch) { loggedMismatch = true; Log.i(TAG, "draw with program " + current[0] + ", armed " + p[0]); }
                    return;
                }
                pendingProgram = null;
                float[] samples = nativeDrain(m);
                final long gridNow = System.currentTimeMillis();
                if (calibrate && samples != null && samples.length >= 29 * 19 * 3
                        && gridNow - lastGridLog > 2000) {
                    lastGridLog = gridNow;
                    // The grid as the shader read it: row 0 first, one character per window, full 29 x 19.
                    final String ramp = " .:-=+*#%@";
                    for (int row = 0; row < 19; row++) {
                        StringBuilder line = new StringBuilder();
                        for (int col = 0; col < 29; col++) {
                            int w = row * 29 + col;
                            float lum = 0.299f * samples[3 * w] + 0.587f * samples[3 * w + 1] + 0.114f * samples[3 * w + 2];
                            int level = Math.max(0, Math.min(9, (int) (lum * 9.99f)));
                            line.append(ramp.charAt(level));
                        }
                        Log.i(TAG, "grid t=" + gridNow + " r" + row + " " + line);
                    }
                }
                if (samples != null) {
                    if (!logged) {
                        logged = true;
                        int mid = samples.length / 6;
                        Log.i(TAG, String.format("first sample model %d, %d windows, centre=(%.4f, %.4f, %.4f)", m, samples.length / 3,
                            samples[3 * mid], samples[3 * mid + 1], samples[3 * mid + 2]));
                    }
                    MasterColor.onPreviewAwbSample(samples);
                }
                long now = System.currentTimeMillis();
                if (now - lastSampleMs < SAMPLE_INTERVAL_MS) return;
                if (!nativeBeginPass(p[1], m)) {
                    if (!loggedPass) { loggedPass = true; Log.i(TAG, "nativeBeginPass refused for model " + m); }
                    return;
                }
                lastSampleMs = now;
                inPass.set(Boolean.TRUE);
                try {
                    XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args);
                } finally {
                    inPass.remove();
                    nativeEndPass(p[1]);
                }
            }
        };
        Log.guard(TAG, "preview draws", () -> {
            XposedBridge.hookMethod(GLES20.class.getMethod("glDrawArrays", int.class, int.class, int.class), draw);
            XposedBridge.hookMethod(GLES20.class.getMethod("glDrawElements", int.class, int.class, int.class, int.class), draw);
            XposedBridge.hookMethod(GLES20.class.getMethod("glDrawElements", int.class, int.class, int.class, java.nio.Buffer.class), draw);
        });
    }

    private static native boolean nativeBeginPass(int locSample, int model);
    private static native void nativeEndPass(int locSample);
    /** The queued readback of `model`'s windows (null when none is queued or it was of another model). */
    private static native float[] nativeDrain(int model);
}
