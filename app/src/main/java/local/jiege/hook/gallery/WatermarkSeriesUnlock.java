package local.jiege.hook.gallery;

import android.os.Build;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Symbols;

/**
 * Gallery photo editor: the hasselblad, LUMO and Ricoh GR master watermarks for every photo.
 *
 * The editor builds its watermark tabs from the photo's WatermarkInfo: hasselblad needs the device
 * block marked as a hasselblad photo, LUMO as a LUMO photo, GR needs the GR effect block
 * (gr.effect.info), and every tab is selectable only for photos with a device name, a supported
 * format and an OPPO / OnePlus / realme EXIF make (WatermarkMasterVM, "[isPhotoSupportWatermark]").
 * Each WatermarkInfo is built with a device block carrying both marks (the phone's market name
 * when the photo has none) and a GR block (all-zero GRInfo, as the photo details panel uses for a
 * photo without one); the selectable check answers true. A photo without EXIF make and model (a
 * screenshot) gets the phone's maker and market name in its WatermarkContent, which the watermark
 * text reads.
 */
public final class WatermarkSeriesUnlock {
    private static final String TAG = "WatermarkSeriesUnlock";

    private WatermarkSeriesUnlock() {}

    public static void installGallery(ClassLoader classLoader) {
        Symbols symbols = Symbols.get();
        Log.guard(TAG, "watermark info marks", () -> hookWatermarkInfo(symbols, classLoader));
        Log.guard(TAG, "watermark model text", () -> hookWatermarkContent(symbols));
        Log.guard(TAG, "watermark tabs selectable", () ->
            XposedBridge.hookMethod(symbols.method("MasterVM.photoSupports"), XC_MethodReplacement.returnConstant(Boolean.TRUE)));
    }

