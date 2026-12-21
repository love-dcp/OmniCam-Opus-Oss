#!/system/bin/sh
# =============================================================================
# uninstall_full.sh — OmniCam Opus full cleanup library (module copy)
#
# Ported from OmniCam Muse (module/uninstall_full.sh) and cut down to what Opus
# actually writes. Sourced by uninstall.sh for a genuine module removal. Every
# entry point is idempotent.
#
# What belongs to OmniCam Opus:
#   * KSU module             /data/adb/modules/ricoh_pop_x9u (+ modules_update)
#   * merged bind sources    /data/adb/omnicam_opus, legacy /data/adb/omnicam_muse
#   * settings app           local.jiege.camera (+ its LSPosed prefs)
#   * camera private data    files/{jiege,ricoh_gr,pop_port,mode_limit_watermark,odm/...}
#   * gallery private data   files/{ricoh_gr_styles,watermark_master/*,earth_explorer}
#   * preferences            module keys in the camera/gallery shared_prefs
#   * system properties      persist.omnicam.*
#   * helper process         monopan_helper (+ its copy in /data/local/tmp)
#
# It never touches DCIM, Pictures, Movies, the camera/gallery APKs themselves,
# any user photo/video, or another module's files. In particular /odm/lib64 is
# left mounted: mountify builds ONE overlay per partition directory from every
# module at once, so detaching it takes OPlusHapticsEnhancer (欧加真马达振动增强)
# down with it - see docs/HAPTICS_CONFLICT.md in the Muse tree. Only this
# module's own per-file binds are unmounted here.
# =============================================================================

