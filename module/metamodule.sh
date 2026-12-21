#!/system/bin/sh
# 元模块兼容公共层。
#
# 支持四类部署方式：
#   mountify      保留本模块逐文件/逐目录 bind；Mountify 不接管这部分。
#   nomount       把本次机型 payload 生成到 system/odm、system/vendor，
#                 由 NoMount 映射；热重放时优先使用 nm rule，失败才按文件回退。
#   hybrid        Hybrid Mount 自己选择 OverlayFS / Magic Mount / VFS；
#                 本层只生成真实文件树，漏挂时按文件回退。
#   overlayfs     OverlayFS MetaModule 接管静态树；运行期生成的项若不在 ext4
#                 镜像中，则由 post-mount 按文件回退，不需要重启或重新刷入。
#
# 重要边界：
#   * 只按 mountinfo 中 source 属于本模块或本模块状态目录的绑定判断归属。
#   * 永远不整体卸载 /odm、/odm/lib64、/vendor、/vendor/lib64。
#   * 生成树只在带本模块标记时清理，不删除打包进模块的静态文件。

OMNICAM_META_KIND=unknown
OMNICAM_META_DIR=
OMNICAM_META_NM_BIN=
OMNICAM_META_MODULE_ID=ricoh_pop_x9u

_omnicam_meta_log() {
    case "${OMNICAM_META_LOG:-/dev/null}" in
        ""|/dev/null) return 0 ;;
    esac
    printf '%s\n' "metamodule: $*" >> "$OMNICAM_META_LOG" 2>/dev/null || true
}

_omnicam_meta_prop() {
    sed -n "s/^$2=//p" "$1" 2>/dev/null | head -n 1 | tr -d '\r'
}

_omnicam_meta_classify() {
    _om_classify_text=$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]')
    case "$_om_classify_text" in
        *mountify*)
            printf '%s\n' mountify
            return 0
            ;;
        *meta-nomount*|nomount|nomount-suite|nomount_suite|maxsteeel*nomount*|*/nomount)
            printf '%s\n' nomount
            return 0
            ;;
        *meta-hybrid_mount*|hybrid_mount|hybrid-mount|hybridmount|*/hybrid_mount)
            printf '%s\n' hybrid
            return 0
            ;;
        *meta-overlayfs*|overlayfs|meta-overlay)
            printf '%s\n' overlayfs
            return 0
            ;;
    esac
    return 1
}

_omnicam_meta_find_nm() {
    _om_nm_candidates="${OMNICAM_NM_BIN:-} $OMNICAM_META_DIR/bin/nm \
        ${OMNICAM_META_MODULES_DIR:-/data/adb/modules}/meta-nomount/bin/nm \
        ${OMNICAM_META_MODULES_DIR:-/data/adb/modules}/nomount/bin/nm \
        /data/adb/ksu/bin/nm /data/adb/ap/bin/nm"
    for _om_nm_candidate in $_om_nm_candidates; do
        [ -n "$_om_nm_candidate" ] || continue
        if [ -x "$_om_nm_candidate" ]; then
            OMNICAM_META_NM_BIN=$_om_nm_candidate
            return 0
        fi
    done
    OMNICAM_META_NM_BIN=
    return 1
}

# 初始化当前元模块环境。
# 参数：模块目录、状态目录、日志路径。环境变量覆盖项只用于离线模拟测试。
metamodule_init() {
    _om_moddir=${1:-${MODDIR:-${0%/*}}}
    _om_state=${2:-/data/adb/omnicam_opus}
    _om_log=${3:-/dev/null}
    OMNICAM_META_MODULE_ID=${OMNICAM_META_MODULE_ID:-ricoh_pop_x9u}
    OMNICAM_META_LOG=$_om_log
    OMNICAM_META_KIND=unknown
    OMNICAM_META_DIR=

    _om_link=${OMNICAM_META_LINK:-/data/adb/metamodule}
    _om_modules=${OMNICAM_META_MODULES_DIR:-/data/adb/modules}
    _om_path=
    if [ -L "$_om_link" ] || [ -e "$_om_link" ]; then
        _om_path=$(readlink -f "$_om_link" 2>/dev/null || true)
        if [ -z "$_om_path" ] && [ -d "$_om_link" ]; then
            _om_path=$_om_link
        fi
    fi

    # 管理器的 /data/adb/metamodule 通常指向活动模块目录。若链接缺失或已失效，
    # 再扫描带 metamodule=1/true 的已启用模块，不能只因目录被改名就失配。
    if [ -z "$_om_path" ] || [ ! -d "$_om_path" ]; then
        for _om_prop in "$_om_modules"/*/module.prop; do
            [ -f "$_om_prop" ] || continue
            _om_mod=${_om_prop%/module.prop}
            [ ! -e "$_om_mod/disable" ] || continue
            [ ! -e "$_om_mod/remove" ] || continue
            _om_mm=$(_omnicam_meta_prop "$_om_prop" metamodule)
            case "$_om_mm" in
                1|true|TRUE|True) ;;
                *) continue ;;
            esac
            _om_id=$(_omnicam_meta_prop "$_om_prop" id)
            _om_name=$(_omnicam_meta_prop "$_om_prop" name)
            if _om_kind=$(_omnicam_meta_classify "$_om_id $_om_name $_om_mod"); then
                _om_path=$_om_mod
                break
            fi
        done
    fi

    if [ -n "$_om_path" ] && [ -d "$_om_path" ]; then
        OMNICAM_META_DIR=$_om_path
        if [ -f "$_om_path/module.prop" ]; then
            _om_id=$(_omnicam_meta_prop "$_om_path/module.prop" id)
            _om_name=$(_omnicam_meta_prop "$_om_path/module.prop" name)
        else
            _om_id=
            _om_name=
        fi
        if _om_kind=$(_omnicam_meta_classify "$_om_id $_om_name $_om_path"); then
            OMNICAM_META_KIND=$_om_kind
        fi
    fi

    _omnicam_meta_find_nm || true
    _omnicam_meta_log "active=$OMNICAM_META_KIND dir=${OMNICAM_META_DIR:-none} nm=${OMNICAM_META_NM_BIN:-none}"
}

metamodule_stage_active() {
    case "$OMNICAM_META_KIND" in
        nomount|hybrid|overlayfs) return 0 ;;
        *) return 1 ;;
    esac
}

