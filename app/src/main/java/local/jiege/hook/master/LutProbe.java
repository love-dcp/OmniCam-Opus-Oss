package local.jiege.hook.master;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.Log;

/**
 * Captures the 3D LUT the master page actually feeds the viewfinder.
 *
 * <p>{@code Lut3dDataManager.p()} rebuilds the preview table by handing
 * {@code CombineLutHelper.process(int, int, int, int, float, float, float, String[], int[])} the tone
 * pair, the saturation, the contrast and the APS array, and the native side returns the merged
 * table as a {@code float[]}. That array is what the GL shader samples, so it is the only honest
 * description of what the preview shows -- reading the {@code SC16Lut} files or re-deriving the
 * pipeline by hand both describe something close, not the same thing.
 *
 * <p>The last table is kept in memory so the still path can apply the same transform to the saved
 * frame, and with {@code persist.omnicam.lutdump=1} every rebuild is also written to
 * {@code /data/data/com.oplus.camera/files/omnicam/lut-N.bin} (raw little-endian float32) with a
 * sidecar {@code .txt} holding the call arguments.
 */
final class LutProbe {
    private static final String TAG = "PaletteLut";
    private static final String HELPER = "com.oplus.ocs.camera.CombineLutHelper";
    private static final String PROP = "persist.omnicam.lutdump";
    private static final String DIR = "/data/data/com.oplus.camera/files/omnicam";

    /** Most recent table the helper returned, and the arguments that produced it. */
    private static volatile float[] latest;

    /**
     * The last table built while the palette dial was armed. With the palette path staged the
     * table is exactly identity at tone 0 / saturation 0 and exactly the dial everywhere else, so
     * this one array is the whole viewfinder transform the still has to reproduce.
     */
    private static volatile float[] stillTable;

    private static volatile int stillTone;

    private static volatile int stillSaturation = -1;

    private static volatile int[] latestInts;

    private static volatile String[] latestStrings;

    private static int sequence;

    /** Argument signature of the last dump: a drag rebuilds with identical args many times. */
    private static volatile String lastDumpKey = "";

    /** The field listing only makes sense once. */
    private static boolean listed;

    private LutProbe() {
    }