MODDIR=${MODDIR:-${0%/*}}
if [ -f "$MODDIR/metamodule.sh" ]; then
    . "$MODDIR/metamodule.sh"
fi

CAM_PKG=com.oplus.camera
GAL_PKG=com.coloros.gallery3d
APP_PKG=local.jiege.camera
CAM_DATA=/data/user/0/$CAM_PKG
GAL_DATA=/data/user/0/$GAL_PKG
MODULE_ID=ricoh_pop_x9u
UPDATE_MARKER=/data/adb/.omnicam_opus_update
# Set by uninstall_settings_app when the package is still present afterwards.
APP_STILL_INSTALLED=0

# Module-only preference keys written by the hooks into the camera's shared_prefs.
# `pref_jiege_*` covers presets/watermark slots; `*_jiege_*` covers the per-mode state.
# The remaining names are stock keys whose values the module changes; removing them makes the
# camera fall back to its defaults instead of pointing at a mode that no longer exists.
PREF_PATTERN='name="pref_jiege_|name="[^"]*_jiege_|name="pref_watermark_gr_capture_switch_key"|name="pref_watermark_capture_switch_key"|name="pref_camera_mode_key"|name="pref_ai_master_watermark_photo_style_id"|name="pref_ai_master_watermark_photo_style_id_backup"|name="pref_ai_master_watermark_photo_open_state"|name="pref_ai_master_watermark_mode_limit_style_id"|name="pref_ai_master_watermark_mode_limit_style_id_backup"|name="pref_ai_master_watermark_mode_limit_open_state"|name="pref_watermark_mode_limit_name"'

# Keys service.sh injects into the camera's override_config_data.xml.
OVERRIDE_KEYS="com.oplus.gr.mode.support \
com.oplus.camera.mode.data.db.version \
com.oplus.available.gr.mode.zoomvalues \
com.oplus.gr.mode.marked.zoomvalues \
com.oplus.camera.capture.hdr.cap.mode.value \
com.oplus.camera.preview.hdr.cap.mode.value \
com.oplus.feature.retro.camera.support \
com.oplus.flashlevel.configurable.support \
com.oplus.feature.tilt.shift.photo.support"

say() {
    if type ui_print >/dev/null 2>&1; then
        ui_print "$1"
    else
        echo "$1"
    fi
}

warn() {
    say "! $1"
}

is_mounted() {
    [ -n "$1" ] || return 1
    grep -q " $1 " /proc/self/mounts 2>/dev/null
}

# mountify keeps its workspace on a tmpfs under /mnt/vendor. Never delete there unless the
# mount is provably in-memory: a real partition mount under this path is a red line.
mountify_workspace_is_tmpfs() {
    [ -L /mnt/vendor ] && return 1
    [ -L /mnt/vendor/mountify ] && return 1
    _mnt=$(awk '$2 == "/mnt/vendor/mountify" { print $3; exit }' /proc/self/mounts 2>/dev/null)
    if [ -n "$_mnt" ]; then
        [ "$_mnt" = "tmpfs" ] && return 0
        return 1
    fi
    grep -q " /mnt/vendor tmpfs " /proc/self/mounts 2>/dev/null && return 0
    return 1
}

# Only user data may be removed. The exact roots are rejected as well, so a malformed
# variable can never turn into `safe_rm_rf /data` or `safe_rm_rf /data/adb/modules_update/`.
allowed_data_path() {
    case "$1" in
        /*) ;;
        *) return 1 ;;
    esac
    case "$1" in
        *"/../"*|*/..|*"/./"*|*/.) return 1 ;;
    esac
    _clean_path=$1
    while [ "${_clean_path%/}" != "$_clean_path" ]; do
        _clean_path=${_clean_path%/}
    done
    case "$_clean_path" in
        /data|/data/adb|/data/adb/modules|/data/adb/modules_update|/data/adb/ksu|/data/user|/data/user/0|/data/user_de|/data/user_de/0|/data/misc|/data/local/tmp|/data/app|/data/data|/sdcard|/sdcard/Android|/storage/emulated/0|/mnt/vendor/mountify) return 1 ;;
        /data/*) return 0 ;;
        /sdcard/*)
            _sdcard_real=$(readlink -f /sdcard 2>/dev/null)
            case "$_sdcard_real" in
                /storage/emulated/*) return 0 ;;
                *) return 1 ;;
            esac
            ;;
        /storage/emulated/*) return 0 ;;
        /mnt/vendor/mountify/*) mountify_workspace_is_tmpfs && return 0; return 1 ;;
    esac
    return 1
}

# All removals in this library go through these two helpers. They refuse /odm, /system,
# /vendor, /product, /system_ext, /boot, /metadata, /dev/block and any other non-data path.
safe_rm_rf() {
    _rm_failed=0
    for _path in "$@"; do
        [ -n "$_path" ] || continue
        if allowed_data_path "$_path"; then
            command rm -rf "$_path" 2>/dev/null || _rm_failed=1
        else
            warn "拒绝删除非数据路径：$_path"
            _rm_failed=1
        fi
    done
    return $_rm_failed
}

safe_rm_f() {
    _rm_failed=0
    for _path in "$@"; do
        [ -n "$_path" ] || continue
        if allowed_data_path "$_path"; then
            command rm -f "$_path" 2>/dev/null || _rm_failed=1
        else
            warn "拒绝删除非数据路径：$_path"
            _rm_failed=1
        fi
    done
    return $_rm_failed
}

# Create a marker/scratch file only inside data. A pre-existing symlink is removed first so
# the redirect cannot be pointed at a partition file.
safe_touch_empty() {
    case "$1" in
        *"/../"*|*/..) warn "拒绝写入带 .. 的路径：$1"; return 1 ;;
        /data/user/*|/data/user_de/*|/data/adb/modules/*|/data/adb/modules_update/*|/data/local/tmp/*) ;;
        *) warn "拒绝写入非数据路径：$1"; return 1 ;;
    esac
    _parent=${1%/*}
    [ -L "$_parent" ] && { warn "拒绝写入符号链接目录：$_parent"; return 1; }
    [ -L "$1" ] && command rm -f "$1" 2>/dev/null
    : > "$1" 2>/dev/null
}

app_alive() {
    pidof "$1" >/dev/null 2>&1 && return 0
    ps -A 2>/dev/null | grep -q "[ ]$1$" && return 0
    return 1
}

force_stop_apps() {
    for _pkg in "$CAM_PKG" "$GAL_PKG" "$APP_PKG"; do
        am force-stop "$_pkg" >/dev/null 2>&1 || true
    done
    # am force-stop is asynchronous; wait briefly so no process recreates its files below.
    _i=0
    while [ "$_i" -lt 20 ]; do
        _alive=0
        app_alive "$CAM_PKG" && _alive=1
        app_alive "$GAL_PKG" && _alive=1
        [ "$_alive" -eq 0 ] && break
        sleep 1
        _i=$((_i + 1))
    done
}

# The MonoPan50 grain helper runs from /data/local/tmp and is started by service.sh.
kill_monopan() {
    pkill -f monopan_helper 2>/dev/null
    for _proc in /proc/[0-9]*; do
        [ -r "$_proc/cmdline" ] || continue
        _cmd=$(tr '\0' ' ' < "$_proc/cmdline" 2>/dev/null)
        case "$_cmd" in
            *monopan_helper*)
                _pid=${_proc##*/}
                [ "$_pid" = "$$" ] && continue
                kill "$_pid" 2>/dev/null || kill -9 "$_pid" 2>/dev/null
                ;;
        esac
    done
}

