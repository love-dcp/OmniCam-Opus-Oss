package local.jiege.hook.palette;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Symbols;
import local.jiege.hook.softlight.SoftLight;

/**
 * Gallery process: which photos the photo editor opens in palette mode.
 *
 * The gallery decides palette mode once for the whole app (isColorPaletteMode, a lazy value), and the
 * mode decides how a camera photo's filter is re-rendered from its src.image: palette mode runs a
 * palette stage (BasicTone with the palette sliders) before the filter stage, the filter mode runs the
 * filter stage alone. Palette mode goes to master photos, palette captures (filter.info version 5 or
 * later, isPalette or paletteAlgoUsed set) and images without filter.info; the camera's other filter
 * photos keep the stock filter editor. For a master photo the stage is skipped while the sliders are
 * untouched (the gallery's own pass-through), and its HDR transform data is withheld from the stage
 * (GalleryColorPalette).
 */
final class GalleryPaletteScope {
    private static final String TAG = "GalleryPaletteScope";
    private static final String EDITOR = "com.oplus.gallery.pictureeditorpage.PhotoEditorActivity";
    private static final String PALETTE_PARAMETER = "com.oplus.tbluniformeditor.plugins.colorpalette.ColorPaletteParameter";
    private static final String CONTAINER = "com.oplus.gallery.foundation.fileaccess.extension.FileExtendedContainer";
    private static final String OPEN_MODE = "com.oplus.gallery.foundation.fileaccess.extension.OpenFileMode";
    private static final String FILTER_INFO = "filter.info";
    // filter.info layout (little endian): version float at 0; from version 5, isPalette at 140 and paletteAlgoUsed at 144.
    private static final int IS_PALETTE = 140;
    private static final int PALETTE_ALGO_USED = 144;
    // filter.info: the recorded filter name, a NUL-terminated string of up to 100 bytes at offset 28.
    private static final int FILTER_NAME = 28;
    private static final int FILTER_NAME_LENGTH = 100;
    private static final String CAPTURE_MODE = "capture.mode";
    private static final ThreadLocal<Boolean> READING_MODE = new ThreadLocal<>();

    private static volatile boolean photoPalette = true;
    private static volatile boolean masterPhoto;
    /**
     * Whether the session being edited runs the palette machinery (palette mode) or the stock
     * filter editor (filter mode). The src-rotation layers must only serve palette mode: the
     * filter editor applies its own quarter-turn to the sensor-oriented block (handing it an
     * upright re-encode stands the photo sideways again), while the palette pipeline's native
     * rotation is the broken one on this device. Reset and set per editor open.
     */
    static volatile boolean paletteMode;

    /**
     * State the src-rotation layers need (X8U captures store src.image in sensor orientation —
     * sideways — and the native stage that would rotate it fails its meta read, so the palette
     * session renders the photo rotated a quarter turn; see GalleryColorPalette).
     */
    /** True when the photo being edited carries a src.image block. */
    static volatile boolean srcImagePresent;
    /** The src.image block's byte length, so the decode hooks can pick exactly that decode. */
    static volatile int srcImageLength;
    /** The raw src.image bytes as read at editor open — the decode hooks match against these. */
    static volatile byte[] srcBytes;
    /** The src decode's stored shape, before any rotation. */
    static volatile int srcShapeW, srcShapeH;
    /** True once the container hook has re-encoded this session's block upright. */
    static volatile boolean containerRotated;
    /** The src block's own EXIF quarter-turn (6→90, 8→270, 3→180), or -1 when it states none. */
    static volatile int srcExifDegrees = -1;
    /** Whether the finished photo displays portrait — the src decode must be rotated to match. */
    static volatile boolean mainPortrait;
    /**
     * The filter the photo was captured with (filter.info +28, mapped to the editor's master name
     * for master photos), or null. The palette re-render must not apply it again: the capture
     * already has it baked in, and this device's pipeline cannot start from src.image (the native
     * meta read fails), so the SDK hooks use this to keep the editor's automatic re-selection of
     * the captured style a no-op.
     */
    static volatile String capturedFilter;
    /** The edited photo's media URI, from the editor-open read — the main decode reads from it. */
    private static volatile String editedUri;
    /** One decoded main image at a time: (uri, size) -> upright bitmap in the pipeline's shape. */
    private static android.graphics.Bitmap mainCache;
    private static String mainCacheKey;
    /**
     * Set while the module itself reads the src.image block or decodes it for re-encode: the
     * rotation hooks must not touch those (a re-encode decode rotated twice would stand sideways
     * again, and the diagnostic read must report the block as stored).
     */
    static volatile boolean internalRead;

