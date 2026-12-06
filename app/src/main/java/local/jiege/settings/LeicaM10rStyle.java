package local.jiege.settings;

/** Leica M10-R in-camera JPEG look from firmware 40.26.35.51 (native style "m10r"; looks/leica_m10r_<mode>.bin). */
final class LeicaM10rStyle extends MasterStyle {
    static final String[] LEICA_M10R_IDS = {"color", "monochrome"};
    private static final String[] LABELS = {"彩色", "黑白"};
    private static final String[] SUMMARIES = {
        "默认；对比度、饱和度各三档",
        "纯黑白；对比度三档",
    };
    private static final Choice MODE = new Choice("色彩模式", "master_look_leica_m10r", LEICA_M10R_IDS, LABELS, SUMMARIES, ALWAYS);
    private static final Choice WB = new Choice(
        "白平衡",
        "master_m10r_wb",
        new String[] {"frame", "preset", "auto", "kelvin"},
        new String[] {"手机测定", "预设白平衡", "M10R 测定", "手动白平衡"},
        new String[] {
            "沿用手机测出的白点",
            "日光、阴天、阴影、钨丝灯、荧光灯、闪光灯",
            "使用 M10-R 的 AWB 算法进行白平衡",
            "2000–13100 K",
        },
        ALWAYS);
    private static final Choice WB_PRESET = new Choice(
        "白平衡预设",
        "master_m10r_wb_preset",
        new String[] {"daylight", "cloudy", "shade", "tungsten", "fluorescent_warm", "fluorescent_cool", "flash"},
        new String[] {"日光", "阴天", "阴影", "钨丝灯", "暖荧光灯", "冷荧光灯", "闪光灯"},
        new String[] {
            "约 5500 K",
            "约 6300 K",
            "约 7300 K",
            "约 3200 K",
            "去绿偏色",
            "去绿偏色",
            "约 7200 K",
        },
        selections -> "preset".equals(WB.id(selections)));
    // Firmware B2Y tables [134/136/138] and [156/157/158]: low (-1), medium (0, default), high (1).
    private static final Param WB_KELVIN = LeicaWb.kelvinParam("master_m10r_wb_kelvin");
    private static final Param CONTRAST = new Param(
        "contrast", "master_m10r_contrast", "对比度", "", 1, -1, 1, 0, "", 1);
    private static final Param SATURATION = new Param(
        "saturation", "master_m10r_saturation", "色彩饱和度", "", 1, -1, 1, 0, "", 1);
    private static final Param[] COLOR_PARAMS = {CONTRAST, SATURATION};
    private static final Param[] MONO_PARAMS = {CONTRAST};
    private static final Param[] ALL_PARAMS = LeicaWb.concat(COLOR_PARAMS, WB_KELVIN);

    LeicaM10rStyle() {
        super(18, "M10-R", "徕卡 M10-R 色彩与影调");
    }

    @Override public Choice[] choices() {
        return new Choice[] {MODE, WB, WB_PRESET};
    }

    @Override public java.util.Map<String, Float> settings(IntLookup selections) {
        java.util.Map<String, Float> out = new java.util.HashMap<>();
        LeicaWb.putSettings(out, selections, WB, WB_PRESET, WB_KELVIN);
        return out;
    }

    @Override public Param[] allParams() {
        return ALL_PARAMS;
    }

    @Override public Param[] params(IntLookup selections) {
        Param[] base = MODE.id(selections).equals("monochrome") ? MONO_PARAMS : COLOR_PARAMS;
        return LeicaWb.withKelvin(base, selections, WB, WB_KELVIN);
    }

    @Override public String lookId(IntLookup selections) {
        return "leica_m10r_" + MODE.id(selections);
    }
}