# Kills the root logcat started by the settings app's "开启日志" if it is still recording.
kill_logcat_capture() {
    for _proc in /proc/[0-9]*; do
        [ -r "$_proc/cmdline" ] || continue
        _cmd=$(tr '\0' ' ' < "$_proc/cmdline" 2>/dev/null)
        case "$_cmd" in
            *"logcat -b main,system,crash -f /data/user/0/local.jiege.camera"*)
                _pid=${_proc##*/}
                [ "$_pid" = "$$" ] && continue
                kill "$_pid" 2>/dev/null || kill -9 "$_pid" 2>/dev/null
                ;;
        esac
    done
}

is_ours_source() {
    case "$1" in
        /data/adb/modules/ricoh_pop_x9u|/data/adb/modules/ricoh_pop_x9u/*) return 0 ;;
        /data/adb/modules_update/ricoh_pop_x9u|/data/adb/modules_update/ricoh_pop_x9u/*) return 0 ;;
        /data/adb/omnicam_opus|/data/adb/omnicam_opus/*) return 0 ;;
        /data/adb/omnicam_muse|/data/adb/omnicam_muse/*) return 0 ;;
        /data/adb/ricoh_pop_x9u|/data/adb/ricoh_pop_x9u/*) return 0 ;;
        # mountinfo reports the bind root relative to the /data mount as /adb/...
        /adb/modules/ricoh_pop_x9u|/adb/modules/ricoh_pop_x9u/*) return 0 ;;
        /adb/modules_update/ricoh_pop_x9u|/adb/modules_update/ricoh_pop_x9u/*) return 0 ;;
        /adb/omnicam_opus|/adb/omnicam_opus/*) return 0 ;;
        /adb/omnicam_muse|/adb/omnicam_muse/*) return 0 ;;
        /adb/ricoh_pop_x9u|/adb/ricoh_pop_x9u/*) return 0 ;;
        /data/local/tmp/x8u-*|/data/local/tmp/omnicam-*) return 0 ;;
    esac
    return 1
}

# Unmounts every bind whose source lives in the module or its scratch trees. This catches
# normal boot state as well as the PKJ110 soft-reboot case, where the kernel keeps the old
# mounts while userspace (and the module directory) has been replaced.
#
# /odm/lib64 itself is never a target here: only the module's own per-file binds under it are.
# Detaching the shared overlay would also drop OPlusHapticsEnhancer's vibration library.
unmount_ours() {
    _list="$MODDIR/unmount.list.$$"
    safe_touch_empty "$_list" || _list=/data/local/tmp/omnicam-unmount.$$
    safe_touch_empty "$_list"
    _unmount_failed=0
    while read -r _id _parent _majmin _root _tgt _opts _rest; do
        if is_ours_source "$_root"; then
            printf '%s\n' "$_tgt" >> "$_list"
        fi
    done < /proc/self/mountinfo
    # Keep the /proc/mounts source fallback for kernels that report the bind source there.
    while read -r _src _tgt _rest; do
        if is_ours_source "$_src"; then
            printf '%s\n' "$_tgt" >> "$_list"
        fi
    done < /proc/mounts
    # Deepest/latest mounts first; a directory bind and a file bind can share a target.
    _targets=$(awk '!seen[$0]++ { a[++n] = $0 } END { for (i = n; i >= 1; i--) print a[i] }' "$_list" 2>/dev/null)
    safe_rm_f "$_list"
    for _tgt in $_targets; do
        # Never unmount /odm itself, /odm/lib64, /system, /vendor or anything outside the
        # module's own bind points. umount only changes the mount table; it does not write a
        # partition. The CAF UBSAN fix binds under /vendor/lib64/camera/components.
        case "$_tgt" in
            *"/../"*|*/..) warn "跳过带 .. 的挂载点：$_tgt"; continue ;;
            /odm/lib64|/odm/lib64/) warn "跳过共享覆盖层：$_tgt"; continue ;;
            /odm/*) ;;
            /vendor/lib64/camera/components/*) ;;
            *) warn "跳过非模块挂载：$_tgt"; continue ;;
        esac
        is_mounted "$_tgt" || continue
        _n=0
        while is_mounted "$_tgt" && [ "$_n" -lt 4 ]; do
            umount "$_tgt" >/dev/null 2>&1 || umount -l "$_tgt" >/dev/null 2>&1 || break
            _n=$((_n + 1))
        done
        if is_mounted "$_tgt"; then
            warn "挂载仍存在：$_tgt"
            _unmount_failed=1
        else
            say "  已卸载 $_tgt"
        fi
    done
    [ "$_unmount_failed" = 0 ]
}

# Merged trees are bind sources. Removing them while still mounted would leave empty
# directories behind the mount, so defer to the boot phase when that happens.
remove_merged_trees() {
    for _dir in /data/adb/omnicam_opus /data/adb/omnicam_muse; do
        [ -e "$_dir" ] || continue
        _root_rel=${_dir#/data}
        if grep -qF " $_dir/" /proc/self/mounts 2>/dev/null || \
           grep -qF " $_dir/" /proc/self/mountinfo 2>/dev/null || \
           grep -qF " $_root_rel/" /proc/self/mountinfo 2>/dev/null; then
            warn "$_dir 仍被挂载，保留到重启后清理"
        else
            safe_rm_rf "$_dir" && say "  已删除 $_dir"
        fi
    done
}

# Legacy module ids from earlier installs. The live module directory ($MODDIR) is skipped:
# in the uninstall.sh context KernelSU removes it right after this script returns.
remove_module_dirs() {
    for _id in $MODULE_ID omnicam_opus omnicam-muse omnicam_muse; do
        for _base in /data/adb/modules /data/adb/modules_update; do
            _dir="$_base/$_id"
            [ "$_dir" = "$MODDIR" ] && continue
            [ -e "$_dir" ] || continue
            # If the recursive delete fails halfway, KernelSU still drops the module at the
            # next boot because of this flag.
            [ -d "$_dir" ] && safe_touch_empty "$_dir/remove"
            if safe_rm_rf "$_dir"; then
                say "  已删除 $_dir"
            else
                warn "无法删除 $_dir（已标记为下次启动移除）"
            fi
        done
        # Newer KernelSU keeps per-module key/value configs outside the module directory.
        safe_rm_rf "/data/adb/ksu/module_configs/$_id" 2>/dev/null
    done
}

remove_mountify_workspace() {
    # The workspace is an in-memory tmpfs. If that cannot be proven, leave it alone: never
    # delete from a real partition. Only this module's scratch trees are removed - the other
    # modules' files in the same workspace belong to them.
    if ! mountify_workspace_is_tmpfs; then
        warn "跳过 mountify 工作区：/mnt/vendor 不是 tmpfs"
        return 0
    fi
    for _dir in /mnt/vendor/mountify/*ricoh_pop_x9u* /mnt/vendor/mountify/*omnicam*; do
        [ -e "$_dir" ] && safe_rm_rf "$_dir"
    done
}

# Deletes every persist.omnicam.* property. `resetprop` ships with KernelSU (and Magisk);
# without it the properties cannot be removed cleanly, so report that instead of leaving an
# empty value behind.
clean_props() {
    _keys=$(getprop 2>/dev/null | sed -n 's/^\[\(persist\.omnicam[^]]*\)\].*/\1/p')
    [ -n "$_keys" ] || return 0
    _resetprop=
    for _candidate in /data/adb/ksu/bin/resetprop /data/adb/magisk/resetprop; do
        [ -x "$_candidate" ] && { _resetprop=$_candidate; break; }
    done
    if [ -z "$_resetprop" ]; then
        _resetprop=$(command -v resetprop 2>/dev/null)
    fi
    if [ -z "$_resetprop" ]; then
        warn "未找到 resetprop，以下属性未删除：$_keys"
        return 0
    fi
    for _key in $_keys; do
        "$_resetprop" --delete "$_key" >/dev/null 2>&1 || \
            "$_resetprop" -d "$_key" >/dev/null 2>&1 || \
            warn "属性未删除：$_key"
    done
}