metamodule_nomount_ready() {
    [ "$OMNICAM_META_KIND" = nomount ] || return 1
    [ -n "$OMNICAM_META_NM_BIN" ] || return 1
    [ -x "$OMNICAM_META_NM_BIN" ] || return 1
    # NoMount Suite 的 Rust 客户端同时接受 `nm v`；旧版和新版命令名不一致，
    # 两个都探测，避免只因帮助页/命令别名差异就整条 NoMount 路径失效。
    "$OMNICAM_META_NM_BIN" version >/dev/null 2>&1 ||
        "$OMNICAM_META_NM_BIN" v >/dev/null 2>&1
}

metamodule_stage_path() {
    _om_stage_target=$1
    _om_stage_mod=${OMNICAM_STAGE_MODDIR:-${MODDIR:-${0%/*}}}
    case "$_om_stage_target" in
        /odm/*)
            printf '%s/system/odm/%s\n' "$_om_stage_mod" "${_om_stage_target#/odm/}"
            return 0
            ;;
        /vendor/*)
            printf '%s/system/vendor/%s\n' "$_om_stage_mod" "${_om_stage_target#/vendor/}"
            return 0
            ;;
    esac
    return 1
}

# 根据挂载目标计算元模块需要的 SELinux 标签。
metamodule_label_for_path() {
    case "$1" in
        /odm/etc/*)
            printf '%s\n' u:object_r:vendor_configs_file:s0
            ;;
        /odm/lib64/lib*.so)
            printf '%s\n' u:object_r:same_process_hal_file:s0
            ;;
        /odm/lib64/*|/vendor/*)
            printf '%s\n' u:object_r:vendor_file:s0
            ;;
        *)
            printf '%s\n' u:object_r:vendor_file:s0
            ;;
    esac
}

metamodule_has_label() {
    _om_label=$2
    _om_type=${_om_label#u:object_r:}
    _om_type=${_om_type%%:*}
    _om_context=$(ls -dZ "$1" 2>/dev/null | awk 'NR == 1 { print $1 }')
    case "$_om_context" in
        *":${_om_type}:s0") return 0 ;;
        *) return 1 ;;
    esac
}

# 创建或清理本模块的运行期生成树。只有带自身标记时才递归清理，
# 因而不会误删以后可能打包进模块的静态 system/odm 文件。
metamodule_prepare_stage() {
    _om_moddir=${1:-${MODDIR:-${0%/*}}}
    _om_marker="$_om_moddir/.omnicam-generated-system"
    if metamodule_stage_active; then
        if [ -f "$_om_marker" ]; then
            rm -rf "$_om_moddir/system/odm" "$_om_moddir/system/vendor" 2>/dev/null || true
        else
            for _om_generated in "$_om_moddir/system/odm" "$_om_moddir/system/vendor"; do
                if [ -e "$_om_generated" ] && [ -n "$(ls -A "$_om_generated" 2>/dev/null)" ]; then
                    _omnicam_meta_log "refuse to overwrite unmarked tree $_om_generated"
                    return 1
                fi
            done
        fi
        mkdir -p "$_om_moddir/system/odm" "$_om_moddir/system/vendor" || return 1
        : > "$_om_marker" 2>/dev/null || return 1
        OMNICAM_STAGE_MODDIR=$_om_moddir
        return 0
    fi

    # Mountify/未知环境走直绑；若此前切到过受支持元模块，移除本层生成的树，
    # 避免下一次 Mountify 启动误把旧运行期树整目录叠到 /odm。
    if [ -f "$_om_marker" ]; then
        rm -rf "$_om_moddir/system/odm" "$_om_moddir/system/vendor" 2>/dev/null || true
        rmdir "$_om_moddir/system" 2>/dev/null || true
        rm -f "$_om_marker" 2>/dev/null || true
    fi
    OMNICAM_STAGE_MODDIR=
    return 0
}

# 元模块在 post-fs-data 与 post-mount 之间读取 system/odm、system/vendor。
# 因此目录标签必须在 post-fs-data 结束前就准备好：/odm/etc 及其子目录
# 使用 vendor_configs_file，其余目录使用 vendor_file。文件标签由
# _stage_payload_file 按具体目标单独设置，不能被这里的目录处理覆盖。
metamodule_label_stage_tree() {
    _om_label_mod=${1:-${MODDIR:-${0%/*}}}
    metamodule_stage_active || return 0
    for _om_label_root in \
        "$_om_label_mod/system/odm" \
        "$_om_label_mod/system/vendor"; do
        [ -d "$_om_label_root" ] || continue
        chcon u:object_r:vendor_file:s0 "$_om_label_root" 2>/dev/null || true
        find "$_om_label_root" -type d -exec \
            chcon u:object_r:vendor_file:s0 {} + 2>/dev/null || true
    done
    if [ -d "$_om_label_mod/system/odm/etc" ]; then
        chcon -R u:object_r:vendor_configs_file:s0 \
            "$_om_label_mod/system/odm/etc" 2>/dev/null || true
    fi
}

_omnicam_meta_source_is_ours() {
    _om_src=$1
    _om_moddir=$2
    _om_state=$3
    case "$_om_src" in
        "${_om_moddir}"/*|"${_om_moddir}//deleted"|\
        "${_om_state}"/*|"${_om_state}//deleted")
            return 0
            ;;
    esac
    _om_src_data="/data${_om_src}"
    case "$_om_src_data" in
        "${_om_moddir}"/*|"${_om_moddir}//deleted"|\
        "${_om_state}"/*|"${_om_state}//deleted")
            return 0
            ;;
    esac
    return 1
}

# 解除 mountinfo 中明确以本模块或状态目录为 source 的旧绑定。
# 不会按目标名猜测归属，也不会碰共享 /odm/lib64 覆盖层。
metamodule_cleanup_own_mounts() {
    _om_moddir=${1:-${MODDIR:-${0%/*}}}
    _om_state=${2:-/data/adb/omnicam_opus}
    _om_list="$_om_state/meta-own-mounts.$$"
    mkdir -p "$_om_state" 2>/dev/null || return 0
    : > "$_om_list" 2>/dev/null || return 0

    while read -r _om_id _om_parent _om_maj _om_min _om_root _om_tgt _om_opts _om_rest; do
        case "$_om_tgt" in
            /odm|/odm/lib64|/vendor|/vendor/lib64) continue ;;
            /odm/*|/vendor/*) ;;
            *) continue ;;
        esac
        if _omnicam_meta_source_is_ours "$_om_root" "$_om_moddir" "$_om_state"; then
            printf '%s\n' "$_om_tgt" >> "$_om_list"
        fi
    done < /proc/self/mountinfo

    _om_failed=0
    _om_targets=$(awk '!seen[$0]++ { a[++n] = $0 } END { for (i = n; i >= 1; i--) print a[i] }' "$_om_list" 2>/dev/null)
    rm -f "$_om_list" 2>/dev/null || true
    for _om_tgt in $_om_targets; do
        case "$_om_tgt" in
            /odm|/odm/lib64|/vendor|/vendor/lib64|*"/../"*|*/..) continue ;;
            /odm/*|/vendor/*) ;;
            *) continue ;;
        esac
        if umount -l "$_om_tgt" >/dev/null 2>&1; then
            _omnicam_meta_log "detached stale bind $_om_tgt"
        else
            _omnicam_meta_log "failed to detach stale bind $_om_tgt"
            _om_failed=$((_om_failed + 1))
        fi
    done
    [ "$_om_failed" = 0 ]
}

# NoMount 的规则只在当前启动会话有效。热更新或软重放前，只删除规则列表中
# real source 属于本模块的无作用域规则；其他模块或带 UID 范围的规则保持不动。
metamodule_cleanup_own_rules() {
    _om_moddir=${1:-${MODDIR:-${0%/*}}}
    _om_state=${2:-/data/adb/omnicam_opus}
    case "$OMNICAM_META_KIND" in
        nomount) ;;
        *) return 0 ;;
    esac
    if ! metamodule_nomount_ready; then
        _omnicam_meta_log "NoMount client unavailable, cannot prove rules were removed"
        return 1
    fi

    _om_rules=$("$OMNICAM_META_NM_BIN" rule list 2>/dev/null)
    _om_rc=$?
    [ "$_om_rc" = 0 ] || {
        _omnicam_meta_log "rule list unavailable (rc=$_om_rc), cleanup skipped"
        return 1
    }
    _om_targets=$(printf '%s\n' "$_om_rules" | awk \
        -v mod="$_om_moddir" -v modadb="${_om_moddir#/data}" \
        -v state="$_om_state" -v stateadb="${_om_state#/data}" '
        {
            if (index($0, " -> ") == 0) next
            # 只处理无作用域规则；本模块由 nm rule add 创建的就是这种形式。
            if (index($0, " [UID:") || index($0, " [SCOPE:") || index($0, " [DENY:")) next
            target = $0
            sub(/ -> .*/, "", target)
            source = $0
            sub(/^.* -> /, "", source)
            sub(/ \\(public\\)$/, "", source)
            ours = (index(source, mod "/") == 1 ||
                    index(source, modadb "/") == 1 ||
                    index(source, state "/") == 1 ||
                    index(source, stateadb "/") == 1 ||
                    source == mod "//deleted" ||
                    source == modadb "//deleted" ||
                    source == state "//deleted" ||
                    source == stateadb "//deleted")
            if (ours && !seen[target]++) print target
        }')
    _om_rule_failed=0
    for _om_tgt in $_om_targets; do
        if "$OMNICAM_META_NM_BIN" rule del "$_om_tgt" >/dev/null 2>&1; then
            _omnicam_meta_log "removed stale NoMount rule $_om_tgt"
        else
            _omnicam_meta_log "failed to remove NoMount rule $_om_tgt"
            _om_rule_failed=$((_om_rule_failed + 1))
        fi
    done
    [ "$_om_rule_failed" = 0 ]
}

