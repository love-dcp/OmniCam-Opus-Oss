package local.jiege.settings;

/** Leica M (Typ 240) film modes from the camera firmware 2.1.0.0 (native style "m240"; looks/leica_m240_<mode>.bin). */
final class LeicaM240Style extends MasterStyle {
    static final String[] LEICA_M240_IDS = {"standard", "vivid", "smooth"};
    private static final String[] LABELS = {"标准", "鲜艳", "柔和"};
    private static final String[] SUMMARIES = {
        "默认；对比度、饱和度各五档",
        "阴影深、颜色浓；不可调",
        "阴影偏重、颜色适中；不可调",
    };
    private static final Choice MODE = new Choice("胶片模式", "master_look_leica_m240", LEICA_M240_IDS, LABELS, SUMMARIES, ALWAYS);
    private static final Choice WB = new Choice(
        "白平衡",
        "master_m240_wb",
        new String[] {"frame", "preset", "auto", "kelvin"},
        new String[] {"手机测定", "预设白平衡", "M240 测定", "手动白平衡"},
        new String[] {
            "沿用手机测出的白点",
            "日光、阴天、阴影、钨丝灯、荧光灯、闪光灯",
            "使用 M240 的 AWB 算法进行白平衡",
            "2000–13100 K",
        },
        ALWAYS);
    private static final Choice WB_PRESET = new Choice(
        "白平衡预设",
        "master_m240_wb_preset",
        new String[] {"daylight", "cloudy", "shade", "tungsten", "fluorescent_warm", "fluorescent_cool", "flash"},
        new String[] {"日光", "阴天", "阴影", "钨丝灯", "暖荧光灯", "冷荧光灯", "闪光灯"},
        new String[] {
            "约 5020 K",
            "约 5550 K",
            "约 6300 K",
            "约 3040 K",
            "去绿偏色",
            "强去绿偏色",
            "约 6110 K",
        },
        selections -> "preset".equals(WB.id(selections)));
    private static final Choice ENHANCE = new Choice(
        "增强",
        "master_m240_enhance",
        new String[] {"off", "soft", "gamut"},
        new String[] {"关闭", "软肩限幅", "色域放宽"},
        new String[] {"颜色与高光溢出时直接截断", "溢出的颜色与高光平滑收住，其余不变",
            "超出 sRGB 的颜色保留在 P3"},
        ALWAYS);
    // The camera's menu steps, low .. high, stored -2 .. 2 (0 = the middle). Only Standard has them: Vivid and Smooth use one fixed
    // tone and saturation curve in the firmware.
    private static final Param WB_KELVIN = LeicaWb.kelvinParam("master_m240_wb_kelvin");
    private static final Param[] PARAMS = {
        new Param("contrast", "master_m240_contrast", "对比度", "", 1, -2, 2, 0, "", 1),
        new Param("saturation", "master_m240_saturation", "色彩饱和度", "", 1, -2, 2, 0, "", 1),
    };
    private static final Param[] ALL_PARAMS = LeicaWb.concat(PARAMS, WB_KELVIN);

    LeicaM240Style() {
        super(17, "M240-P", "徕卡 M (Typ 240) 胶片模式");
    }

    @Override public Choice[] choices() {
        return new Choice[] {MODE, WB, WB_PRESET, ENHANCE};
    }

    @Override public java.util.Map<String, Float> settings(IntLookup selections) {
        java.util.Map<String, Float> out = new java.util.HashMap<>();
        LeicaWb.putSettings(out, selections, WB, WB_PRESET, WB_KELVIN);
        int enhance = ENHANCE.indexOf(selections);
        if (enhance > 0) out.put("enhance", (float) enhance);
        return out;
    }

    @Override public Param[] allParams() {
        return ALL_PARAMS;
    }

    @Override public Param[] params(IntLookup selections) {
        Param[] base = MODE.id(selections).equals("standard") ? PARAMS : NO_PARAMS;
        return LeicaWb.withKelvin(base, selections, WB, WB_KELVIN);
    }

    @Override public String lookId(IntLookup selections) {
        return "leica_m240_" + MODE.id(selections);
    }
}