# Rewrites a SharedPreferences XML file without the lines matching an ERE pattern, keeping
# the inode, owner, mode and SELinux label the owning app expects.
strip_pref_file() {
    _file=$1
    _pattern=$2
    # This function rewrites a file in place; only app data may ever be touched.
    case "$_file" in
        *"/../"*|*/..) warn "拒绝改写带 .. 的路径：$_file"; return 0 ;;
        /data/user/*|/data/user_de/*) ;;
        *) warn "拒绝改写非应用数据路径：$_file"; return 0 ;;
    esac
    [ -L "$_file" ] && { warn "拒绝改写符号链接：$_file"; return 0; }
    [ -L "${_file%/*}" ] && { warn "拒绝改写符号链接目录：${_file%/*}"; return 0; }
    [ -f "$_file" ] || return 0
    grep -Eq "$_pattern" "$_file" 2>/dev/null || return 0
    _owner=$(stat -c '%u:%g' "$_file" 2>/dev/null)
    _mode=$(stat -c '%a' "$_file" 2>/dev/null)
    _tmp="${_file}.omnicam-uninstall.$$"
    # Never follow a pre-existing symlink planted at the temp path.
    safe_rm_f "$_tmp"
    grep -Ev "$_pattern" "$_file" > "$_tmp" 2>/dev/null || true
    if grep -q '<map' "$_tmp" 2>/dev/null; then
        cat "$_tmp" > "$_file"
        [ -n "$_owner" ] && chown "$_owner" "$_file" 2>/dev/null
        [ -n "$_mode" ] && chmod "$_mode" "$_file" 2>/dev/null
        restorecon "$_file" >/dev/null 2>&1 || true
    else
        warn "跳过无法识别的偏好文件：$_file"
    fi
    safe_rm_f "$_tmp"
}

strip_config_keys() {
    _file=$1
    shift
    _regex=
    for _key in "$@"; do
        [ -n "$_regex" ] && _regex="$_regex|"
        _regex="${_regex}name=\"$_key\""
    done
    [ -n "$_regex" ] && strip_pref_file "$_file" "$_regex"
}

# Removes, from a directory that may also hold stock files, exactly the paths this module's
# payload put there. $2 is the payload directory inside the module.
#
# The walk is recursive and mirrors each payload path relative to $2. A flat listing of the
# top level is not enough: service.sh stages payload/leica_watermark with `cp -a .`, and that
# tree has NO files at its top level (fonts/ + leica/<id>/), so the old version deleted
# nothing and left all 319 Leica watermark assets behind in the gallery.
purge_payload_names() {
    _dir=$1
    _src=$2
    [ -d "$_dir" ] || return 0
    case "$_src" in
        "$MODDIR"/*) ;;
        *) warn "拒绝按非模块路径清理：$_src"; return 0 ;;
    esac
    [ -d "$_src" ] || return 0
    find "$_src" -type f 2>/dev/null | while read -r _f; do
        _rel=${_f#"$_src"/}
        [ -n "$_rel" ] || continue
        safe_rm_f "$_dir/$_rel"
        # service.sh also writes a P3 copy of every background_*.jpg.
        case "$_rel" in
            */background_*.jpg|background_*.jpg) safe_rm_f "$_dir/${_rel%.jpg}_p3.jpg" ;;
        esac
    done
    # Drop the directories the payload created, children first. rmdir only succeeds on an
    # empty directory, so a shared directory that still holds stock files survives.
    find "$_src" -depth -mindepth 1 -type d 2>/dev/null | while read -r _d; do
        rmdir "$_dir/${_d#"$_src"/}" 2>/dev/null || true
    done
    return 0
}

