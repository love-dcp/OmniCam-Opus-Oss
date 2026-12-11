package local.jiege.hook.filllight;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import dalvik.system.InMemoryDexClassLoader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import local.jiege.hook.common.Log;

/**
 * The system AI unit "cloud_fill_light" - the fill light the gallery's AI editing already uses - for
 * one still.
 *
 * The call is shaped the way the gallery's own CloudFillLightClient makes it, because that is the only
 * proven caller:
 *
 * <pre>
 * detector  = new CloudDetector(context, "cloud_fill_light")
 * connector = new CloudConnector(context, detector, tag)
 * connector.runAction(action)                  // asynchronous; the answer is not the return value
 *   action.run():
 *     input  = detector.createInputSlot()      // FrameInputSlot
 *     output = detector.createOutputSlot()     // FrameOutputSlot
 *     input.setBitmap(bitmap, TRUE)            // "custom::filllight_method" is read by the plugin
 *     input.setParam("custom::requestId", ...)  // and uid, pkg, timeoutValue, needGainmap, connectMode
 *     detector.process(input, output)          // blocks until the plugin has downloaded and stored
 *     output.framePackage.removeShareMemory("imgUrl") -> the filled jpeg
 * </pre>
 *
 * Two details decide the whole design, and both come from the plugin's byte code:
 *
 * <ul>
 *   <li>The answer is an image, not JSON. FillLightEngine downloads the filled photo and stores it in
 *       the frame's shared memory under "imgUrl" (and the gainmap under "gainmapUrl"), so there is no
 *       JSON field to read - the bytes are pulled out of the frame package in the output slot.</li>
 *   <li>The plugin refuses a frame smaller than 512 px on either side, so the request is only ever
 *       scaled <em>down</em>. The result is used as a fill layer blended over the original, never as
 *       a replacement photo.</li>
 * </ul>
 *
 * Nothing here runs unless the fill switch enabled it. Every failure returns null and leaves the
 * original photo untouched.
 */
final class FillLightCloud {
    private static final String TAG = "FillLightCloud";
    private static final String UNIT = "cloud_fill_light";
    private static final String CONNECTOR_TAG = "CloudFill";
    private static final String BRIDGE_ASSET = "assets/aiunit_bridge.dex";
    /** The plugin's own floor: "Image size too small. Width and height must be at least 512 pixels." */
    private static final int MIN_SIDE = 512;
    /** The long side sent up. The plugin refuses anything under 512, and the cloud's own detector did
     *  not pass a 769x1024 frame ("image detection failed", 3000603), so it gets a 2048 now. */
    private static final int SEND_LONG_SIDE = 2048;
    /** The plugin's own timeout parameter, in ms. It blocks on it in SYNC mode. */
    private static final int PLUGIN_TIMEOUT_MS = 30_000;
    /** How long to keep asking the frame for the image after process() came back. */
    private static final long WAIT_MS = 20_000L;
    /** How often that question is repeated. */
    private static final long POLL_MS = 250L;
    /** A still smaller than this is a thumbnail or a preview, not a photo worth a cloud call. */
    private static final int MIN_STILL_BYTES = 900 * 1024;
    /**
     * How long the fill waits for the camera to finish writing the file once it looks unfinished. It
     * posts a small draft first and writes the full picture over it about ten seconds later, so this
     * is the window in which that second write is expected to land. Waiting costs nothing but time;
     * baking the draft costs a whole decode and encode that the next write throws away.
     */
    private static final long TRAILER_MS = 12_000L;
    /** Burst photos may wait for one upload, but never build an unbounded list of file references. */
    private static final int QUEUE_LIMIT = 3;

    private static final AtomicBoolean copyFailLogged = new AtomicBoolean(false);

    private static ClassLoader camera;
    private static boolean tried;
    private static Object detector;
    private static Object connector;
    private static Method runAction;
    private static Method createInput;
    private static Method createOutput;
    private static Method setBitmap;
    private static Method setParam;
    private static Method process;
    private static Field framePackage;
    private static Method removeShareMemory;
    private static Field paramField;
    private static Method setPlain;
    private static Method getBitmap;
    private static ClassLoader bridgeLoader;
    private static Class<?> messengerClass;
    private static Field messengerImage;
    private static Field messengerAt;
    private static Field messengerFrames;
    private static Class<?> actionInterface;

    private FillLightCloud() {}

    static void setClassLoader(ClassLoader loader) {
        camera = loader;
    }

