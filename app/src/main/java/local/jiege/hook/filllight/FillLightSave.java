package local.jiege.hook.filllight;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodHook.MethodHookParam;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.settings.ModuleSettings;

/**
 * Starts the fill at the moment a still is handed to the camera's save queue.
 *
 * <p>{@code in.k.a(CameraPicture)} runs on the queue thread once the media row exists, and the
 * picture carries the frame kind ({@code n}), the mode that shot it ({@code o}) and its Uri. So the
 * photo the fill is about to touch is known by name, not guessed at: the earlier trigger sat on an
 * intermediate JPEG and looked for "the newest file in the folder", which picked the wrong photo as
 * soon as two were taken within a few seconds - the camera stamps a still with its shutter time,
 * while this module rewrites it later, so "newest" meant different things at different moments.
 *
 * <p>Mode gate: only the still modes this feature was built for are filled, and every other mode
 * passes through untouched. {@code n=jpeg} keeps video and RAW frames out.
 */
final class FillLightSave {
    private static final String TAG = "FillLightSave";
    private static final String QUEUE = "in.k";
    private static final String PICTURE = "com.oplus.camera.picturestore.CameraPicture";
    private static final String PROP_CLOUD = "persist.omnicam.fillcloud";

    /** The modes the fill is allowed to touch; everything else is left exactly as the camera saved it. */
    private static final String[] MODES = {"portrait", "common"};
    /** Same photo announced twice (quick and final) must cost one cloud call. */
    private static final Map<String, Long> requested = new LinkedHashMap<>();

    private FillLightSave() {}

    static void install(ClassLoader classLoader) {
        try {
            Class<?> queue = XposedHelpers.findClass(QUEUE, classLoader);
            XposedBridge.hookAllMethods(queue, "a", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length != 1 || !isPicture(param.args[0])) return;
                        consider(param.args[0]);
                    } catch (Throwable error) {
                        Log.e(TAG, "save hook failed", error);
                    }
                }
            });
            Log.i(TAG, "fill trigger installed on " + QUEUE + ".a");
        } catch (Throwable error) {
            Log.e(TAG, "fill trigger unavailable", error);
        }
    }

    private static boolean isPicture(Object value) {
        return value != null && PICTURE.equals(value.getClass().getName());
    }

    /** Decides whether this save gets a fill, and which file it belongs to. */
    private static void consider(Object picture) {
        if (!enabled()) return;
        String frame = string(picture, "n");
        if (!"jpeg".equals(frame)) return;
        String mode = string(picture, "o");
        if (!allowed(mode)) {
            Log.i(TAG, "mode " + mode + " is not filled, leaving the photo alone");
            return;
        }
        // A face is what the fill was built for. Without one the still is only filled when the user
        // asked for scene fill, since that path uploads every photo it is given.
        if (!FillLightFaces.faceRecently()
            && !Settings.get(ModuleSettings.AI_FILL_LIGHT_SCENE)) {
            Log.i(TAG, "no face in view and scene fill is off, no fill for this still");
            return;
        }
        String path = resolve(field(picture, "g"));
        if (path == null) {
            Log.i(TAG, "no path for this still, no fill");
            return;
        }
        File photo = finalFile(path);
        if (!claim(photo)) {
            Log.i(TAG, photo.getName() + " already sent for a fill");
            return;
        }
        Log.i(TAG, "filling " + photo.getName() + " (mode " + mode + ")");
        FillLightCloud.enqueue(context(), photo);
    }

    /** One cloud call per photo, no matter how often the queue announces it. */
    private static boolean claim(File photo) {
        synchronized (requested) {
            long now = System.currentTimeMillis();
            requested.entrySet().removeIf(entry -> now - entry.getValue() > 300_000L);
            String key = photo.getAbsolutePath();
            if (requested.containsKey(key)) return false;
            requested.put(key, now);
            return true;
        }
    }

    private static boolean allowed(String mode) {
        if (mode == null) return false;
        for (String candidate : MODES) {
            if (candidate.equals(mode)) return true;
        }
        return false;
    }

    /**
     * The name the file will have once the save queue renames it. The queue announces the picture
     * while it still sits at {@code .pending-<stamp>-IMG....jpg}.
     */
    private static File finalFile(String path) {
        int at = path.lastIndexOf("/.pending-");
        if (at < 0) return new File(path);
        String rest = path.substring(at + "/.pending-".length());
        int dash = rest.indexOf('-');
        String name = dash >= 0 ? rest.substring(dash + 1) : rest;
        return new File(path.substring(0, at), name);
    }

    private static Object field(Object target, String name) {
        try {
            return XposedHelpers.getObjectField(target, name);
        } catch (Throwable error) {
            return null;
        }
    }

    private static String string(Object target, String name) {
        Object value = field(target, name);
        return value instanceof String ? (String) value : null;
    }

    /** Turns a media Uri into a path. */
    private static String resolve(Object uri) {
        if (!(uri instanceof Uri)) return null;
        Context context = context();
        if (context == null) return null;
        try (Cursor cursor = context.getContentResolver().query((Uri) uri,
            new String[]{"_data"}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) return cursor.getString(0);
        } catch (Throwable error) {
            Log.e(TAG, "uri lookup failed", error);
        }
        return null;
    }

    private static Context context() {
        try {
            Object app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null);
            return app instanceof Context ? (Context) app : null;
        } catch (Throwable error) {
            return null;
        }
    }

    /** The feature switch, the setting, and the property that turns the upload on. */
    private static boolean enabled() {
        try {
            if (!Settings.get(ModuleSettings.AI_FILL_LIGHT)
                && !Settings.get(ModuleSettings.AI_FILL_LIGHT_SCENE)) return false;
            Class<?> type = Class.forName("android.os.SystemProperties");
            Object value = type.getMethod("get", String.class, String.class)
                .invoke(null, PROP_CLOUD, "0");
            return !"0".equals(String.valueOf(value).trim());
        } catch (Throwable error) {
            return false;
        }
    }
}