clean_camera_data() {
    _full=$1
    [ -d "$CAM_DATA" ] || return 0
    safe_rm_rf "$CAM_DATA/files/jiege" \
           "$CAM_DATA/files/ricoh_gr" \
           "$CAM_DATA/files/pop_port" \
           "$CAM_DATA/files/fisheye_lens" \
           "$CAM_DATA/files/fisheye_capture" \
           "$CAM_DATA/files/omnicam" \
           "$CAM_DATA/files/odm/etc/camera/pld_watermark"
    # mode_limit_watermark may also hold stock styles; remove only the realme GR artwork and
    # JSON the module copied in, then drop the directory if nothing else is left.
    _ml="$CAM_DATA/files/mode_limit_watermark"
    if [ -d "$_ml" ]; then
        safe_rm_rf "$_ml"/gr_style_* "$_ml"/realme_gr_* "$_ml"/sketch_* \
               "$_ml"/watermark_camera_realme_gr_* 2>/dev/null
        rmdir "$_ml" 2>/dev/null || true
    fi
    rmdir "$CAM_DATA/files/odm/etc/camera" "$CAM_DATA/files/odm/etc" "$CAM_DATA/files/odm" 2>/dev/null || true
    safe_rm_f "$CAM_DATA/pop_heif.txt"
    safe_rm_rf "$CAM_DATA"/cache/jiege_* "$CAM_DATA"/cache/xpan_live
    if [ "$_full" = full ]; then
        safe_rm_f "$CAM_DATA"/databases/mode_data.db*
    fi
}