    /** Whether the channel came up; cheap after the first call. Null context is only for a probe. */
    static boolean available(Context context) {
        return context != null && ensure(context);
    }

    /**
     * Starts a fill for one photo the camera has just saved. Returns at once.
     *
     * <p>The photo is named here, not guessed at: the caller hands over the file the save queue
     * produced, so the answer can only ever be applied to that file. Fills run one after another on
     * a single thread because the AI unit plugin keeps a latch per call; two overlapping uploads
     * would swap answers.
     */
    static void enqueue(Context context, java.io.File photo) {
        if (context == null || photo == null) return;
        try {
            fills().execute(() -> {
                try {
                    fillFile(context, photo);
                } catch (Throwable error) {
                    Log.e(TAG, "fill failed for " + photo.getName(), error);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException full) {
            Log.i(TAG, "fill queue full, skipped " + photo.getName());
        }
    }

    private static java.util.concurrent.ExecutorService service;

    private static synchronized java.util.concurrent.ExecutorService fills() {
        if (service == null) {
            service = new java.util.concurrent.ThreadPoolExecutor(
                1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(QUEUE_LIMIT),
                runnable -> {
                    Thread thread = new Thread(runnable, "omnicam-fill");
                    thread.setDaemon(true);
                    return thread;
                },
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        }
        return service;
    }

    /** Blocking: waits for the file to settle, uploads, and writes the lighting back. */
    private static void fillFile(Context context, java.io.File photo) {
        byte[] jpeg = settled(photo, 800L, 25_000L);
        if (jpeg == null) {
            Log.i(TAG, photo.getName() + " never settled on disk, no fill");
            return;
        }
        if (jpeg.length < MIN_STILL_BYTES) {
            Log.i(TAG, photo.getName() + " is " + jpeg.length + " B, too small to fill");
            return;
        }
        if (!ensure(context)) return;
        // A 32 MP camera JPEG is ~128 MB as ARGB_8888. Decode only enough pixels for the
        // 2048-pixel upload instead of allocating the full still and immediately shrinking it.
        Bitmap source = decodeForUpload(jpeg);
        if (source == null) return;
        Bitmap small = scale(source);
        if (small == null) {
            source.recycle();
            return;
        }
        long start = System.currentTimeMillis();
        try {
            byte[] sent = jpeg(small);
            if (debug()) dump("sent_" + start + ".jpg", sent);
            byte[] answer = call(Long.toString(start), small);
            Log.i(TAG, "fill for " + photo.getName() + " took "
                + (System.currentTimeMillis() - start) + " ms, "
                + (answer == null ? "no answer" : answer.length + " bytes"));
            if (answer != null) {
                if (debug()) dump("answer_" + start + ".jpg", answer);
                FillLightBake.bake(context, sent, answer, photo);
            }
        } finally {
            if (small != source) small.recycle();
            source.recycle();
        }
    }

    /**
     * The photo's bytes once the file looks finished.
     *
     * <p>A quiet size on its own is weak evidence: the save queue announces a picture as soon as its
     * row exists, and the camera then writes a 12 MP draft under the final name and the full picture
     * over it minutes later. That draft is a complete, self-consistent JPEG - its own multi-picture
     * block and XMP item directory both describe exactly what it carries - so no inspection of the
     * bytes can tell it apart from a finished photo. What the check here does catch is a file cut
     * short: half a picture whose frames are not in it yet, which {@link FillLightBake#complete}
     * rejects. The draft is filled as it stands, and {@link FillLightBake} keeps watching the file,
     * putting the lighting back into whatever the camera writes over it.
     */
    private static byte[] settled(java.io.File photo, long quiet, long timeout) {
        long deadline = System.currentTimeMillis() + timeout;
        long stableSince = 0;
        long waitingSince = 0;
        long size = -1;
        long rejected = -1;
        while (System.currentTimeMillis() < deadline) {
            long now = photo.length();
            if (photo.isFile() && now > 0 && now == size) {
                if (stableSince == 0) stableSince = System.currentTimeMillis();
                if (System.currentTimeMillis() - stableSince >= quiet && now != rejected) {
                    byte[] data = read(photo);
                    if (data != null && data.length == now && local.jiege.hook.common.JpegFile.complete(data)) return data;
                    rejected = now;
                    if (waitingSince == 0) {
                        waitingSince = System.currentTimeMillis();
                        Log.i(TAG, photo.getName() + " is " + now
                            + " B and not finished yet, holding the fill back");
                    }
                }
                if (waitingSince != 0 && System.currentTimeMillis() - waitingSince >= TRAILER_MS) {
                    Log.i(TAG, photo.getName() + " is still not finished after " + TRAILER_MS
                        + " ms, filling what is there");
                    return read(photo);
                }
            } else {
                stableSince = 0;
            }
            size = now;
            try {
                Thread.sleep(80L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return read(photo);
    }

    private static byte[] read(java.io.File photo) {
        try {
            if (!photo.isFile() || photo.length() == 0) return null;
            byte[] data = new byte[(int) photo.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(photo)) {
                int read = 0;
                while (read < data.length) {
                    int got = in.read(data, read, data.length - read);
                    if (got <= 0) break;
                    read += got;
                }
                return read == data.length ? data : null;
            }
        } catch (Throwable error) {
            Log.e(TAG, "read failed for " + photo.getName(), error);
            return null;
        }
    }

    /** {@code persist.omnicam.filldebug=1} keeps both sides of the call on the sd card. */
    private static boolean debug() {
        try {
            Class<?> type = Class.forName("android.os.SystemProperties");
            Object value = type.getMethod("get", String.class, String.class)
                .invoke(null, "persist.omnicam.filldebug", "0");
            return !"0".equals(String.valueOf(value).trim());
        } catch (Throwable error) {
            return false;
        }
    }

    private static void dump(String name, byte[] jpeg) {
        if (jpeg == null || jpeg.length == 0) return;
        try {
            java.io.File dir = new java.io.File("/sdcard/DCIM/omnicam_fill");
            if (!dir.exists() && !dir.mkdirs()) return;
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(new java.io.File(dir, name))) {
                out.write(jpeg);
            }
            Log.i(TAG, "dumped " + name + " " + jpeg.length + " B");
        } catch (Throwable error) {
            Log.e(TAG, "dump failed " + name, error);
        }
    }

    private static byte[] jpeg(Bitmap bitmap) {
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(256 * 1024);
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out);
            return out.toByteArray();
        } catch (Throwable error) {
            Log.e(TAG, "compress failed", error);
            return null;
        }
    }

    /** The cloud's jpeg, decoded, or null. */
    static Bitmap decode(byte[] jpeg) {
        if (jpeg == null || jpeg.length == 0) return null;
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
        } catch (Throwable error) {
            Log.e(TAG, "decode failed", error);
            return null;
        }
    }

    private static Bitmap decodeForUpload(byte[] jpeg) {
        if (jpeg == null || jpeg.length == 0) return null;
        try {
            BitmapFactory.Options probe = new BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, probe);
            if (probe.outWidth <= 0 || probe.outHeight <= 0) return null;
            int longest = Math.max(probe.outWidth, probe.outHeight);
            int sample = 1;
            while (longest / (sample * 2) >= SEND_LONG_SIDE) sample *= 2;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
        } catch (Throwable error) {
            Log.e(TAG, "upload decode failed", error);
            return null;
        }
    }

    private static Bitmap scale(Bitmap source) {
        int width = source.getWidth();
        int height = source.getHeight();
        if (width <= 0 || height <= 0) return null;
        if (width < MIN_SIDE || height < MIN_SIDE) return source;
        int longSide = Math.max(width, height);
        if (longSide <= SEND_LONG_SIDE) return source;
        float ratio = (float) SEND_LONG_SIDE / longSide;
        int targetW = Math.max(MIN_SIDE, Math.round(width * ratio));
        int targetH = Math.max(MIN_SIDE, Math.round(height * ratio));
        try {
            return Bitmap.createScaledBitmap(source, targetW, targetH, true);
        } catch (Throwable error) {
            Log.e(TAG, "scale failed", error);
            return null;
        }
    }

    private static boolean ensure(Context context) {
        synchronized (FillLightCloud.class) {
            if (tried) return detector != null;
            tried = true;
            try {
                byte[] dex = readBridge();
                if (dex == null) throw new IllegalStateException("aiunit_bridge.dex missing");
                ClassLoader bridge = new InMemoryDexClassLoader(ByteBuffer.wrap(dex), camera);
                bridgeLoader = bridge;
                Class<?> detectorClass = Class.forName("local.jiege.aiunit.CloudDetector", true, bridge);
                Class<?> connectorClass = Class.forName("local.jiege.aiunit.CloudConnector", true, bridge);
                messengerClass = Class.forName("local.jiege.aiunit.ClientMessenger", true, bridge);
                messengerImage = messengerClass.getField("image");
                messengerAt = messengerClass.getField("imageAt");
                messengerFrames = messengerClass.getField("frames");
                Class<?> contextBase = detectorClass.getSuperclass();
                Class<?> connectorBase = connectorClass.getSuperclass();

                Object newDetector = detectorClass.getConstructor(Context.class, String.class)
                    .newInstance(context, UNIT);
                Object newConnector = connectorClass.getConstructor(Context.class, contextBase, String.class)
                    .newInstance(context, newDetector, CONNECTOR_TAG);

                createInput = contextBase.getMethod("createInputSlot");
                createOutput = contextBase.getMethod("createOutputSlot");
                for (Class<?> inner : connectorBase.getDeclaredClasses()) {
                    if (inner.isInterface()) {
                        actionInterface = inner;
                        break;
                    }
                }
                if (actionInterface == null) throw new IllegalStateException("connector action interface not found");
                runAction = oneArgument(connectorBase, actionInterface);

                Class<?> inputSlot = createInput.getReturnType();
                Class<?> outputSlot = createOutput.getReturnType();
                setBitmap = bitmapSetter(inputSlot);
                setParam = stringSetter(inputSlot);
                process = processor(contextBase, inputSlot);
                framePackage = framePackageField(outputSlot);
                removeShareMemory = shareMemoryReader();
                paramField = inputSlot.getField("d");
                setPlain = paramField.getType().getMethod("setParam", String.class, Object.class);
                if (framePackage != null) {
                    try {
                        getBitmap = framePackage.getType().getMethod("getBitmap");
                    } catch (Throwable ignored) {
                        getBitmap = null;
                    }
                }

                if (runAction == null || setBitmap == null || setParam == null || process == null
                    || framePackage == null || removeShareMemory == null) {
                    throw new IllegalStateException("AIUnit SDK members not found"
                        + " bitmap=" + (setBitmap != null) + " param=" + (setParam != null)
                        + " process=" + (process != null) + " frame=" + (framePackage != null)
                        + " share=" + (removeShareMemory != null));
                }
                detector = newDetector;
                connector = newConnector;
                Log.i(TAG, "cloud channel ready unit=" + UNIT
                    + " paramSetter=" + (setParam == null ? "-" : setParam.toString())
                    + " slotClass=" + createInput.getReturnType().getName());
            } catch (Throwable error) {
                Log.e(TAG, "cloud channel unavailable", error);
                detector = null;
            }
            return detector != null;
        }
    }

    private static byte[] call(String requestId, Bitmap bitmap) {
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "run":
                    return run(requestId, bitmap);
                case "toString":
                    return CONNECTOR_TAG;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == (args != null && args.length > 0 ? args[0] : null);
                default:
                    return null;
            }
        };
        Object action = Proxy.newProxyInstance(camera, new Class<?>[]{actionInterface}, handler);
        try {
            runAction.invoke(connector, action);
        } catch (Throwable error) {
            Log.e(TAG, "connector failed", error);
            return null;
        }
        // runAction is asynchronous, but the action's body is where detector.process blocks until the
        // plugin has stored the answer, so the bytes are read there and handed over here.
        return handoff.getAndSet(null);
    }