_omnicam_meta_ksud() {
    if [ -n "${OMNICAM_KSUD:-}" ] && [ -x "${OMNICAM_KSUD:-}" ]; then
        printf '%s\n' "$OMNICAM_KSUD"
        return 0
    fi
    for _om_ksud in /data/adb/ksud /data/adb/ksu/bin/ksud; do
        if [ -x "$_om_ksud" ]; then
            printf '%s\n' "$_om_ksud"
            return 0
        fi
    done
    return 1
}

# Hybrid Mount / OverlayFS 会把自身创建的挂载加入 KernelSU 的自动卸载名单。
# 只移除 mountinfo 中真实存在的 /odm 元模块挂载点；这不是 umount，也不会触碰
# 其他分区。NoMount 的 VFS 注入不出现在 mountinfo 中，因此自然跳过。
metamodule_remove_odm_umounts() {
    _om_ksud=$(_omnicam_meta_ksud 2>/dev/null) || return 0
    _om_mounts=$(awk '
        $5 == "/odm" || index($5, "/odm/") == 1 {
            for (i = 7; i <= NF; i++) {
                if ($i == "-") {
                    if ($(i + 1) == "overlay" || $(i + 1) == "tmpfs" ||
                        $(i + 2) == "KSU" || $(i + 2) == "APatch" ||
                        $(i + 2) == "magisk" ||
                        index($4, "/adb/modules/") > 0 ||
                        index($(i + 2), "/loop") > 0) {
                        print $5
                    }
                    break
                }
            }
        }
    ' /proc/self/mountinfo 2>/dev/null | sort -u)
    for _om_mnt in $_om_mounts; do
        "$_om_ksud" umount remove "$_om_mnt" >/dev/null 2>&1 || true
    done
}

_omnicam_meta_detach_own_bind() {
    _om_target=$1
    _om_moddir=$2
    _om_state=$3
    while :; do
        _om_source=$(awk -v tgt="$_om_target" '
            $5 == tgt { source = $4 }
            END { print source }
        ' /proc/self/mountinfo 2>/dev/null | sed -e 's#^/adb/#/data/adb/#' -e 's#\\040# #g')
        case "$_om_source" in
            "")
                return 0
                ;;
            "${_om_moddir}"/*|"${_om_state}"/*)
                if umount -l "$_om_target" >> "${OMNICAM_META_LOG:-/dev/null}" 2>&1; then
                    _omnicam_meta_log "detached own bind $_om_target <- $_om_source"
                    continue
                fi
                # 来源已确认属于本模块，但部分 Hybrid Mount / 临时 Root
                # 会话会拒绝逐个 umount。调用方可以在最上层叠挂当前文件；
                # 返回 3 与“无法确认归属”的 1 区分开。
                return 3
                ;;
            *)
                return 2
                ;;
        esac
    done
}

_omnicam_meta_content_ok() {
    _om_source=$1
    _om_target=$2
    [ -f "$_om_source" ] && [ -f "$_om_target" ] || return 1
    [ "$(stat -c %s "$_om_source" 2>/dev/null)" = "$(stat -c %s "$_om_target" 2>/dev/null)" ] || return 1
    cmp -s "$_om_source" "$_om_target" 2>/dev/null
}

# 输出 NoMount 规则列表中某个目标的普通规则来源。
# 返回 0：找到无作用域规则并输出 source；1：没有该目标的规则；
# 返回 2：目标被带 UID/范围/拒绝规则的规则占用；3：规则列表不可读。
_omnicam_meta_nomount_rule_source() {
    _om_query_target=$1
    metamodule_nomount_ready || return 3
    _om_query_rules=$("$OMNICAM_META_NM_BIN" rule list 2>/dev/null)
    _om_query_rc=$?
    [ "$_om_query_rc" = 0 ] || return 3
    printf '%s\n' "$_om_query_rules" | awk -v wanted="$_om_query_target" '
        function strip_tail(s,    cut) {
            cut = length(s) + 1
            if (match(s, / \[UID:/) && RSTART < cut) cut = RSTART
            if (match(s, / \[SCOPE:/) && RSTART < cut) cut = RSTART
            if (match(s, / \[DENY:/) && RSTART < cut) cut = RSTART
            tail = substr(s, cut)
            if (cut <= length(s)) s = substr(s, 1, cut - 1)
            return s
        }
        function strip_suffixes(s) {
            while (s ~ / \((public|whiteout|virtual dir)\)$/) {
                sub(/ \([^)]*\)$/, "", s)
            }
            return s
        }
        {
            original = $0
            scoped = (index(original, " [UID:") || index(original, " [SCOPE:") ||
                      index(original, " [DENY:"))
            head = strip_tail(original)
            if (index(head, " -> ") == 0) {
                target = strip_suffixes(head)
                if (target == wanted) {
                    found = 2
                    exit 2
                }
                next
            }
            target = head
            sub(/ -> .*/, "", target)
            if (target != wanted) next
            if (scoped) {
                found = 2
                exit 2
            }
            source = head
            sub(/^.* -> /, "", source)
            sub(/ \(public\)$/, "", source)
            print source
            found = 1
            exit 0
        }
        END {
            if (found == 0) exit 1
            if (found == 2) exit 2
        }
    '
}