# The mode database is rebuilt by the camera from the current feature flags. If a stale one
# still carries the module's GR / POP rows after the module is gone, drop it so the camera
# recreates it with the stock mode list.
reset_mode_db_if_dirty() {
    _db="$CAM_DATA/databases/mode_data.db"
    [ -f "$_db" ] || return 0
    if grep -aq 'tiltShift\|retroCamera' "$_db" 2>/dev/null; then
        safe_rm_f "$_db" "$_db-journal" "$_db-wal" "$_db-shm"
        say "  已重置相机模式数据库"
    fi
}

clean_gallery_data() {
    [ -d "$GAL_DATA" ] || return 0
    # Keep any stock files in these directories; only the names from our payload go.
    _styles="$GAL_DATA/files/ricoh_gr_styles"
    if [ -d "$_styles" ]; then
        safe_rm_rf "$_styles"/gr_style_* "$_styles"/realme_gr_* "$_styles"/sketch_* \
               "$_styles"/watermark_camera_realme_gr_* 2>/dev/null
        purge_payload_names "$_styles" "$MODDIR/payload/watermark_master_styles"
        purge_payload_names "$_styles" "$MODDIR/payload/watermark_drawables"
        rmdir "$_styles" 2>/dev/null || true
    fi
    _wm="$GAL_DATA/files/watermark_master"
    purge_payload_names "$_wm/more_series" "$MODDIR/payload/more_series"
    purge_payload_names "$_wm/phocus/fonts" "$MODDIR/payload/phocus_watermark/fonts"
    purge_payload_names "$_wm/phocus/overlays" "$MODDIR/payload/phocus_watermark/overlays"
    purge_payload_names "$_wm/leica_series" "$MODDIR/payload/leica_series"
    purge_payload_names "$_wm/leica" "$MODDIR/payload/leica_watermark"
    purge_payload_names "$GAL_DATA/files/earth_explorer" "$MODDIR/payload/earth_explorer"
    safe_rm_rf "$GAL_DATA/files/jiege_ipu" "$GAL_DATA/files/jiege"
    safe_rm_rf "$GAL_DATA"/cache/jiege_*
}