    static void install(ClassLoader classLoader) {
        try {
            Class<?> helper = XposedHelpers.findClass(HELPER, classLoader);
            XposedBridge.hookAllMethods(helper, "process", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam x) {
                    Object result = x.getResult();
                    if (!(result instanceof float[])) return;
                    float[] table = (float[]) result;
                    // 16^3*3, 32^3*3 or 64^3*3 -- anything else is a different overload.
                    if (table.length != 12288 && table.length != 98304 && table.length != 786432) return;
                    int[] ints = new int[x.args.length];
                    List<String> strings = new ArrayList<>();
                    for (int i = 0; i < x.args.length; i++) {
                        if (x.args[i] instanceof Integer) ints[i] = (Integer) x.args[i];
                        if (x.args[i] instanceof String[]) {
                            for (String s : (String[]) x.args[i]) strings.add(s);
                        }
                    }
                    latest = table;
                    latestInts = ints;
                    latestStrings = strings.toArray(new String[0]);
                    // The palette branch is the one that is handed the APS array with m[5] = "1".
                    // That is the table the viewfinder shows while the dial is armed, and it is
                    // identity at 0 / 0, so it is exactly the dial and nothing else.
                    boolean paletteOn = strings.size() > 5 && "1".equals(strings.get(5));
                    if (paletteOn && ints.length >= 4) {
                        // The nine SC16Lut cards behind this branch only ever desaturate on this
                        // device, so the dial's own table takes their place -- the shader samples
                        // whatever comes back, which makes this the one place it can be swapped.
                        float[] own = MasterPalette.dialTable(ints[3], ints[2]);
                        if (own != null) {
                            table = own;
                            x.setResult(own);
                            latest = own;
                        }
                        if (ints[2] != stillSaturation || ints[3] != stillTone) {
                            stillTone = ints[3];
                            stillSaturation = ints[2];
                            Log.i(TAG, "dial table tone=" + stillTone + " saturation=" + stillSaturation
                                    + (own != null ? " own" : " stock"));
                            listFields();
                        }
                        stillTable = table;
                    }
                    if (!"1".equals(prop(PROP))) return;
                    dump(table, ints, strings);
                }
            });
            Log.i(TAG, "probe installed");
        } catch (Throwable error) {
            Log.e(TAG, "probe install failed", error);
        }
    }

    /** The table the viewfinder is showing right now, or null before the first rebuild. */
    static float[] latest() {
        return latest;
    }

    /** Called when the master page hands the tone environment back: its table no longer applies. */
    static void reset() {
        stillTable = null;
        stillTone = 0;
        stillSaturation = 0;
    }

    /**
     * The viewfinder table for the dial, or null when the dial is at 0 / 0 (where that table is
     * identity and the still needs no work).
     */
    static float[] stillTable() {
        if (stillTone == 0 && stillSaturation == 0) return null;
        return stillTable;
    }

    /** Side of the cube: {@code round(cbrt(len / 3))}. */
    static int sizeOf(float[] table) {
        if (table == null) return 0;
        int side = Math.round((float) Math.cbrt(table.length / 3.0));
        return side * side * side * 3 == table.length ? side : 0;
    }

    /**
     * Lists the arrays the tone environment keeps, once.
     *
     * <p>Swapping the value {@code process} returns does not move the viewfinder, so the table the
     * shader actually uses is stored on the manager rather than handed back up the call. This says
     * which field it is instead of guessing.
     */
    private static void listFields() {
        if (listed) return;
        listed = true;
        Object manager = MasterPalette.toneManager();
        if (manager == null) return;
        try {
            for (java.lang.reflect.Field field : manager.getClass().getDeclaredFields()) {
                field.setAccessible(true);
                Object value = field.get(manager);
                if (value instanceof float[]) {
                    Log.i(TAG, "field " + field.getName() + " float[" + ((float[]) value).length + "]");
                } else if (value instanceof int[]) {
                    Log.i(TAG, "field " + field.getName() + " int[" + ((int[]) value).length + "]");
                } else if (value instanceof String[]) {
                    Log.i(TAG, "field " + field.getName() + " String[" + ((String[]) value).length + "]");
                }
            }
        } catch (Throwable error) {
            Log.e(TAG, "field listing failed", error);
        }
    }

    private static void dump(float[] table, int[] ints, List<String> strings) {
        try {
            String key = java.util.Arrays.toString(ints) + strings;
            if (key.equals(lastDumpKey)) return;
            lastDumpKey = key;
            File dir = new File(DIR);
            if (!dir.exists() && !dir.mkdirs()) return;
            int n = ++sequence;
            File bin = new File(dir, "lut-" + n + ".bin");
            ByteBuffer buf = ByteBuffer.allocate(table.length * 4).order(ByteOrder.LITTLE_ENDIAN);
            buf.asFloatBuffer().put(table);
            try (FileOutputStream out = new FileOutputStream(bin)) {
                out.write(buf.array());
            }
            try (Writer text = new OutputStreamWriter(new FileOutputStream(
                    new File(dir, "lut-" + n + ".txt")), "UTF-8")) {
                text.write("len=" + table.length + " side=" + sizeOf(table) + "\n");
                StringBuilder line = new StringBuilder("ints=");
                for (int value : ints) line.append(value).append(',');
                text.write(line.append('\n').toString());
                text.write("strings=" + strings + "\n");
            }
            Log.i(TAG, "dumped lut-" + n + " side=" + sizeOf(table) + " ints="
                    + java.util.Arrays.toString(ints));
        } catch (Throwable error) {
            Log.e(TAG, "dump failed", error);
        }
    }

    private static String prop(String key) {
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            return (String) XposedHelpers.callStaticMethod(properties, "get", key, "");
        } catch (Throwable error) {
            return "";
        }
    }
}
