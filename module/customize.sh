#!/system/bin/sh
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
# 临时 Root 热更新（KernelSU / Magisk）。
#
# X8U 是临时 Root、未解锁 BL，硬重启会丢 Root；X9U 虽然已永久 Root，
# 也不需要把普通更新变成硬重启。设备已完整启动时按以下顺序原位生效：
#
#   1. 复制模块到 /data/adb/modules/ricoh_pop_x9u
#   2. 停相机、相册和 vendor.camera-provider
#   3. 在 init 的全局挂载命名空间执行 apply-now.sh
#      （其中完整运行 post-fs-data.sh 与 post-mount.sh 并校验）
#   4. 成功后才运行 service.sh 并恢复 provider
#
# 每一步都只处理本模块拥有的挂载；失败时不会继续启动 provider，也不会
# 把失败说成“重启后即可生效”。X8U 上尤其禁止用硬重启兜底。

LIVE_DIR=/data/adb/modules/ricoh_pop_x9u

if [ -f "$MODPATH/namespace.sh" ]; then
    . "$MODPATH/namespace.sh"
else
    install_failed "模块包缺少 namespace.sh，无法安全执行临时 Root 热更新"
fi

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
    if [ "$HOT_FAILED" = "0" ]; then
        in_init sh "$LIVE_DIR/service.sh" || HOT_FAILED=1
    fi
    if [ "$HOT_FAILED" != "0" ]; then
        echo "hot: 热更新未完成；相机和 provider 保持关闭（见 bind.log / mount.log）" >&2
        return 1
    fi
    if [ "$PROVIDER_WAS_RUNNING" = "1" ]; then
        start "$PROVIDER_SVC" >/dev/null 2>&1 || {
            echo "hot: provider 启动失败；相机保持关闭" >&2
            return 1
        }
    fi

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
    ui_print "! 热更新失败（模块文件已安装，但本次未生效，请保持相机关闭）：$HOT_ERR"
    ui_print "! 临时 Root 设备不要硬重启；查看 bind.log / mount.log 后重试执行按钮"
    printf 'hot-apply failed: %s\n' "$HOT_ERR" >> "$MODPATH/install.log"
    printf 'hot-apply failed: %s\n' "$HOT_ERR" >> "$LIVE_DIR/install.log" 2>/dev/null
fi