    private GalleryPaletteScope() {}

    /** The cached upright main decode, for render paths that bypass the pipeline input. */
    static android.graphics.Bitmap cachedMain() {
        synchronized (GalleryPaletteScope.class) {
            return mainCache != null && !mainCache.isRecycled() ? mainCache : null;
        }
    }

    /** Drops the cached main-image decode; called on every editor open, before the photo is known. */
    private static void dropMainCache() {
        synchronized (GalleryPaletteScope.class) {
            mainCache = null;  // not recycled: a render in flight may still hold it
            mainCacheKey = null;
        }
    }

    /** Releases the editor-session data once the editor window is gone. */
    static void closeEditor() {
        editedUri = null;
        srcBytes = null;
        srcImagePresent = false;
        srcImageLength = 0;
        GalleryColorPalette.releaseSession();
        dropMainCache();
    }

    /**
     * The edited photo's own rendered JPEG, decoded upright (EXIF orientation applied) at the
     * template's working size and in its config/color space. This is the replacement the palette
     * pipeline renders from instead of the decoded src.image (that one is the un-toned sensor
     * image, stored sideways, and the native stage that would tone and rotate it is exactly the
     * broken one on this device). Null when the decode fails.
     */
    static android.graphics.Bitmap capturedMainDecode(android.graphics.Bitmap template) {
        String uri = editedUri;
        if (uri == null) return null;
        // The pipeline's own input already has the capture's tone and colour space - an Ultra HDR
        // still is composited for display there, while a decode of the file only gives its SDR base.
        // Handing the palette our darker base is what made the sliders drive the frame red long
        // before saturation reached its end (measured 2026-12-07: with the swap off the colour was
        // right). So keep those pixels and only put their geometry right; the file decode below is
        // the fallback for a block too small to use.
        android.graphics.Bitmap upright = uprightInput(template);
        if (upright != null) return upright;
        // cap at the pipeline's own working scale: a full-size decode of a 61-megapixel capture
        // (~200 MB RGBA) would risk killing the gallery process
        int target = Math.min(Math.max(template.getWidth(), template.getHeight()), 4096);
        String key = uri + "@" + target;
        synchronized (GalleryPaletteScope.class) {
            if (mainCache != null && key.equals(mainCacheKey) && !mainCache.isRecycled()) {
                return mainCache;
            }
            mainCache = null;
            mainCacheKey = null;
            android.graphics.Bitmap decoded = decodeMain(uri, target);
            if (decoded == null) return null;
            android.graphics.Bitmap shaped = intoTemplate(decoded, template);
            android.graphics.Bitmap out = shaped == null ? decoded : shaped;
            mainCache = out;
            mainCacheKey = key;
            return out;
        }
    }

    /**
     * Same decode without a pipeline template (plain ARGB_8888, upright), for render paths that
     * bypass the pipeline input — the pass-through guard when the input swap never ran.
     */
    static android.graphics.Bitmap capturedMainDecode(int target) {
        String uri = editedUri;
        if (uri == null || target <= 0) return null;
        String key = uri + "@" + target;
        synchronized (GalleryPaletteScope.class) {
            if (mainCache != null && key.equals(mainCacheKey) && !mainCache.isRecycled()) {
                return mainCache;
            }
            mainCache = null;
            mainCacheKey = null;
            android.graphics.Bitmap decoded = decodeMain(uri, target);
            if (decoded == null) return null;
            mainCache = decoded;
            mainCacheKey = key;
            return decoded;
        }
    }

