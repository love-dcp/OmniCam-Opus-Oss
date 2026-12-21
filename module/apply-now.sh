#!/system/bin/sh
# apply-now.sh -- 不重启系统，热重放本模块的启动阶段。
#
# KernelSU 在更新模块时会替换模块目录，但已经建立的 bind/NoMount 规则仍可能
# 指向旧 inode；软重启只重启用户态，也不会再次运行 init 的 post-fs-data。
# 因而临时 Root 设备真正可靠的重载方式是：
#
#   1. 停相机与 vendor.camera-provider
#   2. 重跑 post-fs-data.sh，重建运行期树
#   3. 重跑 post-mount.sh，让 NoMount / Hybrid Mount / OverlayFS 或直接 bind 接管
#   4. 校验最终内容与 SELinux 标签
#
# 用法（root）：
#   sh /data/adb/modules/ricoh_pop_x9u/apply-now.sh
#   sh /data/adb/modules/ricoh_pop_x9u/apply-now.sh --check
#   sh /data/adb/modules/ricoh_pop_x9u/apply-now.sh --keep-camera
#
# 本脚本不执行 reboot、setprop ctl.restart 或 stop/start 全系统服务。X8U
# 的临时 Root 不会因为热更新而丢失；X9U 的永久 Root 也走同一安全流程。
# 直接调用时若当前 Shell 不在 init 挂载命名空间，会先经 namespace.sh 重入。

