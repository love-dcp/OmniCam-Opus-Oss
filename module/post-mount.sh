#!/system/bin/sh
#
# Library replacement, after the overlay mount and before zygote.
#
# KernelSU runs the stages in this order inside post-fs-data:
#     post-fs-data.sh -> load system.prop -> metamount.sh (mounts every module's system/ tree)
#         -> post-mount.sh
# so this runs after the overlay and can still key on the device.
#
#   PMA110 (Find X9 Ultra) - installs the module's X9U backends over /odm/lib64:
#                            libAlgoInterface.so (POP capture / palette nodes), libmsnativefilter.so
#                            (fisheye, soft focus, light flow), the BasicTone router and its two
#                            X9/X10 backends.
#   PKJ110 (Find X8 Ultra) - keeps X8U's stock algorithm libraries, and swaps only the BasicTone
#                            backend plus the grain-patched libAlgoInterface.so built for this exact
#                            engine (post-fs-data.sh binds it): X8U's libAlgoInterface.so /
#                            libmsnativefilter.so are different
#                            builds with different internal offsets, so the X9U patches cannot be
#                            bound there. X8U's stock libBasicTonePhoto.so carries no palette code
#                            at all -- the capture keeps iPaletteFlag = 0 and the 影调/饱和度 panel
#                            never reaches the JPEG -- so the X10 backend is bound by default
#                            (post-fs-data.sh seeds persist.omnicam.palettebt=1 on a fresh
#                            install). Measured trade-off on PKJ110: master-colour captures keep
#                            meanSat 0.6011 with the X10 backend against 0.0647 stock, i.e. the
#                            master look does not bake in. Set persist.omnicam.palettebt=0 and
#                            re-run apply-now.sh to go back to the stock backend.
set -eu
MODDIR=${0%/*}
STATE_ROOT=/data/adb/omnicam_opus
LOG=$MODDIR/mount.log
: > "$LOG"
log() { echo "$1" >> "$LOG"; }

getprop_safe() {
    getprop "$1" 2>/dev/null
}

. "$MODDIR/pkj_gen.sh"
. "$MODDIR/metamodule.sh"
metamodule_init "$MODDIR" "$STATE_ROOT" "$LOG"
log "metamodule kind=$OMNICAM_META_KIND dir=${OMNICAM_META_DIR:-none} nm=${OMNICAM_META_NM_BIN:-none}"
if [ -e "$MODDIR/disable" ] || [ -e "$MODDIR/remove" ] || [ -e "$MODDIR/skip_mount" ]; then
    log "post-mount skipped (disabled, remove, or skip_mount)"
    exit 0
fi

detect_profile() {
    # Keep this identical to post-fs-data.sh. The model name is NOT in ro.product.device on this
    # platform: PKJ110 reports OP5DD3L1 there, so a device-based probe silently falls through to
    # the ISP fallback. Verified on PKJ110: ro.product.model=PKJ110.
    for P in ro.product.vendor.model ro.product.vendor.name \
             ro.product.model ro.product.name \
             ro.product.odm.model ro.product.odm.name \
             ro.product.bootimage.model \
             ro.build.product \
             ro.build.display.id \
             ro.oplus.version.my_manifest \
             ro.product.vendor.device ro.product.device ro.product.odm.device \
             ro.product.odm.vendor.device ro.vendor.oplus.device; do
        V=$(getprop_safe "$P")
        case "$V" in
            *PKJ110*) log "detect: $P=$V"; echo PKJ110; return ;;
            *PMA110*) log "detect: $P=$V"; echo PMA110; return ;;
        esac
    done
    if [ -f /odm/lib64/camera/com.qti.tuned.lighthousemain.bin ]; then
        log "detect: lighthouse ISP tuning present"
        echo PMA110
    elif [ -f /odm/lib64/camera/com.qti.tuned.zfmain.bin ]; then
        log "detect: zf ISP tuning present"
        echo PKJ110
    else
        log "detect: unknown device, assuming PKJ110 (backends left stock)"
        echo PKJ110
    fi
}

bind_library() {
    NAME=$1
    SOURCE="${2:-$MODDIR/payload/lib64/$NAME}"
    TARGET="/odm/lib64/$NAME"
    if [ ! -f "$SOURCE" ]; then log "lib FAIL $NAME: no source"; return 1; fi
    if [ ! -f "$TARGET" ]; then log "lib FAIL $NAME: target absent"; return 1; fi
    # 只替换本模块旧挂载。其他模块或系统自己的绑定必须保留并让本项失败。
    # 本模块自己的旧 bind 在 Hybrid Mount 下可能拒绝 umount -l（EINVAL），
    # 但允许继续在最上层 bind 当前文件。与第三方占用不同，这种已确认归属
    # 的旧挂载可以安全地用新 mount 覆盖，后续进程会读取新的顶层 inode。
    if detach_module_bind "$TARGET"; then
        :
    else
        DETACH_RC=$?
        if [ "$DETACH_RC" = "1" ]; then
            log "lib note $NAME: stale module bind is undeletable; rebinding current payload on top"
        else
            log "lib FAIL $NAME: foreign bind kept on $TARGET"
            return 1
        fi
    fi
    chown root:root "$SOURCE"
    chmod 0644 "$SOURCE"
    chcon u:object_r:same_process_hal_file:s0 "$SOURCE" 2>>"$LOG" || true
    if mount --bind "$SOURCE" "$TARGET" >> "$LOG" 2>&1; then
        if cmp -s "$SOURCE" "$TARGET" &&
           metamodule_has_label "$TARGET" u:object_r:same_process_hal_file:s0; then
            log "lib bind ok $TARGET ($(stat -c %s "$SOURCE") B)"
        else
            umount -l "$TARGET" >> "$LOG" 2>&1 || true
            log "lib bind verification FAIL $TARGET"
            return 1
        fi
    else
        log "lib bind FAIL $TARGET"
        return 1
    fi
}

detach_if_bound() {
    # post-mount.sh enables errexit.  On a Hybrid Mount / temporary-root session a
    # stale bind owned by this module can reject umount -l with EINVAL, even
    # though mountinfo still names our payload as its source.  This helper is
    # deliberately best-effort: keep the diagnostic, but do not let one
    # undeletable legacy bind skip every later PKJ300 detach and merged-tree
    # bind.  bind_library() below remains fail-closed when it really needs to
    # replace a target because that mount can carry a different renderer.
    DETACH_RC=0
    detach_module_bind "$1" || DETACH_RC=$?
    if [ "$DETACH_RC" = "2" ]; then log "kept foreign bind $1"; fi
    if [ "$DETACH_RC" = "1" ]; then log "failed to detach module bind $1"; fi
    return 0
}

# 返回 0：目标没有绑定或本模块旧绑定已解除；1：本模块挂载解除失败；
# 2：目标当前最上层属于别的模块。只根据 mountinfo 的 source 判断，绝不按目标名
# 猜测归属，也不会把 /odm/lib64 或其他模块的挂载整个卸掉。
detach_module_bind() {
    DETACH_TARGET=$1
    while :; do
        DETACH_SOURCE=$(awk -v tgt="$DETACH_TARGET" '
            $5 == tgt { source = $4 }
            END { print source }
        ' /proc/self/mountinfo 2>/dev/null | sed -e 's#^/adb/#/data/adb/#' -e 's#\\040# #g')
        case "$DETACH_SOURCE" in
            "")
                return 0
                ;;
            "$MODDIR"/*|"$STATE_ROOT"/*)
                if umount -l "$DETACH_TARGET" 2>>"$LOG"; then
                    log "detached stale module bind $DETACH_TARGET <- $DETACH_SOURCE"
                    continue
                fi
                # 旧版热更新后可能留下 source 带 //deleted 的底层 bind。内核在部分
                # 临时 Root / Hybrid Mount 环境下会对它返回 EINVAL，无法单独摘除。
                # 这时继续在新挂载点叠一层当前模块文件；新进程会读取最上层，
                # 绝不能因为底层死挂载删不掉而放弃本次修复。
                case "$DETACH_SOURCE" in
                    *"//deleted")
                        log "kept undeletable deleted module bind $DETACH_TARGET <- $DETACH_SOURCE; rebinding on top"
                        return 0
                        ;;
                esac
                return 1
                ;;
            *)
                return 2
                ;;
        esac
    done
}

# The two own BasicTone backends are plain payload files, bound one at a time. They used to live
# under system/odm/lib64/, which system-mounting installs overlay unconditionally -- on an X8U that
# put X9 backends next to the stock library whether this script wanted them or not. Keeping them in
# payload/lib64 lets the profile branch below decide.
PAYLOAD_LIB="$MODDIR/payload/lib64"

PROFILE=$(detect_profile)
PKJ_GEN=
if [ "$PROFILE" = PKJ110 ]; then
    PKJ_GEN=$(pkj_generation)
fi
log "begin profile=$PROFILE gen=${PKJ_GEN:-n/a}"

if metamodule_stage_active; then
    STAGE_OK=0
    if ! metamodule_reconcile_stage_tree "$MODDIR" "$STATE_ROOT"; then
        STAGE_OK=1
    fi
    metamodule_remove_odm_umounts
    if [ "$STAGE_OK" = 0 ]; then
        log "end profile=$PROFILE metamodule=$OMNICAM_META_KIND stage=ok"
        exit 0
    fi
    log "end profile=$PROFILE metamodule=$OMNICAM_META_KIND stage=failed"
    exit 1
fi

if [ "$PROFILE" = PMA110 ]; then
    # The engine library is the stock one of ROM 17.0.1.200 plus this module's patches, bound
    # whatever library the device has, so camera app and engine always come from the same ROM.
    bind_library libAlgoInterface.so "$MODDIR/payload/algo/libAlgoInterface.so"
    # libmsnativefilter.so: the stock one plus the fisheye / soft-focus / light-flow patches.
    bind_library libmsnativefilter.so "$MODDIR/payload/algo/libmsnativefilter.so"
    # Hybrid Mount creates the two backend paths before this phase.
    bind_library libBasicTonePhotoX9.so "$PAYLOAD_LIB/libBasicTonePhotoX9.so"
    bind_library libBasicTonePhotoX10.so "$PAYLOAD_LIB/libBasicTonePhotoX10.so"
    bind_library libBasicTonePhoto.so "$MODDIR/payload/lib64/libBasicTonePhoto.so"
else
    log "PKJ110: X8U keeps its stock algo libraries (except the grain engine bound by post-fs-data.sh) and BasicTone backend"
    for L in libBasicTonePhoto.so libAlgoInterface.so libmsnativefilter.so; do
        log "  $L = $(stat -c %s "/odm/lib64/$L" 2>/dev/null) B (X8U stock 538400 / 60867488 / 7992584)"
    done
    # 一个会话内热更新时，旧模块的 bind 可能还在。只卸载 mount source
    # 属于本模块的绑定，避免误卸第三方模块或 300 原厂后端。
    # libAlgoInterface.so is not detached here: post-fs-data.sh owns its bind now (the master grain
    # engine, see the [PKJ110] native block there) and it runs before this script, so detaching would
    # throw that bind away. Its own bind_native_file unmounts whatever was there first.
    detach_if_bound /odm/lib64/libmsnativefilter.so
    # POP fish-eye opt-in (persist.omnicam.aura.fisheye=1): mount the patched renderer the X9U
    # build ships (Muse's x8u-fix payload, measured working on PKJ110 -- preview and still both
    # carry the lens). The stock X8U renderer has no fisheye shader at all, so without this mount
    # the tile previews flat. Any other value keeps the stock renderer, as before.
    if [ "$(getprop persist.omnicam.aura.fisheye 2>/dev/null)" = "1" ]; then
        MSNF_PKJ="$MODDIR/payload/algo/libmsnativefilter_pkj110.so"
        bind_library libmsnativefilter.so "$MSNF_PKJ"
        log "PKJ110: fisheye renderer mounted"
    fi

    # 300 原厂 libBasicTonePhoto.so 已带官方调色盘。这里必须保持原厂文件；
    # 即使测试残留 persist.omnicam.palettebt=1，也不能重新绑定 X10。
    if [ "$PKJ_GEN" = "17.0.2.300" ]; then
        detach_if_bound /odm/lib64/libBasicTonePhoto.so
        log "PKJ300: official BasicTone kept stock $(md5sum /odm/lib64/libBasicTonePhoto.so 2>/dev/null | cut -d' ' -f1)"
    # 旧 PKJ110：X8U stock libBasicTonePhoto.so 没有调色盘实现。
    #
    # Palette-backend switch, on by default. X8U stock libBasicTonePhoto.so has no palette code,
    # so the 影调/饱和度 panel renders in preview and the JPEG comes back uncoloured; X10's
    # backend carries BasicTonePaletteProcessNext, which is what bakes the palette in. Its
    # loadLut(CamMode, const char*, bool) is already handled by the gr_basictone hook, but master
    # captures still do not take the look on this backend (see the header). Prop is kept short on
    # purpose (PROP_NAME_MAX is 32 including the NUL).
    elif [ "$(getprop_safe persist.omnicam.palettebt)" = "1" ]; then
        if [ ! -f "$PAYLOAD_LIB/libBasicTonePhotoX10.so" ]; then
            log "PKJ110: palette backend FAIL: X10 payload missing"
            exit 1
        fi
        detach_if_bound /odm/lib64/libBasicTonePhoto.so
        bind_library libBasicTonePhoto.so "$PAYLOAD_LIB/libBasicTonePhotoX10.so"
        log "PKJ110: palette backend X10 bound (gallery palette ON, master-colour capture trade-off)"
    else
        detach_if_bound /odm/lib64/libBasicTonePhoto.so
        log "PKJ110: basic-tone left stock $(md5sum /odm/lib64/libBasicTonePhoto.so 2>/dev/null | cut -d' ' -f1)"
    fi
fi

# Hybrid Mount / OverlayFS 会把实际存在的 /odm 元模块挂载点加入 KernelSU
# 自动卸载名单。只精确移除 mountinfo 中列出的挂载点；NoMount 的 VFS
# 注入不在 mountinfo 中，因此自然跳过。绝不整体 umount /odm/lib64，也不按
# 目标名猜测归属，避免带走其他模块的共享覆盖层。
metamodule_remove_odm_umounts

# OpenGate UI layer, only when post-fs-data.sh inserted its sensor-mode rows (merged/og_ready).
# PMA110 only: the layer is built against X9U's camera.oemlayer.uilayer.so.
if [ "$PROFILE" = PMA110 ] && [ -f "/data/adb/omnicam_opus/merged/og_ready" ]; then
    SOURCE="$MODDIR/payload/og/camera.oemlayer.uilayer.so"
    if [ ! -f "$SOURCE" ] || [ ! -f /odm/lib64/camera.oemlayer.uilayer.so ]; then
        log "OpenGate bind FAIL: source or target missing"
        exit 1
    fi
    chown root:root "$SOURCE"
    chmod 0644 "$SOURCE"
    chcon u:object_r:vendor_file:s0 "$SOURCE"
    if ! detach_module_bind /odm/lib64/camera.oemlayer.uilayer.so; then
        log "OpenGate bind FAIL: foreign bind kept"
        exit 1
    fi
    if ! mount --bind "$SOURCE" /odm/lib64/camera.oemlayer.uilayer.so; then
        log "OpenGate bind FAIL: mount failed"
        exit 1
    fi
    if ! cmp -s "$SOURCE" /odm/lib64/camera.oemlayer.uilayer.so ||
       ! metamodule_has_label /odm/lib64/camera.oemlayer.uilayer.so u:object_r:vendor_file:s0; then
        umount -l /odm/lib64/camera.oemlayer.uilayer.so >> "$LOG" 2>&1 || true
        log "OpenGate bind FAIL: verification failed"
        exit 1
    fi
fi

# ---------------------------------------------------------------------------------------------
# Put back what other modules need under /odm/lib64.
#
# This module no longer has a system/odm/lib64 subtree (its two BasicTone backends live in
# payload/lib64 and are bound one at a time), so it never shadows a stock name and never needs to
# clear that directory. What remains is the opposite risk: if mountify's merged overlay did not
# run, or was lost, third-party libraries are missing outright. Put them back by hand - a per-file
# bind is exactly what the overlay would have produced and survives anything this module does.
restore_foreign_lib64() {
    for SYSDIR in /data/adb/modules/*/system/odm/lib64; do
        [ -d "$SYSDIR" ] || continue
        OTHER=${SYSDIR%/system/odm/lib64}
        [ "$OTHER" = "$MODDIR" ] && continue
        if [ -f "$OTHER/disable" ] || [ -f "$OTHER/remove" ]; then
            log "foreign lib64 skipped (module disabled): ${OTHER##*/}"
            continue
        fi
        for SRC in "$SYSDIR"/*; do
            [ -f "$SRC" ] || continue
            NAME=${SRC##*/}
            TARGET=/odm/lib64/$NAME
            [ -f "$TARGET" ] || continue
            LIVE_MD5=$(md5sum "$TARGET" 2>/dev/null | cut -d' ' -f1)
            SRC_MD5=$(md5sum "$SRC" 2>/dev/null | cut -d' ' -f1)
            if [ -n "$LIVE_MD5" ] && [ "$LIVE_MD5" = "$SRC_MD5" ]; then
                log "foreign lib64 already active: $NAME (${OTHER##*/})"
                continue
            fi
            chown root:root "$SRC"
            chmod 0644 "$SRC"
            # Mirror the label of the stock file being replaced: that context is the one the HAL
            # opening it is known to accept.
            chcon --reference="$TARGET" "$SRC" 2>>"$LOG" \
                || chcon u:object_r:vendor_file:s0 "$SRC" 2>>"$LOG" || true
            if ! detach_module_bind "$TARGET"; then
                log "foreign lib64 kept: $TARGET (${OTHER##*/}) is already bound elsewhere"
                continue
            fi
            if mount --bind "$SRC" "$TARGET" >>"$LOG" 2>&1; then
                log "foreign lib64 restored: $TARGET (${OTHER##*/})"
            else
                log "foreign lib64 bind FAIL: $TARGET (${OTHER##*/})"
            fi
        done
    done
}
restore_foreign_lib64

log "end profile=$PROFILE"