    /**
     * The pipeline input turned upright, or null when it is too small to serve as the palette's input
     * (a proxy thumbnail) and the file decode has to take over. Rotation keeps the bitmap's config and
     * colour space, which is the whole point: those are the pixels the editor itself displays.
     */
    private static android.graphics.Bitmap uprightInput(android.graphics.Bitmap input) {
        if (input == null || input.isRecycled()) return null;
        int w = input.getWidth(), h = input.getHeight();
        if (w <= 0 || h <= 0) return null;
        boolean sideways = mainPortrait ? w > h : (srcExifDegrees != 0 && h > w);
        if (!sideways) return input;  // already the right way up: the caller keeps it as it is
        try {
            android.graphics.Matrix matrix = new android.graphics.Matrix();
            matrix.postRotate(90f);
            android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(input, 0, 0, w, h, matrix, true);
            return out != null && !out.isRecycled() ? out : null;
        } catch (Throwable error) {
            Log.i(TAG, "input rotation failed: " + error);
            return null;
        }
    }

    /** Media-store decode at a power-of-two sample, rotated per EXIF, scaled so the long side is target. */
    private static android.graphics.Bitmap decodeMain(String uri, int target) {
        try {
            android.net.Uri parsed = Uri.parse(uri);
            android.app.Application app = android.app.AndroidAppHelper.currentApplication();
            if (app == null) return null;
            android.content.ContentResolver resolver = app.getContentResolver();
            android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (java.io.InputStream in = resolver.openInputStream(parsed)) {
                if (in != null) android.graphics.BitmapFactory.decodeStream(in, null, bounds);
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int orientation = 1;
            try (java.io.InputStream in = resolver.openInputStream(parsed)) {
                if (in != null) orientation = new android.media.ExifInterface(in)
                    .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1);
            } catch (Throwable ignored) {
                // no readable EXIF: treat as upright
            }
            int longSide = Math.max(bounds.outWidth, bounds.outHeight);
            int sample = 1;
            while (longSide / (sample * 2) >= target) sample *= 2;
            android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
            options.inSampleSize = sample;
            // Decode in the capture's own colour space. The camera writes Display P3 stills, and a
            // decode that lands in sRGB moves every hue: handed to the palette, a saturation slider
            // then drives the frame red - the SDK's own input keeps the wide gamut, which is why the
            // same drag looks right in the camera (measured 2026-12-07).
            options.inPreferredColorSpace =
                android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.DISPLAY_P3);
            android.graphics.Bitmap raw = null;
            try (java.io.InputStream in = resolver.openInputStream(parsed)) {
                if (in != null) raw = android.graphics.BitmapFactory.decodeStream(in, null, options);
            }
            if (raw == null) return null;
            android.graphics.Matrix matrix = new android.graphics.Matrix();
            switch (orientation) {
                case 6: matrix.postRotate(90); break;
                case 3: matrix.postRotate(180); break;
                case 8: matrix.postRotate(270); break;
                default: break;
            }
            float scale = target / (float) Math.max(raw.getWidth(), raw.getHeight());
            if (Math.abs(scale - 1f) > 0.01f) matrix.postScale(scale, scale);
            android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(
                raw, 0, 0, raw.getWidth(), raw.getHeight(), matrix, true);
            if (out != raw) raw.recycle();
            return out;
        } catch (Throwable error) {
            Log.i(TAG, "main image decode failed: " + error);
            return null;
        }
    }

    /** The decode drawn into the template's config and color space (the pipeline's own shape). */
    private static android.graphics.Bitmap intoTemplate(android.graphics.Bitmap decoded, android.graphics.Bitmap template) {
        try {
            android.graphics.Bitmap.Config config = template.getConfig();
            // The palette unit is handed no HDR transform data (GalleryColorPalette
            // .masterWithoutTransformData), so its result is an SDR rendition either way: a 10-bit
            // input buys nothing and costs a lot. The SDK uploads the swap-in bitmap through paths
            // that do not all take GL_RGB10_A2 - the same lesson the output texture already carries
            // ("the earlier 1010102 upload never made it to the screen") - and the editor then drew
            // the photo black on every other palette switch (reported 2026-12-07). Keep it 8-bit.
            if ((Build.VERSION.SDK_INT >= 33
                        && config == android.graphics.Bitmap.Config.RGBA_1010102)
                    || config == android.graphics.Bitmap.Config.RGBA_F16) {
                config = android.graphics.Bitmap.Config.ARGB_8888;
            }
            if (config != android.graphics.Bitmap.Config.ARGB_8888
                    && config != android.graphics.Bitmap.Config.RGBA_F16
                    && (Build.VERSION.SDK_INT < 33
                        || config != android.graphics.Bitmap.Config.RGBA_1010102)) {
                return decoded;  // HARDWARE or exotic: a software bitmap is fine for the editor path
            }
            if (config == android.graphics.Bitmap.Config.ARGB_8888
                    && decoded.getConfig() == android.graphics.Bitmap.Config.ARGB_8888
                    && template.getColorSpace().equals(decoded.getColorSpace())) {
                return decoded;
            }
            android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(
                decoded.getWidth(), decoded.getHeight(), config, true, template.getColorSpace());
            new android.graphics.Canvas(out).drawBitmap(decoded, 0f, 0f,
                new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
            return out;
        } catch (Throwable error) {
            Log.i(TAG, "main image re-shape failed: " + error);
            return null;
        }
    }

    static void install(ClassLoader classLoader) {
        try {
            Symbols symbols = Symbols.get();
            if (!symbols.has("ColorPaletteMode.lazy")) {
                Log.i(TAG, "palette mode symbol missing");
                return;
            }
            Field field = symbols.field("ColorPaletteMode.lazy");
            Object base = field.get(null);
            Class<?> lazy = field.getType();
            InvocationHandler handler = (proxy, method, args) -> {
                Object value = method.invoke(base, args);
                if ("getValue".equals(method.getName())) {
                    // The palette entry hides itself once the session switched to another filter: the SDK
                    // then draws the result from a texture nothing prepares, so every drag after that
                    // showed a colour-flooded frame and then black (2026-12-07; the stock pipeline does
                    // the same with the module's hooks bypassed, so the combination is unusable here).
                    return Boolean.TRUE.equals(value) && photoPalette && !foreignFilter;
                }
                return value;
            };
            field.set(null, Proxy.newProxyInstance(lazy.getClassLoader(), new Class<?>[] {lazy}, handler));
            XposedHelpers.findAndHookMethod(EDITOR, classLoader, "onCreate", android.os.Bundle.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    Activity activity = (Activity) param.thisObject;
                    masterPhoto = false;
                    foreignFilter = false;
                    photoPalette = paletteCapture(activity, editedImage(activity.getIntent()), classLoader);
                }
            });
            XposedHelpers.findAndHookMethod(PALETTE_PARAMETER, classLoader, "shouldPassThroughAsOriginal", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (!masterPhoto || Boolean.TRUE.equals(param.getResult())) return;
                    boolean untouched = (Integer) XposedHelpers.callMethod(param.thisObject, "getTone") == 0
                        && (Integer) XposedHelpers.callMethod(param.thisObject, "getFilterSaturation") == 0
                        && (Integer) XposedHelpers.callMethod(param.thisObject, "getSoftLight") == -1;
                    if (untouched) param.setResult(Boolean.TRUE);
                }
            });
            XposedHelpers.findAndHookMethod(CONTAINER, classLoader, "getExtensionData", String.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (!FILTER_INFO.equals(param.args[0]) || READING_MODE.get() != null) return;
                    byte[] info = (byte[]) param.getResult();
                    if (info == null || info.length < FILTER_NAME + FILTER_NAME_LENGTH) return;
                    READING_MODE.set(Boolean.TRUE);
                    try {
                        if (!masterCapture((byte[]) XposedHelpers.callMethod(param.thisObject, "getExtensionData", CAPTURE_MODE))) return;
                        byte[] mapped = masterFilterInfo(info);
                        if (mapped != null) param.setResult(mapped);
                    } finally {
                        READING_MODE.remove();
                    }
                }
            });
            Log.i(TAG, "installed");
        } catch (Throwable error) {
            Log.e(TAG, "palette scope hook failed", error);
        }
    }

    /** The image the editor opens (InputArgumentsVM): editor_image_uri when started from a photo, else the intent data. */
    private static Uri editedImage(Intent intent) {
        if (intent == null) return null;
        if (intent.getBooleanExtra("editor_from_photo", false)) {
            String uri = intent.getStringExtra("editor_image_uri");
            return uri == null ? null : Uri.parse(uri);
        }
        return intent.getData();
    }

    private static boolean paletteCapture(Activity activity, Uri uri, ClassLoader classLoader) {
        if (uri == null) return true;
        editedUri = uri.toString();
        srcImagePresent = false;
        srcImageLength = 0;
        srcBytes = null;
        srcShapeW = 0;
        srcShapeH = 0;
        containerRotated = false;
        srcExifDegrees = -1;
        mainPortrait = false;
        paletteMode = false;
        capturedFilter = null;
        dropMainCache();
        GalleryColorPalette.dropSessionTextures();
        Object container = null;
        try {
            container = XposedHelpers.newInstance(XposedHelpers.findClass(CONTAINER, classLoader));
            Object read = XposedHelpers.getStaticObjectField(XposedHelpers.findClass(OPEN_MODE, classLoader), "MODE_READ");
            if (!(Boolean) XposedHelpers.callMethod(container, "setDataSource", activity, uri, read)) {
                paletteMode = true;
                return true;
            }
            byte[] info = (byte[]) XposedHelpers.callMethod(container, "getExtensionData", FILTER_INFO);
            byte[] mode = (byte[]) XposedHelpers.callMethod(container, "getExtensionData", "capture.mode");
            // A GR capture runs the same master pipeline, so capture.mode alone says "master" and the
            // palette was offered on GR photos - which have no palette of their own and no sliders to
            // restore (reported 2026-12-07). GR writes gr.effect.info into the photo (module/post-fs-data
            // .sh installs the GR watermark from it), so that block is the marker.
            byte[] grInfo = null;
            try {
                grInfo = (byte[]) XposedHelpers.callMethod(container, "getExtensionData", "gr.effect.info");
            } catch (Throwable ignored) {
                // no GR block: not a GR capture
            }
            boolean grCapture = grInfo != null && grInfo.length > 0;
            readSrcBlock(container, uri);
            masterPhoto = masterCapture(mode);
            SoftLight.galleryPhoto(activity, uri, masterPhoto);
            boolean palette = (info == null || paletteSemantics(info) || masterPhoto) && !grCapture;
            if (!srcImagePresent) {
                // Without src.image there is nothing for the takeover to fix, and the SDK
                // pipeline's own path black-screens huge captures (56MP at 原尺寸: the
                // editor churns its texture pool every filter switch until the GL context
                // dies). Hand the session to the editor's own render engine — the path
                // stock uses, proven stable by the module-off control test.
                palette = false;
            }
            if (info == null && srcImagePresent) {
                // A capture that carries src.image but no filter.info: the editor knows nothing
                // about the filter the shot was taken with, and the palette stage has no tone
                // record to start from — its BasicTone is handed version -1.0 and skips the tone
                // work, so the session renders black (人像/GR/POP leave the record out whenever no
                // filter is picked, because aps_algo_filter only runs then). The same texture-pool
                // death the no-src case hits, so give these to the editor's own engine too.
                palette = false;
            }
            paletteMode = palette;
            capturedFilter = palette ? capturedFilterId(info) : null;
            readMainShape(uri);
            Log.i(TAG, "editing " + uri + ": " + (palette ? "palette" : "filter") + " mode"
                + (grCapture ? " (GR capture, palette not offered)" : "")
                + (srcImagePresent ? ", src " + srcShapeW + "x" + srcShapeH + " exif=" + srcExifDegrees : ", no src.image")
                + " mainPortrait=" + mainPortrait);
            try {
                android.app.Application app = android.app.AndroidAppHelper.currentApplication();
                if (app != null) {
                    java.io.File file = new java.io.File(app.getFilesDir(), "jiege_palette_trace.log");
                    java.io.Writer writer = new java.io.FileWriter(file, true);
                    writer.write(android.text.format.DateFormat.format("HH:mm:ss.SSS", System.currentTimeMillis())
                        + " editing " + uri + ": src=" + (srcImagePresent ? srcShapeW + "x" + srcShapeH : "none")
                        + " exif=" + srcExifDegrees + " len=" + srcImageLength
                        + " mainPortrait=" + mainPortrait + " master=" + masterPhoto
                        + " engine=" + (palette ? "sdk-pipeline" : "editor") + "\n");
                    writer.close();
                }
            } catch (Throwable ignored) {
                // tracing must never break the hook
            }
            return palette;
        } catch (Throwable error) {
            Log.e(TAG, "filter.info read failed for " + uri, error);
            paletteMode = true;
            return true;
        } finally {
            if (container != null) {
                try {
                    XposedHelpers.callMethod(container, "close");
                } catch (Throwable ignored) {
                    // closing a container that failed to open
                }
            }
        }
    }

    /**
     * Reads the src.image block once at editor open — the exact bytes and stored shape the
     * decode hooks below match against. The internalRead guard keeps the rotation layers off
     * this read: it must report the block as stored (sideways on X8U captures).
     */
    private static void readSrcBlock(Object container, Uri uri) {
        internalRead = true;
        try {
            byte[] data = (byte[]) XposedHelpers.callMethod(container, "getExtensionData", "src.image");
            srcImagePresent = data != null;
            srcImageLength = data == null ? 0 : data.length;
            srcBytes = data;
            if (data == null || data.length == 0) return;
            android.graphics.BitmapFactory.Options shape = new android.graphics.BitmapFactory.Options();
            shape.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, shape);
            srcShapeW = shape.outWidth;
            srcShapeH = shape.outHeight;
            try {
                android.media.ExifInterface exif = new android.media.ExifInterface(
                    new java.io.ByteArrayInputStream(data));
                switch (exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                    case 6: srcExifDegrees = 90; break;
                    case 8: srcExifDegrees = 270; break;
                    case 3: srcExifDegrees = 180; break;
                    default: srcExifDegrees = -1; break;
                }
            } catch (Throwable ignored) {
                srcExifDegrees = -1;
            }
        } catch (Throwable error) {
            Log.i(TAG, "src.image read failed: " + error);
        } finally {
            internalRead = false;
        }
    }

    /**
     * The finished photo's displayed orientation, from its bounds plus EXIF: the src.image decode
     * must stand the same way for the editor's palette session to build upright textures (X8U
     * captures store the source in sensor orientation; the meta that would rotate it is the part
     * this device cannot read). Header reads only, a few kilobytes.
     */
    private static void readMainShape(Uri uri) {
        try {
            android.app.Application app = android.app.AndroidAppHelper.currentApplication();
            if (app == null) return;
            android.content.ContentResolver resolver = app.getContentResolver();
            android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (java.io.InputStream in = resolver.openInputStream(uri)) {
                if (in != null) android.graphics.BitmapFactory.decodeStream(in, null, bounds);
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return;
            int orientation = 1;
            try (java.io.InputStream in = resolver.openInputStream(uri)) {
                if (in != null) orientation = new android.media.ExifInterface(in)
                    .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1);
            } catch (Throwable ignored) {
                // no readable EXIF: treat as upright
            }
            boolean storedPortrait = bounds.outHeight > bounds.outWidth;
            boolean swaped = orientation >= 5;  // 5..8 rotate a quarter turn
            mainPortrait = swaped ? !storedPortrait : storedPortrait;
        } catch (Throwable ignored) {
            // the decode hook then falls back to the source's own EXIF only
        }
    }

    /** The photo being edited is a master capture: its src.image already carries the style's tone. */
    static boolean masterPhoto() {
        return masterPhoto;
    }

    /**
     * True while this editing session shows a filter other than the one the photo was taken with:
     * format-drift {@code needsFilterStage} sets it, the palette entry hides while it is set.
     */
    private static volatile boolean foreignFilter;

    static void setForeignFilter(boolean value) {
        foreignFilter = value;
    }

    /**
     * The filter name recorded at filter.info +28 (NUL-terminated), mapped to the editor's master
     * name for master photos — the editor re-selects the captured style under that name and the
     * needsFilterStage guard matches the PALETTE_FILTER_ID request value against it.
     */
    private static String capturedFilterId(byte[] info) {
        if (info == null || info.length < FILTER_NAME + 1 || info[FILTER_NAME] == 0) return null;
        int end = FILTER_NAME;
        while (end < FILTER_NAME + FILTER_NAME_LENGTH && info[end] != 0) end++;
        String name = new String(info, FILTER_NAME, end - FILTER_NAME, StandardCharsets.UTF_8);
        if (name.isEmpty()) return null;
        if (masterPhoto) {
            String mapped = masterType(name);
            if (mapped != null) return mapped;
        }
        return name;
    }

    private static boolean masterCapture(byte[] mode) {
        return mode != null && new String(mode, StandardCharsets.UTF_8).startsWith("master");
    }

    /**
     * The camera records a master photo's filter by the type the app uses ("800t.bin", "positive_normal.bin"),
     * the editor's master group lists the master files ("800t_master.bin", "positive_master.bin"); the
     * editor finds the photo's filter by that name. The record is answered with the master group's name.
     */
    private static byte[] masterFilterInfo(byte[] info) {
        int end = FILTER_NAME;
        while (end < FILTER_NAME + FILTER_NAME_LENGTH && info[end] != 0) end++;
        String name = new String(info, FILTER_NAME, end - FILTER_NAME, StandardCharsets.UTF_8);
        String mapped = masterType(name);
        if (mapped == null || mapped.equals(name) || mapped.length() >= FILTER_NAME_LENGTH) return null;
        byte[] copy = info.clone();
        java.util.Arrays.fill(copy, FILTER_NAME, FILTER_NAME + FILTER_NAME_LENGTH, (byte) 0);
        byte[] bytes = mapped.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(bytes, 0, copy, FILTER_NAME, bytes.length);
        Log.i(TAG, "master filter " + name + " -> " + mapped);
        return copy;
    }

    /** The master group's type for a recorded app type, or null when the group has none (or the name is already one). */
    private static String masterType(String name) {
        java.util.Set<String> types = GalleryFilters.masterTypes();
        if (name.isEmpty() || types.contains(name)) return null;
        String stem = name.endsWith(".bin") ? name.substring(0, name.length() - 4) : name;
        int variant = stem.indexOf("_normal");
        if (variant < 0) variant = stem.indexOf("_sdr");
        if (variant < 0) variant = stem.indexOf("_hdr");
        if (variant >= 0) stem = stem.substring(0, variant);
        String candidate = stem + "_master.bin";
        return types.contains(candidate) ? candidate : null;
    }

    private static boolean paletteSemantics(byte[] info) {
        ByteBuffer buffer = ByteBuffer.wrap(info).order(ByteOrder.LITTLE_ENDIAN);
        if (info.length < PALETTE_ALGO_USED + 4 || buffer.getFloat(0) < 5.0f) return false;
        return buffer.getInt(IS_PALETTE) == 1 || buffer.getInt(PALETTE_ALGO_USED) == 1;
    }
}
