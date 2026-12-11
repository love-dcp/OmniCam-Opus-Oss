package local.jiege.hook.palette;

import android.graphics.Color;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Props;

/**
 * X9U ColourOS 17.0.2.300 palette colour recipes for the stock filters whose row the current
 * SDK collapses to {@code PLACEHOLDER_RECIPE}.
 *
 * <p>The values were extracted from the X9U SDK jar
 * ({@code product_overlay/framework/com.oplus.camera.unit.sdk.jar}, see
 * docs/X9U-COLOROS-17.0.2.300-ANALYSIS.md). A recipe is up to four gradient segments
 * (secondary, emphasisOne, emphasisTwo, emphasis), each with colours, positions and a direction;
 * two-entry simple rows carry colours only. Keys are LUT file names, the same keys the SDK colour
 * tables use, and only applied when the matching LUT is present on this device.
 *
 * <p>Spec encoding: {@code colors;positions;direction ^ ...} for the four segments, an empty
 * segment for none; simple rows are {@code colors ^ colors}. Colours are {@code #RRGGBB}.
 *
 * <p>{@code persist.omnicam.x9upalette=0} turns the recipes off.
 */
final class X9uPaletteRecipes {
    private static final String TAG = "X9uPaletteRecipes";
    private static final String PROP = "persist.omnicam.x9upalette";
    private static final String[] LUT_DIRS = {
        "/odm/etc/camera/meishe_lut/", "/odm/etc/camera/filters_lut/"
    };

    private static final Map<String, String> RECIPES = new HashMap<>();

    static {
        RECIPES.put("kodak.cube.rgb.bin",
            "#D58E75,#57FFC9;0.0,1.0;0^#EFD0C6,#EFD0C6;0.0,1.0;2^^");
        RECIPES.put("morandi.cube.rgb.bin",
            "#D7D6D7,#D7D6D7;0.0,1.0;2^#8799B8,#8799B8,#8799B8;0.0,0.5,1.0;3"
                + "^#97B68B,#97B68B,#97B68B;0.0,0.28,1.0;2^;0;5");
        RECIPES.put("cyberpunk-kitsch-3.1.CUBE.rgb.bin",
            "#AC8096,#E5D5A1;0.0,1.0;0^#EFD0C6,#EFD0C6;0.0,1.0;2^^");
        RECIPES.put("tone-of-light.cube.rgb.bin",
            "#D7DAD3,#C7C1C4;0.0,0.47;2^#3D85AB,#D09668;0.0,1.0;3^^");
        RECIPES.put("jzk-movie.cube.rgb.bin",
            "#DBD7D1,#DBD7D1;0.0,0.44;2^#1BB8C3,#D1AA86;0.06,0.81;3^^");
        RECIPES.put("mountains.cube.rgb.bin",
            "#D7DAD3,#C7C1C4;0.0,0.47;2^#E0BB83,#84D6A1;0.13,1.0;3^^");
        RECIPES.put("island.cube.rgb.bin",
            "#C1C3C7,#C7C1C4;0.0,0.47;2^#5AA0CD,#5AA0CD,#69C7C9;0.0,0.52,1.0;3^^");
        RECIPES.put("city.cube.rgb.bin",
            "#D7DAD3,#C7C1C4;0.0,0.47;2^#D99163,#64A0C4;0.13,1.0;3^^");
        RECIPES.put("vivid-warm.cube.rgb.bin",
            "#D1AB80,#D1AB80,#E3C15C;1.0,0.78,0.0;0^#C1B19A,#C1B19A,#BAA68B;1.0,0.5,0.0;2^;0;1^;0;5");
        RECIPES.put("oplus-black-gold.cube.rgb.bin",
            "#000000,#000000^#FF9E00,#EDBE3A");
        RECIPES.put("oplus-cyberpunk.cube.rgb.bin",
            "#D25FA4,#0FFFF8;;0^#66FFE5,#D25FA4;;0^#D4C7D7,#D4C7D7,#EDE4EF;1.0,0.36,0.0;2"
                + "^#CE5EA3,#CE5EA3,#CE5EA3;0.0,0.5,1.0;3");
        RECIPES.put("oplus-nightcity.cube.rgb.bin",
            "#7CD2A5,#23D7F7;;0^#B8C4B2,#B8C4B2,#CDE3D0;0.0,1.0;2"
                + "^#75D9A7,#75D9A7,#75D9A7,#75D9A7;1.0,0.5,0.86,0.0;3^;0;5");
        RECIPES.put("oplus-yellow-blue.cube.rgb.bin",
            "#F6E78B,#889FFF;;0^#BFB157,#BFB157,#F7E362;0.0,0.46,1.0;3"
                + "^#DFDAC0,#DFDAC0,#F3EDD0;0.13,1.0;2^;0;5");
    }