MODDIR=${0%/*}
STATE_ROOT=/data/adb/omnicam_opus

if [ "$(id -u)" != "0" ]; then
    echo "need root" >&2
    exit 1
fi
if [ ! -f "$MODDIR/namespace.sh" ]; then
    echo "namespace.sh not found next to apply-now.sh ($MODDIR)" >&2
    exit 1
fi
. "$MODDIR/namespace.sh"

# 管理器按钮和安装器已经把命令送入 init 命名空间；手动从普通 Root Shell
# 调用时也做同一保证。先比较真实链接，避免在隔离 Shell 中挂载后误报成功。
_apply_self_ns=$(readlink /proc/self/ns/mnt 2>/dev/null || true)
_apply_init_ns=$(readlink /proc/1/ns/mnt 2>/dev/null || true)
if [ -z "$_apply_self_ns" ] || [ -z "$_apply_init_ns" ] ||
   [ "$_apply_self_ns" != "$_apply_init_ns" ]; then
    in_init sh "$MODDIR/apply-now.sh" "$@"
    exit $?
fi

. "$MODDIR/pkj_gen.sh"
. "$MODDIR/metamodule.sh"
metamodule_init "$MODDIR" "$STATE_ROOT" "$MODDIR/bind.log"

CHECK_ONLY=0
KEEP_CAMERA=0
for ARG in "$@"; do
    case "$ARG" in
        --check)       CHECK_ONLY=1 ;;
        --keep-camera) KEEP_CAMERA=1 ;;
        *) echo "unknown option: $ARG" >&2; exit 2 ;;
    esac
done

if [ ! -f "$MODDIR/post-fs-data.sh" ] || [ ! -f "$MODDIR/post-mount.sh" ]; then
    echo "post-fs-data.sh / post-mount.sh not found next to this script ($MODDIR)" >&2
    exit 1
fi

# 与 post-fs-data.sh、post-mount.sh、service.sh 保持同一探测顺序。
detect_profile() {
    for P in ro.product.vendor.model ro.product.vendor.name \
             ro.product.model ro.product.name \
             ro.product.odm.model ro.product.odm.name \
             ro.product.bootimage.model \
             ro.build.product \
             ro.build.display.id \
             ro.oplus.version.my_manifest \
             ro.product.vendor.device ro.product.device ro.product.odm.device \
             ro.product.odm.vendor.device ro.vendor.oplus.device; do
        V=$(getprop "$P" 2>/dev/null)
        case "$V" in
            *PKJ110*) echo PKJ110; return ;;
            *PMA110*) echo PMA110; return ;;
        esac
    done
    if [ -f /odm/lib64/camera/com.qti.tuned.lighthousemain.bin ]; then
        echo PMA110
    elif [ -f /odm/lib64/camera/com.qti.tuned.zfmain.bin ]; then
        echo PKJ110
    else
        echo PKJ110
    fi
}

pkj_payload_dir() {
    case "$PKJ_GEN" in
        17.0.0) echo "$MODDIR/payload_pkj110" ;;
        17.0.1.201) echo "$MODDIR/payload_pkj110_201" ;;
        *) echo "" ;;
    esac
}

PROFILE=$(detect_profile)
PKJ_GEN=
PKJ_CONFIG="$MODDIR/payload_pkj110"
if [ "$PROFILE" = PKJ110 ]; then
    PKJ_GEN=$(pkj_generation)
    if [ "$PKJ_GEN" = "17.0.2.300" ]; then
        PKJ_CONFIG="$MODDIR/payload_pkj110_300"
    fi
fi

echo "profile=$PROFILE  gen=${PKJ_GEN:-n/a}  module=$MODDIR"
echo "metamodule=$OMNICAM_META_KIND  dir=${OMNICAM_META_DIR:-none}"

# target<TAB>source。这里列的是“条件已满足、本次应最终生效”的文件。
pairs() {
    if [ "$PROFILE" = PMA110 ]; then
        for NAME in camera_unit_config camera_unit_feature_config.protobuf oplus_camera_config \
                    oplus_camera_algo_switch_config oplus_camera_aps_config \
                    oplus_camera_preview_decision_config.json; do
            printf '%s\t%s\n' "/odm/etc/camera/config/$NAME" "$MODDIR/payload/$NAME"
        done
        printf '%s\t%s\n' /odm/etc/audio/audio_policy_volumes.xml \
            "$MODDIR/payload/audio_policy_volumes.xml"
        for NAME in gamma_preview_sdr_conf.json gamma_quick_sdr_conf.json gamma_preview_hdr_conf.json; do
            printf '%s\t%s\n' "/odm/etc/camera/$NAME" "$MODDIR/payload/gamma/$NAME"
        done
        for LENS in main wide tele; do
            printf '%s\t%s\n' "/odm/lib64/camera/com.qti.tuned.lighthouse${LENS}.bin" \
                "$MODDIR/payload/isp/com.qti.tuned.lighthouse${LENS}.bin"
        done
    else
        for NAME in camera_unit_config camera_unit_feature_config.protobuf \
                    oplus_camera_algo_switch_config; do
            printf '%s\t%s\n' "/odm/etc/camera/config/$NAME" "$PKJ_CONFIG/$NAME"
        done
        PKJ=$(pkj_payload_dir)
        if [ -n "$PKJ" ] && [ -f "$PKJ/lib64/com.qti.stats.caflogicaldriver.so" ] &&
           [ ! -e "$MODDIR/disable_caf_ubsan_fix" ]; then
            printf '%s\t%s\n' \
                /vendor/lib64/camera/components/com.qti.stats.caflogicaldriver.so \
                "$PKJ/lib64/com.qti.stats.caflogicaldriver.so"
        fi
        if [ -n "$PKJ" ] && [ -f "$PKJ/etc/oplus_eis_camera.vcfg" ] &&
           [ ! -e "$MODDIR/disable_eis_config" ]; then
            printf '%s\t%s\n' /odm/etc/camera/oplus_eis_camera.vcfg \
                "$PKJ/etc/oplus_eis_camera.vcfg"
        fi
        if [ "$PKJ_GEN" != "17.0.2.300" ] &&
           [ ! -e "$MODDIR/disable_grain_engine" ] &&
           [ -f "$MODDIR/payload/algo/libAlgoInterface_pkj110.so" ]; then
            GRAIN_CUR=$(md5sum /odm/lib64/libAlgoInterface.so 2>/dev/null | cut -d' ' -f1)
            GRAIN_WANT=$(md5sum "$MODDIR/payload/algo/libAlgoInterface_pkj110.so" 2>/dev/null | cut -d' ' -f1)
            case "$GRAIN_CUR" in
                b8c8773381865ee75f1a1f8c9bafb1e6|"$GRAIN_WANT")
                    printf '%s\t%s\n' /odm/lib64/libAlgoInterface.so \
                        "$MODDIR/payload/algo/libAlgoInterface_pkj110.so"
                    ;;
            esac
        fi
        if [ -f "$MODDIR/enable_native_isz" ] && [ -n "$PKJ" ] &&
           [ -f "$PKJ/lib64/libextensionlayer.so" ]; then
            printf '%s\t%s\n' /odm/lib64/libextensionlayer.so \
                "$PKJ/lib64/libextensionlayer.so"
        fi
        if [ "$PKJ_GEN" != "17.0.2.300" ] &&
           [ ! -e "$MODDIR/disable_native_bokeh" ] &&
           [ -f "$MODDIR/payload/lib64/libCaptureBokeh.so" ]; then
            printf '%s\t%s\n' /odm/lib64/libCaptureBokeh.so \
                "$MODDIR/payload/lib64/libCaptureBokeh.so"
        fi
    fi
}

# post-mount.sh 按设备与属性选择的后端库。它们也必须进入最终校验，
# 否则只验证配置会让“配置已更新、库仍读旧 inode”的情况静默通过。
runtime_pairs() {
    if [ "$PROFILE" = PMA110 ]; then
        printf '%s\t%s\n' /odm/lib64/libAlgoInterface.so \
            "$MODDIR/payload/algo/libAlgoInterface.so"
        printf '%s\t%s\n' /odm/lib64/libmsnativefilter.so \
            "$MODDIR/payload/algo/libmsnativefilter.so"
        printf '%s\t%s\n' /odm/lib64/libBasicTonePhotoX9.so \
            "$MODDIR/payload/lib64/libBasicTonePhotoX9.so"
        printf '%s\t%s\n' /odm/lib64/libBasicTonePhotoX10.so \
            "$MODDIR/payload/lib64/libBasicTonePhotoX10.so"
        printf '%s\t%s\n' /odm/lib64/libBasicTonePhoto.so \
            "$MODDIR/payload/lib64/libBasicTonePhoto.so"
        if [ -f "$STATE_ROOT/merged/og_ready" ] &&
           [ -f "$MODDIR/payload/og/camera.oemlayer.uilayer.so" ]; then
            printf '%s\t%s\n' /odm/lib64/camera.oemlayer.uilayer.so \
                "$MODDIR/payload/og/camera.oemlayer.uilayer.so"
        fi
    else
        if [ "$(getprop persist.omnicam.aura.fisheye 2>/dev/null)" = "1" ]; then
            printf '%s\t%s\n' /odm/lib64/libmsnativefilter.so \
                "$MODDIR/payload/algo/libmsnativefilter_pkj110.so"
        fi
        if [ "$PKJ_GEN" != "17.0.2.300" ] &&
           [ "$(getprop persist.omnicam.palettebt 2>/dev/null)" = "1" ]; then
            printf '%s\t%s\n' /odm/lib64/libBasicTonePhoto.so \
                "$MODDIR/payload/lib64/libBasicTonePhotoX10.so"
        fi
    fi
}

expected_pairs() {
    {
        pairs
        runtime_pairs
    } | awk -F '\t' 'NF == 2 && !seen[$1]++ { print }'
}

# mountinfo 第 4 字段是绑定源文件系统内部的根路径。设备上的 /data 挂载
# 会在该字段显示成 /adb/...，这里恢复为真实 /data/adb/...。
bind_source() {
    awk -v tgt="$1" '
        $5 == tgt { source = $4 }
        END { print source }
    ' /proc/self/mountinfo 2>/dev/null \
        | sed -e 's#^/adb/#/data/adb/#' -e 's#\\040# #g'
}

report() {
    echo ""
    echo "== current payload state =="
    while IFS='	' read -r T S; do
        [ -n "$T" ] || continue
        B=$(bind_source "$T")
        LABEL=$(metamodule_label_for_path "$T")
        if [ -f "$S" ] && cmp -s "$S" "$T" &&
           metamodule_has_label "$T" "$LABEL"; then
            if metamodule_stage_active; then
                V="module($OMNICAM_META_KIND)"
                B="元模块已提供相同内容"
            else
                V=module-bind
            fi
        else
            case "$B" in
                */modules/*|*/omnicam_opus/*) V=module-stale ;;
                "")                           V=stock ;;
                *)                            V=other ;;
            esac
        fi
        echo "$V   $T"
        echo "       <- ${B:-（未挂载，读原厂）}"
    done <<EOF
$(expected_pairs)
EOF
    if [ "$PROFILE" = PKJ110 ]; then
        B=$(bind_source /odm/lib64/libBasicTonePhoto.so)
        echo ""
        echo "palette backend: gen=$PKJ_GEN palettebt=$(getprop persist.omnicam.palettebt 2>/dev/null | sed 's/^$/unset/')  $([ -n "$B" ] && echo bound || echo stock)"
        echo "       <- ${B:-（未挂载，读原厂）}"
    fi
}

if [ "$CHECK_ONLY" = "1" ]; then
    report
    echo ""
    echo "check-only: nothing changed"
    exit 0
fi

# 绑定切换时，每个目标会短暂回落到下层原厂文件。先停相机和 provider，
# 避免任何进程在切换窗口读到半更新状态。
PROVIDER_SVC=vendor.camera-provider
PROVIDER_PROC=vendor.qti.camera.provider-service_64
STOPPED=0
if [ "$KEEP_CAMERA" = "0" ]; then
    echo "== stopping camera =="
    am force-stop com.oplus.camera >/dev/null 2>&1 || true
    if [ "$(getprop init.svc.$PROVIDER_SVC 2>/dev/null)" = "running" ]; then
        stop "$PROVIDER_SVC" >/dev/null 2>&1 && STOPPED=1 &&
            echo "  $PROVIDER_SVC stopped"
        N=0
        while [ -n "$(pidof "$PROVIDER_PROC" 2>/dev/null)" ] && [ "$N" -lt 30 ]; do
            sleep 0.1
            N=$((N + 1))
        done
    fi
fi

APPLY_FAILED=0
echo ""
echo "== replaying post-fs-data.sh =="
if sh "$MODDIR/post-fs-data.sh"; then
    echo "  ok"
else
    echo "  FAILED (exit $?)" >&2
    APPLY_FAILED=1
fi
[ -f "$MODDIR/bind.log" ] && tail -12 "$MODDIR/bind.log"

# post-fs-data 只负责生成运行期树与直接绑定。NoMount 规则、Hybrid Mount /
# OverlayFS 的漏挂检查、PMA110 与 PKJ110 的最终后端库选择都在 post-mount。
# 以前这里只重放 post-fs-data，导致热更新在半路停止；现在无论哪种部署方式，
# 都在同一全局挂载命名空间里完整走完两个阶段。
if [ "$APPLY_FAILED" = "0" ]; then
    echo ""
    echo "== replaying post-mount.sh =="
    if sh "$MODDIR/post-mount.sh"; then
        echo "  ok"
    else
        echo "  FAILED (exit $?)" >&2
        APPLY_FAILED=1
    fi
    [ -f "$MODDIR/mount.log" ] && tail -12 "$MODDIR/mount.log"
else
    echo "  post-mount skipped because post-fs-data failed; camera remains closed" >&2
fi

report

echo ""
echo "== final verification =="
BAD=0
while IFS='	' read -r T S; do
    [ -n "$T" ] || continue
    LABEL=$(metamodule_label_for_path "$T")
    LIVE=$(md5sum "$T" 2>/dev/null | cut -d' ' -f1)
    WANT=$(md5sum "$S" 2>/dev/null | cut -d' ' -f1)
    if [ -z "$WANT" ]; then
        echo "MISSING ${T##*/} (payload missing: $S)" >&2
        BAD=1
    elif [ "$LIVE" = "$WANT" ] && metamodule_has_label "$T" "$LABEL"; then
        echo "ok    ${T##*/}"
    else
        echo "STALE ${T##*/}  live=${LIVE:-none} payload=${WANT:-none} label=$LABEL"
        BAD=1
    fi