_omnicam_meta_del_own_rule() {
    _om_del_target=$1
    _om_del_moddir=$2
    _om_del_state=$3
    _om_del_source=$(_omnicam_meta_nomount_rule_source "$_om_del_target")
    _om_del_rc=$?
    [ "$_om_del_rc" = 0 ] || return "$_om_del_rc"
    _omnicam_meta_source_is_ours "$_om_del_source" "$_om_del_moddir" "$_om_del_state" || return 2
    "$OMNICAM_META_NM_BIN" rule del "$_om_del_target" >/dev/null 2>&1
}

# 记录在可写 overlay 上层新建过的目标。卸载时只有在内容仍与本模块写入的
# 指纹一致时才删除，避免把后来恢复的原厂文件或第三方修改误删。
_omnicam_meta_record_created() {
    _om_created_target=$1
    _om_created_state=$2
    _om_created_sum=$(md5sum "$_om_created_target" 2>/dev/null | awk 'NR == 1 { print $1 }')
    [ -n "$_om_created_sum" ] || return 1
    mkdir -p "$_om_created_state" 2>/dev/null || return 1
    printf '%s\t%s\n' "$_om_created_target" "$_om_created_sum" >> \
        "$_om_created_state/meta-created-targets" 2>/dev/null || return 1
}

