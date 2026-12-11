package local.jiege.hook.filterpanel;

import android.app.Activity;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.hook.common.Symbols;
import local.jiege.hook.filters.FilterCore;
import local.jiege.hook.filters.FilterEntry;
import local.jiege.hook.filters.FilterScope;
import local.jiege.settings.ModuleSettings;

/**
 * 哈苏超清's filter row, drawn here instead of opening the camera's effect panel.
 *
 * <p>The mode has the filter presenter (this module puts the feature in its config and lets the factory
 * build it) but no panel to pick a filter from: the stock strip is the style / soft light page, whose
 * GL surface comes up a few frames after the panel, so the first tap opened an empty page and the page
 * was titled 风格 rather than 滤镜. The row here is the one photo mode shows under its palette: one
 * fixed card with the filter's name on the black band and its label on the white one, five dots under
 * it, and the filter changed by swiping the picture above it.
 *
 * <p>Nothing of the camera's panel is opened: the list is the presenter's own
 * ({@code FilterPresenter.types}, which is {@code bg.c.o} - the normal filter group for this mode), each
 * pick goes through {@code FilterPresenter.select} + {@code apply(...)}, the same two calls the stock
 * strip makes on a tap, and the preview then takes the filter the way it does in photo mode. Only this
 * mode reaches this class: the caller is the 哈苏超清 entry tap, after the mode instance was checked.
 *
 * <p>The row is a view on the activity's decor, not part of the camera's layout: the camera's own
 * controls keep their state, and a tap on the picture (or on the entry again) takes it down.
 */
public final class HighPixelFilterRow {
    private static final String TAG = "HighPixelFilterRow";
    private static final String CAMERA = "com.oplus.camera";
    /** The mode the row serves. Written out where the presenter is read, for the log only. */
    private static final String MODE = "highPixel";
    private static final String ENTRY = "camera_menu_right_enter_button";
    private static final String PREVIEW_CARD = "frame_layout";
    /** The card, the gap and the dot row - the row's height. */
    private static final int CARD_H_DP = 28;
    private static final int DOT_GAP_DP = 10;
    private static final int DOT_DP = 4;
    /** Dots on screen; the strip carries one spare cell each side for the scroll. */
    private static final int DOTS = 5;
    /** Swipe distance that counts as a switch, and tap distance that counts as a tap. */
    private static final int SWIPE_DP = 36;
    private static final int TAP_DP = 12;

    /** The presenter the row drives, or null while it is not up. */
    private static volatile Object presenter;
    /** The presenter whose selection {@link #current} holds (the index survives closing the row). */
    private static volatile WeakReference<Object> driven = new WeakReference<>(null);
    private static volatile List<String> types = Collections.emptyList();
    private static volatile int current = -1;
    /**
     * The filter the mode is on, as the capture side needs it: the type name, not the index. Kept apart from
     * {@link #types} and {@link #current} because those are emptied when the row closes, while a capture may
     * still be taken with the look on.
     */
    private static volatile String selected;
    /** Guards the camera reporting a pick back into {@link #select} (it walks the row otherwise). */
    private static boolean applying;

    private static View row;
    private static View scrim;
    private static Runnable panelRefresh;
    private static SwipeAnim panelSwipe;
    /**
     * The strip the swipe works on, in screen coordinates. Kept here rather than read from the views on every
     * event: the activity dispatch runs before any of the camera's own touch handling, so it is the one place a
     * drag cannot leak through to the camera's mode switch.
     */
    private static volatile int guardTop = -1;
    private static volatile int guardBottom = -1;
    /** The activity the row is up in, for dp and for taking the row down. */
    private static volatile WeakReference<Activity> host = new WeakReference<>(null);
    /** The dispatch currently taken over (between ACTION_DOWN inside the strip and its ACTION_UP). */
    private static boolean consuming;
    private static float downX, downY;
    /** One hook for the whole process, whatever number of times the module is installed. */
    private static boolean installed;
    /** Things already logged once (select callers, ...). */
    private static final java.util.Set<String> answered =
        Collections.synchronizedSet(new java.util.HashSet<String>());