done <<EOF
$(expected_pairs)
EOF

if metamodule_stage_active; then
    if ! metamodule_verify_stage_tree "$MODDIR" "$STATE_ROOT"; then
        echo "STALE generated runtime tree; see bind.log / mount.log" >&2
        BAD=1
    fi
fi

# PKJ300 的 BasicTone 必须保持官方版本。命中 here 时既不能有本模块旧规则，
# 也不能有其它模块遮蔽；指纹不一致就保持相机关闭并明确报错。
if [ "$PROFILE" = PKJ110 ] && [ "$PKJ_GEN" = "17.0.2.300" ]; then
    LIVE=$(md5sum /odm/lib64/libBasicTonePhoto.so 2>/dev/null | cut -d' ' -f1)
    if [ "$LIVE" = "5cc5469c639d266df62ce8f5469a1c5a" ]; then
        echo "ok    PKJ300 official BasicTone"
    else
        echo "STALE PKJ300 official BasicTone (live=${LIVE:-none})" >&2
        BAD=1
    fi
fi

if [ "$APPLY_FAILED" != "0" ] || [ "$BAD" != "0" ]; then
    echo "" >&2
    echo "apply-now: 热重放未完整生效，请保持相机关闭并检查 bind.log / mount.log" >&2
    exit 1
fi

if [ "$STOPPED" = "1" ]; then
    if ! start "$PROVIDER_SVC" >/dev/null 2>&1; then
        echo "apply-now: failed to restart $PROVIDER_SVC; keep the camera closed" >&2
        exit 1
    fi
    echo ""
    echo "  $PROVIDER_SVC started"
fi

echo ""
echo "done. open the camera when ready: monkey -p com.oplus.camera -c android.intent.category.LAUNCHER 1"