metamodule_cleanup_created_targets() {
    _om_clean_state=${1:-/data/adb/omnicam_opus}
    _om_clean_manifest="$_om_clean_state/meta-created-targets"
    [ -f "$_om_clean_manifest" ] || return 0
    _om_clean_failed=0
    # 生产环境为空；离线测试可把它指向临时根目录，避免触碰真实 /odm、/vendor。
    _om_clean_root=${OMNICAM_META_ROOT:-}
    case "$_om_clean_root" in
        ""|/*) ;;
        *)
            _omnicam_meta_log "refuse invalid OMNICAM_META_ROOT"
            return 1
            ;;
    esac
    _om_clean_root=${_om_clean_root%/}
    while IFS='	' read -r _om_clean_target _om_clean_sum; do
        case "$_om_clean_target" in
            /odm/*|/vendor/*) ;;
            *) continue ;;
        esac
        case "$_om_clean_target" in
            /odm|/odm/lib64|/odm/lib64/|/vendor|/vendor/lib64|/vendor/lib64/|\
            *"/../"*|*/..)
                continue
                ;;
        esac
        _om_clean_path="${_om_clean_root}${_om_clean_target}"
        [ -f "$_om_clean_path" ] && [ ! -L "$_om_clean_path" ] || continue
        if [ "$OMNICAM_META_KIND" = nomount ]; then
            # NoMount 的 VFS 规则不在 mountinfo 中。只有确认目标当前没有任何
            # 规则时才允许按真实路径删除，否则 rm 可能穿过重定向删到 source。
            if ! metamodule_nomount_ready; then
                _omnicam_meta_log "cannot verify NoMount rules; keeping $_om_clean_target"
                _om_clean_failed=$((_om_clean_failed + 1))
                continue
            fi
            if _omnicam_meta_nomount_rule_source "$_om_clean_target" >/dev/null 2>&1; then
                _omnicam_meta_log "NoMount rule still covers $_om_clean_target; keeping target"
                _om_clean_failed=$((_om_clean_failed + 1))
                continue
            else
                _om_rule_rc=$?
            fi
            # 只有源查询明确返回 1（目标没有规则）才允许删除。返回 2/3
            # 分别是带作用域或不可读，在 set -e 环境下也必须安全跳过。
            if [ "$_om_rule_rc" != 1 ]; then
                _omnicam_meta_log "NoMount rule state is rc=$_om_rule_rc on $_om_clean_target"
                _om_clean_failed=$((_om_clean_failed + 1))
                continue
            fi
        fi
        # 如果目标后来叠了逐文件 bind，rm 会穿过挂载删到 bind source。
        # 卸载流程随后会处理本模块绑定；这里只删除 overlay 上层的真实副本。
        _om_clean_mount_target=$_om_clean_target
        [ -z "$_om_clean_root" ] || _om_clean_mount_target=$_om_clean_path
        _om_clean_bound=$(awk -v tgt="$_om_clean_mount_target" \
            '$5 == tgt { found = 1 } END { print found + 0 }' \
            /proc/self/mountinfo 2>/dev/null)
        if [ "$_om_clean_bound" != 0 ]; then
            _omnicam_meta_log "target is still mounted; keeping $_om_clean_target"
            _om_clean_failed=$((_om_clean_failed + 1))
            continue
        fi
        _om_clean_live=$(md5sum "$_om_clean_path" 2>/dev/null | awk 'NR == 1 { print $1 }')
        if [ -n "$_om_clean_sum" ] && [ "$_om_clean_live" = "$_om_clean_sum" ]; then
            if rm -f "$_om_clean_path" 2>/dev/null; then
                _omnicam_meta_log "removed module-created overlay target $_om_clean_target"
            else
                _omnicam_meta_log "failed to remove module-created overlay target $_om_clean_target"
                _om_clean_failed=$((_om_clean_failed + 1))
            fi
        fi
    done < "$_om_clean_manifest"
    if [ "$_om_clean_failed" != 0 ]; then
        _omnicam_meta_log "kept created-target manifest after $_om_clean_failed unresolved item(s)"
        return 1
    fi
    rm -f "$_om_clean_manifest" 2>/dev/null || true
}

