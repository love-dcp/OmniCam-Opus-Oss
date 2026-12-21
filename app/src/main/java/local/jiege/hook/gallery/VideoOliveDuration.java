package local.jiege.hook.gallery;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import android.content.Context;
import android.util.AttributeSet;
import java.lang.reflect.Field;
import local.jiege.hook.common.DeviceProfile;
import local.jiege.hook.common.Props;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Symbols;

/**
 * Video editor (EditorActivity, SaveType.OLIVE): lifts the 3s/6s live-photo export duration cap.
 *
 * The photo viewer's "导出实况" flow (VideoExportOliveFragment) is left untouched: ExportOliveTask
 * marks that flow via isMenuExport = true, so OliveExportLimit.maxMs is overridden only while
 * ExportOliveTask.run executes for the video editor (isMenuExport == false).
 */
public final class VideoOliveDuration {
    private static final String TAG = "VideoOliveDuration";
    private static final String KEY_MAX_DURATION = "video_editor_olive_save_max_duration";
    private static final int MAX_DURATION_SEC = 86400;
    private static final long MAX_DURATION_MS = MAX_DURATION_SEC * 1000L;
    private static final String PROP = "persist.omnicam.oliveextract";
    private static final String OFFICIAL_STORAGE =
        "com.oplus.gallery.framework.abilities.config.storage.OtherSystemStorage";
    private static final String OFFICIAL_SAVE_SPEC =
        "com.oplus.gallery.basebiz.olive.util.OliveSaveSpec";
    private static final String OFFICIAL_KEY_TYPE = "com.oplus.aiunit.vision.byb";
    private static final String OFFICIAL_COVER_VIEW =
        "com.oplus.gallery.videoeditorpage.video.business.exportolive.VideoOliveCoverView";
    private static final String KEY_EXTRACT =
        "feature_is_support_video_extract_olive";
    private static final String KEY_DYNAMIC_DURATION =
        "feature_is_support_olive_export_dynamic_duration";
    private static final int OFFICIAL_MAX_DURATION_SEC = 6;
    private static final long OFFICIAL_MAX_DURATION_MS = OFFICIAL_MAX_DURATION_SEC * 1000L;

    private static final ThreadLocal<Boolean> inVideoEditorExport = new ThreadLocal<>();

    private VideoOliveDuration() {}

    public static void installGallery(ClassLoader loader) {
        if (DeviceProfile.usesOfficialGalleryFeatures()) {
            // PKJ110 ColorOS 17.0.2.300 的相册已经原生提供视频提取实况、动态时长、
            // 0.3–6 秒三手柄和独立封面。这里必须整体跳过，连功能开关和界面字段也
            // 不再接管，避免模块补丁覆盖新固件的官方实现。
            Log.i(TAG, "PKJ300 原厂视频提取实况已自带，跳过模块时长与界面钩子");
            return;
        }
        if (!"0".equals(Props.get(PROP, "1").trim())) {
            if (installOfficial(loader)) return;
        } else {
            Log.i(TAG, "olive extract off (" + PROP + "=0)");
            return;
        }
        Symbols symbols = Symbols.get();
        Log.guard(TAG, "video editor olive max duration config", () -> hookConfigMaxDuration(symbols));
        Log.guard(TAG, "video editor olive task duration limit", () -> hookTaskLimit(symbols));
        Log.guard(TAG, "video editor olive description", () -> hookDescription(symbols));
    }

