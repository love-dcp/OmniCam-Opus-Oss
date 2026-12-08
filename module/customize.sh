# Settings app and hooks: install the APK this module ships while the module is flashed, so LSPosed
# points at it before the reboot that activates the module. A failed install (e.g. a different
# signing key) is left as it is and logged to install.log; the installed app is never uninstalled.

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
[ -f "$APK" ] || APK=$(ls "$MODPATH"/omnicam-muse-*.apk 2>/dev/null | sort -V | tail -n 1)
STAGED=/data/local/tmp/omnicam-muse-module.apk
HAVE=$(dumpsys package "$PACKAGE" 2>/dev/null | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -n 1)
WANT=$(sed -n 's/^versionCode=//p' "$MODPATH/module.prop")
if [ -n "$APK" ] && cp "$APK" "$STAGED" && chmod 0644 "$STAGED"; then
    RESULT=$(pm install -r -d "$STAGED" 2>&1)
    rm -f "$STAGED"
else
    RESULT="APK missing or not staged"
fi
# Any other settings-app APK here is a leftover from an earlier flash: drop it so the next flash has one candidate.
for OTHER in "$MODPATH"/omnicam-muse-*.apk; do
    [ -f "$OTHER" ] && [ "$OTHER" != "$APK" ] && rm -f "$OTHER"
done
printf 'installed %s -> %s: %s\n' "${HAVE:-none}" "$WANT" "$RESULT" > "$MODPATH/install.log"
ui_print "- Settings app: $RESULT"