    /** Rows built once, not on every palette open. */
    private static final Map<String, Object> ROWS = new HashMap<>();

    private X9uPaletteRecipes() {}

    static boolean enabled() {
        return !"0".equals(Props.get(PROP, "1").trim());
    }

    /**
     * The X9U palette recipe for an SDK colour-table key, or {@code null} when this device has
     * neither the verified recipe nor the matching LUT.
     */
    static Object rowFor(String key, ClassLoader loader) {
        if (key == null || !enabled() || !RECIPES.containsKey(key)) return null;
        Object row = ROWS.get(key);
        if (row != null) return row;
        if (!lutExists(key)) return null;
        try {
            String spec = RECIPES.get(key);
            Class<?> rowType = XposedHelpers.findClass(
                "com.oplus.ocs.camera.ipusdk.processunit.filter.palette.PaletteColorRow", loader);
            String[] parts = spec.split("\\^", -1);
            Object result;
            if (parts.length == 2 && !parts[0].contains(";") && !parts[1].contains(";")) {
                result = XposedHelpers.newInstance(rowType, colors(parts[0]), colors(parts[1]));
            } else {
                while (parts.length < 4) {
                    String[] padded = new String[4];
                    System.arraycopy(parts, 0, padded, 0, parts.length);
                    for (int i = parts.length; i < 4; i++) padded[i] = "";
                    parts = padded;
                }
                int[][] colors = new int[4][];
                float[][] positions = new float[4][];
                int[] directions = new int[4];
                for (int i = 0; i < 4; i++) {
                    String[] seg = parts[i].split(";", -1);
                    colors[i] = colors(seg[0]);
                    positions[i] = seg.length > 1 && !seg[1].isEmpty()
                        ? positions(seg[1]) : new float[0];
                    directions[i] = seg.length > 2 && !seg[2].isEmpty()
                        ? Integer.parseInt(seg[2]) : 0;
                }
                result = XposedHelpers.newInstance(rowType,
                    colors[0], positions[0], directions[0],
                    colors[1], positions[1], directions[1],
                    colors[2], positions[2], directions[2],
                    colors[3], positions[3], directions[3]);
            }
            ROWS.put(key, result);
            Log.i(TAG, "X9U palette recipe applied: " + key);
            return result;
        } catch (Throwable error) {
            Log.e(TAG, "X9U palette recipe failed: " + key, error);
            return null;
        }
    }

    private static int[] colors(String spec) {
        if (spec.isEmpty()) return new int[0];
        String[] hex = spec.split(",");
        int[] out = new int[hex.length];
        for (int i = 0; i < hex.length; i++) out[i] = Color.parseColor(hex[i].trim());
        return out;
    }

    private static float[] positions(String spec) {
        String[] raw = spec.split(",");
        float[] out = new float[raw.length];
        for (int i = 0; i < raw.length; i++) out[i] = Float.parseFloat(raw[i].trim());
        return out;
    }

    private static boolean lutExists(String type) {
        for (String dir : LUT_DIRS) {
            if (new File(dir + type).isFile()) return true;
        }
        return false;
    }
}