    /**
     * The X9U gallery owns the native video-to-live-photo flow, including its 0.3-6 s handles.
     * Its two feature keys are only turned on for whitelisted builds, so answer both true; when
     * that storage class is present the module's own arbitrary-duration editor patches stay off,
     * because they would replace the official UI.
     */
    private static boolean installOfficial(ClassLoader loader) {
        try {
            Class<?> storage = XposedHelpers.findClassIfExists(OFFICIAL_STORAGE, loader);
            Class<?> keyType = XposedHelpers.findClassIfExists(OFFICIAL_KEY_TYPE, loader);
            if (storage == null || keyType == null) return false;
            XposedHelpers.findAndHookMethod(storage, "h", keyType, boolean.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object key = param.args[0];
                    if (key == null) return;
                    String name;
                    try {
                        name = String.valueOf(XposedHelpers.callMethod(key, "a"));
                    } catch (Throwable error) {
                        Log.e(TAG, "official feature key read failed", error);
                        return;
                    }
                    if (KEY_EXTRACT.equals(name) || KEY_DYNAMIC_DURATION.equals(name)) {
                        param.setResult(Boolean.TRUE);
                    }
                }
            });
            // The dynamic-duration UI reads the flag again through OliveSaveSpec; without this
            // it still shows the 3 s wording even though OtherSystemStorage answered true.
            Class<?> saveSpec = XposedHelpers.findClassIfExists(OFFICIAL_SAVE_SPEC, loader);
            if (saveSpec != null) {
                XposedHelpers.findAndHookMethod(saveSpec, "b", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        param.setResult(Boolean.TRUE);
                    }
                });
            }
            // Gallery 17.24.x still answers the numeric cap through OtherSystemStorage.j with a
            // hardcoded 3, so the "6s" description template formats as "支持导出3s以内的实况".
            XposedHelpers.findAndHookMethod(storage, "j", keyType, int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object key = param.args[0];
                    if (key == null) return;
                    String name;
                    try {
                        name = String.valueOf(XposedHelpers.callMethod(key, "a"));
                    } catch (Throwable error) {
                        Log.e(TAG, "official int feature key read failed", error);
                        return;
                    }
                    if (KEY_MAX_DURATION.equals(name)) {
                        param.setResult(OFFICIAL_MAX_DURATION_SEC);
                    }
                }
            });
            // In dynamic mode the trim cover still hardcodes its cap at 3000 ms, so the handles
            // never reach 6 s even with the feature flag on. Stretch it to the official 6 s.
            Class<?> coverView = XposedHelpers.findClassIfExists(OFFICIAL_COVER_VIEW, loader);
            if (coverView != null) {
                XposedHelpers.findAndHookConstructor(coverView,
                    Context.class, AttributeSet.class, int.class, int.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Object view = param.thisObject;
                        try {
                            XposedHelpers.setLongField(view, "g", OFFICIAL_MAX_DURATION_MS);
                            XposedHelpers.setLongField(view, "h", OFFICIAL_MAX_DURATION_MS / 2);
                            XposedHelpers.setLongField(view, "i", OFFICIAL_MAX_DURATION_MS / 2);
                            XposedHelpers.setLongField(view, "o", OFFICIAL_MAX_DURATION_MS / 2);
                            XposedHelpers.setLongField(view, "p", OFFICIAL_MAX_DURATION_MS / 2);
                        } catch (Throwable error) {
                            Log.e(TAG, "official olive cover cap patch failed", error);
                        }
                    }
                });
            } else {
                Log.i(TAG, "official olive cover view not found");
            }
            Log.i(TAG, "official video extract olive enabled");
            return true;
        } catch (Throwable error) {
            Log.e(TAG, "official video extract olive hook failed", error);
            return false;
        }
    }

    private static void hookConfigMaxDuration(Symbols symbols) {
        XposedBridge.hookMethod(symbols.method("Config.getInt"), new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (KEY_MAX_DURATION.equals(param.args[0])) {
                    param.setResult(MAX_DURATION_SEC);
                }
            }
        });
    }

    private static void hookTaskLimit(Symbols symbols) {
        Field isMenuExport = symbols.field("ExportOliveTask.isMenuExport");
        XposedBridge.hookMethod(symbols.method("ExportOliveTask.run"), new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                if (!isMenuExport.getBoolean(param.thisObject)) {
                    inVideoEditorExport.set(Boolean.TRUE);
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                inVideoEditorExport.remove();
            }
        });
        XposedBridge.hookMethod(symbols.method("OliveExportLimit.maxMs"), new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(inVideoEditorExport.get())) {
                    param.setResult(MAX_DURATION_MS);
                }
            }
        });
    }

    private static void hookDescription(Symbols symbols) {
        XposedBridge.hookMethod(symbols.method("TopActionbarSection.oliveDescription"),
            XC_MethodReplacement.returnConstant("支持导出任意时长的实况照片"));
    }
}
