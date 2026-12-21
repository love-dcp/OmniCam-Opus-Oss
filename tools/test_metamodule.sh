#!/usr/bin/env bash
# 元模块兼容层离线测试。只写临时目录，不需要 root、adb 或真机。
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
. "$ROOT/module/metamodule.sh"

PASS=0
fail() {
    echo "FAIL: $*" >&2
    exit 1
}

ok() {
    PASS=$((PASS + 1))
    echo "ok $PASS - $*"
}

assert_eq() {
    [ "$1" = "$2" ] || fail "expected [$2], got [$1]"
}

make_meta() {
    _mm_dir=$1
    _mm_id=$2
    _mm_flag=$3
    mkdir -p "$_mm_dir"
    printf 'id=%s\nname=%s\nmetamodule=%s\n' \
        "$_mm_id" "$_mm_id" "$_mm_flag" > "$_mm_dir/module.prop"
}

MODULES="$TMP/modules"
mkdir -p "$MODULES"
NM="$TMP/nm"
cat > "$NM" <<'EOF'
#!/bin/sh
case "$1" in
    version) exit "${NM_VERSION_RC:-0}" ;;
    v)       exit "${NM_V_RC:-0}" ;;
    rule)
        case "$2" in
            list) cat "${NM_RULES:-/dev/null}" ;;
            add)  printf 'add %s %s\n' "$3" "$4" >> "${NM_ACTIONS:-/dev/null}" ;;
            del)  printf 'del %s\n' "$3" >> "${NM_ACTIONS:-/dev/null}" ;;
        esac
        ;;
    *) exit 1 ;;
esac
EOF
chmod 0755 "$NM"

make_meta "$MODULES/meta-nomount" meta-nomount true
make_meta "$MODULES/mountify" mountify 1
make_meta "$MODULES/meta-hybrid_mount" meta-hybrid_mount true
make_meta "$MODULES/meta-overlayfs" meta-overlayfs 1

OMNICAM_META_LINK="$MODULES/meta-nomount" \
OMNICAM_META_MODULES_DIR="$MODULES" \
OMNICAM_NM_BIN="$NM" \
    metamodule_init "$ROOT/module" "$TMP/state" "$TMP/meta.log"
assert_eq "$OMNICAM_META_KIND" nomount
ok "元模块指针指向 NoMount 时优先于扫描结果"

OMNICAM_META_LINK="$MODULES/mountify" \
OMNICAM_META_MODULES_DIR="$MODULES" \
OMNICAM_NM_BIN="$NM" \
    metamodule_init "$ROOT/module" "$TMP/state" "$TMP/meta.log"
assert_eq "$OMNICAM_META_KIND" mountify
ok "可识别 Mountify"

