package local.jiege.settings;

/** Leica M9 colour engine from the camera firmware 1.216 (native style "m9"; looks/leica_m9.bin). */
final class LeicaStyle extends MasterStyle {
    private static final String WB_KEY = "master_m9_wb";
    private static final String[] NAMES = {"手机测定", "预设白平衡", "M9 测定", "手动白平衡"};
    private static final Choice WB = new Choice(
        "白平衡",
        WB_KEY,
        new String[] {"frame", "preset", "auto", "kelvin"},
        NAMES,
        new String[] {
            "沿用手机测出的白点",
            "日光、阴天、阴影、钨丝灯、荧光灯、闪光灯",
            "使用 M9 的 AWB 算法进行白平衡",
            "2000–13100 K",
        },
        ALWAYS);
    private static final Choice WB_PRESET = new Choice(
        "白平衡预设",
        "master_m9_wb_preset",
        new String[] {"daylight", "cloudy", "shade", "tungsten", "fluorescent", "flash"},
        new String[] {"日光", "阴天", "阴影", "钨丝灯", "荧光灯", "闪光灯"},
        new String[] {
            "保留暖光",
            "画面略偏暖",
            "去掉偏蓝",
            "压低偏黄",
            "去绿偏色",
            "闪光灯",
        },
        selections -> "preset".equals(WB.id(selections)));
    private static final Choice COLOUR = new Choice(
        "色彩",
        "master_m9_colour",
        new String[] {"colour", "mono"},
        new String[] {"彩色", "黑白"},
        new String[] {"默认", "纯黑白；对比度五档"},
        ALWAYS);
    private static final Choice ENHANCE = new Choice(
        "增强",
        "master_m9_enhance",
        new String[] {"off", "soft", "range"},
        new String[] {"关闭", "软肩限幅", "动态范围扩展"},
        new String[] {"高光到顶直接截断", "只平滑收住快到顶的高光",
            "HDR 屏上补回被截掉的高光"},
        ALWAYS);
    // The camera's menu steps, low .. high, stored -2 .. 2 (0 = the middle). B&W has no saturation steps.
    private static final Param CONTRAST =
        new Param("contrast", "master_m9_contrast", "对比度", "", 1, -2, 2, 0, "", 1);
    private static final Param WB_KELVIN = LeicaWb.kelvinParam("master_m9_wb_kelvin");
    private static final Param[] PARAMS = {
        CONTRAST,
        new Param("saturation", "master_m9_saturation", "色彩饱和度", "", 1, -2, 2, 0, "", 1),
    };
    private static final Param[] MONO_PARAMS = {CONTRAST};
    private static final Param[] ALL_PARAMS = LeicaWb.concat(PARAMS, WB_KELVIN);

    LeicaStyle() {
        super(8, "M9", "徕卡 M9 色彩与影调");
    }

    @Override public Choice[] choices() {
        return new Choice[] {WB, COLOUR, WB_PRESET, ENHANCE};
    }

    @Override public java.util.Map<String, Float> settings(IntLookup selections) {
        java.util.Map<String, Float> out = new java.util.HashMap<>();
        LeicaWb.putSettings(out, selections, WB, WB_PRESET, WB_KELVIN);
        out.put("mono", COLOUR.id(selections).equals("mono") ? 1f : 0f);
        int enhance = ENHANCE.indexOf(selections);
        if (enhance > 0) out.put("enhance", (float) enhance);
        return out;
    }

    @Override public Param[] allParams() {
        return ALL_PARAMS;
    }

    @Override public Param[] params(IntLookup selections) {
        Param[] base = COLOUR.id(selections).equals("mono") ? MONO_PARAMS : PARAMS;
        return LeicaWb.withKelvin(base, selections, WB, WB_KELVIN);
    }

    @Override public String lookId(IntLookup selections) {
        return "leica_m9";
    }
}
