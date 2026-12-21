package local.jiege.hook.x10;

import android.content.Context;
import android.graphics.Color;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import local.jiege.hook.filters.X10Filters;
import local.jiege.hook.common.DeviceProfile;
import local.jiege.hook.common.ModeName;
import local.jiege.hook.common.Settings;
import local.jiege.hook.common.Symbols;
import local.jiege.settings.ModuleSettings;

/**
 * X10 port: the X10 filters 清透 (qing_tou.bin) and 琥珀 (hu_po.bin), and the X10 palette.
 *
 * - Filter lists: listed in both filter catalogs (local.jiege.hook.filters.X10Filters), which put
 *   them into the normal and master groups independently. This class gives them capture filter
 *   IDs 123/124 (plus the soft-light combinations), which are keyed by type and so shared.
 * - Palette: seek-bar and palette colours for every filter type, and the palette capture
 *   algorithm (aps_algo_color_palette) is added to the capture algorithm list when the palette
 *   is on.
 * The LUTs, palette LMTs and APS configuration come from the KSU module payload.
 */
public final class X10FilterPort {
    private static final String TAG = "X10Filter";

    private X10FilterPort() {}
    private static final String[] TYPES = {X10Filters.QING_TOU, X10Filters.HU_PO};
    private static final Map<String, int[]> PALETTE = buildPalette();

    public static void installCamera(ClassLoader classLoader) {
        ModeName.install(classLoader);
        hookFilterMap(classLoader);
        hookDrawing(classLoader);
        // The palette half of the port follows 调色盘 in the settings: the seek-bar colours, the
        // per-filter recipes and the capture algorithm exist only to make the stock palette work
        // on this platform, so they go away together with its entry.
        if (Settings.get(ModuleSettings.PALETTE) && !DeviceProfile.usesOfficialPalette()) {
            hookPalette(classLoader);
            hookPaletteColors(classLoader);
            hookPaletteCapture(classLoader);
        } else if (DeviceProfile.usesOfficialPalette()) {
            XposedBridge.log(TAG + ": 旧 X10 调色盘钩子跳过（PKJ300 使用官方后端）");
        } else {
            XposedBridge.log(TAG + ": palette hooks skipped (" + ModuleSettings.PALETTE + "=false)");
        }
        XposedBridge.log(TAG + ": loaded");
    }

    private static Map<String, int[]> buildPalette() {
        Map<String, int[]> m = new HashMap<>();
        int[] none = colors("#312F2D", "#A2988F");
        put(m, none, "default", "Radiance.cube.rgb.bin", "vivid-warm.cube.rgb.bin", "vivid-lut.cube.rgb.bin", "mono.cube.rgb.bin", "mountains.cube.rgb.bin", "island.cube.rgb.bin", "city.cube.rgb.bin");
        put(m, colors("#848484", "#6591A0", "#8FB5C6"), "qing_tou.bin");
        put(m, colors("#746A64", "#967C7C", "#DC7B30"), "hu_po.bin");
        put(m, colors("#848484", "#3B9B6C", "#279AC4"), "800t.bin", "800t_master.bin", "neon-2020.cube.rgb.bin", "oplus_video_filter_neon");
        put(m, colors("#848484", "#6EC5B5", "#FFD239"), "fuji-eterna-v2.cube.rgb.bin");
        put(m, colors("#848484", "#4CA7C2"), "fuji_cc.bin", "fuji_cc_master.bin");
        put(m, colors("#848484", "#6CBC8A", "#3B66FB"), "natural.cube.rgb.bin");
        put(m, colors("#848484", "#D9AD92", "#FFA27D"), "portra400_normal.bin", "portra400_master.bin", "portra400_sdr_gen_a_1.bin,portra400_sdr_gen_d_1.bin", "portra400_hdr_normal_a_1.bin,portra400_hdr_normal_d_1.bin", "portra400_hdr_master_a_1.bin,portra400_hdr_master_d_1.bin");
        put(m, colors("#848484", "#957D5D", "#D7BF74"), "gourmet.cube.rgb.bin");
        put(m, colors("#848484", "#C69586", "#6B9BFF"), "fuji-proNegHi.bin", "fuji-proNegHi_master.bin");
        put(m, colors("#848484", "#2784B0", "#1EADF0"), "vivid-cool.cube.rgb.bin");
        put(m, colors("#848484", "#6E8C83", "#D4775A"), "fuji-nc.bin", "fuji-nc_master.bin");
        put(m, colors("#848484", "#967C7C", "#E69D55"), "ccd_base_warm.bin");
        put(m, colors("#848484", "#A1EBDD", "#95D6F3"), "ccd_base_cold.bin");
        put(m, colors("#848484", "#7A8C8D", "#93A4C0", "#D0B6B4"), "positive_normal.bin", "positive_master.bin", "positive_sdr_gen_a_1.bin,positive_sdr_gen_d_1.bin", "positive_hdr_normal_a_1.bin,positive_hdr_normal_d_1.bin", "positive_hdr_master_a_1.bin,positive_hdr_master_d_1.bin");
        put(m, colors("#848484", "#D2C1BA", "#FFC0BB"), "meicam.child.bin");
        put(m, colors("#141A18", "#6A6A5A", "#8E8E7C", "#F8FF95"), "Serenity.cube.rgb.bin");
        put(m, colors("#000000", "#A7A7A7"), "blackandwhite.cube.rgb.bin", "blackandwhite_HC_normal.bin", "blackandwhite_HC_master.bin", "blackandwhite_HC_sdr.bin", "blackandwhite_HC_hdr_normal.bin", "blackandwhite_HC_hdr_master.bin");
        return m;
    }

