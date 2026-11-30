package local.jiege.settings;

import local.jiege.hook.common.DeviceProfile;

/** The stock master colour of a phone model: this phone's own, or the Find X7 / X8 Ultra's (native style "stock"). */
final class StockStyle extends MasterStyle {
    // The native "oppo" id keeps this phone's own master LMT; the label names whichever model
    // that actually is. The "x8u" / "x7u" ids load the style_stock plugin's staged tables for
    // that model, so on that model itself they are marked as the module copy.
    private static final Choice MODEL = new Choice("机型", "master_look_oppo", new String[] {"oppo", "x8u", "x7u"},
        stockLabels(), null, ALWAYS);

    private static String[] stockLabels() {
        if (DeviceProfile.isPma110())
            return new String[] {"Find X9 Ultra（本机）", "Find X8 Ultra", "Find X7 Ultra"};
        if (DeviceProfile.isPkj110())
            return new String[] {"Find X8 Ultra", "Find X8 Ultra（模块表）", "Find X7 Ultra"};
        return new String[] {"本机原厂", "Find X8 Ultra", "Find X7 Ultra"};
    }

    private static final String TITLE =
            DeviceProfile.isPma110() ? "Find X9 Ultra" : DeviceProfile.isPkj110() ? "Find X8 Ultra" : "本机原厂";

    StockStyle() {
        super(0, TITLE, "原厂大师模式色彩");
    }

    @Override public Choice[] choices() {
        return new Choice[] {MODEL};
    }

    @Override public String lookId(IntLookup selections) {
        return MODEL.id(selections);
    }

    @Override public boolean blendable() {
        return false;
    }
}