    /** The action body, run on the AIUnit connector's thread. */
    private static Object run(String requestId, Bitmap bitmap) {
        try {
            Object input = createInput.invoke(detector);
            Object output = createOutput.invoke(detector);
            Object code = setBitmap.invoke(input, bitmap, Boolean.TRUE);
            if (!(code instanceof Integer) || (Integer) code != 0) {
                Log.i(TAG, "frame rejected " + code);
                return null;
            }
            // The keys, in the order and through the very calls the gallery's own
            // FillLightClient.handleFillLightInput makes (dump8.txt 0ac656). That caller is the only
            // proven one, so nothing here is guessed:
            //
            //   input.setCustomParam("custom::filllight_method", "method_fill_light")
            //   input.setCustomParam("pkg", pkg)
            //   input.setCustomParam("uid", uid)
            //   input.setCustomParam("requestId", requestId)
            //   input.setParamInt("timeoutValue", timeout)
            //   input.setParamInt("needGainmap", needGainMap)
            //
            // setCustomParam is base.k.i here; it prefixes "custom::" itself, which is why only the
            // method key - the one the plugin reads with a doubled prefix - already carries one.
            custom(input, "custom::filllight_method", "method_fill_light");
            custom(input, "pkg", PKG);
            custom(input, "uid", uid());
            custom(input, "requestId", requestId);
            // timeoutValue / needGainmap are read straight off the frame with no prefix, and this
            // SDK build has no setParamInt on the slot, so they go into the slot's ParamPackage
            // directly. A String is fine: ParamPackage.getParamInt parses getParamStr's result.
            plain(input, "timeoutValue", Integer.toString(PLUGIN_TIMEOUT_MS));
            plain(input, "needGainmap", "0");
            // The plugin answers through the client messenger it finds in the frame. Without one it
            // logs "sendCallbackMessage messenger == null" and the photo never comes back.
            long started = System.currentTimeMillis();
            Object messenger = messengerClass.getConstructor().newInstance();
            plain(input, "package:client_messenger", messenger);
            Log.i(TAG, "params written, map=" + paramMap(input));
            Object result = process.invoke(detector, input, output);
            Log.i(TAG, "process returned " + result);
            Object frame = framePackage.get(output);
            if (frame == null) {
                Log.i(TAG, "no frame package in the output slot");
                return null;
            }
            // process() returns on the cloud's first answer ("success" with no image yet); the plugin
            // keeps its session open, downloads the result a couple of seconds later and only then
            // sends it over the messenger. So both ends are polled instead of read once.
            byte[] image = awaitImage(output, started);
            if (image == null) {
                Log.i(TAG, "no imgUrl in the answer");
                return null;
            }
            handoff.set(image);
            return null;
        } catch (Throwable error) {
            Log.e(TAG, "call failed", error);
            return null;
        }
    }

