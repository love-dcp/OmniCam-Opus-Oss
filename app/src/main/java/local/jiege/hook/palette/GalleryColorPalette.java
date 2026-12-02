package local.jiege.hook.palette;

import dalvik.system.BaseDexClassLoader;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Symbols;

/**
 * Gallery process (com.coloros.gallery3d): palette editing in the photo editor ("色彩风格": style
 * list, palette panel, re-edit of the camera's filter + palette from the photo's filter.info).
 *
 * One gap on this device: feature_is_support_color_palette requires ro.product.first_api_level >= 37
 * (this device shipped with 36); every other term holds. The hook answers true for that one switch.
 * The system com.oplus.camera.unit.sdk.jar carries the palette mode and renders through the APS
 * texture entry. Which photos the editor treats as palette photos: GalleryPaletteScope.
 */
public final class GalleryColorPalette {
    private static final String TAG = "GalleryColorPalette";
    private static final String FEATURE = "feature_is_support_color_palette";
    private static final String SDK_JAR = "com.oplus.camera.unit.sdk.jar";

    private GalleryColorPalette() {}

    /** Before anything in the gallery touches the camera unit SDK. */
    public static void installGallery(ClassLoader classLoader) {
        if (!hookSdkLoader(classLoader)) return;
        try {
            XposedBridge.hookMethod(Symbols.get().method("Config.getBoolean"), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (FEATURE.equals(param.args[0])) param.setResult(Boolean.TRUE);
                }
            });
            GalleryPaletteScope.install(classLoader);
            rotateSrcImageBlock(classLoader);
            rotateSidewaysSrcDecode();
            Log.i(TAG, "gallery palette editor enabled");
        } catch (Throwable error) {
            Log.e(TAG, "gallery palette switch hook failed", error);
        }
    }

    /**
     * The palette stage rebuilds HDR from the photo's hdr.transform.data (its HLG and sRGB curves) before it
     * applies the sliders. A master photo's data is the master HDR transform, which the camera already ran
     * on the src.image, so the stage would apply the master tone a second time. Without the data the engine
     * runs the palette sliders as an SDR edit of the base (is_hdr downgraded by the SDK); the gain map is
     * copied through by the gallery, so the photo stays UltraHDR.
     */
    private static void masterWithoutTransformData(ClassLoader sdkLoader) {
        Class<?> base = XposedHelpers.findClass("com.oplus.ocs.camera.ipusdk.processunit.BaseProcessUnitSDK", sdkLoader);
        Class<?> key = XposedHelpers.findClass("com.oplus.ocs.camera.ipusdk.processunit.RequestKey", sdkLoader);
        XposedHelpers.findAndHookMethod(base, "setProcessParameter", key, Object.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (!GalleryPaletteScope.masterPhoto()) return;
                Object name = XposedHelpers.getObjectField(param.args[0], "mKeyName");
                if ("hdr_transform_data".equals(name)) param.args[1] = new byte[0];
            }
        });
    }

    /** The SDK's own loader (a system shared library): hooks go on its classes. */
    private static boolean hookSdkLoader(ClassLoader classLoader) {
        try {
            ClassLoader[] loaders = (ClassLoader[]) XposedHelpers.getObjectField(classLoader, "sharedLibraryLoaders");
            if (loaders == null) return false;
            for (ClassLoader loader : loaders) {
                if (loader instanceof BaseDexClassLoader && loader.toString().contains(SDK_JAR)) {
                    masterWithoutTransformData(loader);
                    GalleryFilters.install(loader);
                    return true;
                }
            }
            Log.i(TAG, "camera unit SDK loader not found");
        } catch (Throwable error) {
            Log.e(TAG, "camera unit SDK hooks failed", error);
        }
        return false;
    }

    /** The src.image block as last re-encoded (in/out pair), so a repeated read is free. */
    private static byte[] lastSrcIn;
    private static byte[] lastSrcOut;

    private static final java.util.concurrent.atomic.AtomicBoolean SRC_LOGGED =
        new java.util.concurrent.atomic.AtomicBoolean();
    private static final java.util.concurrent.atomic.AtomicBoolean SRC_FAILED =
        new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * X8U captures store src.image sideways — the block's own EXIF says orientation 6, but the
     * gallery's media cache decodes it without applying that, so every palette session texture
     * comes out landscape (4096x3072 for a portrait capture) and the editor shows the upright
     * photo rotated a quarter turn. The block is rotated at its source instead:
     * FileExtendedContainer.getExtensionData("src.image") — the gallery's own extension-block
     * API — returns a re-encoded upright JPEG, so whichever decoder the cache uses sees an
     * upright image and the whole session (textures, input bitmap, write-back, display, save)
     * stands portrait. The module's own editor-open read keeps the stored bytes (skipped by the
     * internalRead guard, so it still reports the raw shape and EXIF); the decode hooks below
     * catch paths that bypass the container. Ported from the Muse build (r17, verified there).
     */
    private static void rotateSrcImageBlock(ClassLoader galleryLoader) {
        try {
            Class<?> container = XposedHelpers.findClass(
                "com.oplus.gallery.foundation.fileaccess.extension.FileExtendedContainer", galleryLoader);
            XposedHelpers.findAndHookMethod(container, "getExtensionData", String.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (!"src.image".equals(param.args[0])) return;
                    if (GalleryPaletteScope.internalRead) return;  // diagnostics read the block as stored
                    byte[] data = (byte[]) param.getResult();
                    if (data == null || data.length == 0) return;
                    param.setResult(uprightSrcBytes(data));
                }
            });
            Log.i(TAG, "src block rotation enabled");
        } catch (Throwable error) {
            Log.e(TAG, "src block rotation hook failed", error);
        }
    }

    /** The block decoded, rotated upright per its own EXIF (or the photo's shape) and re-encoded. */
    private static byte[] uprightSrcBytes(byte[] data) {
        if (sameBytes(data, lastSrcIn) && lastSrcOut != null) return lastSrcOut;
        try {
            android.graphics.BitmapFactory.Options shape = new android.graphics.BitmapFactory.Options();
            shape.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, shape);
            if (shape.outWidth <= 0) return data;
            int degrees = srcUprightDegrees(data, shape.outWidth, shape.outHeight);
            if (degrees == 0) {
                lastSrcIn = data;
                lastSrcOut = data;
                return data;
            }
            // Decode at a capped working scale: a source decoded flat at tens of megapixels
            // would need hundreds of MB, plus the same again for the rotated copy. The editor
            // session works well below this; sources at or under 4096 keep full resolution.
            android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
            int longSide = Math.max(shape.outWidth, shape.outHeight);
            int sample = 1;
            while (longSide / (sample * 2) >= 4096) sample *= 2;
            options.inSampleSize = sample;
            GalleryPaletteScope.internalRead = true;
            android.graphics.Bitmap decoded;
            try {
                decoded = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, options);
            } finally {
                GalleryPaletteScope.internalRead = false;
            }
            android.graphics.Bitmap upright = decoded == null ? null : rotateBitmap(decoded, degrees);
            if (decoded != null && upright != decoded) decoded.recycle();
            if (upright == null) return data;
            java.io.ByteArrayOutputStream encoded = new java.io.ByteArrayOutputStream(1 << 20);
            boolean ok = upright.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, encoded);
            upright.recycle();
            if (!ok) return data;
            byte[] out = encoded.toByteArray();
            lastSrcIn = data;
            lastSrcOut = out;
            GalleryPaletteScope.containerRotated = true;
            if (SRC_LOGGED.compareAndSet(false, true)) {
                Log.i(TAG, "src block re-encoded upright: " + shape.outWidth + "x" + shape.outHeight
                    + " rotated " + degrees + " degrees, " + out.length + " bytes");
            }
            return out;
        } catch (Throwable error) {
            if (SRC_FAILED.compareAndSet(false, true)) {
                Log.e(TAG, "src block rotation failed", error);
            }
            return data;
        }
    }

    /**
     * X8U captures store src.image in sensor orientation (sideways). The stock palette session
     * builds every texture off that decode, so the whole editor panel renders a landscape band
     * of the upright photo. This is the fallback for decodes that bypass the container read
     * (the MediaCache reads the block natively on this build): decodeByteArray (4-arg only —
     * the 3-arg delegates into it) and decodeStream are hooked, matched by byte length / stored
     * shape, and the matched decode is rotated upright before the cache ever sees it. The
     * re-entrancy guard keeps the re-encode's own decode out of these hooks (it would be
     * rotated twice otherwise).
     */
    private static void rotateSidewaysSrcDecode() {
        XC_MethodHook bytesHook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (GalleryPaletteScope.internalRead) return;
                android.graphics.Bitmap decoded = (android.graphics.Bitmap) param.getResult();
                byte[] bytes = (byte[]) param.args[0];
                if (decoded == null || decoded.isRecycled() || bytes == null) return;
                int length = GalleryPaletteScope.srcImageLength;
                if (length <= 0 || bytes.length != length) return;
                rotateMatchedDecode(param, decoded, bytes);
            }
        };
        XC_MethodHook streamHook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (GalleryPaletteScope.internalRead) return;
                android.graphics.Bitmap decoded = (android.graphics.Bitmap) param.getResult();
                if (decoded == null || decoded.isRecycled()) return;
                if (GalleryPaletteScope.srcShapeW <= 0 || GalleryPaletteScope.srcShapeH <= 0) return;
                if (decoded.getWidth() != GalleryPaletteScope.srcShapeW
                        || decoded.getHeight() != GalleryPaletteScope.srcShapeH) return;
                if (GalleryPaletteScope.containerRotated) return;  // the block was already fixed upstream
                Object stream = param.args[0];
                byte[] bytes = null;
                if (stream instanceof java.io.ByteArrayInputStream) {
                    try {
                        bytes = (byte[]) XposedHelpers.getObjectField(stream, "buf");
                    } catch (Throwable ignored) {
                        // not the buffered shape expected: fall through to the thread rule
                    }
                    if (bytes != null && !sameBytes(bytes, GalleryPaletteScope.srcBytes)) return;
                } else if (!Thread.currentThread().getName().contains("MediaCache")) {
                    return;  // no byte identity and not the media cache: too risky to touch
                }
                rotateMatchedDecode(param, decoded, bytes);
            }
        };
        try {
            // Only the 4-arg overload is hooked: the 3-arg one delegates into it internally, so
            // hooking both would rotate one matched decode twice (180 degrees).
            XposedHelpers.findAndHookMethod(android.graphics.BitmapFactory.class, "decodeByteArray",
                byte[].class, int.class, int.class, android.graphics.BitmapFactory.Options.class, bytesHook);
            XposedHelpers.findAndHookMethod(android.graphics.BitmapFactory.class, "decodeStream",
                java.io.InputStream.class, android.graphics.Rect.class,
                android.graphics.BitmapFactory.Options.class, streamHook);
            Log.i(TAG, "src decode rotation enabled");
        } catch (Throwable error) {
            Log.e(TAG, "src decode rotation hook failed", error);
        }
    }

    /** Rotates one matched source decode upright and replaces the hook result with it. */
    private static void rotateMatchedDecode(XC_MethodHook.MethodHookParam param,
            android.graphics.Bitmap decoded, byte[] bytes) {
        try {
            int degrees = bytes != null
                ? srcUprightDegrees(bytes, decoded.getWidth(), decoded.getHeight())
                : srcShapeDegrees(decoded.getWidth(), decoded.getHeight());
            if (degrees == 0) return;
            android.graphics.Bitmap upright = rotateBitmap(decoded, degrees);
            if (upright == decoded) return;
            param.setResult(upright);
            decoded.recycle();  // replaced: the caller only ever sees the rotated one
            if (SRC_LOGGED.compareAndSet(false, true)) {
                Log.i(TAG, "src decode rotated " + degrees + " degrees: palette session stands upright");
            }
        } catch (Throwable error) {
            if (SRC_FAILED.compareAndSet(false, true)) {
                Log.e(TAG, "src decode rotation failed", error);
            }
        }
    }

    /** The source's own EXIF orientation when its bytes are at hand, else the photo's shape. */
    private static int srcUprightDegrees(byte[] bytes, int width, int height) {
        if (bytes != null) {
            try {
                android.media.ExifInterface exif =
                    new android.media.ExifInterface(new java.io.ByteArrayInputStream(bytes));
                switch (exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                    case 6: return 90;
                    case 8: return 270;
                    case 3: return 180;
                    default: break;  // upright per its EXIF — but X8U stores raw sensor bytes
                }
            } catch (Throwable ignored) {
                // not a container ExifInterface can parse: fall through to the shape rule
            }
        }
        return srcShapeDegrees(width, height);
    }

    /** A source lying the other way than the finished photo gets the rear sensor's quarter turn. */
    private static int srcShapeDegrees(int width, int height) {
        boolean srcLandscape = width > height;
        if (srcLandscape == GalleryPaletteScope.mainPortrait) return 90;
        return 0;
    }

    private static android.graphics.Bitmap rotateBitmap(android.graphics.Bitmap source, int degrees) {
        android.graphics.Matrix matrix = new android.graphics.Matrix();
        matrix.postRotate(degrees);
        return android.graphics.Bitmap.createBitmap(
            source, 0, 0, source.getWidth(), source.getHeight(), matrix, true);
    }

    /** Length plus first and last 64 bytes — enough to recognize the same block across reads. */
    private static boolean sameBytes(byte[] a, byte[] b) {
        if (a == b) return true;
        if (a == null || b == null || a.length != b.length) return false;
        for (int i = 0; i < 64; i++) {
            if (a[i] != b[i]) return false;
        }
        for (int i = 1; i <= 64; i++) {
            if (a[a.length - i] != b[b.length - i]) return false;
        }
        return true;
    }
}