for SPEC in \
    "$MODULES/meta-hybrid_mount:hybrid" \
    "$MODULES/meta-overlayfs:overlayfs"; do
    DIR=${SPEC%%:*}
    WANT=${SPEC##*:}
    OMNICAM_META_LINK="$DIR" \
    OMNICAM_META_MODULES_DIR="$MODULES" \
    OMNICAM_NM_BIN="$NM" \
        metamodule_init "$ROOT/module" "$TMP/state" "$TMP/meta.log"
    assert_eq "$OMNICAM_META_KIND" "$WANT"
done
ok "可识别 Hybrid Mount 与 OverlayFS"

mkdir -p "$TMP/fallback"
make_meta "$TMP/fallback/meta-overlayfs" meta-overlayfs 1
OMNICAM_META_LINK="$TMP/no-such-link" \
OMNICAM_META_MODULES_DIR="$TMP/fallback" \
OMNICAM_NM_BIN="$NM" \
    metamodule_init "$ROOT/module" "$TMP/state" "$TMP/meta.log"
assert_eq "$OMNICAM_META_KIND" overlayfs
ok "指针缺失或失效时回退扫描 metamodule=1"

mkdir -p "$TMP/disabled"
make_meta "$TMP/disabled/meta-overlayfs" meta-overlayfs "0"
OMNICAM_META_LINK="$TMP/no-such-link" \
OMNICAM_META_MODULES_DIR="$TMP/disabled" \
OMNICAM_NM_BIN="$NM" \
    metamodule_init "$ROOT/module" "$TMP/state" "$TMP/meta.log"
assert_eq "$OMNICAM_META_KIND" unknown
ok "metamodule=0 的普通模块不会被误识别"

OMNICAM_STAGE_MODDIR=/data/adb/modules/ricoh_pop_x9u
assert_eq "$(metamodule_stage_path /odm/etc/camera/a)" \
    /data/adb/modules/ricoh_pop_x9u/system/odm/etc/camera/a
assert_eq "$(metamodule_stage_path /vendor/lib64/a.so)" \
    /data/adb/modules/ricoh_pop_x9u/system/vendor/lib64/a.so
ok "运行期目标可映射到 system/odm 与 system/vendor"

OMNICAM_META_KIND=nomount
STAGE_MOD="$TMP/stage-module"
mkdir -p "$STAGE_MOD"
metamodule_prepare_stage "$STAGE_MOD"
mkdir -p "$STAGE_MOD/system/odm/etc/camera"
printf x > "$STAGE_MOD/system/odm/etc/camera/a"
metamodule_prepare_stage "$STAGE_MOD"
[ ! -e "$STAGE_MOD/system/odm/etc/camera/a" ] || fail "带标记树未清理"
[ -f "$STAGE_MOD/.omnicam-generated-system" ] || fail "清理后未重建标记"
ok "带本模块标记的运行期树可安全重建"

UNMARKED="$TMP/unmarked-module"
mkdir -p "$UNMARKED/system/odm/etc/camera"
printf keep > "$UNMARKED/system/odm/etc/camera/static"
if metamodule_prepare_stage "$UNMARKED" >/dev/null 2>&1; then
    fail "未带标记的非空树不应被接管"
fi
assert_eq "$(cat "$UNMARKED/system/odm/etc/camera/static")" keep
ok "拒绝清理未带本模块标记的静态树"

OMNICAM_META_KIND=nomount
OMNICAM_META_NM_BIN="$NM"
NM_VERSION_RC=1 NM_V_RC=0 metamodule_nomount_ready ||
    fail "仅支持 nm v 的客户端应视为可用"
ok "NoMount 客户端兼容 version 与 v 两种版本命令"

FAKE_BIN="$TMP/bin"
mkdir -p "$FAKE_BIN"
cat > "$FAKE_BIN/ls" <<'EOF'
#!/bin/sh
printf 'u:object_r:vendor_configs_file:s0  %s\n' "${2:-file}"
EOF
chmod 0755 "$FAKE_BIN/ls"
PATH="$FAKE_BIN:$PATH"
metamodule_has_label /x u:object_r:vendor_configs_file:s0 ||
    fail "标签匹配失败"
if metamodule_has_label /x u:object_r:vendor_file:s0; then
    fail "错误标签不应通过"
fi
ok "通过 ls -Z 校验目标 SELinux 类型"

RULE_MOD="$TMP/rule-module"
RULES="$TMP/rules.txt"
ACTIONS="$TMP/actions.txt"
mkdir -p "$RULE_MOD"
: > "$ACTIONS"
cat > "$RULES" <<EOF
/odm/etc/ours -> $RULE_MOD/system/odm/etc/ours (public)
/odm/etc/other -> /data/adb/modules/other/system/odm/etc/other
/odm/etc/uid -> $RULE_MOD/system/odm/etc/uid [UID: 10123]
/odm/etc/scope -> $RULE_MOD/system/odm/etc/scope [SCOPE: 10000-19999]
/odm/etc/deny -> $RULE_MOD/system/odm/etc/deny [DENY: 10123]
/odm/etc/deleted -> $RULE_MOD/system/odm/etc/deleted//deleted (public)
EOF
NM_RULES="$RULES" NM_ACTIONS="$ACTIONS" \
    metamodule_cleanup_own_rules "$RULE_MOD" "$TMP/state"
assert_eq "$(cat "$ACTIONS")" "del /odm/etc/ours
del /odm/etc/deleted"
ok "只删除来源属于本模块的普通 NoMount 规则，包括旧 inode"

: > "$ACTIONS"
cat > "$RULES" <<EOF
/odm/etc/a -> $RULE_MOD/system/odm/etc/a (public)
/odm/etc/b -> $RULE_MOD/system/odm/etc/b [UID: 10123]
/odm/etc/c (whiteout)
EOF
export NM_RULES="$RULES"
SOURCE=$(_omnicam_meta_nomount_rule_source /odm/etc/a)
assert_eq "$SOURCE" "$RULE_MOD/system/odm/etc/a"
if _omnicam_meta_nomount_rule_source /odm/etc/b >/dev/null; then
    fail "带 UID 的规则不应被当作普通自有规则"
fi
if _omnicam_meta_nomount_rule_source /odm/etc/c >/dev/null; then
    fail "whiteout 规则不应被当作普通文件规则"
fi
ok "NoMount 规则解析可区分普通、带作用域与 whiteout 规则"

ONLY_VENDOR="$TMP/only-vendor"
mkdir -p "$ONLY_VENDOR/system/vendor/lib64"
printf v > "$ONLY_VENDOR/system/vendor/lib64/a.so"
RECORD="$TMP/reconciled"
(
    set -eu
    metamodule_ensure_file() {
        printf '%s\n' "$2" >> "$RECORD"
        return 0
    }
    export RECORD
    metamodule_reconcile_stage_tree "$ONLY_VENDOR" "$TMP/state"
)
assert_eq "$(cat "$RECORD")" /vendor/lib64/a.so
ok "仅有 system/vendor 时，reconcile 不会因缺失 system/odm 提前退出"

rm -f "$RECORD"
ONLY_ODM="$TMP/only-odm"
mkdir -p "$ONLY_ODM/system/odm/etc/camera"
printf o > "$ONLY_ODM/system/odm/etc/camera/a"
(
    set -eu
    metamodule_ensure_file() {
        printf '%s\n' "$2" >> "$RECORD"
        return 0
    }
    export RECORD
    metamodule_reconcile_stage_tree "$ONLY_ODM" "$TMP/state"
)
assert_eq "$(cat "$RECORD")" /odm/etc/camera/a
ok "仅有 system/odm 时可正常遍历运行期树"

CLEAN_ROOT="$TMP/clean-root"
CLEAN_STATE="$TMP/clean-state"
mkdir -p "$CLEAN_ROOT/odm/etc" "$CLEAN_ROOT/vendor/lib64" "$CLEAN_ROOT/etc"
mkdir -p "$CLEAN_STATE"
printf good > "$CLEAN_ROOT/odm/etc/owned"
printf changed > "$CLEAN_ROOT/odm/etc/changed"
printf outside > "$CLEAN_ROOT/etc/outside"
printf target > "$CLEAN_ROOT/odm/etc/link-target"
CHECK_SYMLINK=0
if ln -s link-target "$CLEAN_ROOT/odm/etc/link" 2>/dev/null &&
   [ -L "$CLEAN_ROOT/odm/etc/link" ]; then
    CHECK_SYMLINK=1
else
    # Windows 上普通 Git Bash 可能没有创建软链接的权限，甚至会把 ln -s
    # 退化成普通文件。此时不能把“普通文件按指纹删除”误判成符号链接失败。
    rm -f "$CLEAN_ROOT/odm/etc/link"
fi
GOOD_SUM=$(md5sum "$CLEAN_ROOT/odm/etc/owned" | awk 'NR == 1 { print $1 }')
OLD_SUM=$(printf old | md5sum | awk 'NR == 1 { print $1 }')
: > "$CLEAN_STATE/meta-created-targets"
printf '/odm/etc/owned\t%s\n' "$GOOD_SUM" >> "$CLEAN_STATE/meta-created-targets"
printf '/odm/etc/changed\t%s\n' "$OLD_SUM" >> "$CLEAN_STATE/meta-created-targets"
printf '/etc/outside\t%s\n' "$(md5sum "$CLEAN_ROOT/etc/outside" | awk 'NR == 1 { print $1 }')" \
    >> "$CLEAN_STATE/meta-created-targets"
if [ "$CHECK_SYMLINK" = 1 ]; then
    printf '/odm/etc/link\t%s\n' \
        "$(md5sum "$CLEAN_ROOT/odm/etc/link-target" | awk 'NR == 1 { print $1 }')" \
        >> "$CLEAN_STATE/meta-created-targets"
fi
OMNICAM_META_ROOT="$CLEAN_ROOT" OMNICAM_META_KIND=overlayfs \
    metamodule_cleanup_created_targets "$CLEAN_STATE"
[ ! -e "$CLEAN_ROOT/odm/etc/owned" ] || fail "指纹一致的自建目标未删除"
[ -f "$CLEAN_ROOT/odm/etc/changed" ] || fail "指纹变化的自建目标被误删"
[ -f "$CLEAN_ROOT/etc/outside" ] || fail "/odm、/vendor 之外的文件被误删"
if [ "$CHECK_SYMLINK" = 1 ]; then
    [ -L "$CLEAN_ROOT/odm/etc/link" ] || fail "符号链接被误删"
fi
[ ! -e "$CLEAN_STATE/meta-created-targets" ] || fail "处理后的自建目标清单未删除"
ok "仅删除指纹一致且位于受管分区内的自建普通文件"

NOMOUNT_STATE="$TMP/nomount-clean-state"
NOMOUNT_ROOT="$TMP/nomount-clean-root"
EMPTY_RULES="$TMP/empty-rules.txt"
mkdir -p "$NOMOUNT_ROOT/odm/etc"
mkdir -p "$NOMOUNT_STATE"
printf owned > "$NOMOUNT_ROOT/odm/etc/owned"
: > "$EMPTY_RULES"
printf '/odm/etc/owned\t%s\n' \
    "$(md5sum "$NOMOUNT_ROOT/odm/etc/owned" | awk 'NR == 1 { print $1 }')" \
    > "$NOMOUNT_STATE/meta-created-targets"
(
    set -eu
    OMNICAM_META_ROOT="$NOMOUNT_ROOT" \
    OMNICAM_META_KIND=nomount \
    OMNICAM_META_NM_BIN="$NM" \
    NM_RULES="$EMPTY_RULES" \
    NM_ACTIONS="$ACTIONS" \
        metamodule_cleanup_created_targets "$NOMOUNT_STATE"
)
[ ! -e "$NOMOUNT_ROOT/odm/etc/owned" ] ||
    fail "NoMount 规则已移除后仍未能清理自建目标"
[ ! -e "$NOMOUNT_STATE/meta-created-targets" ] ||
    fail "NoMount 自建目标清单未删除"
ok "严格模式下 NoMount 无规则返回码不会中止卸载清理"

for KIND in mountify hybrid overlayfs; do
    OMNICAM_META_KIND="$KIND" OMNICAM_META_NM_BIN=/no/such/nm \
        metamodule_cleanup_own_rules "$RULE_MOD" "$TMP/state" ||
        fail "$KIND 不应要求 NoMount 客户端"
done
if OMNICAM_META_KIND=nomount OMNICAM_META_NM_BIN=/no/such/nm \
    metamodule_cleanup_own_rules "$RULE_MOD" "$TMP/state" >/dev/null 2>&1; then
    fail "NoMount 客户端缺失时不应报告规则清理成功"
fi
ok "四类元模块卸载入口按各自能力分流，NoMount 缺失客户端会明确失败"

UNRESOLVED_STATE="$TMP/unresolved-clean-state"
UNRESOLVED_ROOT="$TMP/unresolved-clean-root"
MISSING_RULES="$TMP/does-not-exist-rules.txt"
mkdir -p "$UNRESOLVED_STATE" "$UNRESOLVED_ROOT/odm/etc"
printf owned > "$UNRESOLVED_ROOT/odm/etc/owned"
printf '/odm/etc/owned\t%s\n' \
    "$(md5sum "$UNRESOLVED_ROOT/odm/etc/owned" | awk 'NR == 1 { print $1 }')" \
    > "$UNRESOLVED_STATE/meta-created-targets"
if OMNICAM_META_ROOT="$UNRESOLVED_ROOT" \
   OMNICAM_META_KIND=nomount \
   OMNICAM_META_NM_BIN="$NM" \
   NM_RULES="$MISSING_RULES" \
   metamodule_cleanup_created_targets "$UNRESOLVED_STATE" >/dev/null 2>&1; then
    fail "规则状态不可读时不应报告自建目标清理成功"
fi
[ -f "$UNRESOLVED_ROOT/odm/etc/owned" ] ||
    fail "规则状态不可读时误删了自建目标"
[ -f "$UNRESOLVED_STATE/meta-created-targets" ] ||
    fail "规则状态不可读时丢失了卸载指纹清单"
ok "清理未确认时保留自建目标与清单，并返回失败供重试"

HYBRID_DIR="$TMP/meta-hybrid"
mkdir -p "$HYBRID_DIR"
cat > "$HYBRID_DIR/hybrid-mount" <<'EOF'
#!/bin/sh
[ "$1 $2 $3" = "runtime unload ricoh_pop_x9u" ] || exit 9
printf '%s\n' "${HM_OUTPUT:-}"
exit "${HM_RC:-0}"
EOF
chmod 0755 "$HYBRID_DIR/hybrid-mount"
OMNICAM_META_KIND=hybrid OMNICAM_META_DIR="$HYBRID_DIR" \
OMNICAM_META_MODULE_ID=ricoh_pop_x9u HM_RC=0 \
HM_OUTPUT='{"ok":true,"generation":7}' \
    metamodule_release_owned_module ricoh_pop_x9u ||
    fail "Hybrid Mount 已存在的 VFS 规则应能热卸载"
OMNICAM_META_KIND=hybrid OMNICAM_META_DIR="$HYBRID_DIR" \
OMNICAM_META_MODULE_ID=ricoh_pop_x9u HM_RC=1 \
HM_OUTPUT='module has no owned active VFS rules' \
    metamodule_release_owned_module ricoh_pop_x9u ||
    fail "未由 Hybrid VFS 接管的模块应按无规则处理"
if OMNICAM_META_KIND=hybrid OMNICAM_META_DIR="$HYBRID_DIR" \
   OMNICAM_META_MODULE_ID=ricoh_pop_x9u HM_RC=1 \
   HM_OUTPUT='module has active Magic/Overlay ownership; reboot required' \
   metamodule_release_owned_module ricoh_pop_x9u >/dev/null 2>&1; then
    fail "Hybrid 的 Magic/Overlay 后端不应假报无重启卸载成功"
fi
ok "Hybrid Mount 按官方 runtime unload 处理，并识别 Overlay/Magic 重启限制"

OVERLAY_DIR="$TMP/meta-overlayfs-test"
mkdir -p "$OVERLAY_DIR/mnt/ricoh_pop_x9u"
cat > "$OVERLAY_DIR/metauninstall.sh" <<'EOF'
#!/bin/sh
[ "$MODULE_ID" = ricoh_pop_x9u ] || exit 9
rm -rf "$(dirname "$0")/mnt/ricoh_pop_x9u"
EOF
chmod 0755 "$OVERLAY_DIR/metauninstall.sh"
OMNICAM_META_KIND=overlayfs OMNICAM_META_DIR="$OVERLAY_DIR" \
    metamodule_release_owned_module ricoh_pop_x9u ||
    fail "OverlayFS 镜像内容清理钩子执行失败"
[ ! -e "$OVERLAY_DIR/mnt/ricoh_pop_x9u" ] ||
    fail "OverlayFS 镜像内容未删除"
ok "OverlayFS 调用 metauninstall.sh 并从内容镜像移除本模块"

echo "全部通过：$PASS 项"