    /**
     * Waits for the filled jpeg, up to {@link #WAIT_MS}. The plugin hands it to the client messenger
     * rather than to the output slot, so that is checked first; the slot is still looked at, since
     * the answer may also be written there by the SDK.
     */
    private static byte[] awaitImage(Object output, long started) throws Exception {
        long start = System.currentTimeMillis();
        long deadline = start + WAIT_MS;
        long lastLog = 0;
        while (System.currentTimeMillis() < deadline) {
            if (messengerImage != null) {
                Object photo = messengerImage.get(null);
                Object at = messengerAt.get(null);
                if (photo instanceof byte[] && ((byte[]) photo).length > 0
                    && at instanceof Long && (Long) at >= started) {
                    Log.i(TAG, "messenger delivered " + ((byte[]) photo).length + " B after "
                        + (System.currentTimeMillis() - start) + " ms");
                    return (byte[]) photo;
                }
            }
            Object frame = framePackage.get(output);
            if (frame != null) {
                Object image = removeShareMemory.invoke(frame, "imgUrl");
                if (image instanceof byte[] && ((byte[]) image).length > 0) {
                    Log.i(TAG, "imgUrl after " + (System.currentTimeMillis() - start) + " ms");
                    return (byte[]) image;
                }
                if (getBitmap != null) {
                    Object bitmap = getBitmap.invoke(frame);
                    if (bitmap instanceof Bitmap) {
                        byte[] decoded = jpeg((Bitmap) bitmap);
                        if (decoded != null && decoded.length > 0) {
                            Log.i(TAG, "answer as a bitmap after "
                                + (System.currentTimeMillis() - start) + " ms, " + decoded.length + " B");
                            return decoded;
                        }
                    }
                }
            }
            long now = System.currentTimeMillis();
            if (debug() && now - lastLog >= 3000) {
                lastLog = now;
                Log.i(TAG, "still waiting at " + (now - start) + " ms, messenger frames="
                    + frames());
            }
            Thread.sleep(POLL_MS);
        }
        return null;
    }