clean_prefs() {
    for _base in /data/user/0 /data/user_de/0; do
        for _file in "$_base/$CAM_PKG"/shared_prefs/*.xml "$_base/$CAM_PKG"/shared_prefs/*.xml.bak; do
            strip_pref_file "$_file" "$PREF_PATTERN"
        done
        _file="$_base/$CAM_PKG/shared_prefs/override_config_data.xml"
        # shellcheck disable=SC2086
        strip_config_keys "$_file" $OVERRIDE_KEYS
        # shellcheck disable=SC2086
        [ -f "$_file.bak" ] && strip_config_keys "$_file.bak" $OVERRIDE_KEYS
        for _file in "$_base/$GAL_PKG"/shared_prefs/*.xml "$_base/$GAL_PKG"/shared_prefs/*.xml.bak; do
            strip_pref_file "$_file" "$PREF_PATTERN"
        done
        _file="$_base/$GAL_PKG/shared_prefs/business_featureSwitch_config.xml"
        # service.sh inserts this key as true; removing it restores the stock default (false).
        strip_pref_file "$_file" 'name="business_featureSwitch_is_camera_gr_supported"'
    done
    # The characteristics cache is built from our feature flags; let the camera rebuild it.
    safe_rm_f "$CAM_DATA/shared_prefs/com.oplus.ocs.camera.camera_characteristics_cache.xml"
}

# The settings app carries the LSPosed registration: LSPosed stores the module's APK path in
# its own database, and a `pm uninstall` + reinstall gives the package a new /data/app/<hash>
# path. Measured on PKJ110 (2026-11-04, Muse tree): after a full uninstall + reinstall,
# LSPosed still had the deleted path and loaded no module at all. Nothing in the module can
# repair that without writing LSPosed's SQLite database, so by default a full uninstall keeps
# the APK and only wipes its data; the next reinstall is an in-place update.
# Set OMNICAM_PURGE_APP=1 for a real removal (then LSPosed must be told about the module again).
uninstall_settings_app() {
    APP_STILL_INSTALLED=0
    if ! command -v pm >/dev/null 2>&1; then
        APP_STILL_INSTALLED=1
        warn "找不到 pm，设置应用保持原样：$APP_PKG"
        return 0
    fi
    if ! pm path "$APP_PKG" >/dev/null 2>&1; then
        say "  设置应用未安装，跳过"
        return 0
    fi
    if [ "${OMNICAM_PURGE_APP:-0}" != "1" ]; then
        say "  保留设置应用（保住 LSPosed 登记），只清空它的数据"
        am force-stop "$APP_PKG" >/dev/null 2>&1 || true
        pm clear "$APP_PKG" >/dev/null 2>&1 || warn "清空 $APP_PKG 数据失败"
        APP_STILL_INSTALLED=1
        return 0
    fi
    say "  卸载设置应用 $APP_PKG（OMNICAM_PURGE_APP=1）"
    am force-stop "$APP_PKG" >/dev/null 2>&1 || true
    pm uninstall "$APP_PKG" >/dev/null 2>&1 || \
        pm uninstall --user 0 "$APP_PKG" >/dev/null 2>&1 || true
    if pm path "$APP_PKG" >/dev/null 2>&1; then
        # Do not delete the package directory behind the package manager's back: a half
        # uninstalled app is worse than a retry on the next boot.
        APP_STILL_INSTALLED=1
        warn "设置应用卸载失败，将在重启后再试：$APP_PKG"
        return 0
    fi
    for _dir in "/data/user/0/$APP_PKG" "/data/user_de/0/$APP_PKG" \
                "/data/misc/profiles/cur/0/$APP_PKG" "/data/misc/profiles/ref/$APP_PKG"; do
        safe_rm_rf "$_dir" 2>/dev/null
    done
    for _dir in /data/app/*/"$APP_PKG"-*; do
        [ -e "$_dir" ] && safe_rm_rf "$_dir" 2>/dev/null
    done
}

# LSPosed keeps a new-style module's SharedPreferences under
# /data/misc/<random>/prefs/<package> (or prefs<userId> for non-zero users), not in the app's
# own data dir. Uninstalling the APK normally makes LSPosed delete it via removeModule(), but
# remove the package directory here as well in case that broadcast was missed.
clean_lsposed_module_data() {
    for _dir in /data/misc/*/prefs /data/misc/*/prefs[0-9]*; do
        [ -e "$_dir/$APP_PKG" ] || continue
        safe_rm_rf "$_dir/$APP_PKG" 2>/dev/null && say "  已删除 LSPosed 偏好 $_dir/$APP_PKG"
    done
    for _base in /data/adb/lspd/prefs /data/adb/lsposed/prefs; do
        [ -e "$_base/$APP_PKG" ] && safe_rm_rf "$_base/$APP_PKG" 2>/dev/null
    done
}

# Dumps written by the capture debugging switches; they live inside the camera's external
# data dir, not in DCIM.
clean_external_data() {
    safe_rm_rf "/sdcard/Android/data/$CAM_PKG/files/muse" 2>/dev/null
    safe_rm_rf /sdcard/omnicam-diag-* 2>/dev/null
}