    private static int[] colors(String... values) {
        int[] result = new int[values.length];
        for (int i = 0; i < values.length; i++) result[i] = Color.parseColor(values[i]);
        return result;
    }

    private static void put(Map<String, int[]> map, int[] recipe, String... types) {
        for (String type : types) map.put(type, recipe);
    }

    private static void hookPalette(ClassLoader classLoader) {
        try {
            Class<?> c = XposedHelpers.findClass("com.oplus.ocs.camera.ipuapi.process.filter.palette.PaletteSeekbarColors", classLoader);
            Class<?> recipe = XposedHelpers.findClass("com.oplus.ocs.camera.ipuapi.process.filter.palette.PaletteSeekbarColorRecipe", classLoader);
            XposedHelpers.findAndHookMethod(c, "get", String.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam x) {
                    String type = (String) x.args[0];
                    int[] value = PALETTE.get(type);
                    if (value == null) value = PALETTE.get("default");
                    x.setResult(XposedHelpers.newInstance(recipe, (Object) value.clone()));
                }
            });
            XposedHelpers.findAndHookMethod(c, "hasSeekbarColors", String.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam x) { x.setResult(Boolean.TRUE); }
            });
            XposedBridge.log(TAG + ": palette compatibility installed");
        } catch (Throwable t) { XposedBridge.log(TAG + ": palette hook failed " + t); }
    }

    private static void hookPaletteColors(ClassLoader classLoader) {
        try {
            Class<?> c = XposedHelpers.findClass("com.oplus.ocs.camera.ipuapi.process.filter.palette.PaletteColors", classLoader);
            Class<?> recipe = XposedHelpers.findClass("com.oplus.ocs.camera.ipuapi.process.filter.palette.PaletteColorRecipe", classLoader);
            XposedHelpers.findAndHookMethod(c, "get", String.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam x) {
                    String type = (String) x.args[0];
                    Object value;
                    if (TYPES[0].equals(type)) {
                        value = XposedHelpers.newInstance(recipe,
                            (Object) new int[] {-6898736, 16777215},
                            (Object) new int[] {-1279595777, -1171735566});
                    } else if (TYPES[1].equals(type)) {
                        value = XposedHelpers.newInstance(recipe,
                            (Object) new int[] {16728642, 1694450242}, null,
                            (Object) new int[] {14449968, 1524399408, -2327248},
                            (Object) new float[] {0.0f, 0.43f, 1.0f});
                    } else {
                        value = XposedHelpers.newInstance(recipe,
                            (Object) new int[] {16777215, 16777215},
                            (Object) new int[] {1051431803, -1280601221});
                    }
                    x.setResult(value);
                }
            });
            XposedHelpers.findAndHookMethod(c, "hasPalette", String.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam x) { x.setResult(Boolean.TRUE); }
            });
            XposedBridge.log(TAG + ": palette color compatibility installed");
        } catch (Throwable t) { XposedBridge.log(TAG + ": palette color hook failed " + t); }
    }

    private static void hookDrawing(ClassLoader classLoader) {
        try {
            Class<?> helper = XposedHelpers.findClass("com.oplus.camera.filter.FilterHelper", classLoader);
            XposedBridge.hookAllMethods(helper, "checkSpecialDrawingItem", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam x) {
                    if (x.args.length < 5 || !(x.args[3] instanceof Integer) || !(x.args[4] instanceof String)) return;
                    String type = (String) x.args[4];
                    int index = ((Integer) x.args[3]).intValue();
                    int filter = type.equals(TYPES[0]) ? 123 : type.equals(TYPES[1]) ? 124 : -1;
                    if (filter < 0) return;
                    Object model = x.args[1];
                    XposedHelpers.callMethod(model, "updateValue", Integer.valueOf(index), "drawing_item_filter_type", type);
                    XposedHelpers.callMethod(model, "setFilterIndex", type, Integer.valueOf(index));
                    XposedBridge.log(TAG + ": drawing mapped " + type + " id=" + filter);
                }
            });
        } catch (Throwable t) { XposedBridge.log(TAG + ": drawing hook failed " + t); }
    }

    private static void hookFilterMap(ClassLoader classLoader) {
        try {
            Class<?> helper = XposedHelpers.findClass("com.oplus.camera.filter.FilterHelper", classLoader);
            @SuppressWarnings("unchecked") Map<String, Integer> ids =
                (Map<String, Integer>) XposedHelpers.getStaticObjectField(helper, "sFilterPathConvertMap");
            putFilterId(ids, "qing_tou.bin", 123);
            putFilterId(ids, "hu_po.bin", 124);
            putFilterId(ids, "qing_tou.bin,morning.dream.cube.rgb.bin", 1096);
            putFilterId(ids, "hu_po.bin,morning.dream.cube.rgb.bin", 1097);
            putFilterId(ids, "qing_tou.bin,nostalgic.scene.cube.rgb.bin", 2096);
            putFilterId(ids, "hu_po.bin,nostalgic.scene.cube.rgb.bin", 2097);
            XposedBridge.log(TAG + ": capture filter enum map installed");
        } catch (Throwable t) { XposedBridge.log(TAG + ": capture filter enum map failed " + t); }
    }

    private static void putFilterId(Map<String, Integer> ids, String type, int id) {
        Integer previous = ids.get(type);
        if (previous != null && previous.intValue() != id) {
            throw new IllegalStateException(type + " already has enum " + previous);
        }
        ids.put(type, Integer.valueOf(id));
    }

    private static void hookPaletteCapture(ClassLoader classLoader) {
        try {
            Class<?> processor = XposedHelpers.findClass("com.oplus.ocs.camera.consumer.ApsProcessor", classLoader);
            Class<?> tagClass = XposedHelpers.findClass("com.oplus.ocs.camera.common.util.CameraRequestTag", classLoader);
            Class<?> keys = XposedHelpers.findClass("com.oplus.ocs.camera.common.util.ParameterKeys", classLoader);
            final Class<?> converter = XposedHelpers.findClass("com.oplus.ocs.camera.consumer.ApsDataConvert", classLoader);
            final Class<?> switches = XposedHelpers.findClass("com.oplus.ocs.camera.consumer.apsAdapter.config.AlgoSwitchConfig", classLoader);
            final Object algorithmKey = XposedHelpers.getStaticObjectField(keys, "KEY_CAPTURE_ALGO_LIST");
            XposedHelpers.findAndHookMethod(processor, "createMetaItemInfo", tagClass,
                new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam x) {
                    if (x.hasThrowable()) return;
                    try {
                        Object tag = x.args[0];
                        if (!XposedHelpers.getBooleanField(tag, "mbPaletteEnable")) return;
                        Object apsTag = XposedHelpers.getObjectField(tag, "mApsRequestTag");
                        int cameraId = XposedHelpers.getIntField(tag, "mRearFrontCameraId");
                        String mode = (String) XposedHelpers.callStaticMethod(converter, "getApsModeName",
                            XposedHelpers.getObjectField(apsTag, "mModeName"), cameraId);
                        if (!((Boolean) XposedHelpers.callStaticMethod(switches, "getSupportCaptureAlgo",
                                mode, cameraId, PaletteCaptureAlgorithms.PALETTE)).booleanValue()) return;
                        Object meta = x.getResult();
                        String[] original = (String[]) XposedHelpers.callMethod(meta, "get", algorithmKey);
                        String[] updated = PaletteCaptureAlgorithms.include(original);
                        if (updated == original) return;
                        XposedHelpers.callMethod(meta, "setParameter", algorithmKey, (Object) updated);
                        XposedBridge.log(TAG + ": palette capture algorithm added, request="
                            + XposedHelpers.getIntField(tag, "mRequestId") + ", mode=" + mode + ", camera=" + cameraId);
                    } catch (Throwable t) { XposedBridge.log(TAG + ": palette capture update failed " + t); }
                }
            });
            XposedBridge.log(TAG + ": palette capture hook installed");
        } catch (Throwable t) { XposedBridge.log(TAG + ": palette capture hook install failed " + t); }
    }
}
