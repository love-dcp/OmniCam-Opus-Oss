package local.jiege.hook.gl;

import android.graphics.RectF;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import local.jiege.hook.common.Log;

/**
 * Repairs the GLES20Canvas inverse-mask shader the screen fill light draws with.
 *
 * <p>Crash proof (logs/modules_2026-12-11.log, two FATAL EXCEPTIONs at 23:03:15 and 23:03:42,
 * both in POP front selfie with the flash fill light open):
 *
 * <pre>
 * FATAL EXCEPTION: PreviewGLThread
 * java.lang.NullPointerException: Attempt to invoke virtual method
 *   'void com.oplus.camera.common.gl.y0.s()' on a null object reference
 *   at com.oplus.camera.common.gl.n.r0(GLES20Canvas.java:120)
 *   at fq.b1.dh(CameraPreviewUI.java:866) ...
 * </pre>
 *
 * <p>Decompiled stock code ({@code .tmp_camera_base.apk}): {@code GLES20Canvas.&lt;init&gt;} only
 * builds the {@code draw_inverse_mask_shader} program (field {@code k0}) when
 * {@code ka.l0.m0()} is true, and {@code m0()} reads the feature key
 * {@code com.oplus.feature.colorful.screen.torch.config} and tests binary bit 4. The answer is
 * cached in a static, so every canvas in the process sees the same {@code null} field. The
 * preview UI draw path {@code fq.b1.dh} nevertheless still calls
 * {@code GLES20Canvas.r0(RectF, float, float[], float)} -- the screen fill light's inverse
 * rounded-rect mask, coloured through {@code InverseManager.getInverseColor} -- and {@code r0}
 * dereferences {@code k0} without a null check. Any frame that reaches that draw crashes the GL
 * thread. The draw is light-dependent: with enough light the fill light never engages, which is
 * why the same steps survived a retry in daylight.
 *
 * <p>The fix mirrors what stock does when the gate allows it: after every canvas constructor
 * returns, rebuild the missing shader from the same two raw resources
 * ({@code texture_vertex_shader_inverse_mask} + {@code draw_inverse_mask_shader}) on the GL
 * thread that is constructing the canvas. Resource names and the shader constructor are read by
 * reflection from the same build, never hardcoded ids.
 */
public final class InverseMaskGuard {
    private static final String TAG = "InverseMask";
    /** Base GL canvas of the crash stack; the preview canvas subclasses it. */
    private static final String CANVAS = "com.oplus.camera.common.gl.n";
    /** Compiled-program wrapper; {@code s()} is the use-program call the stack crashed on. */
    private static final String SHADER = "com.oplus.camera.common.gl.y0";
    /** The field {@code r0} dereferences. Present in this build; fallback keeps it defensive. */
    private static final String FIELD = "k0";
    private static final String RAW_CLASS = "com.oplus.camera.common.R$raw";
    private static final String RAW_VERTEX = "texture_vertex_shader_inverse_mask";
    private static final String RAW_FRAGMENT = "draw_inverse_mask_shader";

    private static volatile boolean installed;
    private static volatile boolean shapeLogged;
    private static volatile boolean repairFailureLogged;

    private InverseMaskGuard() {}

    public static void install(ClassLoader classLoader) {
        if (installed) return;
        installed = true;
        try {
            Class<?> canvas = classLoader.loadClass(CANVAS);
            XposedBridge.hookAllConstructors(canvas, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    repair(param.thisObject);
                }
            });
            Method inverseDraw = findInverseDraw(canvas);
            if (inverseDraw == null) {
                Log.i(TAG, "inverse-mask draw method not found on " + CANVAS);
            } else {
                XposedBridge.hookMethod(inverseDraw, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        /*
                         * 构造结束后补建只覆盖“画布先于 shader 门控创建”的路径。实况自动闪光
                         * 仍可能在补建尚未完成时进入绘制，故在真正解引用 k0 前再次确认。
                         * 若本机资源或字段形态变化导致无法修复，则跳过这一笔装饰绘制；
                         * r0 是 void，跳过遮罩不会中断拍照或 GL 线程。
                         */
                        if (!repair(param.thisObject)) param.setResult(null);
                    }
                });
            }
            Log.i(TAG, "guard installed on " + CANVAS
                + ", inverseDraw=" + inverseDraw);
        } catch (Throwable error) {
            Log.e(TAG, "install failed", error);
        }
    }

    /** Rebuilds the inverse-mask program if the canvas left it behind. Cheap when healthy. */
    private static boolean repair(Object canvas) {
        try {
            Field field = field(canvas);
            if (field == null) {
                if (!shapeLogged) {
                    shapeLogged = true;
                    Log.i(TAG, "no shader field found on " + canvas.getClass().getName());
                }
                return false;
            }
            if (field.get(canvas) != null) return true;
            Object program = build(canvas);
            if (program == null) return false;
            field.set(canvas, program);
            Log.i(TAG, "rebuilt missing inverse-mask shader " + field.getName()
                + " (screen-torch gate m0=false on this device)");
            return true;
        } catch (Throwable error) {
            if (!repairFailureLogged) {
                repairFailureLogged = true;
                Log.e(TAG, "repair failed", error);
            }
            return false;
        }
    }

    private static Method findInverseDraw(Class<?> canvas) {
        for (Method method : canvas.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (types.length == 4
                    && types[0] == RectF.class
                    && types[1] == float.class
                    && types[2] == float[].class
                    && types[3] == float.class) {
                return method;
            }
        }
        return null;
    }

    /**
     * Prefers the named field this build crashes on; otherwise the last declared field of the
     * shader type, which is where the stock constructor assigns it (the gate is the last build
     * step). Only a single null candidate is accepted in the fallback.
     */
    private static Field field(Object canvas) throws Exception {
        Class<?> shader = canvas.getClass().getClassLoader().loadClass(SHADER);
        Field named = null;
        Field lastNull = null;
        int nullCount = 0;
        for (Class<?> c = canvas.getClass(); c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!f.getType().equals(shader)) continue;
                f.setAccessible(true);
                if (FIELD.equals(f.getName())) named = f;
                if (f.get(canvas) == null) {
                    lastNull = f;
                    nullCount++;
                }
            }
        }
        if (named != null) return named;
        return nullCount == 1 ? lastNull : null;
    }

    private static Object build(Object canvas) throws Exception {
        ClassLoader loader = canvas.getClass().getClassLoader();
        Class<?> shader = loader.loadClass(SHADER);
        Class<?> raw = loader.loadClass(RAW_CLASS);
        int vertex = raw.getField(RAW_VERTEX).getInt(null);
        int fragment = raw.getField(RAW_FRAGMENT).getInt(null);
        Constructor<?> constructor = shader.getDeclaredConstructor(int.class, int.class);
        constructor.setAccessible(true);
        return constructor.newInstance(vertex, fragment);
    }
}