# Scratch files used by the module's repair/diagnostic scripts and the MonoPan helper.
clean_tmp_files() {
    safe_rm_rf /data/local/tmp/monopan \
           /data/local/tmp/omnicam-muse-module.apk \
           /data/local/tmp/omnicam-diag.log \
           /data/local/tmp/x8u-fixcfg \
           /data/local/tmp/x8u-fixlut \
           /data/local/tmp/x8u-repair-backup 2>/dev/null
    safe_rm_f /data/local/tmp/x8u-fix-pop.log \
          /data/local/tmp/x8u-fix-vibrant.log \
          /data/local/tmp/x8u-repair*.log \
          /data/local/tmp/omnicam-*.log \
          /data/local/tmp/omnicam-unmount.* 2>/dev/null
}

# --- module context entry point ---------------------------------------------

cleanup_module_full() {
    CLEANUP_FAILED=0
    say "- 停止相机、相册和设置应用"
    force_stop_apps
    kill_logcat_capture
    kill_monopan

    say "- 卸载模块挂载（不碰共享的 /odm/lib64）"
    if type metamodule_init >/dev/null 2>&1; then
        metamodule_init "$MODDIR" /data/adb/omnicam_opus "$MODDIR/bind.log"
        # NoMount 的规则不在 mountinfo 中。先移除 source 属于本模块的规则，
        # 否则模块目录删掉后，当前会话仍可能把查找重定向到已删除的 inode。
        if ! metamodule_cleanup_own_rules "$MODDIR" /data/adb/omnicam_opus; then
            warn "NoMount 规则未完全清除；保留模块源和状态目录，不能用硬重启兜底"
            CLEANUP_FAILED=1
        fi
    fi
    unmount_ours || true
    # Run a second pass for per-file binds that became visible after the first scan.
    if ! unmount_ours; then
        warn "仍有本模块逐文件挂载；保留模块源和状态目录以便原位重试"
        CLEANUP_FAILED=1
    fi
    RELEASE_OWNED_OK=1
    if type metamodule_release_owned_module >/dev/null 2>&1; then
        if ! metamodule_release_owned_module "$MODULE_ID"; then
            warn "Hybrid Mount 的 Overlay/Magic 后端或 OverlayFS 镜像内容未释放；按上游限制需保留模块源"
            CLEANUP_FAILED=1
            RELEASE_OWNED_OK=0
        fi
    fi
    if [ "$RELEASE_OWNED_OK" = 1 ] &&
       type metamodule_cleanup_created_targets >/dev/null 2>&1; then
        # Hybrid Mount / OverlayFS 上为“原厂不存在”的库临时补进 overlay
        # 上层时，只删除仍与本模块写入指纹一致的副本。必须放在规则移除和
        # 逐文件解绑、Hybrid VFS / OverlayFS 官方释放之后，否则 VFS 映射或
        # 临时 bind 会让真实上层文件被跳过，随后清单却被删掉而永久遗留。
        if ! metamodule_cleanup_created_targets /data/adb/omnicam_opus; then
            warn "元模块自建目标或规则仍未清理；已保留指纹清单，禁止声称卸载完成"
            CLEANUP_FAILED=1
        fi
    fi

    say "- 卸载设置应用"
    uninstall_settings_app
    [ "$APP_STILL_INSTALLED" = "0" ] && clean_lsposed_module_data

    say "- 清理相机数据"
    clean_camera_data full
    reset_mode_db_if_dirty

    say "- 清理相册数据"
    clean_gallery_data

    say "- 恢复相机与相册偏好"
    clean_prefs

    say "- 清理调试产物与系统属性"
    clean_external_data
    clean_tmp_files
    clean_props

    say "- 清理 /data/adb 残留"
    if [ "$CLEANUP_FAILED" = 0 ]; then
        remove_merged_trees
        remove_mountify_workspace
        remove_module_dirs
    else
        warn "挂载或规则清理未完成：保留 /data/adb/omnicam_opus 与模块源，避免留下失效引用"
    fi
    safe_rm_f "$UPDATE_MARKER" 2>/dev/null

    if [ "$CLEANUP_FAILED" = 0 ]; then
        say "- 完成（模块目录由 KernelSU 移除；相机与相册下次启动恢复原厂状态）"
    else
        say "- 卸载未完全生效；请查看 bind.log，在不能硬重启的设备上直接重试执行按钮"
    fi
    return "$CLEANUP_FAILED"
}
