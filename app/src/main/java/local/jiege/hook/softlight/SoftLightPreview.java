package local.jiege.hook.softlight;

import android.opengl.GLES20;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import local.jiege.hook.common.Log;

/**
 * The soft light of the master and GR preview, on the LMT's input like the capture's (soft_light.cpp, preview section).
 *
 * The BasicTone shader gets a stage switch (inject): stage 1 outputs the code the shader is about to send through its BasicTone LUT,
 * stage 2 reads that code back from uSoftTex. Before the stock BasicTone draw the same draw is issued at stage 1 into a frame of the
 * native side's, which scatters it; the stock draw then runs at stage 2.
 */
public final class SoftLightPreview {
    private static final String TAG = "SoftLightPreview";
    private static final Pattern BASIC_TONE_CALL =
        Pattern.compile("apply3DLut\\(uBasicToneLut3dTexture,\\s*uBasicToneLutSize,\\s*(.+?),\\s*uNeedBasicTone\\)");
    private static final String SINGLE_LUT_CALL = "apply3DLut(textureColor)";
    private static final String INLINE_LUT = "vFragColor.rgb *= scale;";
    private static final Pattern OUT = Pattern.compile("\\bout\\s+(?:(?:highp|mediump|lowp)\\s+)?vec4\\s+(\\w+)\\s*;");
    private static final String MAIN = "void main() {";
    /** soft_light.cpp kPreviewUnit. */
    private static final int PREVIEW_UNIT = 15;

    /** BasicTone program and its stage and texture locations, used on this thread until its draw. */
    private static final ThreadLocal<int[]> pendingProgram = new ThreadLocal<>();
    private static final ThreadLocal<int[]> drawing = new ThreadLocal<>();
    private static boolean logged;
    private static final java.util.Set<Integer> seenPrograms = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static long lastInactiveLog;

    private SoftLightPreview() {}

    private static native boolean nativeActive();
    private static native boolean nativeBegin(int locStage);
    private static native boolean nativeScatter(int locStage, int locTex);
    private static native void nativeEnd(int locStage);

    /** The stage switch for a BasicTone shader (GLSL ES 3.00 with one main); null for any other shader. */
    public static String inject(String src) {
        String out = injectOrNull(src);
        Log.i(TAG, "shader " + (out != null ? "injected" : "left (" + why + ")") + ", " + src.length() + " chars");
        return out;
    }

    private static String why = "";

    private static String injectOrNull(String src) {
        why = "not ES 3.00";
        if (src.contains("uSoftStage") || !src.contains("#version 300")) return null;
        why = "main";
        int main = src.indexOf(MAIN);
        if (main < 0 || src.indexOf(MAIN, main + 1) >= 0) return null;
        why = "no out vec4";
        Matcher out = OUT.matcher(src);
        if (!out.find()) return null;
        why = "no BasicTone LUT call";
        String head = src.substring(0, main), body = src.substring(main + MAIN.length());
        String wrapped;
        Matcher call = BASIC_TONE_CALL.matcher(body);
        if (call.find()) {
            wrapped = call.replaceAll("apply3DLut(uBasicToneLut3dTexture, uBasicToneLutSize, softPre($1), uNeedBasicTone)");
        } else if (body.contains(SINGLE_LUT_CALL)) {
            wrapped = body.replace(SINGLE_LUT_CALL, "apply3DLut(softPre(textureColor))");
        } else if (body.contains(INLINE_LUT) && body.indexOf(INLINE_LUT) == body.lastIndexOf(INLINE_LUT)) {
            // The LUT lookup written into main: the code goes through the scale and offset just before it.
            wrapped = body.replace(INLINE_LUT, out.group(1) + " = softPre(" + out.group(1) + ");\n    " + INLINE_LUT);
        } else {
            return null;
        }
        String glsl =
            "uniform int uSoftStage;\n" +
            "uniform highp sampler2D uSoftTex;\n" +
            "highp vec4 gSoftCode;\n" +
            "vec4 softPre(vec4 c) {\n" +
            "    gSoftCode = c;\n" +
            "    if (uSoftStage == 2) return vec4(texelFetch(uSoftTex, ivec2(gl_FragCoord.xy), 0).rgb, c.a);\n" +
            "    return c;\n" +
            "}\n\n";
        return head + glsl + "void softStockMain() {" + wrapped + "\n" + MAIN + "\n"
            + "    gSoftCode = vec4(0.0);\n"
            + "    softStockMain();\n"
            + "    if (uSoftStage == 1) " + out.group(1) + " = vec4(gSoftCode.rgb, 1.0);\n"
            + "}\n";
    }

    /** From GlShader.use: remembers the BasicTone program that carries the stage switch. */
    public static void onShaderUse(int program, boolean basicTone) {
        if (!basicTone || program <= 0) {
            pendingProgram.remove();
            return;
        }
        int stage = GLES20.glGetUniformLocation(program, "uSoftStage");
        int tex = GLES20.glGetUniformLocation(program, "uSoftTex");
        if (stage < 0 || tex < 0) {
            pendingProgram.remove();
            return;
        }
        // A sampler left on unit 0 shares it with the stock input texture of another type, and the driver then refuses the draw:
        // uSoftTex always sits on the native side's own unit (soft_light.cpp kPreviewUnit), soft light on or off.
        GLES20.glUniform1i(tex, PREVIEW_UNIT);
        if (seenPrograms.add(program)) Log.i(TAG, "BasicTone program " + program + " has the stage switch");
        pendingProgram.set(new int[] {program, stage, tex});
    }

    /** Hooks the GLES20 draws: the stage-1 pass and the scatter before the BasicTone draw, the stage reset after it. */
    public static void installCamera() {
        XC_MethodHook draw = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                int[] p = pendingProgram.get();
                if (p == null || drawing.get() != null) return;
                int[] current = new int[1];
                GLES20.glGetIntegerv(GLES20.GL_CURRENT_PROGRAM, current, 0);
                if (current[0] != p[0]) return;
                if (!nativeActive()) {
                    long now = System.currentTimeMillis();
                    if (now - lastInactiveLog > 5000) {
                        lastInactiveLog = now;
                        Log.i(TAG, "BasicTone draw, no replaced soft light in the preview");
                    }
                    return;
                }
                pendingProgram.remove();
                if (!nativeBegin(p[1])) return;
                drawing.set(p);
                try {
                    XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args);
                } finally {
                    if (!nativeScatter(p[1], p[2])) drawing.remove();
                }
                if (!logged) {
                    logged = true;
                    Log.i(TAG, "first preview scatter, program " + p[0]);
                }
            }

            @Override protected void afterHookedMethod(MethodHookParam param) {
                int[] p = drawing.get();
                if (p == null) return;
                drawing.remove();
                nativeEnd(p[1]);
            }
        };
        Log.guard(TAG, "preview draws", () -> {
            XposedBridge.hookMethod(GLES20.class.getMethod("glDrawArrays", int.class, int.class, int.class), draw);
            XposedBridge.hookMethod(GLES20.class.getMethod("glDrawElements", int.class, int.class, int.class, int.class), draw);
            XposedBridge.hookMethod(GLES20.class.getMethod("glDrawElements", int.class, int.class, int.class, java.nio.Buffer.class), draw);
            XposedBridge.hookMethod(android.opengl.GLES30.class.getMethod("glDrawArraysInstanced", int.class, int.class, int.class, int.class), draw);
            XposedBridge.hookMethod(android.opengl.GLES30.class.getMethod("glDrawElementsInstanced", int.class, int.class, int.class, int.class, int.class), draw);
        });
    }
}
