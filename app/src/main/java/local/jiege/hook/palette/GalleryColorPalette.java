package local.jiege.hook.palette;

import dalvik.system.BaseDexClassLoader;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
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
            alignPaletteOutputGeometry(classLoader);
            swapOutputWrite(classLoader);
            replacePassThrough(classLoader);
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
                if (!"hdr_transform_data".equals(name)) return;
                if (withholdsTransformData(param.thisObject)) param.args[1] = new byte[0];
            }
        });
    }

    /**
     * Diagnosis switch: {@code persist.omnicam.palettestock=1} makes every palette hook behave as if the
     * module were absent, so a filter-then-drag session can be compared against the stock pipeline.
     */
    private static boolean stockPalette() {
        return "1".equals(prop("persist.omnicam.palettestock", "0"));
    }

    /** System property read with a fallback, for the diagnosis switches on this path. */
    private static String prop(String key, String fallback) {
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            Object value = properties.getMethod("get", String.class, String.class).invoke(null, key, fallback);
            return String.valueOf(value).trim();
        } catch (Throwable error) {
            return fallback;
        }
    }

    /**
     * Only the palette and filter stages re-render the master look; any other unit in the same editing session
     * (the watermark unit above all) gets the photo's HDR data untouched, or it would draw its layer as an SDR edit
     * and the gain map under thin text would no longer match.
     */
    private static boolean withholdsTransformData(Object unit) {
        String name = unit.getClass().getName();
        return name.contains(".processunit.palette.") || name.contains(".processunit.filter.");
    }

    /** The SDK's own loader (a system shared library): hooks go on its classes. */
    private static boolean hookSdkLoader(ClassLoader classLoader) {
        try {
            ClassLoader[] loaders = (ClassLoader[]) XposedHelpers.getObjectField(classLoader, "sharedLibraryLoaders");
            if (loaders == null) return false;
            for (ClassLoader loader : loaders) {
                if (loader instanceof BaseDexClassLoader && loader.toString().contains(SDK_JAR)) {
                    masterWithoutTransformData(loader);
                    swapSrcInput(loader);
                    restyleDirectly(loader);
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

    /**
     * Drops every cross-session cache, called at each editor open: a texture or letterboxed
     * bitmap held for a closed session may have been recycled into the gallery's pool, and a
     * re-encoded block of a previous photo must not answer this photo's reads.
     */
    static void dropSessionTextures() {
        heldOutputTexture = null;
        heldSource = null;
        heldShaped = null;
        heldShapedAlt = null;
        shapedFlip = false;
        lastSrcIn = null;
        lastSrcOut = null;
        lastOutputGeometry = null;
        lastWriteDecision = null;
        lastInputDecision = null;
        lastRestyleDiag = null;
        SRC_LOGGED.set(false);
        SRC_FAILED.set(false);
        SWAP_LOGGED.set(false);
        SWAP_FAILED.set(false);
        OUT_LOGGED.set(false);
        OUT_FAILED.set(false);
    }

    private static final java.util.concurrent.atomic.AtomicBoolean SRC_LOGGED =
        new java.util.concurrent.atomic.AtomicBoolean();

    /** Appends to the gallery's files dir — logd's per-process quota drops our lines during editor init. */
    private static void trace(String message) {
        try {
            android.app.Application app = android.app.AndroidAppHelper.currentApplication();
            if (app == null) return;
            java.io.File file = new java.io.File(app.getFilesDir(), "jiege_palette_trace.log");
            java.io.Writer writer = new java.io.FileWriter(file, true);
            writer.write(android.text.format.DateFormat.format("HH:mm:ss.SSS", System.currentTimeMillis())
                + " " + message + "\n");
            writer.close();
        } catch (Throwable ignored) {
            // tracing must never break the hook
        }
    }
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
                    if (!GalleryPaletteScope.paletteMode) return;  // the filter editor turns the raw block itself
                    byte[] data = (byte[]) param.getResult();
                    trace("container read src.image: " + (data == null ? "null" : data.length + " bytes"));
                    if (data == null || data.length == 0) return;
                    param.setResult(uprightSrcBytes(data));
                }
            });
            Log.i(TAG, "src block rotation enabled");
        } catch (Throwable error) {
            Log.e(TAG, "src block rotation hook failed", error);
        }
    }

    /**
     * For photos that carry a src.image the gallery hands the pipeline the decoded source as its
     * input bitmap (palette_input_bitmap): un-toned and stored in sensor orientation. On this
     * device the stages that would re-tone and rotate it are the broken ones (the native meta
     * read fails, metaIndex=0), so the editor would show a sideways neutral image. When the
     * gallery provides that source bitmap, the resolved input is replaced by the photo's own
     * rendered JPEG (upright, captured look baked in — GalleryPaletteScope.capturedMainDecode);
     * the identity BasicTone passes it through and the filter stage layers the picked style on
     * top. Photos without a src.image already render from the finished image and are left alone.
     * This replaces the earlier rotate-in-place attempt: no rotation can fix a pipeline whose
     * tone stage garbles the sensor-oriented source, so the input becomes the finished photo.
     */
    private static void swapSrcInput(ClassLoader sdkLoader) {
        String unit = "com.oplus.ocs.camera.ipusdk.processunit.palette.PaletteProcessUnitSDK";
        try {
            final Class<?> keys = XposedHelpers.findClass(
                "com.oplus.ocs.camera.ipusdk.processunit.palette.key.PaletteProcessKeySDK", sdkLoader);
            XposedHelpers.findAndHookMethod(unit, sdkLoader, "resolveProcessInputBitmap",
                int.class, boolean.class, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        if (stockPalette()) return;
                        android.graphics.Bitmap input = (android.graphics.Bitmap) param.getResult();
                        if (input == null || input.isRecycled()) return;
                        try {
                            Object entity = XposedHelpers.getObjectField(param.thisObject, "mRequestEntities");
                            Object provided = XposedHelpers.callMethod(entity, "getProcessValue",
                                XposedHelpers.getStaticObjectField(keys, "PALETTE_INPUT_BITMAP"));
                            if (provided == null) {
                                // no source bitmap: the finished image is the pipeline input
                                // already. Warm the main cache anyway: editor-saved photos lose
                                // src.image on re-encode, and the pass-through guard below needs
                                // the finished photo to keep their palette session upright.
                                try {
                                    GalleryPaletteScope.capturedMainDecode(input);
                                } catch (Throwable ignored) {
                                    // cache warm-up is best-effort
                                }
                                if (!"provided-null".equals(lastInputDecision)) {
                                    lastInputDecision = "provided-null";
                                    trace("input swap: provided==null, left alone "
                                        + input.getWidth() + "x" + input.getHeight());
                                }
                                return;
                            }
                            // warm the cache for the original-entry layer regardless
                            android.graphics.Bitmap main = GalleryPaletteScope.capturedMainDecode(input);
                            if (!GalleryPaletteScope.srcImagePresent) {
                                // No src.image: the provided input IS the finished photo (the
                                // gallery's own template). Swapping it for our decode would only
                                // change the aspect the pipeline renders at (the template is 3:4
                                // for a 2:3 photo), forcing a letterboxed write-back on every
                                // filter switch - on 61-megapixel captures that churn (50 MB per
                                // switch, doubled uploads) freezes the editor. Leave it alone.
                                if (!"no-src".equals(lastInputDecision)) {
                                    lastInputDecision = "no-src";
                                    trace("input swap: no src.image, left alone "
                                        + input.getWidth() + "x" + input.getHeight());
                                }
                                return;
                            }
                            if (main == null || main == input) return;
                            if (SWAP_LOGGED.compareAndSet(false, true)) {
                                Log.i(TAG, "palette input swapped: src " + input.getWidth() + "x" + input.getHeight()
                                    + " -> rendered " + main.getWidth() + "x" + main.getHeight()
                                    + " " + main.getConfig());
                            }
                            param.setResult(main);
                        } catch (Throwable error) {
                            if (SWAP_FAILED.compareAndSet(false, true)) {
                                Log.e(TAG, "palette input swap failed", error);
                            }
                        }
                    }
                });
            Log.i(TAG, "palette src-image input swap enabled");
        } catch (Throwable error) {
            Log.e(TAG, "palette input swap hook failed", error);
        }
    }

    /** The block decoded, rotated upright per its own EXIF (or the photo's shape) and re-encoded. */
    private static byte[] uprightSrcBytes(byte[] data) {
        if (sameBytes(data, lastSrcIn) && lastSrcOut != null) return lastSrcOut;
        try {
            android.graphics.BitmapFactory.Options shape = new android.graphics.BitmapFactory.Options();
            shape.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, shape);
            if (shape.outWidth <= 0) {
                trace("uprightSrcBytes: bounds decode failed");
                return data;
            }
            int degrees = srcUprightDegrees(data, shape.outWidth, shape.outHeight);
            trace("uprightSrcBytes: " + shape.outWidth + "x" + shape.outHeight
                + " exifDegrees=" + GalleryPaletteScope.srcExifDegrees + " degrees=" + degrees);
            dumpSrcOnce(data);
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
            int upW = upright.getWidth(), upH = upright.getHeight();
            boolean ok = upright.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, encoded);
            upright.recycle();
            if (!ok) {
                trace("uprightSrcBytes: compress failed");
                return data;
            }
            byte[] out = encoded.toByteArray();
            lastSrcIn = data;
            lastSrcOut = out;
            GalleryPaletteScope.containerRotated = true;
            trace("uprightSrcBytes: done " + shape.outWidth + "x" + shape.outHeight
                + " -> " + upW + "x" + upH + " " + out.length + " bytes");
            if (SRC_LOGGED.compareAndSet(false, true)) {
                Log.i(TAG, "src block re-encoded upright: " + shape.outWidth + "x" + shape.outHeight
                    + " rotated " + degrees + " degrees, " + out.length + " bytes");
            }
            return out;
        } catch (Throwable error) {
            trace("uprightSrcBytes: failed " + error);
            if (SRC_FAILED.compareAndSet(false, true)) {
                Log.e(TAG, "src block rotation failed", error);
            }
            return data;
        }
    }

    /** Writes the raw src bytes out once, so the stored content can be inspected off-device. */
    private static void dumpSrcOnce(byte[] data) {
        if (SRC_DUMPED.getAndSet(true)) return;
        try {
            android.app.Application app = android.app.AndroidAppHelper.currentApplication();
            if (app == null) return;
            java.io.File file = new java.io.File(app.getFilesDir(), "jiege_src_dump.jpg");
            java.io.FileOutputStream stream = new java.io.FileOutputStream(file);
            stream.write(data);
            stream.close();
            trace("dumpSrcOnce: " + data.length + " bytes -> jiege_src_dump.jpg");
        } catch (Throwable error) {
            trace("dumpSrcOnce failed " + error);
        }
    }

    private static final java.util.concurrent.atomic.AtomicBoolean SRC_DUMPED =
        new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * The palette pipeline cannot re-render from src.image on this device: the native meta read
     * fails ("resolvePaletteSrcOrientation invalid metaIndex=0") and the BasicTone stage outputs
     * garbage, while the gallery hardcodes runFilterStage=false so the selected style is never
     * applied at all. Both are replaced: BasicTone passes its input through (every photo is
     * already toned at capture), and the filter stage runs for any style except the one the
     * photo was captured with (already baked in, see GalleryPaletteScope.capturedFilter). The
     * result is the stock filter editor's rendering path, which does work here.
     *
     * The panel's tone/saturation sliders live in the bypassed native stage, so they would do
     * nothing. The gallery sends them as process values (palette_tone / palette_saturation,
     * both -100..100, saturation 100 meaning a 2.0 multiplier); the replacement reads them off
     * the request entity and applies a Java equivalent onto the copy: tone as a gamma curve,
     * saturation as a luminance mix.
     */
    private static void restyleDirectly(ClassLoader sdkLoader) {
        String unit = "com.oplus.ocs.camera.ipusdk.processunit.palette.PaletteProcessUnitSDK";
        String stage = "com.oplus.ocs.camera.ipusdk.processunit.palette.PaletteFilterPreviewStage";
        try {
            XposedHelpers.findAndHookMethod(unit, sdkLoader, "runBasicToneStage",
                String.class, android.graphics.Bitmap.class, android.graphics.Bitmap.class,
                String.class, boolean.class, new XC_MethodReplacement() {
                    @Override protected Object replaceHookedMethod(MethodHookParam param) {
                        if (stockPalette()) {
                            try {
                                return XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args);
                            } catch (Throwable error) {
                                return null;
                            }
                        }
                        android.graphics.Bitmap input = (android.graphics.Bitmap) param.args[1];
                        if (input == null) return null;  // the caller turns this into failProcess
                        // Photos without a src.image block have no broken capture-side meta for
                        // the native stage to trip on - the stock BasicTone stage works and,
                        // critically, renders into its reusable output buffer. Our pass-through
                        // (a fresh input.copy() per run) makes every filter switch hand the
                        // pipeline a brand-new bitmap, and each becomes a fresh GPU upload the
                        // native side never frees - on 50MP+ captures that leaks hundreds of MB
                        // of GPU memory per switch until the editor black-screens. Stock handles
                        // these sessions; only the sideways-src takeover stays replaced.
                        if (!GalleryPaletteScope.srcImagePresent) {
                            if (!"tone-stock".equals(lastRestyleDiag)) {
                                lastRestyleDiag = "tone-stock";
                                trace("basic tone: no src.image, stock stage runs");
                            }
                            try {
                                return XposedBridge.invokeOriginalMethod(
                                    param.method, param.thisObject, param.args);
                            } catch (Throwable error) {
                                return null;  // the caller turns this into failProcess
                            }
                        }
                        int[] panel = panelValues(sdkLoader, param.thisObject);
                        android.graphics.Bitmap restyled = panel == null ? null : toneSaturation(input, panel[0], panel[1]);
                        if (restyled == null && panel != null && (panel[0] != 0 || panel[1] != 0)) {
                            String diag = "tone/sat not applied: tone=" + panel[0] + " sat=" + panel[1]
                                + " config=" + input.getConfig() + " colorspace=" + input.getColorSpace();
                            if (!diag.equals(lastRestyleDiag)) {
                                lastRestyleDiag = diag;  // once per distinct situation, not per drag frame
                                Log.i(TAG, diag);
                            }
                        }
                        if (restyled != null) return restyled;
                        // Nothing to apply this frame: hand back the reusable stage buffer holding the
                        // input. Not the input itself - the SDK writes into whatever it is given, and
                        // aliasing the input made the following frame render garbage or black - and not
                        // a fresh copy either: after a filter switch this stage runs once per drag
                        // frame, and each new bitmap became a GPU upload the native side never frees
                        // (reported 2026-12-07: dragging is fine on the stock filter, black only after
                        // switching to one). A reusable buffer is what the stock stage keeps too.
                        return stageCopy(input);
                    }
                });
            final Class<?> entity = XposedHelpers.findClass(
                "com.oplus.ocs.camera.ipusdk.processunit.BaseProcessUnitSDK$ParameterEntity", sdkLoader);
            XposedHelpers.findAndHookMethod(stage, sdkLoader, "shouldRunFilterStage", entity,
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        Object value = needsFilterStage(sdkLoader, stage, param.args[0]);
                        if (value == null) return;  // hook setup incomplete: keep the stock answer
                        param.setResult(value);
                    }
                });
            Log.i(TAG, "gallery palette restyle enabled");
        } catch (Throwable error) {
            Log.e(TAG, "gallery palette restyle hook failed", error);
        }
    }

    /** needsFilterStage(entity), plus a runFilterStage override: false for the captured style. */
    private static Boolean needsFilterStage(ClassLoader sdkLoader, String stage, Object entity) {
        if (entity == null) return Boolean.FALSE;
        try {
            boolean needs = (Boolean) XposedHelpers.callStaticMethod(XposedHelpers.findClass(stage, sdkLoader),
                "needsFilterStage", entity);
            if (!needs) {
                GalleryPaletteScope.setForeignFilter(false);
                return Boolean.FALSE;
            }
            String captured = GalleryPaletteScope.capturedFilter;
            if (captured != null) {
                Object key = XposedHelpers.getStaticObjectField(XposedHelpers.findClass(
                    "com.oplus.ocs.camera.ipusdk.processunit.palette.key.PaletteProcessKeySDK", sdkLoader),
                    "PALETTE_FILTER_ID");
                if (captured.equals(XposedHelpers.callMethod(entity, "getProcessValue", key))) {
                    GalleryPaletteScope.setForeignFilter(false);
                    return Boolean.FALSE;
                }
            }
            // Another filter than the captured one: this is the combination whose palette drags come out
            // garbage and then black (see GalleryPaletteScope.foreignFilter), so the entry hides now.
            GalleryPaletteScope.setForeignFilter(true);
            return Boolean.TRUE;
        } catch (Throwable error) {
            Log.e(TAG, "needsFilterStage reflection failed", error);
            return Boolean.FALSE;
        }
    }

    /** The panel sliders of the request being processed: {tone, saturation}, both -100..100. */
    private static int[] panelValues(ClassLoader sdkLoader, Object unit) {
        try {
            Object entity = XposedHelpers.getObjectField(unit, "mRequestEntities");
            Class<?> keys = XposedHelpers.findClass(
                "com.oplus.ocs.camera.ipusdk.processunit.palette.key.PaletteProcessKeySDK", sdkLoader);
            return new int[] {
                intValue(XposedHelpers.callMethod(entity, "getProcessValue",
                    XposedHelpers.getStaticObjectField(keys, "PALETTE_TONE"))),
                intValue(XposedHelpers.callMethod(entity, "getProcessValue",
                    XposedHelpers.getStaticObjectField(keys, "PALETTE_SATURATION"))),
            };
        } catch (Throwable error) {
            return null;  // keys or entity unavailable: keep the identity bypass
        }
    }

    private static int intValue(Object value) {
        return value instanceof Integer ? (Integer) value : 0;
    }

    /** Last tone/sat fallback diagnostic, so a drag does not spam one log line per frame. */
    private static String lastRestyleDiag;

    /** Reusable stage output for the tone/saturation fallback (see toneSaturation). */
    private static android.graphics.Bitmap restyleBuffer;

    /**
     * The input drawn into the reusable stage buffer, which is handed back as the stage's result
     * whenever nothing has to be applied. See the caller for why it is neither the input nor a copy.
     */
    private static android.graphics.Bitmap stageCopy(android.graphics.Bitmap input) {
        int w = input.getWidth(), h = input.getHeight();
        if (w <= 0 || h <= 0) return input;
        try {
            if (restyleBuffer == null || restyleBuffer.getWidth() != w || restyleBuffer.getHeight() != h) {
                restyleBuffer = android.graphics.Bitmap.createBitmap(
                    w, h, android.graphics.Bitmap.Config.ARGB_8888);
            }
            new android.graphics.Canvas(restyleBuffer).drawBitmap(input, 0f, 0f, null);
            return restyleBuffer;
        } catch (Throwable error) {
            Log.i(TAG, "stage copy failed: " + error);
            return input;  // e.g. a HARDWARE bitmap: better than failing the whole stage
        }
    }

    private static final java.util.concurrent.atomic.AtomicBoolean SWAP_LOGGED =
        new java.util.concurrent.atomic.AtomicBoolean();
    private static final java.util.concurrent.atomic.AtomicBoolean SWAP_FAILED =
        new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * The Java stand-in for the bypassed BasicTone: tone as a gamma curve over 0..255 (positive
     * brightens the midtones, 2^(-tone/100)), saturation as a mix towards/away from luminance
     * (100 = 2.0x, -100 = grayscale). The editor's input bitmap is typically RGBA_F16 in an
     * extended scRGB color space, so the pixel pass runs on an sRGB/8888 flatten and the result
     * is drawn back into the input's config and color space (values beyond 0..1 clamp — the
     * panel is SDR-only here). Returns null when the values are neutral or the bitmap cannot be
     * processed this way; the caller then falls back to the plain identity copy.
     */
    private static android.graphics.Bitmap toneSaturation(android.graphics.Bitmap input, int tone, int saturation) {
        if (tone == 0 && saturation == 0) return null;
        android.graphics.Bitmap.Config config = input.getConfig();
        if (config != android.graphics.Bitmap.Config.ARGB_8888
                && config != android.graphics.Bitmap.Config.RGBA_F16
                && config != android.graphics.Bitmap.Config.RGBA_1010102) return null;
        int w = input.getWidth(), h = input.getHeight();
        if (w <= 0 || h <= 0) return null;
        android.graphics.Bitmap flat;
        try {
            if (config == android.graphics.Bitmap.Config.ARGB_8888) {
                // One reusable stage buffer, not a fresh copy per frame: the same reason as the
                // identity return in runBasicToneStage - a new bitmap per drag frame is a new GPU
                // upload the native side never releases.
                if (restyleBuffer == null || restyleBuffer.getWidth() != w || restyleBuffer.getHeight() != h) {
                    restyleBuffer = android.graphics.Bitmap.createBitmap(
                        w, h, android.graphics.Bitmap.Config.ARGB_8888);
                }
                flat = restyleBuffer;
                new android.graphics.Canvas(flat).drawBitmap(input, 0f, 0f, null);
            } else {
                flat = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
                new android.graphics.Canvas(flat).drawBitmap(input, 0f, 0f,
                    new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
            }
        } catch (Throwable error) {
            Log.i(TAG, "tone/sat flatten failed: " + error);
            return null;
        }
        try {
            int[] toneLut = new int[256];
            double gamma = Math.pow(2.0, -tone / 100.0);
            for (int i = 0; i < 256; i++) {
                toneLut[i] = (int) Math.round(255.0 * Math.pow(i / 255.0, gamma));
            }
            float satMul = Math.max(0f, 1f + saturation / 100f);
            int rowsPerStrip = Math.max(1, 4 * 1024 * 1024 / w);  // ~16MB pixel strips, at least one row
            int[] pixels = new int[w * rowsPerStrip];
            for (int top = 0; top < h; ) {
                int rows = Math.min(h - top, rowsPerStrip);
                flat.getPixels(pixels, 0, w, 0, top, w, rows);
                for (int i = 0, count = w * rows; i < count; i++) {
                    int p = pixels[i];
                    int r = toneLut[(p >> 16) & 0xFF];
                    int g = toneLut[(p >> 8) & 0xFF];
                    int b = toneLut[p & 0xFF];
                    float luma = 0.299f * r + 0.587f * g + 0.114f * b;
                    pixels[i] = (p & 0xFF000000)
                        | (channel(luma, r, satMul) << 16)
                        | (channel(luma, g, satMul) << 8)
                        | channel(luma, b, satMul);
                }
                flat.setPixels(pixels, 0, w, 0, top, w, rows);
                top += rows;
            }
        } catch (Throwable error) {
            flat.recycle();
            Log.i(TAG, "tone/sat pixel pass failed: " + error);
            return null;
        }
        if (config == android.graphics.Bitmap.Config.ARGB_8888) {
            if (android.os.Build.VERSION.SDK_INT >= 34) {  // keep an Ultra HDR gainmap if any
                try {
                    android.graphics.Gainmap gainmap = input.getGainmap();
                    if (gainmap != null && flat.getGainmap() == null) flat.setGainmap(gainmap);
                } catch (Throwable ignored) {
                    // gainmaps are optional extras
                }
            }
            return flat;
        }
        try {  // back into the pipeline's own config + color space
            android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(w, h, config, true, input.getColorSpace());
            new android.graphics.Canvas(out).drawBitmap(flat, 0f, 0f,
                new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
            flat.recycle();
            return out;
        } catch (Throwable error) {
            flat.recycle();
            Log.i(TAG, "tone/sat re-encode failed: " + error);
            return null;
        }
    }

    private static int channel(float luma, int value, float satMul) {
        float c = luma + (value - luma) * satMul;
        return c <= 0f ? 0 : c >= 255f ? 255 : (int) c;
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
                if (!GalleryPaletteScope.paletteMode) return;  // the filter editor turns its own decode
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
                if (!GalleryPaletteScope.paletteMode) return;  // the filter editor turns its own decode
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
                : srcExifDegreesOrShape(decoded.getWidth(), decoded.getHeight());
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

    /** The stored src EXIF quarter-turn when there is one, else the shape rule. */
    private static int srcExifDegreesOrShape(int width, int height) {
        if (GalleryPaletteScope.srcExifDegrees > 0) return GalleryPaletteScope.srcExifDegrees;
        return srcShapeDegrees(width, height);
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

    /** The texture uploaded for the previous write-back, kept so a slider drag does not upload anew. */
    private static Object heldOutputTexture;
    /** The letterboxed copy of heldSource in the editor texture's shape (palette output guard). */
    private static android.graphics.Bitmap heldSource;
    private static android.graphics.Bitmap heldShaped;
    /** The alternate letterbox buffer: two slots alternate so a write never recycles a bitmap a render may still read. */
    private static android.graphics.Bitmap heldShapedAlt;
    private static boolean shapedFlip;
    private static String lastOutputGeometry;
    private static String lastWriteDecision;
    private static String lastInputDecision;

    private static final java.util.concurrent.atomic.AtomicBoolean OUT_LOGGED =
        new java.util.concurrent.atomic.AtomicBoolean();
    /** The upright output reroute stays on; the black frames below were the stock pipeline's own. */
    private static final boolean REROUTE_OUTPUT = true;
    private static final java.util.concurrent.atomic.AtomicBoolean OUT_FAILED =
        new java.util.concurrent.atomic.AtomicBoolean();
    private static final java.util.concurrent.atomic.AtomicBoolean PASS_LOGGED =
        new java.util.concurrent.atomic.AtomicBoolean();
    private static final java.util.concurrent.atomic.AtomicBoolean PASS_FAILED =
        new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * The editor's palette write-back (BitmapColorPaletteManager.writeResultToOutput) copies the
     * result into the output texture object it holds: same size is a plain copy, any size
     * difference goes through a stretch to the texture's exact dimensions with no aspect
     * preservation — and the display fits the output texture into the photo canvas uniformly, so
     * a sideways or mis-sized texture shows up rotated/deformed. With swapSrcInput the result is
     * the upright rendered photo, so two writes cover both possible display paths:
     *
     *  - a new upright texture of the result's own size is swapped into the accessor's
     *    global_key_output_source_map (setStoreAbleArg) and the result written into it through
     *    the stock same-size copy; if the display renders from the map, the photo shows full size;
     *  - the result letterboxed into the original texture's exact dimensions (centered, black
     *    bands) through the stock same-size copy; if the display holds the original texture
     *    object, the photo shows at the right aspect, smaller.
     */
    private static void swapOutputWrite(ClassLoader galleryLoader) {
        try {
            Class<?> accessorType = XposedHelpers.findClass(
                "com.oplus.tbluniformeditor.plugins.pool.export.inst.IPluginArgumentsAccessor", galleryLoader);
            Class<?> textureType = XposedHelpers.findClass(
                "com.oplus.gallery.sdk.texture.texture.f", galleryLoader);
            XposedHelpers.findAndHookMethod(
                "com.oplus.tbluniformeditor.plugins.colorpalette.BitmapColorPaletteManager", galleryLoader,
                "writeResultToOutput", accessorType, android.graphics.Bitmap.class, textureType,
                new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        if (stockPalette()) return;
                        android.graphics.Bitmap result = (android.graphics.Bitmap) param.args[1];
                        Object outputTexture = param.args[2];
                        if (result == null || result.isRecycled() || outputTexture == null) return;
                        if (!GalleryPaletteScope.srcImagePresent) return;  // no src.image: the stock write path is already correct
                        try {
                            int bw = result.getWidth(), bh = result.getHeight();
                            int tw = XposedHelpers.getIntField(outputTexture, "l");
                            int th = XposedHelpers.getIntField(outputTexture, "k");
                            logOutputGeometry("write result=" + bw + "x" + bh
                                + " target=" + tw + "x" + th + ' ' + describeOutputGeometry(param.args[0]));
                            if (bw == tw && bh == th) return;    // straight copy: the stock path is correct
                            if (bw > 0 && bh > 0 && tw > 0 && th > 0
                                    && (long) bw * th == (long) bh * tw) {
                                // A same-aspect downscale is normally faithful, but a small
                                // display texture (e.g. 276x368 for a portrait photo) would leave
                                // the editor painting a thumbnail-sized image. Only promote truly
                                // undersized targets; near-size proxy textures keep the stock path.
                                if (Math.max(tw, th) * 2L >= Math.max(bw, bh)) return;
                                Log.i(TAG, "palette output triggered reroute from small same-aspect texture "
                                    + tw + "x" + th + " for result " + bw + "x" + bh);
                            }
                            Object accessor = param.args[0];
                            boolean rerouted = REROUTE_OUTPUT && rerouteOutputTexture(param, accessor, result);
                            android.graphics.Bitmap shaped = letterbox(result, tw, th);
                            if (shaped == null && !rerouted) return;  // fall through to the stock stretched write
                            if (shaped != null) {
                                XposedBridge.invokeOriginalMethod((java.lang.reflect.Method) param.method,
                                    param.thisObject, new Object[] { accessor, shaped, outputTexture });
                            }
                            param.setResult(null);  // both writes done (or attempted) above
                            String decision = (rerouted ? "reroute+" : "")
                                + (shaped != null ? "letterbox " : "stock ") + bw + "x" + bh
                                + " into " + tw + "x" + th;
                            if (!decision.equals(lastWriteDecision)) {
                                lastWriteDecision = decision;
                                trace("write " + decision);
                            }
                            if (OUT_LOGGED.compareAndSet(false, true)) {
                                Log.i(TAG, "palette output " + (rerouted ? "re-routed to an upright texture and letterboxed "
                                    : "letterboxed ") + bw + "x" + bh
                                    + " into the editor texture " + tw + "x" + th);
                            }
                        } catch (Throwable error) {
                            if (OUT_FAILED.compareAndSet(false, true)) {
                                Log.e(TAG, "palette output reshape failed", error);
                            }
                            // fall through: the stock stretched write-back still runs
                        }
                    }
                });
            Log.i(TAG, "palette output write guard enabled");
        } catch (Throwable error) {
            Log.e(TAG, "palette output write hook failed", error);
        }
    }

    /**
     * Puts an upright texture of the result's own size into the accessor's output map and writes
     * the result into it through the stock same-size copy. The texture is kept across frames (the
     * stock copy refreshes its content every frame); a new one is created only when the result
     * size changes. False when the accessor does not cooperate — the caller then keeps to the
     * letterbox-only write.
     */
    private static boolean rerouteOutputTexture(XC_MethodHook.MethodHookParam param, Object accessor,
            android.graphics.Bitmap result) {
        try {
            int w = result.getWidth(), h = result.getHeight();
            // staleness first: the editor re-seeding the output map (GL context loss makes it
            // rebuild its pool) means the held texture is dead — writing into it every frame
            // would render nothing (a black photo forever). Drop it and rebuild below. A map that
            // no longer holds our texture at all counts too: the editor clearing it (empty array)
            // left the same black photo behind, because the old check only looked at arrays.
            if (heldOutputTexture != null) {
                Object current = XposedHelpers.callMethod(accessor, "getArg",
                    "global_key_output_source_map", "");
                boolean stillOurs = current instanceof Object[] && ((Object[]) current).length > 0
                    && ((Object[]) current)[0] == heldOutputTexture;
                if (!stillOurs) {
                    try {
                        XposedHelpers.callMethod(accessor, "reuse", heldOutputTexture);
                    } catch (Throwable ignored) {
                        // pool recycling is best-effort
                    }
                    heldOutputTexture = null;
                    Log.i(TAG, "palette output texture re-seeded by the editor, rebuilt");
                    trace("output texture re-seeded by the editor, rebuilt");
                }
            }
            if (heldOutputTexture != null) {
                int hw = XposedHelpers.getIntField(heldOutputTexture, "l");
                int hh = XposedHelpers.getIntField(heldOutputTexture, "k");
                if (hw != w || hh != h) {
                    try {
                        XposedHelpers.callMethod(accessor, "reuse", heldOutputTexture);
                    } catch (Throwable ignored) {
                        // pool recycling is best-effort
                    }
                    heldOutputTexture = null;
                }
            }
            if (heldOutputTexture == null) {
                // plain 8888: the earlier 1010102 upload never made it to the screen
                android.graphics.Bitmap seed = android.graphics.Bitmap.createBitmap(
                    w, h, android.graphics.Bitmap.Config.ARGB_8888);
                heldOutputTexture = XposedHelpers.callMethod(accessor, "toTexture", seed, false);
                if (heldOutputTexture == null) return false;
                trace("output texture created " + w + "x" + h);
            }
            Object current = XposedHelpers.callMethod(accessor, "getArg",
                "global_key_output_source_map", "");
            Object replacement;
            if (current instanceof Object[]) {
                Object[] arr = ((Object[]) current).clone();
                if (arr.length == 0) return false;
                arr[0] = heldOutputTexture;  // keep any gainmap companions the host put there
                replacement = arr;
            } else {
                replacement = new Object[] { heldOutputTexture };
            }
            XposedHelpers.callMethod(accessor, "setStoreAbleArg",
                "global_key_output_source_map", replacement);
            XposedBridge.invokeOriginalMethod((java.lang.reflect.Method) param.method,
                param.thisObject, new Object[] { accessor, result, heldOutputTexture });
            return true;
        } catch (Throwable error) {
            return false;
        }
    }

    /**
     * The result drawn centered into a tw x th bitmap at a uniform scale, black bands filling the
     * rest. The editor's canvas fits the output texture uniformly, so content drawn at its own
     * aspect inside the texture displays at the correct shape. Two buffers alternate: each filter
     * switch renders a new result bitmap, and allocating a ~50 MB target per switch churned the
     * heap hard enough to stall the editor on 61-megapixel captures. The alternate buffer keeps
     * the previous write intact while a render in flight may still read it.
     */
    private static android.graphics.Bitmap letterbox(android.graphics.Bitmap source, int tw, int th) {
        if (source == heldSource && heldShaped != null && !heldShaped.isRecycled()
                && heldShaped.getWidth() == tw && heldShaped.getHeight() == th) {
            return heldShaped;
        }
        try {
            android.graphics.Bitmap.Config config = source.getConfig();
            if (config != android.graphics.Bitmap.Config.ARGB_8888
                    && config != android.graphics.Bitmap.Config.RGBA_F16
                    && config != android.graphics.Bitmap.Config.RGBA_1010102) {
                config = android.graphics.Bitmap.Config.ARGB_8888;
            }
            android.graphics.Bitmap out = shapedFlip ? heldShapedAlt : heldShaped;
            shapedFlip = !shapedFlip;
            if (out == null || out.isRecycled() || out.getWidth() != tw || out.getHeight() != th
                    || out.getConfig() != config) {
                if (out != null && out != heldShaped && out != heldShapedAlt) out.recycle();
                out = android.graphics.Bitmap.createBitmap(tw, th, config, true, source.getColorSpace());
                trace("letterbox buffer allocated " + tw + "x" + th + " for source "
                    + source.getWidth() + "x" + source.getHeight());
            }
            android.graphics.Canvas canvas = new android.graphics.Canvas(out);
            canvas.drawColor(android.graphics.Color.BLACK);
            float scale = Math.min(tw / (float) source.getWidth(), th / (float) source.getHeight());
            float dw = source.getWidth() * scale, dh = source.getHeight() * scale;
            android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
            canvas.drawBitmap(source, (tw - dw) / 2f, (th - dh) / 2f, paint);
            // the written buffer becomes the current one; the other slot keeps the last write
            heldShapedAlt = heldShaped;
            heldShaped = out;
            heldSource = source;
            return out;
        } catch (Throwable error) {
            return null;
        }
    }

    /**
     * The panel's 标准/original entry renders through passThroughToOutput: a plain copy of the
     * input texture into the output. That chain flips the image relative to the normal render
     * path (with the sideways source the flip hid inside the old "rotated" look; with the source
     * upright it shows upside down). The photo as captured is exactly the upright main decode
     * the input swap already renders from, so the pass-through is replaced by the same
     * write-back the normal chain uses — the standard entry then shows the photo exactly like
     * the identity render does.
     */
    private static void replacePassThrough(ClassLoader galleryLoader) {
        try {
            Class<?> accessorType = XposedHelpers.findClass(
                "com.oplus.tbluniformeditor.plugins.pool.export.inst.IPluginArgumentsAccessor", galleryLoader);
            Class<?> textureType = XposedHelpers.findClass(
                "com.oplus.gallery.sdk.texture.texture.f", galleryLoader);
            XposedHelpers.findAndHookMethod(
                "com.oplus.tbluniformeditor.plugins.colorpalette.BitmapColorPaletteManager", galleryLoader,
                "passThroughToOutput", accessorType, textureType, textureType, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        // Only the sideways-src takeover (src.image present) needs a hand-made
                        // 标准 render. Fresh captures without a src.image block have an upright
                        // input texture, and injecting a differently-shaped decoded bitmap into
                        // the texture write breaks the editor's geometry contract - it then
                        // re-seeds its output pool (a 5460x7280 texture on 50MP captures) and
                        // the reroute/letterbox loop leaks GPU memory to a black screen.
                        if (!GalleryPaletteScope.srcImagePresent) return;
                        android.graphics.Bitmap main = GalleryPaletteScope.cachedMain();
                        if (main == null || main.isRecycled()) {
                            // Editor-saved photos carry no src.image, so the input swap never
                            // warmed the cache — decode the finished photo here (at the input
                            // texture's scale) so the flipped stock copy is replaced for them too.
                            try {
                                int tw = XposedHelpers.getIntField(param.args[1], "l");
                                int th = XposedHelpers.getIntField(param.args[1], "k");
                                int target = Math.max(1024, Math.min(Math.max(tw, th), 4096));
                                main = GalleryPaletteScope.capturedMainDecode(target);
                            } catch (Throwable ignored) {
                                // no texture dims: fall through to the stock copy
                            }
                        }
                        if (main == null || main.isRecycled()) return;  // nothing better to show: keep the stock copy
                        try {
                            java.lang.reflect.Method writer = param.thisObject.getClass()
                                .getDeclaredMethod("writeResultToOutput",
                                    accessorType, android.graphics.Bitmap.class, textureType);
                            writer.setAccessible(true);
                            writer.invoke(param.thisObject, param.args[0], main, param.args[2]);
                            param.setResult(null);
                            if (PASS_LOGGED.compareAndSet(false, true)) {
                                Log.i(TAG, "original entry rendered from the finished photo");
                            }
                        } catch (Throwable error) {
                            if (PASS_FAILED.compareAndSet(false, true)) {
                                Log.e(TAG, "original entry replacement failed", error);
                            }
                            // fall through: the stock pass-through copy still runs
                        }
                    }
                });
            Log.i(TAG, "palette original entry guard enabled");
        } catch (Throwable error) {
            Log.e(TAG, "palette original entry hook failed", error);
        }
    }

    /**
     * Gallery builds the palette output from the source image's sideways geometry. The input
     * bitmap is replaced by the upright rendered photo later in execute(), so changing only the
     * output texture at write-back leaves the host with a portrait texture and a landscape
     * width/height contract — the gallery then paints that mismatch as a stretched or mis-sized
     * image. Align the primary output dimensions with the finished photo before the gallery
     * allocates the output texture: the stock palette manager can then copy the portrait result
     * as a normal same-size write instead of relying on the late texture reroute.
     */
    private static void alignPaletteOutputGeometry(ClassLoader galleryLoader) {
        try {
            Class<?> accessorType = XposedHelpers.findClass(
                "com.oplus.tbluniformeditor.plugins.pool.export.inst.IPluginArgumentsAccessor", galleryLoader);
            XposedHelpers.findAndHookMethod(
                "com.oplus.tbluniformeditor.plugins.colorpalette.ColorPaletteAlgoImpl", galleryLoader,
                "getOutputInfo", accessorType, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        if (stockPalette()) return;
                        if (!GalleryPaletteScope.srcImagePresent) return;  // no src.image: stock geometry is already correct
                        if (!Boolean.TRUE.equals(param.getResult())) return;
                        Object accessor = param.args[0];
                        String before = describeOutputGeometry(accessor);
                        boolean changed = alignPrimaryOutputToPhoto(accessor);
                        logOutputGeometry((changed ? "aligned " : "stock ") + before
                            + " -> " + describeOutputGeometry(accessor));
                    }
                });
            Log.i(TAG, "palette output geometry alignment enabled");
        } catch (Throwable error) {
            Log.e(TAG, "palette output geometry alignment hook failed", error);
        }
    }

    /** Swaps only the primary map dimensions; HDR gainmap companions keep their own size. */
    private static boolean alignPrimaryOutputToPhoto(Object accessor) {
        if (!GalleryPaletteScope.mainPortrait) return false;
        try {
            int[] widths = (int[]) XposedHelpers.callMethod(
                accessor, "getArg", "global_key_output_source_map_width", null);
            int[] heights = (int[]) XposedHelpers.callMethod(
                accessor, "getArg", "global_key_output_source_map_height", null);
            if (widths == null || heights == null || widths.length == 0 || heights.length == 0) {
                return false;
            }
            int width = widths[0], height = heights[0];
            if (width <= 0 || height <= 0 || height > width) return false;
            int[] uprightWidths = widths.clone();
            int[] uprightHeights = heights.clone();
            uprightWidths[0] = height;
            uprightHeights[0] = width;
            XposedHelpers.callMethod(accessor, "setTemporaryArg",
                "global_key_output_source_map_width", uprightWidths);
            XposedHelpers.callMethod(accessor, "setTemporaryArg",
                "global_key_output_source_map_height", uprightHeights);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String describeOutputGeometry(Object accessor) {
        try {
            Object widths = XposedHelpers.callMethod(
                accessor, "getArg", "global_key_output_source_map_width", null);
            Object heights = XposedHelpers.callMethod(
                accessor, "getArg", "global_key_output_source_map_height", null);
            Object map = XposedHelpers.callMethod(accessor, "getArg", "global_key_output_source_map", null);
            int maps = map instanceof Object[] ? ((Object[]) map).length : -1;
            return "w=" + java.util.Arrays.toString((int[]) widths)
                + " h=" + java.util.Arrays.toString((int[]) heights)
                + " maps=" + maps + " portraitPhoto=" + GalleryPaletteScope.mainPortrait;
        } catch (Throwable error) {
            return "unreadable(" + error.getClass().getSimpleName() + ')';
        }
    }

    private static synchronized void logOutputGeometry(String state) {
        if (state.equals(lastOutputGeometry)) return;
        lastOutputGeometry = state;
        Log.i(TAG, "palette output geometry " + state);
        trace("geometry " + state);
    }
}
