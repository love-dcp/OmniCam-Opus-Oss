package local.jiege.hook.palette;

import android.graphics.Color;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Props;

/**
 * X9U ColourOS 17.0.2.300 seek-bar colours for stock filters whose row the current SDK
 * collapses to {@code RECIPE_NONE}.
 *
 * <p>The values were read from the X9U gallery build (see
 * docs/X9U-COLOROS-17.0.2.300-ANALYSIS.md). They are keyed by LUT file name, the same key the
 * SDK colour tables use, and only applied when the matching LUT is present on this device.
 * VIBE is deliberately absent: its colour exists in the X9U data, but the LUT does not. MONO
 * has no colour strip there either.
 */
final class X9uSeekbarColors {
    private static final String TAG = "X9uSeekbarColors";
    private static final String PROP = "persist.omnicam.x9useekbar";
    private static final String[] LUT_DIRS = {
        "/odm/etc/camera/meishe_lut/", "/odm/etc/camera/filters_lut/"
    };

    private static final Map<String, String[]> COLORS = new HashMap<>();

    static {
        put("vivid-warm.cube.rgb.bin", "#848484", "#C7B682", "#DCBA95");
        put("morandi.cube.rgb.bin", "#848484", "#63716E", "#60A2A2");
        put("oplus-black-gold.cube.rgb.bin", "#848484", "#A57933", "#EFC344");
        put("oplus-yellow-blue.cube.rgb.bin", "#848484", "#8D98B6", "#EEDB65");
        put("oplus-cyberpunk.cube.rgb.bin", "#848484", "#46B5BC", "#FF62C0");
        put("oplus-nightcity.cube.rgb.bin", "#848484", "#6DB2B6", "#79EEB4");
        put("kodak.cube.rgb.bin", "#848484", "#A3CDB2", "#F5A78D");
        put("tone-of-light.cube.rgb.bin", "#848484", "#7EA1B5", "#DAA96C");
        put("city.cube.rgb.bin", "#848484", "#CD997A", "#6394B1");
        put("mountains.cube.rgb.bin", "#848484", "#CFAF7E", "#7EC395");
        put("island.cube.rgb.bin", "#848484", "#699EC0", "#64B6B9");
        put("cyberpunk-kitsch-3.1.CUBE.rgb.bin", "#848484", "#B4AE92", "#E395BC");
        put("jzk-movie.cube.rgb.bin", "#E6848484", "#E6669899", "#E6E0B185");
    }

    /** Rows built once, not on every seek-bar draw. */
    private static final Map<String, Object> ROWS = new HashMap<>();

    private X9uSeekbarColors() {}

    static boolean enabled() {
        return !"0".equals(Props.get(PROP, "1").trim());
    }

    /**
     * The X9U row for an SDK seek-bar key, or {@code null} when this device has neither the
     * verified colour nor the matching LUT.
     */
    static Object rowFor(String key, ClassLoader loader) {
        if (key == null || !enabled() || !COLORS.containsKey(key)) return null;
        Object row = ROWS.get(key);
        if (row != null) return row;
        if (!lutExists(key)) return null;
        try {
            String[] hex = COLORS.get(key);
            int[] colors = new int[hex.length];
            for (int i = 0; i < hex.length; i++) colors[i] = Color.parseColor(hex[i]);
            Class<?> rowType = XposedHelpers.findClass(
                "com.oplus.ocs.camera.ipusdk.processunit.filter.palette.PaletteSeekbarColorRow",
                loader
            );
            row = XposedHelpers.newInstance(rowType, (Object) colors);
            ROWS.put(key, row);
            Log.i(TAG, "X9U seek-bar colours applied: " + key);
            return row;
        } catch (Throwable error) {
            Log.e(TAG, "X9U seek-bar colours failed: " + key, error);
            return null;
        }
    }

    private static void put(String type, String... colors) {
        COLORS.put(type, colors);
    }

    private static boolean lutExists(String type) {
        for (String dir : LUT_DIRS) {
            if (new File(dir + type).isFile()) return true;
        }
        return false;
    }
}