    /** The card/dot switch animation for a swipe in this direction (+1 next, -1 previous). */
    private interface SwipeAnim {
        void run(int direction);
    }

    private HighPixelFilterRow() {}

    /**
     * Takes the picture's own drags before the camera sees them.
     *
     * <p>The row used to rely on being the topmost view of the decor, and that is what broke after a few
     * swipes: the camera keeps adding and raising views of its own (watermark, preview overlays) while the
     * look changes, so at some point a drag missed the row and reached the camera, whose own left/right drag
     * on the picture switches the mode - 哈苏超清 went to 人像 mid-swipe. The activity's dispatch is above all
     * of that, so a drag that starts inside the strip is taken there and never reaches the camera's views.
     */
    public static void install() {
        if (installed) return;
        installed = true;
        try {
            de.robv.android.xposed.XposedHelpers.findAndHookMethod(Activity.class, "dispatchTouchEvent",
                MotionEvent.class, new de.robv.android.xposed.XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        MotionEvent event = (MotionEvent) param.args[0];
                        handleDispatch(event, param);
                    }
                });
            de.robv.android.xposed.XposedHelpers.findAndHookMethod(
                Activity.class, "onDestroy", new de.robv.android.xposed.XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        Activity activity = (Activity) param.thisObject;
                        if (CAMERA.equals(activity.getPackageName()) && host.get() == activity) hide();
                    }
                });
            Log.i(TAG, "swipe guard installed");
        } catch (Throwable error) {
            Log.e(TAG, "swipe guard", error);
        }
    }

    /** Takes a drag that starts inside the strip; everything outside it - the shutter, the mode bar - passes on. */
    private static void handleDispatch(MotionEvent event,
                                       de.robv.android.xposed.XC_MethodHook.MethodHookParam param) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                consuming = false;
                if (row == null) return;
                // Two fingers are a zoom, not a filter switch - the camera keeps those.
                if (event.getPointerCount() > 1) return;
                float y = event.getRawY();
                if (guardTop < 0 || y < guardTop || y > guardBottom) return;
                consuming = true;
                downX = event.getRawX();
                downY = y;
                param.setResult(Boolean.TRUE);
                if (answered.add("guard")) Log.i(TAG, "swipe guard took the picture at " + (int) y);
                return;
            case MotionEvent.ACTION_UP:
                if (!consuming) return;
                consuming = false;
                param.setResult(Boolean.TRUE);
                gesture(event.getRawX() - downX, event.getRawY() - downY);
                return;
            case MotionEvent.ACTION_CANCEL:
                if (!consuming) return;
                consuming = false;
                param.setResult(Boolean.TRUE);
                return;
            default:
                if (consuming) param.setResult(Boolean.TRUE);
        }
    }

    /** Puts the row and its touch cover back on top of the decor, after the camera raised views of its own. */
    private static void raiseLater(FrameLayout decor, View bar, View cover, long delay) {
        decor.postDelayed(() -> {
            try {
                if (row != bar) return;
                if (cover.getParent() == decor) decor.bringChildToFront(cover);
                if (bar.getParent() == decor) decor.bringChildToFront(bar);
            } catch (Throwable error) {
                Log.e(TAG, "filter row raise", error);
            }
        }, delay);
    }

    /** A horizontal drag switches one filter over; a tap takes the row down. */
    private static void gesture(float dx, float dy) {
        Activity activity = host.get();
        if (activity == null) return;
        if (Math.abs(dx) > dp(activity, SWIPE_DP) && Math.abs(dx) > Math.abs(dy)) {
            swipe(dx < 0 ? 1 : -1);
        } else if (Math.abs(dx) < dp(activity, TAP_DP) && Math.abs(dy) < dp(activity, TAP_DP)) {
            hide();
        }
    }

    /** Whether the row is on screen. */
    public static boolean shown() {
        return row != null;
    }

    /**
     * The filter type the mode is on, or null while nothing was picked. The capture side stamps this into the
     * request; "default" is the unfiltered one and needs no stamping.
     */
    public static String currentType() {
        return selected;
    }

    /**
     * The entry tap: takes the row down when it is up, puts it up otherwise. False when this mode has
     * no presenter to drive (the caller then leaves the tap to the camera).
     */
    public static boolean toggle(Activity activity, Object mode) {
        if (activity == null) return false;
        if (shown()) {
            hide();
            return true;
        }
        return show(activity, mode);
    }

    /** Takes the row down; safe when it is not up. The selection is kept for the next open. */
    public static void hide() {
        panelRefresh = null;
        panelSwipe = null;
        presenter = null;
        types = Collections.emptyList();
        host = new WeakReference<>(null);
        guardTop = -1;
        guardBottom = -1;
        consuming = false;
        View bar = row;
        View cover = scrim;
        row = null;
        scrim = null;
        if (bar != null && bar.getParent() instanceof ViewGroup) {
            ((ViewGroup) bar.getParent()).removeView(bar);
            Log.i(TAG, "filter row closed");
        }
        if (cover != null && cover.getParent() instanceof ViewGroup) {
            ((ViewGroup) cover.getParent()).removeView(cover);
        }
    }

    private static boolean show(Activity activity, Object mode) {
        if (!Settings.get(ModuleSettings.HIGH_PIXEL_EFFECTS)) return false;
        // The presenter built for exactly this mode instance, with its create step run when the camera
        // never ran it (the mode gets its filter presenter after it is already up).
        Object found = LegacyFilterPanel.readyPresenter(activity, mode);
        if (found == null) {
            Log.i(TAG, "no filter presenter for the mode, the tap is left to the camera");
            return false;
        }
        List<String> list = typesOf(found);
        if (list.isEmpty()) {
            Log.i(TAG, "the presenter has no filters (" + MODE + ")");
            return false;
        }
        presenter = found;
        types = list;
        // The presenter's own index is only asked the first time it is driven: after that the row keeps the
        // selection itself (the presenter's count does not follow what the row picked on this build), and the
        // card shows the same filter as the picture when the row is opened again.
        if (driven.get() != found) {
            driven = new WeakReference<>(found);
            int read = selected == null ? -1 : list.indexOf(selected);
            if (read < 0) read = indexOf(found);
            current = read < 0 || read >= list.size() ? 0 : read;
        } else if (current < 0 || current >= list.size()) {
            current = 0;
        }
        selected = list.get(current);
        try {
            View bar = build(activity, list);
            FrameLayout decor = (FrameLayout) activity.getWindow().getDecorView();
            int height = dp(activity, CARD_H_DP + DOT_GAP_DP + DOT_DP);
            int top = rowTop(activity, decor, height);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, height, Gravity.TOP);
            params.leftMargin = dp(activity, 4);
            params.rightMargin = dp(activity, 4);
            params.topMargin = top;
            decor.addView(bar, params);
            decor.bringChildToFront(bar);
            row = bar;

            // The whole picture, as photo mode's strip has it: a horizontal drag anywhere on the viewfinder
            // switches the filter, a tap takes the row down. The shutter, the entry and the mode bar are below
            // the card and stay the camera's. The strip is not a half of the picture: the camera's own left/right
            // drag switches the mode anywhere on the preview, so a drag below the middle used to slip past and
            // change the mode instead of the filter.
            int[] coverRect = swipeArea(activity, decor, top);
            View cover = new View(activity);
            cover.setBackgroundColor(0x01000000);
            cover.setClickable(true);
            cover.setOnTouchListener(new SwipeTouch(activity));
            FrameLayout.LayoutParams coverParams = new FrameLayout.LayoutParams(
                -1, Math.max(1, coverRect[1] - coverRect[0]), Gravity.TOP);
            coverParams.topMargin = coverRect[0];
            decor.addView(cover, coverParams);
            decor.bringChildToFront(cover);
            decor.bringChildToFront(bar);
            scrim = cover;

            int[] decorLocation = new int[2];
            decor.getLocationOnScreen(decorLocation);
            host = new WeakReference<>(activity);
            guardTop = decorLocation[1] + coverRect[0];
            guardBottom = decorLocation[1] + coverRect[1];
            // The first tap on a freshly entered mode runs the presenter's create step (ensureCreated), and that
            // rebuild raises the camera's own views above anything already sitting on the decor: the row then
            // stayed up but drew nothing, and every touch went to the camera, which switched the mode on the
            // next drag. Raised again once that rebuild settles, and once more after it.
            raiseLater(decor, bar, cover, 250);
            raiseLater(decor, bar, cover, 900);

            panelRefresh.run();
            Log.i(TAG, "filter row at " + top + ": " + list.size() + " filters, current " + current + " ("
                + list.get(Math.min(current, list.size() - 1)) + ")");
            return true;
        } catch (Throwable error) {
            Log.e(TAG, "filter row", error);
            hide();
            return false;
        }
    }

    /** The presenter's own filter list (the normal filter group for this mode). */
    private static List<String> typesOf(Object presenter) {
        try {
            Object list = Symbols.get().call("FilterPresenter.types", presenter);
            if (!(list instanceof List)) return Collections.emptyList();
            List<String> read = new ArrayList<>();
            for (Object type : (List<?>) list) {
                if (type != null) read.add(String.valueOf(type));
            }
            return read;
        } catch (Throwable error) {
            Log.e(TAG, "filter list", error);
            return Collections.emptyList();
        }
    }

    /** The filter the mode is on, as the presenter reports it (-1 when unreadable). */
    private static int indexOf(Object presenter) {
        try {
            Object index = Symbols.get().call("FilterPresenter.currentIndex", presenter);
            return index instanceof Number ? ((Number) index).intValue() : -1;
        } catch (Throwable error) {
            return -1;
        }
    }

    /**
     * The camera's own card, as photo mode draws it: the name on the black band, the label on the white
     * one, five dots under the card. The card and the dots keep their place - a swipe only moves the
     * selection and fades the text.
     */
    private static View build(final Activity activity, final List<String> list) {
        final List<String> labels = labels(activity, list);
        final int cardW = dp(activity, 46);
        final int cardH = dp(activity, CARD_H_DP);
        final int dotSize = dp(activity, DOT_DP);
        final int dotGap = dp(activity, 4);
        final int dotSlot = dotSize + 2 * dotGap;
        final int cells = DOTS + 2;

        final TextView nameView = new TextView(activity);
        final TextView traitView = new TextView(activity);
        final LinearLayout card = card(activity, nameView, traitView, cardW, cardH);

        final List<View> dots = new ArrayList<>();
        final LinearLayout dotStrip = new LinearLayout(activity);
        dotStrip.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < cells; i++) {
            View dot = new View(activity);
            LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dotSize, dotSize);
            dotParams.leftMargin = dotGap;
            dotParams.rightMargin = dotGap;
            dotStrip.addView(dot, dotParams);
            dots.add(dot);
        }
        // The strip is a cell wider than the window on both sides; the window shows cells 1..5.
        final FrameLayout dotWindow = new FrameLayout(activity);
        dotWindow.setClipChildren(true);
        dotWindow.addView(dotStrip, new FrameLayout.LayoutParams(cells * dotSlot, dotSize));

        LinearLayout block = new LinearLayout(activity);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setGravity(Gravity.CENTER_HORIZONTAL);
        block.addView(card, new LinearLayout.LayoutParams(cardW, cardH));
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(DOTS * dotSlot, dotSize);
        dotParams.topMargin = dp(activity, DOT_GAP_DP);
        block.addView(dotWindow, dotParams);
        dotStrip.setTranslationX(-dotSlot);

        final Runnable texts = () -> {
            int index = Math.max(0, Math.min(list.size() - 1, current));
            nameView.setText(index < labels.size() ? labels.get(index) : list.get(index));
            traitView.setText(trait(list.get(index)));
        };
        final Runnable paintDots = () -> refreshDots(dots, list.size());
        panelRefresh = () -> {
            texts.run();
            paintDots.run();
        };

        // The switch animates the way the camera's strip does: the card stays put and only fades round
        // the new text; the dots scroll one slot when the five-dot window moves.
        panelSwipe = direction -> {
            card.animate().cancel();
            card.animate().alpha(0.3f).setDuration(90)
                .withEndAction(() -> {
                    texts.run();
                    card.animate().alpha(1f).setDuration(150).start();
                }).start();
            dotStrip.animate().cancel();
            if (windowMoves(direction, list.size())) {
                dotStrip.animate().translationX(-dotSlot - direction * (float) dotSlot).setDuration(150)
                    .withEndAction(() -> {
                        paintDots.run();
                        dotStrip.setTranslationX(-dotSlot);
                    }).start();
            } else {
                dotStrip.postDelayed(paintDots, 60);
            }
        };
        return block;
    }

    /**
     * Display names for the filter types: the camera's own strings from the normal filter group, which
     * the camera already localizes (标准, 清透, 琥珀 ...). The group names the none filter 原图; the cards
     * photo mode draws print 标准 for it (effect_style_standard), so it is renamed here the same way. A
     * type the group does not name is taken from the module catalog, and a type neither knows keeps the
     * file name, minus ".bin".
     */
    private static List<String> labels(Activity activity, List<String> list) {
        List<String> out = new ArrayList<>();
        java.util.Map<String, String> fromGroup = groupNames(activity);
        android.content.res.Resources resources = activity.getResources();
        int noneId = resources.getIdentifier("camera_filter_none", "string", CAMERA);
        int standardId = resources.getIdentifier("effect_style_standard", "string", CAMERA);
        String none = noneId == 0 ? null : resources.getString(noneId);
        String standard = standardId == 0 ? null : resources.getString(standardId);
        for (String type : list) {
            String name = fromGroup.get(type);
            if ("default".equals(type) || (name != null && none != null && none.equals(name))) {
                if (standard != null) name = standard;
            }
            if (name == null || name.isEmpty()) {
                FilterEntry entry = FilterCore.get(FilterScope.NORMAL).find(type);
                name = entry != null && entry.title != null ? entry.title : null;
            }
            if (name == null || name.isEmpty()) {
                name = type;
                int dot = name.indexOf('.');
                if (dot > 0) name = name.substring(0, dot);
            }
            out.add(name);
        }
        return out;
    }

    /** Type to display name, as the normal filter group has them (names are resource ids). */
    private static java.util.Map<String, String> groupNames(Activity activity) {
        java.util.Map<String, String> names = new java.util.HashMap<>();
        try {
            Class<?> manager = de.robv.android.xposed.XposedHelpers.findClass(
                "com.oplus.camera.filter.FilterGroupManager", activity.getClassLoader());
            Object group = de.robv.android.xposed.XposedHelpers.getStaticObjectField(manager, "sFilterGroup");
            List<?> groupTypes = (List<?>) de.robv.android.xposed.XposedHelpers.callMethod(group, "getTypeList", Boolean.FALSE);
            List<?> ids = (List<?>) de.robv.android.xposed.XposedHelpers.callMethod(group, "getNameIdList", Boolean.FALSE);
            if (groupTypes == null || ids == null) return names;
            for (int i = 0; i < groupTypes.size() && i < ids.size(); i++) {
                Object id = ids.get(i);
                String name = id instanceof Integer
                    ? activity.getResources().getString((Integer) id) : String.valueOf(id);
                names.put(String.valueOf(groupTypes.get(i)), name);
            }
        } catch (Throwable error) {
            Log.i(TAG, "filter names from the group failed: " + error);
        }
        return names;
    }

    /** One filter's card: the name on the black band, the label on the white one. */
    private static LinearLayout card(Activity activity, TextView top, TextView bottom, int width, int height) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xFF0D0D0D);
        background.setCornerRadius(dp(activity, 5));
        card.setBackground(background);
        // Rounds the white band's bottom corners with the card's, as the camera's card does.
        card.setClipToOutline(true);

        top.setTextColor(0xFFFFFFFF);
        top.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12);
        top.setGravity(Gravity.CENTER);
        top.setSingleLine(true);
        top.setEllipsize(android.text.TextUtils.TruncateAt.END);
        top.setBackgroundColor(0xFF0D0D0D);
        top.setPadding(dp(activity, 2), 0, dp(activity, 2), 0);

        bottom.setTextColor(0xFF141414);
        bottom.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 8);
        bottom.setGravity(Gravity.CENTER);
        bottom.setSingleLine(true);
        bottom.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bottom.setBackgroundColor(0xFFF7F7F7);
        bottom.setPadding(dp(activity, 2), 0, dp(activity, 2), 0);

        int topHeight = Math.round(height * 0.60f);
        card.addView(top, new LinearLayout.LayoutParams(width, topHeight));
        card.addView(bottom, new LinearLayout.LayoutParams(width, height - topHeight));
        return card;
    }

    /** The dot strip: five on screen, one spare cell each side; the selection is filled. */
    private static void refreshDots(List<View> dots, int size) {
        int index = Math.max(0, Math.min(size - 1, current));
        int offset = dotOffset(index, size);
        for (int i = 0; i < dots.size(); i++) {
            int at = offset + i - 1;
            View dot = dots.get(i);
            dot.setVisibility(at >= 0 && at < size ? View.VISIBLE : View.INVISIBLE);
            GradientDrawable background = new GradientDrawable();
            background.setShape(GradientDrawable.OVAL);
            background.setColor(at == index ? 0xFFFFFFFF : 0x59FFFFFF);
            dot.setBackground(background);
        }
    }

    /** Whether moving one filter over scrolls the five-dot window instead of just the highlight. */
    private static boolean windowMoves(int direction, int size) {
        return dotOffset(current, size) != dotOffset(current - direction, size);
    }

    /** First filter the dot window shows for a selection: the window keeps the selection centred. */
    private static int dotOffset(int index, int size) {
        int safe = Math.max(0, Math.min(size - 1, index));
        return Math.max(0, Math.min(safe - DOTS / 2, Math.max(0, size - DOTS)));
    }

    /**
     * Picks a filter through the camera's own presenter, the way the stock strip does: {@code select}
     * records the index, {@code apply(index, softLight, style, group)} is what pushes the look to the
     * preview. {@code applyFilter} is not used: it re-enters the camera's own strip handler and draws
     * the filter twice (the second pass drops the look).
     */
    private static boolean select(String type) {
        Object active = presenter;
        if (active == null) return false;
        int index = types.indexOf(type);
        if (index < 0) return false;
        if (applying) return true;
        applying = true;
        if (answered.add("selectCaller=" + index)) {
            StringBuilder who = new StringBuilder("select " + index + " from");
            StackTraceElement[] frames = new Throwable().getStackTrace();
            for (int i = 1; i < Math.min(6, frames.length); i++) {
                who.append(' ').append(frames[i].getClassName()).append('.').append(frames[i].getMethodName());
            }
            Log.i(TAG, who.toString());
        }
        Symbols symbols = Symbols.get();
        try {
            symbols.call("FilterPresenter.select", active, Integer.valueOf(index));
            current = index;
            selected = type;
            try {
                symbols.call("FilterPresenter.apply", active, Integer.valueOf(index),
                    symbols.call("FilterPresenter.softLightIndex", active),
                    symbols.call("FilterPresenter.styleIndex", active),
                    symbols.call("FilterPresenter.groupIndex", active));
                symbols.call("FeaturePresenter.resetState", active);
            } catch (Throwable error) {
                Log.e(TAG, "filter apply", error);
            }
            Log.i(TAG, "selected " + type + " at " + index);
            return true;
        } catch (Throwable error) {
            Log.e(TAG, "filter select", error);
            return false;
        } finally {
            applying = false;
        }
    }

    /** Moves the selection one filter over, the way a horizontal swipe on the picture does. */
    private static boolean swipe(int direction) {
        List<String> list = types;
        Object active = presenter;
        if (active == null || list.isEmpty()) return false;
        int index = current + direction;
        if (index < 0 || index >= list.size()) return false;
        if (!select(list.get(index))) return false;
        SwipeAnim animate = panelSwipe;
        if (animate != null) {
            animate.run(direction);
        } else {
            Runnable refresh = panelRefresh;
            if (refresh != null) refresh.run();
        }
        return true;
    }

    /** The white band's text: the catalog's series label, or the camera's own 原生质感 for its presets. */
    private static String trait(String type) {
        FilterEntry entry = FilterCore.get(FilterScope.NORMAL).find(type);
        return entry != null && entry.label != null && !entry.label.isEmpty() ? entry.label : "原生质感";
    }

    /** Where the row sits: just above the mode's entry button, inside the bottom of the picture. */
    private static int rowTop(Activity activity, FrameLayout decor, int height) {
        int[] location = new int[2];
        int[] decorLocation = new int[2];
        decor.getLocationOnScreen(decorLocation);
        View entry = id(activity, ENTRY);
        if (entry != null && entry.getHeight() > 0) {
            entry.getLocationOnScreen(location);
            int buttonTop = location[1] - decorLocation[1];
            if (buttonTop > height) return Math.max(dp(activity, 100), buttonTop - height - dp(activity, 10));
        }
        View card = id(activity, PREVIEW_CARD);
        int bottom = card != null && card.getHeight() > 0
            ? screenTop(card, decor, decorLocation) + card.getHeight()
            : decor.getHeight() - dp(activity, 500);
        return Math.max(dp(activity, 100), bottom - dp(activity, 78) - height);
    }

    /**
     * The strip of the picture the swipe works on: the whole preview card, the way photo mode's strip lets a
     * drag on any part of the picture switch the filter - not a half of it. The shutter, the entry and the
     * mode bar sit below the card and keep the camera's own gestures. {top, bottom} in decor coordinates; a
     * fallback when the card is not laid out.
     */
    private static int[] swipeArea(Activity activity, FrameLayout decor, int rowTop) {
        int[] decorLocation = new int[2];
        decor.getLocationOnScreen(decorLocation);
        View card = id(activity, PREVIEW_CARD);
        if (card != null && card.getHeight() > 0) {
            int top = screenTop(card, decor, decorLocation);
            return new int[] {top, top + card.getHeight()};
        }
        return new int[] {0, Math.max(1, rowTop - dp(activity, 6))};
    }

    private static int screenTop(View view, View decor, int[] decorLocation) {
        int[] location = new int[2];
        view.getLocationOnScreen(location);
        return location[1] - decorLocation[1];
    }

    private static View id(Activity activity, String name) {
        int res = activity.getResources().getIdentifier(name, "id", CAMERA);
        return res == 0 ? null : activity.findViewById(res);
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    /** A drag on the picture switches the filter; a tap takes the row down. */
    private static final class SwipeTouch implements View.OnTouchListener {
        private final Activity activity;
        private float downX, downY;

        SwipeTouch(Activity activity) {
            this.activity = activity;
        }

        @Override public boolean onTouch(View view, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getRawX();
                    downY = event.getRawY();
                    return true;
                case MotionEvent.ACTION_UP:
                    gesture(event.getRawX() - downX, event.getRawY() - downY);
                    return true;
                default:
                    return true;
            }
        }
    }
}