    /** How many frames the plugin has sent back so far; -1 when the field is not readable. */
    private static int frames() {
        try {
            return messengerFrames == null ? -1 : messengerFrames.getInt(null);
        } catch (Throwable error) {
            return -1;
        }
    }

    /** The plugin's process() blocks, so the bytes are the answer; this carries them out of the action. */
    private static final java.util.concurrent.atomic.AtomicReference<byte[]> handoff =
        new java.util.concurrent.atomic.AtomicReference<>();

    /** A one line dump of the input slot's parameter map, to see what actually reached the plugin. */
    private static String paramMap(Object input) {
        try {
            Field field = paramField != null ? paramField : input.getClass().getField("d");
            Object params = field.get(input);
            if (params == null) return "null";
            java.lang.reflect.Method map = params.getClass().getMethod("getParamMap");
            Object value = map.invoke(params);
            return String.valueOf(value);
        } catch (Throwable error) {
            return "unreadable: " + error;
        }
    }

    /** FrameInputSlot's setCustomParam: the slot adds the "custom::" prefix on its way in. */
    private static void custom(Object input, String key, String value) throws Exception {
        setParam.invoke(input, key, value);
    }

    /** A parameter the plugin reads under its bare name, with no prefix: written straight to the slot. */
    private static void plain(Object input, String key, Object value) throws Exception {
        if (paramField == null || setPlain == null) {
            throw new IllegalStateException("ParamPackage.setParam not resolved");
        }
        setPlain.invoke(paramField.get(input), key, value);
    }

