package local.jiege.hook.preview;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.Field;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.hook.common.Symbols;
import local.jiege.settings.ModuleSettings;

/**
 * The display's HDR/SDR ratio comes from the system's EDR brightness manager, which picks a policy
 * by the type bits of the layer's EDR flags. The camera marks the viewfinder HDR_EDR (type 8), which
 * hits CameraPreviewEdrStrategy and its cameraPreviewMaxNit cap; the gallery marks its photos
 * HDR_IMAGE (type 1) and gets the default policy. The viewfinder is flagged HDR_IMAGE as well, so
 * the same brightness gives the same ratio. The preview transform also runs every frame instead of
 * skipping frames whose ratio is close to the native one.
 */
public final class ViewfinderHdr {
    private static final int TYPE_MASK = 0xFFFF0000;
    private static final int TYPE_HDR_EDR = 8 << 16;
    private static final int TYPE_HDR_IMAGE = 1 << 16;
    private static final float DESIRED_RATIO = 8f;
    private static final java.util.concurrent.atomic.AtomicInteger seen =
            new java.util.concurrent.atomic.AtomicInteger();

    private ViewfinderHdr() {}

    public static void installCamera() {
        boolean on = Settings.get(ModuleSettings.VIEWFINDER_HDR);
        Log.i("ViewfinderHdr", "check viewfinder_hdr=" + on + " prefs=" + Settings.path());
        if (!on) return;
        Log.guard("ViewfinderHdr", "HDR preview", () -> {
            Class<?> preview = Symbols.get().cls("HdrTransformPreview");
            Field tolerance = Symbols.get().field("HdrTransformPreview.tolerance");
            XposedBridge.hookAllConstructors(preview, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    XposedHelpers.setStaticFloatField(preview, tolerance.getName(), Float.NEGATIVE_INFINITY);
                }
            });
            XposedBridge.hookAllMethods(Class.forName("com.oplus.view.OplusEdrUtils"), "setEdrFlags", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length < 3 || !(param.args[2] instanceof Integer)) return;
                    int flags = (Integer) param.args[2];
                    if (seen.getAndIncrement() < 4) {
                        Log.i("ViewfinderHdr", "setEdrFlags type=0x" + Integer.toHexString(flags & TYPE_MASK)
                                + " flags=0x" + Integer.toHexString(flags));
                    }
                    if ((flags & TYPE_MASK) == TYPE_HDR_EDR) param.args[2] = (flags & ~TYPE_MASK) | TYPE_HDR_IMAGE;
                }
            });
            // The brightness the viewfinder asks for never reads the layer flags: the mode itself
            // reports it from BaseMode.V9() / qm.r0.V9(), which parse
            // com.oplus.camera.preview.hdr(.video).brightness.ratio out of the vendor config
            // ("5" on 7.006.352, and the PKJ110 copy of that file is encrypted so it cannot be
            // rebound). Raise the answer instead; 8 stays under the panel's HBM headroom.
            XC_MethodHook raiseRatio = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    float ratio = (Float) param.getResult();
                    if (ratio < DESIRED_RATIO) param.setResult(DESIRED_RATIO);
                }
            };
            for (String holder : new String[] {"com.oplus.camera.module.BaseMode", "qm.r0"}) {
                try {
                    int count = XposedBridge.hookAllMethods(Symbols.get().loader().loadClass(holder), "V9", raiseRatio).size();
                    Log.i("ViewfinderHdr", "raise " + holder + ".V9 hooked=" + count);
                } catch (Throwable error) {
                    Log.i("ViewfinderHdr", "raise " + holder + ".V9 absent: " + error.getClass().getSimpleName());
                }
            }
        });
        Log.i("ViewfinderHdr", "HDR preview hook installed");
    }
}
