# Settings app and hooks: install the APK this module ships while the module is flashed, so LSPosed
# points at it before the reboot that activates the module. If the APK cannot be installed (for
# example, because the installed copy uses another signing key), abort the flash and write the
# reason to install.log; an incomplete module must never be reported as successfully installed.

# Boot scripts must be executable. tools/zip_module.py records 0755 itself, but a zip made by
# another packer on Windows carries 0666 and post-fs-data.sh would then be skipped silently.
chmod 0755 "$MODPATH"/*.sh 2>/dev/null || true

# A flash over an already installed module is an UPDATE, and uninstall.sh must then keep the
# settings app (its prefs, its user settings and the LSPosed registration). The manager runs
# uninstall.sh for updates too, so the two cases are told apart by this marker: it is written
# here, cleared by the new module's service.sh after the first boot, and a later uninstall.sh
# without it is a genuine removal and does the full cleanup.
if [ -d /data/adb/modules/ricoh_pop_x9u ]; then
    : > /data/adb/.omnicam_opus_update 2>/dev/null
    ui_print "- In-place update detected: uninstall.sh will keep the settings app"
fi

PACKAGE=local.jiege.camera
# The APK this zip ships: named after module.prop's version, never "whichever sorts first" -- a module directory
# left with an older omnicam-muse-*.apk from a previous flash would hand that one to pm install.
VERSION=$(sed -n 's/^version=//p' "$MODPATH/module.prop" | tr -d '\r' | tr ' ' '-')
APK="$MODPATH/omnicam-muse-$VERSION.apk"
STAGED=/data/local/tmp/omnicam-muse-module.apk
HAVE=$(dumpsys package "$PACKAGE" 2>/dev/null | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -n 1)
WANT=$(sed -n 's/^versionCode=//p' "$MODPATH/module.prop")

install_failed() {
    printf '%s\n' "$1" > "$MODPATH/install.log"
    ui_print "! $1"
    if type abort >/dev/null 2>&1; then
        abort "$1"
    fi
    exit 1
}

[ -f "$APK" ] || install_failed "模块包缺少与 module.prop 对应的 APK：$VERSION"
[ -n "$WANT" ] || install_failed "module.prop 缺少 versionCode"
if cp "$APK" "$STAGED" && chmod 0644 "$STAGED"; then
    RESULT=$(pm install -r -d "$STAGED" 2>&1)
    rm -f "$STAGED"
else
    rm -f "$STAGED"
    install_failed "设置应用 APK 无法复制到安装暂存目录"
fi
# Any other settings-app APK here is a leftover from an earlier flash: drop it so the next flash has one candidate.
for OTHER in "$MODPATH"/omnicam-muse-*.apk; do
    [ -f "$OTHER" ] && [ "$OTHER" != "$APK" ] && rm -f "$OTHER"
done
printf 'installed %s -> %s: %s\n' "${HAVE:-none}" "$WANT" "$RESULT" > "$MODPATH/install.log"
ui_print "- Settings app: $RESULT"
case "$RESULT" in
    *Success*) ;;
    *) install_failed "设置应用安装失败：$RESULT" ;;
esac

# ---------------------------------------------------------------------------
# Temporary-root hot apply (KernelSU / Magisk): a flashed module normally only
# becomes active at the NEXT boot, and on a temporary-root device a reboot
# loses root. When the device is already fully booted, activate the fresh
# module right away instead:
#
#   1. copy the staged module into /data/adb/modules/ricoh_pop_x9u
#   2. stop the camera app, gallery and camera provider
#   3. apply-now.sh --keep-camera  -> replay post-fs-data.sh's config binds
#   4. post-mount.sh               -> rebind the /odm/lib64 libraries
#   5. restart the camera provider
#   6. service.sh                  -> stage the app-side files, restart helper
#
# Every step is idempotent (stale binds are detached before rebind), so this
# is safe on top of an already active module. A failure here does NOT abort
# the flash: the module is installed and the normal boot path still activates
# it (which is also what happens when the device is not fully booted).

LIVE_DIR=/data/adb/modules/ricoh_pop_x9u

in_init() {
    if command -v nsenter >/dev/null 2>&1 && [ -d /proc/1/ns/mnt ]; then
        nsenter -t 1 -m -- "$@"
    else
        "$@"
    fi
}

hot_apply() {
    [ "$(id -u)" = "0" ] || { echo "hot: not running as root" >&2; return 1; }
    [ "$(getprop sys.boot_completed 2>/dev/null)" = "1" ] || { echo "hot: device not fully booted" >&2; return 1; }
    command -v am >/dev/null 2>&1 || { echo "hot: am unavailable" >&2; return 1; }

    FRESH=0
    [ -d "$LIVE_DIR" ] || FRESH=1
    mkdir -p "$LIVE_DIR" || { echo "hot: cannot create $LIVE_DIR" >&2; return 1; }
    cp -a "$MODPATH"/. "$LIVE_DIR"/ || { echo "hot: copying the module into place failed" >&2; return 1; }
    # A leftover removal/disable flag from the previous install would delete the
    # freshly copied module at the next boot.
    rm -f "$LIVE_DIR/remove" "$LIVE_DIR/disable" 2>/dev/null

    # Stop everything that reads the payload trees or rewrites the staged files.
    am force-stop com.oplus.camera >/dev/null 2>&1 || true
    am force-stop com.coloros.gallery3d >/dev/null 2>&1 || true
    pkill -f monopan_helper >/dev/null 2>&1 || true

    PROVIDER_SVC=vendor.camera-provider
    PROVIDER_PROC=vendor.qti.camera.provider-service_64
    PROVIDER_WAS_RUNNING=0
    if [ "$(getprop init.svc.$PROVIDER_SVC 2>/dev/null)" = "running" ]; then
        PROVIDER_WAS_RUNNING=1
        stop "$PROVIDER_SVC" >/dev/null 2>&1 || true
        N=0
        while [ -n "$(pidof "$PROVIDER_PROC" 2>/dev/null)" ] && [ "$N" -lt 30 ]; do
            sleep 0.1
            N=$((N + 1))
        done
    fi

    HOT_FAILED=0
    in_init sh "$LIVE_DIR/apply-now.sh" --keep-camera || HOT_FAILED=1
    in_init sh "$LIVE_DIR/post-mount.sh" || HOT_FAILED=1
    if [ "$PROVIDER_WAS_RUNNING" = "1" ]; then
        start "$PROVIDER_SVC" >/dev/null 2>&1 || true
    fi
    [ "$HOT_FAILED" = "0" ] || { echo "hot: bind replay failed (see bind.log / mount.log)" >&2; return 1; }

    in_init sh "$LIVE_DIR/service.sh" || { echo "hot: service.sh staging failed" >&2; return 1; }

    if [ "$FRESH" = "1" ]; then
        echo "hot: applied, but this was a fresh install -- confirm the module scope in LSPosed before opening the camera"
    else
        echo "hot: applied, module active without a reboot"
    fi
}

if HOT_ERR=$(hot_apply 2>&1); then
    ui_print "- $HOT_ERR"
    printf '%s\n' "$HOT_ERR" >> "$MODPATH/install.log"
    printf '%s\n' "$HOT_ERR" >> "$LIVE_DIR/install.log" 2>/dev/null
else
    ui_print "! 热更新失败（模块已安装，重启后生效）：$HOT_ERR"
    printf 'hot-apply failed: %s\n' "$HOT_ERR" >> "$MODPATH/install.log"
    printf 'hot-apply failed: %s\n' "$HOT_ERR" >> "$LIVE_DIR/install.log" 2>/dev/null
fi