    private static String uid() {
        // The gallery's cloud caller passes a fresh UUID here (CloudAILightClient.createFillLightRequest),
        // not an account id, so this is what the service is used to seeing.
        return java.util.UUID.randomUUID().toString();
    }

    private static final String PKG = "com.oplus.camera";

    private static Method oneArgument(Class<?> connectorBase, Class<?> action) {
        for (Method method : connectorBase.getMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (types.length == 1 && types[0] == action && method.getReturnType() == Object.class) return method;
        }
        return null;
    }

    /** FrameInputSlot's (Bitmap, Boolean) -> int setter: the fill light's only frame. */
    private static Method bitmapSetter(Class<?> slot) {
        for (Method method : slot.getMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (types.length == 2 && types[0] == Bitmap.class && types[1] == Boolean.class
                && method.getReturnType() == int.class) {
                return method;
            }
        }
        return null;
    }

    /** FrameInputSlot's (String, String) -> void setter, which carries the engine's parameters. */
    private static Method stringSetter(Class<?> slot) {
        for (Method method : slot.getMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (types.length == 2 && types[0] == String.class && types[1] == String.class
                && method.getReturnType() == void.class) {
                return method;
            }
        }
        return null;
    }

    private static Method processor(Class<?> contextBase, Class<?> slot) {
        for (Method method : contextBase.getMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (types.length == 2 && types[0].isAssignableFrom(slot) && method.getReturnType() != void.class) {
                return method;
            }
        }
        return null;
    }

    /** FrameOutputSlot.framePackage - the slot's only frame-typed field. */
    private static Field framePackageField(Class<?> slot) {
        Class<?> frame;
        try {
            frame = Class.forName("com.oplus.aiunit.core.FramePackage", false, camera);
        } catch (Throwable error) {
            Log.e(TAG, "FramePackage missing", error);
            return null;
        }
        for (Field field : slot.getFields()) {
            if (frame.isAssignableFrom(field.getType())) return field;
        }
        return null;
    }

    /** FramePackage.removeShareMemory(String) -> byte[]: where the plugin leaves the jpeg. */
    private static Method shareMemoryReader() {
        try {
            Class<?> frame = Class.forName("com.oplus.aiunit.core.FramePackage", false, camera);
            return frame.getMethod("removeShareMemory", String.class);
        } catch (Throwable error) {
            Log.e(TAG, "FramePackage.removeShareMemory missing", error);
            return null;
        }
    }

    private static byte[] readBridge() {
        try {
            ClassLoader loader = FillLightCloud.class.getClassLoader();
            InputStream stream = loader == null ? null : loader.getResourceAsStream(BRIDGE_ASSET);
            if (stream != null) {
                try (InputStream in = stream) {
                    return readAll(in);
                }
            }
        } catch (Throwable error) {
            Log.e(TAG, "bridge read failed", error);
        }
        return readBridgeFromApk();
    }

    /** The asset lives in the module's own apk; the loader's resources do not always reach into it. */
    private static byte[] readBridgeFromApk() {
        String path = moduleApk();
        if (path == null) return null;
        try (ZipFile zip = new ZipFile(path)) {
            ZipEntry entry = zip.getEntry(BRIDGE_ASSET);
            if (entry == null) return null;
            try (InputStream in = zip.getInputStream(entry)) {
                return readAll(in);
            }
        } catch (Throwable error) {
            Log.e(TAG, "bridge not in " + path, error);
            return null;
        }
    }

    private static String moduleApk() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object app = activityThread.getMethod("currentApplication").invoke(null);
            if (app == null) return null;
            Object info = app.getClass().getMethod("getApplicationInfo").invoke(app);
            Field source = info.getClass().getField("sourceDir");
            Object dir = source.get(info);
            return dir instanceof String ? (String) dir : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        return out.toByteArray();
    }
}
