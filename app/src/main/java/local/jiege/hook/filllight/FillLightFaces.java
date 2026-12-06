package local.jiege.hook.filllight;

import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.params.Face;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import local.jiege.hook.common.Log;
import local.jiege.hook.common.Settings;
import local.jiege.settings.ModuleSettings;

/**
 * The 拍前决策 half of the fill light: watches the camera's own face detection and shows a small
 * pill while a face is in frame, so the user knows the fill will engage before they press the
 * shutter.
 *
 * <p>The camera keeps the Camera2 face array in {@code FaceView.l} and redraws the overlay every
 * detection frame. Hooking {@code onDraw} reads exactly the array the overlay is painting, and its
 * field name is the only obfuscated dependency here. The older {@code h(Face)} hook never fired:
 * that method exists but has no caller in the APK.
 *
 * <p>Absence of faces means the array is null or empty, so recency -- not a reset -- decides
 * whether a face is currently visible.
 */
final class FillLightFaces {
    private static final String TAG = "FillLight";
    private static final String FACE_VIEW = "com.oplus.camera.feature.facedetect.view.FaceView";
    /** Field holding the current {@code Face[]} the overlay draws (see handover 4.2). */
    private static final String FACES_FIELD = "l";
    /** A face stops being reported the moment it leaves the frame; allow a few dropped frames. */
    private static final long FACE_TTL_MS = 4000L;
    /**
     * The overlay is not redrawn on every detection frame (in portrait mode it can stay idle for
     * seconds while the face array keeps its last value), so the pill cannot depend on onDraw
     * happening: after the first draw the field is re-read on this interval instead.
     */
    private static final long POLL_MS = 500L;
    /** How long the poll keeps waiting for a detached overlay before it lets its chain end. */
    private static final long DETACH_GRACE_MS = 5000L;

    private static volatile boolean installed;
    private static volatile long lastFaceAt;
    private static volatile TextView pill;
    private static volatile boolean pillLogged;
    private static volatile boolean probeLogged;
    private static volatile boolean pillShown;
    private static volatile boolean polling;
    private static volatile long detachedAt;
    private static volatile WeakReference<View> probe = new WeakReference<>(null);
    private static final Handler main = new Handler(Looper.getMainLooper());

    private FillLightFaces() {}