# 让活动元模块撤销本模块自己拥有的运行期状态。
# * Hybrid Mount 只有 VFS 规则支持运行时卸载；Overlay/Magic 后端由上游设计
#   要求在重启时重建，不能为卸载本模块而拆掉其它模块共用的挂载。
# * OverlayFS 提供 metauninstall.sh，用于从它的 ext4 内容镜像删除本模块。
metamodule_release_owned_module() {
    _om_release_id=${1:-$OMNICAM_META_MODULE_ID}
    case "$OMNICAM_META_KIND" in
        hybrid)
            _om_hm=
            for _om_hm_candidate in \
                "$OMNICAM_META_DIR/hybrid-mount" \
                /data/adb/modules/hybrid_mount/hybrid-mount \
                /data/adb/modules/meta-hybrid_mount/hybrid-mount; do
                if [ -x "$_om_hm_candidate" ]; then
                    _om_hm=$_om_hm_candidate
                    break
                fi
            done
            if [ -z "$_om_hm" ]; then
                _omnicam_meta_log "Hybrid Mount runtime CLI not found; cannot prove module unload"
                return 1
            fi
            _om_hm_out=$("$_om_hm" runtime unload "$_om_release_id" 2>&1)
            _om_hm_rc=$?
            if [ "$_om_hm_rc" = 0 ]; then
                _omnicam_meta_log "Hybrid Mount VFS rules unloaded for $_om_release_id"
                return 0
            fi
            case "$_om_hm_out" in
                *"no owned active VFS rules"*)
                    # 模块可能走 ignore、直接 bind，或本就没有生成规则。
                    _omnicam_meta_log "Hybrid Mount reports no owned VFS rules for $_om_release_id"
                    return 0
                    ;;
                *"reboot required"*|*"Magic/Overlay ownership"*)
                    _omnicam_meta_log "Hybrid Mount uses Magic/Overlay for $_om_release_id; upstream requires reboot"
                    return 1
                    ;;
            esac
            _omnicam_meta_log "Hybrid Mount unload failed for $_om_release_id (rc=$_om_hm_rc): $_om_hm_out"
            return 1
            ;;
        overlayfs)
            _om_ov_dir=
            for _om_ov_candidate in \
                "$OMNICAM_META_DIR/mnt/$_om_release_id" \
                /data/adb/metamodule/mnt/"$_om_release_id"; do
                if [ -e "$_om_ov_candidate" ]; then
                    _om_ov_dir=$_om_ov_candidate
                    break
                fi
            done
            # 本模块不打包静态 system/ 树，正常没有内容进入镜像；没有内容时
            # 运行期文件全部由本模块自己的 bind 持有，无需碰共享 overlay。
            [ -n "$_om_ov_dir" ] || return 0
            _om_ov_hook=$OMNICAM_META_DIR/metauninstall.sh
            if [ ! -f "$_om_ov_hook" ]; then
                _omnicam_meta_log "OverlayFS content exists but metauninstall.sh is missing"
                return 1
            fi
            _om_ov_out=$(MODULE_ID="$_om_release_id" sh "$_om_ov_hook" 2>&1)
            _om_ov_rc=$?
            if [ "$_om_ov_rc" != 0 ] || [ -e "$_om_ov_dir" ]; then
                _omnicam_meta_log "OverlayFS content cleanup failed for $_om_release_id (rc=$_om_ov_rc): $_om_ov_out"
                return 1
            fi
            _omnicam_meta_log "OverlayFS image content removed for $_om_release_id"
            return 0
            ;;
        *) return 0 ;;
    esac
}