    private static void hookWatermarkInfo(Symbols symbols, ClassLoader classLoader) throws Throwable {
        Class<?> watermarkInfo = symbols.cls("WatermarkInfo");
        Class<?> realmeInfo = symbols.cls("RealmeWatermarkInfo");
        Device device = Device.of(deviceType(watermarkInfo));
        if (device == null) throw new IllegalStateException("watermark device block unavailable");
        GrBlock gr = GrBlock.of(realmeInfo);

        boolean deviceRoute = false;
        boolean grRoute = false;
        for (Constructor<?> constructor : watermarkInfo.getDeclaredConstructors()) {
            Class<?>[] types = constructor.getParameterTypes();
            int deviceIndex = indexOf(types, device.type);
            int realmeIndex = indexOf(types, realmeInfo);
            if (deviceIndex < 0 && realmeIndex < 0) continue;
            if (deviceIndex >= 0) deviceRoute = true;
            if (realmeIndex >= 0) grRoute = true;
            final int deviceArg = deviceIndex;
            final int realmeArg = realmeIndex;
            XposedBridge.hookMethod(constructor, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (deviceArg >= 0) param.args[deviceArg] = device.marked(param.args[deviceArg]);
                    if (realmeArg >= 0) param.args[realmeArg] = gr.withGr(param.args[realmeArg]);
                }
            });
        }

        Method setDevice = setter(watermarkInfo, "setDevice", device.type);
        if (setDevice != null) {
            deviceRoute = true;
            XposedBridge.hookMethod(setDevice, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    param.args[0] = device.marked(param.args[0]);
                }
            });
        }

        Method setRealme = setter(watermarkInfo, "setRealmeWatermarkInfo", realmeInfo);
        if (setRealme != null) {
            grRoute = true;
            XposedBridge.hookMethod(setRealme, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    param.args[0] = gr.withGr(param.args[0]);
                }
            });
        }

        if (!deviceRoute || !grRoute) {
            throw new IllegalStateException("no WatermarkInfo route with "
                + (!deviceRoute ? "device" : "realme") + " block");
        }
        Log.i(TAG, "watermark info hooks: " + watermarkInfo.getName()
            + ", device=" + device.type.getName() + ", gr=" + gr.type.getName());
    }

    /** WatermarkContent(make, deviceName, location, time, shooting info, location array, address). */
    private static void hookWatermarkContent(Symbols symbols) {
        int hooked = 0;
        for (Constructor<?> constructor : symbols.cls("WatermarkContent").getDeclaredConstructors()) {
            Class<?>[] types = constructor.getParameterTypes();
            if (types.length != 7 || types[0] != String.class || types[1] != String.class) continue;
            XposedBridge.hookMethod(constructor, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (blank(param.args[0])) param.args[0] = Build.MANUFACTURER;
                    if (blank(param.args[1])) param.args[1] = marketName();
                }
            });
            hooked++;
        }
        if (hooked == 0) throw new IllegalStateException("no WatermarkContent constructor");
    }

    private static boolean blank(Object text) {
        return !(text instanceof String) || ((String) text).trim().isEmpty();
    }

    private static Class<?> deviceType(Class<?> watermarkInfo) {
        for (Field field : watermarkInfo.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())
                && !field.getType().isPrimitive()
                && field.getName().equalsIgnoreCase("mDevice")) {
                return field.getType();
            }
        }
        for (Field field : watermarkInfo.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())
                && !field.getType().isPrimitive()
                && field.getName().toLowerCase().contains("device")) {
                return field.getType();
            }
        }
        for (Constructor<?> constructor : watermarkInfo.getDeclaredConstructors()) {
            for (Class<?> type : constructor.getParameterTypes()) {
                if (!type.isPrimitive() && type.getSimpleName().toLowerCase().contains("device")) {
                    return type;
                }
            }
        }
        throw new IllegalStateException("no device block in " + watermarkInfo.getName());
    }

    private static Method setter(Class<?> cls, String name, Class<?> parameter) {
        try {
            Method method = cls.getDeclaredMethod(name, parameter);
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    /**
     * Older galleries put both blocks in the WatermarkInfo constructor. The current gallery creates
     * an empty object and fills it with setters, so both routes are hooked when present.
     */
    private static final class GrBlock {
        final Class<?> type;
        final Field field;

        private GrBlock(Class<?> type, Field field) {
            this.type = type;
            this.field = field;
        }

        static GrBlock of(Class<?> realmeInfo) {
            for (Field field : realmeInfo.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                String name = field.getName().toLowerCase();
                if (name.contains("gr") || name.contains("ricoh")) {
                    field.setAccessible(true);
                    return new GrBlock(field.getType(), field);
                }
            }
            throw new IllegalStateException("no GR block in " + realmeInfo.getName());
        }

        Object withGr(Object realme) throws Throwable {
            if (realme != null && field.get(realme) != null) return realme;

            Constructor<?> selected = constructor(false);
            if (selected != null) {
                Object[] args = arguments(selected, realme, null);
                if (args != null) {
                    selected.setAccessible(true);
                    Object copy = selected.newInstance(args);
                    if (copy != null && field.get(copy) != null) return copy;
                }
            }

            selected = constructor(true);
            if (selected != null) {
                Object gr = defaultGr();
                Object[] args = arguments(selected, realme, gr);
                if (args != null) {
                    selected.setAccessible(true);
                    Object copy = selected.newInstance(args);
                    if (copy != null && field.get(copy) != null) return copy;
                }
            }
            throw new IllegalStateException("no constructor can add " + type.getName()
                + " to " + field.getDeclaringClass().getName());
        }

        /** Prefer a constructor that initializes the GR block itself; otherwise pass one in. */
        private Constructor<?> constructor(boolean takesGr) {
            Constructor<?> best = null;
            for (Constructor<?> constructor : field.getDeclaringClass().getDeclaredConstructors()) {
                Class<?>[] types = constructor.getParameterTypes();
                if (types.length == 0 || (indexOf(types, type) >= 0) != takesGr) continue;
                if (best == null || types.length > best.getParameterTypes().length) best = constructor;
            }
            return best;
        }

        private Object[] arguments(Constructor<?> constructor, Object original, Object gr) throws Throwable {
            Class<?>[] types = constructor.getParameterTypes();
            List<Field> fields = new ArrayList<>();
            for (Field candidate : field.getDeclaringClass().getDeclaredFields()) {
                if (!Modifier.isStatic(candidate.getModifiers())) {
                    candidate.setAccessible(true);
                    fields.add(candidate);
                }
            }
            boolean[] used = new boolean[fields.size()];
            Object[] args = new Object[types.length];
            for (int i = 0; i < types.length; i++) {
                if (types[i] == type && gr != null) {
                    args[i] = gr;
                    continue;
                }
                int match = unusedField(fields, used, types[i]);
                if (match < 0 || (original == null && types[i].isPrimitive())) return null;
                used[match] = true;
                args[i] = original == null ? null : fields.get(match).get(original);
            }
            return args;
        }

        private int unusedField(List<Field> fields, boolean[] used, Class<?> wanted) {
            for (int i = 0; i < fields.size(); i++) {
                if (!used[i] && fields.get(i).getType() == wanted) return i;
            }
            return -1;
        }

        private Object defaultGr() throws Throwable {
            for (Constructor<?> constructor : type.getDeclaredConstructors()) {
                Class<?>[] types = constructor.getParameterTypes();
                if (types.length != 0) continue;
                constructor.setAccessible(true);
                return constructor.newInstance();
            }
            for (Constructor<?> constructor : type.getDeclaredConstructors()) {
                Class<?>[] types = constructor.getParameterTypes();
                boolean primitives = true;
                for (Class<?> parameter : types) primitives &= parameter.isPrimitive();
                if (!primitives) continue;
                Object[] args = new Object[types.length];
                for (int i = 0; i < types.length; i++) args[i] = defaultValue(types[i]);
                constructor.setAccessible(true);
                return constructor.newInstance(args);
            }
            throw new IllegalStateException("no default constructor for " + type.getName());
        }

        private static Object defaultValue(Class<?> type) {
            if (type == boolean.class) return false;
            if (type == byte.class) return (byte) 0;
            if (type == short.class) return (short) 0;
            if (type == int.class) return 0;
            if (type == long.class) return 0L;
            if (type == float.class) return 0.0f;
            if (type == double.class) return 0.0d;
            if (type == char.class) return '\0';
            throw new IllegalArgumentException(type.getName());
        }
    }

    private static int indexOf(Class<?>[] types, Class<?> type) {
        for (int i = 0; i < types.length; i++) if (types[i] == type) return i;
        return -1;
    }

    /** Current galleries have one Hasselblad flag; older builds also have a separate LUMO flag. */
    private static final class Device {
        final Class<?> type;
        final Field name;
        final Field hasselblad;
        final Field lumo;
        final Constructor<?> factory;

        private Device(Class<?> type, Field name, Field hasselblad, Field lumo, Constructor<?> factory) {
            this.type = type;
            this.name = name;
            this.hasselblad = hasselblad;
            this.lumo = lumo;
            this.factory = factory;
        }

        static Device of(Class<?> cls) {
            Field name = null;
            Field hasselblad = null;
            Field lumo = null;
            List<Field> booleans = new ArrayList<>();
            for (Field field : cls.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                field.setAccessible(true);
                String lower = field.getName().toLowerCase();
                if (field.getType() == String.class && (name == null || lower.contains("device"))) {
                    name = field;
                } else if (field.getType() == boolean.class) {
                    booleans.add(field);
                    if (lower.contains("hassel")) hasselblad = field;
                    else if (lower.contains("lumo")) lumo = field;
                }
            }
            if (hasselblad == null && !booleans.isEmpty()) {
                for (Field field : booleans) {
                    if (field != lumo) {
                        hasselblad = field;
                        break;
                    }
                }
            }
            if (lumo == null) {
                for (Field field : booleans) {
                    if (field != hasselblad) {
                        lumo = field;
                        break;
                    }
                }
            }
            if (name == null || hasselblad == null) return null;

            Constructor<?> factory = null;
            try {
                factory = cls.getDeclaredConstructor();
                factory.setAccessible(true);
            } catch (NoSuchMethodException ignored) {
                for (Constructor<?> constructor : cls.getDeclaredConstructors()) {
                    Class<?>[] types = constructor.getParameterTypes();
                    boolean simple = true;
                    for (Class<?> parameter : types) {
                        simple &= parameter == String.class || parameter == boolean.class || parameter == int.class;
                    }
                    if (simple) {
                        factory = constructor;
                        factory.setAccessible(true);
                        break;
                    }
                }
            }
            return new Device(cls, name, hasselblad, lumo, factory);
        }

        Object marked(Object device) throws Throwable {
            Object target = device;
            if (target == null && factory != null) target = create();
            if (target == null) return null;
            if (blank(name.get(target))) name.set(target, marketName());
            hasselblad.setBoolean(target, true);
            if (lumo != null) lumo.setBoolean(target, true);
            return target;
        }

        private Object create() throws Throwable {
            if (factory.getParameterTypes().length == 0) return factory.newInstance();
            Class<?>[] types = factory.getParameterTypes();
            Object[] args = new Object[types.length];
            for (int i = 0; i < types.length; i++) {
                if (types[i] == String.class) args[i] = marketName();
                else if (types[i] == boolean.class) args[i] = true;
                else args[i] = 0;
            }
            return factory.newInstance(args);
        }
    }

    private static String marketName() {
        try {
            Object name = XposedHelpers.callStaticMethod(Class.forName("android.os.SystemProperties"), "get", "ro.vendor.oplus.market.name", "");
            if (name instanceof String && !((String) name).isEmpty()) return (String) name;
        } catch (Throwable ignored) {
        }
        return Build.MODEL;
    }
}