    static void install(ClassLoader classLoader) {
        if (installed) return;
        try {
            Class<?> faceView = XposedHelpers.findClass(FACE_VIEW, classLoader);
            XposedBridge.hookAllMethods(faceView, "onDraw", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof View)) return;
                    if (!probeLogged) {
                        probeLogged = true;
                        Log.i(TAG, "face probe live: first onDraw");
                    }
                    View view = (View) param.thisObject;
                    probe = new WeakReference<>(view);
                    ensurePill(view);
                    refresh(view);
                    if (!polling) {
                        polling = true;
                        main.postDelayed(poll, POLL_MS);
                    }
                }
            });
            installed = true;
            Log.i(TAG, "face probe installed on " + FACE_VIEW + ".onDraw");
        } catch (Throwable error) {
            Log.e(TAG, "face probe unavailable", error);
        }
    }

    /**
     * Reads the live face array on a fixed interval; the overlay itself may not be redrawing.
     *
     * <p>The chain has to end when the overlay leaves the window (camera closing, the view tree a
     * mode switch throws away). It used to keep re-posting forever: the pill this class keeps in a
     * static field held the dead view tree, so the weak probe never cleared and the camera process
     * spun a 500 ms timer for the rest of its life. A mode switch detaches for a moment and the
     * same overlay re-attaches, so the stop is delayed by {@link #DETACH_GRACE_MS}; a real exit
     * outlives it and the timer dies.
     */
    private static final Runnable poll = new Runnable() {
        @Override public void run() {
            View view = probe.get();
            if (view == null) {
                polling = false;
                detachedAt = 0L;
                return;
            }
            if (view.isAttachedToWindow()) {
                detachedAt = 0L;
                refresh(view);
            } else if (detachedAt == 0L) {
                detachedAt = System.currentTimeMillis();
            } else if (System.currentTimeMillis() - detachedAt > DETACH_GRACE_MS) {
                polling = false;
                detachedAt = 0L;
                probe = new WeakReference<>(null);
                return;
            }
            main.postDelayed(this, POLL_MS);
        }
    };

    private static void refresh(View view) {
        if (hasFace(view)) {
            lastFaceAt = System.currentTimeMillis();
            ensurePill(view);
            updatePill(true);
        } else if (System.currentTimeMillis() - lastFaceAt > FACE_TTL_MS) {
            updatePill(false);
        }
    }

    private static boolean hasFace(View view) {
        try {
            Object faces = XposedHelpers.getObjectField(view, FACES_FIELD);
            return faces instanceof Face[] && ((Face[]) faces).length > 0;
        } catch (Throwable error) {
            return false;
        }
    }

    /** True when the camera reported a face recently (used to gate the still render). */
    static boolean faceRecently() {
        return System.currentTimeMillis() - lastFaceAt < FACE_TTL_MS + 4000L;
    }

    private static void ensurePill(View faceView) {
        TextView existing = pill;
        if (existing != null) {
            // The camera rebuilds its view tree on mode switches; re-home on the live root. A pill
            // whose parent chain is already gone still has a non-null getParent(), so attachment
            // is what decides -- otherwise the entry never comes back after the first switch.
            if (existing.isAttachedToWindow() && existing.getParent() != null) return;
            pill = null;
            pillShown = false;
        }
        if (hostFor(faceView) == null) return;
        main.post(() -> {
            try {
                FrameLayout rootLayout = hostFor(faceView);
                if (rootLayout == null || pill != null) return;
                TextView label = new TextView(rootLayout.getContext());
                label.setText("人脸补光");
                label.setTextColor(Color.WHITE);
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                label.setTypeface(Typeface.DEFAULT_BOLD);
                label.setGravity(Gravity.CENTER);
                int h = dp(26, rootLayout);
                int pad = dp(10, rootLayout);
                label.setPadding(pad, 0, pad, 0);
                GradientDrawable background = new GradientDrawable();
                background.setCornerRadius(h / 2f);
                background.setColor(0x99000000);
                label.setBackground(background);
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, h);
                // Top bar, horizontally centred: the left group (flash, live photo) ends at ~246 px
                // and the menu starts at ~942 px, so the middle is the only free spot there. At the
                // left edge the pill covered the flash button, and taps on it toggled flash instead.
                lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                lp.topMargin = dp(56, rootLayout);
                label.setAlpha(0f);
                label.setVisibility(View.GONE);
                // An indicator, not a button, but it must still swallow the touch: a clickable view
                // consumes it, so a tap on the pill never falls through to the preview and moves the
                // spot metering (that is what darkened the shot when the pill sat over the frame).
                label.setClickable(true);
                label.setOnClickListener(v -> { });
                label.setFocusable(false);
                label.setFocusableInTouchMode(false);
                label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                rootLayout.addView(label, lp);
                // Drop the static reference the moment the camera takes its tree down. The pill is
                // built with the activity's context and sits in its window, so keeping it here
                // after the camera closes pins the whole activity -- preview surfaces included.
                label.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                    @Override public void onViewAttachedToWindow(View view) {}

                    @Override public void onViewDetachedFromWindow(View view) {
                        view.removeOnAttachStateChangeListener(this);
                        if (pill == view) {
                            pill = null;
                            pillShown = false;
                        }
                    }
                });
                pill = label;
                if (!pillLogged) {
                    pillLogged = true;
                    Log.i(TAG, "face pill added to " + rootLayout.getClass().getSimpleName());
                }
                // A fresh view starts hidden, so the cached state must not suppress its first fade-in.
                pillShown = false;
                updatePill(true);
            } catch (Throwable error) {
                Log.e(TAG, "pill add failed", error);
            }
        });
    }

    /**
     * The camera root is a FrameLayout on this build; the overlay's own parent chain is the
     * fallback when the root is something else, so the pill always lands in a FrameLayout.
     */
    private static FrameLayout hostFor(View faceView) {
        if (faceView instanceof FrameLayout) return (FrameLayout) faceView;
        ViewParent parent = faceView.getParent();
        while (parent instanceof View) {
            if (parent instanceof FrameLayout) return (FrameLayout) parent;
            parent = parent.getParent();
        }
        View root = faceView.getRootView();
        return root instanceof FrameLayout ? (FrameLayout) root : null;
    }

    private static void updatePill(boolean faceSeen) {
        TextView label = pill;
        if (label == null) return;
        boolean want = Settings.get(ModuleSettings.AI_FILL_LIGHT)
                && faceSeen && System.currentTimeMillis() - lastFaceAt < FACE_TTL_MS;
        // The poll runs twice a second; only touch the view when the state actually changes.
        if (want == pillShown) return;
        pillShown = want;
        main.post(() -> {
            TextView view = pill;
            if (view == null || view.getParent() == null) return;
            if (want) {
                if (view.getVisibility() != View.VISIBLE) view.setVisibility(View.VISIBLE);
                if (view.getAlpha() < 1f) view.animate().alpha(1f).setDuration(180).start();
            } else if (view.getAlpha() > 0f) {
                view.animate().alpha(0f).setDuration(180)
                        .withEndAction(() -> view.setVisibility(View.GONE)).start();
            }
        });
    }

    private static int dp(int value, View host) {
        return Math.round(value * host.getResources().getDisplayMetrics().density);
    }
}