# 确保一个受支持元模块资源已正确生效。
# NoMount 先尝试 nm rule；规则不可用时再按文件 bind。
# Hybrid Mount / OverlayFS 正常应由元模块命中；仅缺项或标签错时回退 bind。
metamodule_ensure_file() {
    _om_source=$1
    _om_target=$2
    _om_label=$3
    _om_moddir=${4:-${OMNICAM_STAGE_MODDIR:-${MODDIR:-${0%/*}}}}
    _om_state=${5:-/data/adb/omnicam_opus}
    [ -f "$_om_source" ] || return 1

    if _omnicam_meta_content_ok "$_om_source" "$_om_target" &&
       metamodule_has_label "$_om_target" "$_om_label"; then
        return 0
    fi

    chown root:root "$_om_source" 2>/dev/null || true
    chmod 0644 "$_om_source" 2>/dev/null || true
    chcon "$_om_label" "$_om_source" 2>/dev/null || true

    if metamodule_nomount_ready; then
        _om_existing=$(_omnicam_meta_nomount_rule_source "$_om_target")
        _om_existing_rc=$?
        if [ "$_om_existing_rc" = 3 ]; then
            _omnicam_meta_log "nm rule list failed; no blind bind fallback on $_om_target"
            return 1
        fi
        if [ "$_om_existing_rc" = 2 ]; then
            _omnicam_meta_log "foreign or scoped nm rule kept on $_om_target"
            return 1
        fi
        if [ "$_om_existing_rc" = 0 ]; then
            if ! _omnicam_meta_source_is_ours "$_om_existing" "$_om_moddir" "$_om_state"; then
                _omnicam_meta_log "foreign nm rule kept on $_om_target <- $_om_existing"
                return 1
            fi
            # 同一会话的热重放可能留下旧规则。先删本模块自己的规则，
            # 再注册当前文件，避免旧 source 遮蔽新 payload。
            if ! "$OMNICAM_META_NM_BIN" rule del "$_om_target" >> "${OMNICAM_META_LOG:-/dev/null}" 2>&1; then
                _omnicam_meta_log "could not replace stale nm rule on $_om_target"
                return 1
            fi
        fi

        if "$OMNICAM_META_NM_BIN" rule add "$_om_target" "$_om_source" >> "${OMNICAM_META_LOG:-/dev/null}" 2>&1; then
            if _omnicam_meta_content_ok "$_om_source" "$_om_target" &&
               metamodule_has_label "$_om_target" "$_om_label"; then
                _omnicam_meta_log "nm rule ok $_om_target"
                return 0
            fi
            # 命令返回成功不等于内核已立即映射成功。只撤销仍指向本模块的
            # 那条规则，然后才允许逐文件 bind 回退；绝不留下两层同时生效。
            _omnicam_meta_del_own_rule "$_om_target" "$_om_moddir" "$_om_state" >/dev/null 2>&1 || true
            _omnicam_meta_log "nm rule verification failed and rolled back $_om_target"
        fi
    fi

    # 目标在原厂树中不存在时，只有 overlay 上层可写才能继续 bind。
    # 先复制真实文件，绝不覆盖已有原厂文件。
    if [ ! -e "$_om_target" ] && [ -d "${_om_target%/*}" ]; then
        if cp -f "$_om_source" "$_om_target" >> "${OMNICAM_META_LOG:-/dev/null}" 2>&1; then
            chown root:root "$_om_target" 2>/dev/null || true
            chmod 0644 "$_om_target" 2>/dev/null || true
            chcon "$_om_label" "$_om_target" 2>/dev/null || true
            if _omnicam_meta_content_ok "$_om_source" "$_om_target" &&
               metamodule_has_label "$_om_target" "$_om_label"; then
                if _omnicam_meta_record_created "$_om_target" "$_om_state"; then
                    _omnicam_meta_log "created missing overlay target $_om_target"
                    return 0
                fi
                # 记录失败就不能留下卸载脚本不知道的自建文件。
                rm -f "$_om_target" 2>/dev/null || true
                _omnicam_meta_log "created target could not be tracked $_om_target"
            fi
            # 这个文件是本函数刚创建的，校验失败时删掉，避免把错误标签的
            # 临时 upper 文件永久留在 /odm。
            rm -f "$_om_target" 2>/dev/null || true
        fi
    fi

    _omnicam_meta_detach_own_bind "$_om_target" "$_om_moddir" "$_om_state"
    _om_detach_rc=$?
    if [ "$_om_detach_rc" = 2 ]; then
        _omnicam_meta_log "foreign bind kept on $_om_target"
        return 1
    fi
    if [ "$_om_detach_rc" = 3 ]; then
        _omnicam_meta_log "stale own bind undeletable; stacking current file on $_om_target"
    elif [ "$_om_detach_rc" != 0 ]; then
        _omnicam_meta_log "could not inspect stale bind on $_om_target"
        return 1
    fi
    [ -e "$_om_target" ] || return 1
    if ! mount --bind "$_om_source" "$_om_target" >> "${OMNICAM_META_LOG:-/dev/null}" 2>&1; then
        _omnicam_meta_log "bind fallback failed $_om_target"
        return 1
    fi
    if _omnicam_meta_content_ok "$_om_source" "$_om_target" &&
       metamodule_has_label "$_om_target" "$_om_label"; then
        _omnicam_meta_log "bind fallback ok $_om_target"
        return 0
    fi
    umount -l "$_om_target" >/dev/null 2>&1 || true
    _omnicam_meta_log "bind fallback verification failed $_om_target"
    return 1
}

_omnicam_meta_collect_stage_files() {
    _om_collect_moddir=$1
    _om_collect_list=$2
    : > "$_om_collect_list" || return 1
    for _om_collect_part in odm vendor; do
        _om_collect_dir="$_om_collect_moddir/system/$_om_collect_part"
        [ -d "$_om_collect_dir" ] || continue
        find "$_om_collect_dir" -type f 2>>"${OMNICAM_META_LOG:-/dev/null}" >> "$_om_collect_list" || {
            _omnicam_meta_log "stage tree scan failed $_om_collect_dir"
            return 1
        }
    done
}

_omnicam_meta_stage_target() {
    _om_stage_file=$1
    _om_stage_moddir=$2
    case "$_om_stage_file" in
        "$_om_stage_moddir/system/odm/"*)
            printf '%s\n' "/odm/${_om_stage_file#"$_om_stage_moddir/system/odm/"}"
            ;;
        "$_om_stage_moddir/system/vendor/"*)
            printf '%s\n' "/vendor/${_om_stage_file#"$_om_stage_moddir/system/vendor/"}"
            ;;
        *)
            return 1
            ;;
    esac
}

# 校验运行期生成的 system/odm 与 system/vendor 树，逐文件补缺。
metamodule_reconcile_stage_tree() {
    _om_moddir=${1:-${MODDIR:-${0%/*}}}
    _om_state=${2:-/data/adb/omnicam_opus}
    [ -d "$_om_moddir/system/odm" ] || [ -d "$_om_moddir/system/vendor" ] || return 0

    _om_list="$_om_state/meta-stage-files.$$"
    mkdir -p "$_om_state" 2>/dev/null || return 1
    if ! _omnicam_meta_collect_stage_files "$_om_moddir" "$_om_list"; then
        rm -f "$_om_list" 2>/dev/null || true
        return 1
    fi

    _om_failed=0
    while IFS= read -r _om_source; do
        [ -n "$_om_source" ] || continue
        _om_target=$(_omnicam_meta_stage_target "$_om_source" "$_om_moddir") || continue
        _om_label=$(metamodule_label_for_path "$_om_target")
        if ! metamodule_ensure_file "$_om_source" "$_om_target" "$_om_label" "$_om_moddir" "$_om_state"; then
            _omnicam_meta_log "reconcile failed $_om_target"
            _om_failed=$((_om_failed + 1))
        fi
    done < "$_om_list"
    rm -f "$_om_list" 2>/dev/null || true
    [ "$_om_failed" = 0 ]
}

# 只读校验最终目标。apply-now 在所有挂载阶段结束后调用，不能只看脚本返回码。
metamodule_verify_stage_tree() {
    _om_moddir=${1:-${MODDIR:-${0%/*}}}
    _om_state=${2:-/data/adb/omnicam_opus}
    [ -d "$_om_moddir/system/odm" ] || [ -d "$_om_moddir/system/vendor" ] || return 0

    _om_list="$_om_state/meta-verify-files.$$"
    mkdir -p "$_om_state" 2>/dev/null || return 1
    if ! _omnicam_meta_collect_stage_files "$_om_moddir" "$_om_list"; then
        rm -f "$_om_list" 2>/dev/null || true
        return 1
    fi

    _om_failed=0
    while IFS= read -r _om_source; do
        [ -n "$_om_source" ] || continue
        _om_target=$(_omnicam_meta_stage_target "$_om_source" "$_om_moddir") || {
            _om_failed=$((_om_failed + 1))
            continue
        }
        _om_label=$(metamodule_label_for_path "$_om_target")
        if ! _omnicam_meta_content_ok "$_om_source" "$_om_target" ||
           ! metamodule_has_label "$_om_target" "$_om_label"; then
            _omnicam_meta_log "verify failed $_om_target"
            _om_failed=$((_om_failed + 1))
        fi
    done < "$_om_list"
    rm -f "$_om_list" 2>/dev/null || true
    [ "$_om_failed" = 0 ]
}

