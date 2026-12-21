#!/usr/bin/env python3
"""从 PKJ110 ColorOS 17.0.2.300 原厂明文配置生成模块 payload。

300 固件的 libBasicTonePhoto.so 已自带官方调色盘，并新增
SINGLE_ALGO_COLOR_PALETTE 决策节点。因此不能整份复用为旧固件生成的
payload_pkj110，否则会把官方调色盘链路覆盖掉。

本脚本以 300 原厂文件为底，只叠加模块原有的增量：

* oplus_camera_algo_switch_config：
  master 与 aiHighPixel 开启 aps_algo_color_palette，并补入旧模块的
  retroCamera capture / preview 配置块；
* pop_decision.json：
  补入移轴前置节点、大师模式入口、POP/retro BasicTone 条件；
  保留 300 原厂的 SINGLE_ALGO_COLOR_PALETTE 与 AI_DEBLUR 到它的链路；
* unlock25mp/oplus_camera_preview_decision_config.json：
  只替换旧模块已验证的 ALGO_HYBRIDRAW_DAYTIME_2DOL 节点。

camera_unit_config 与 camera_unit_feature_config.protobuf 在两代原厂中
相同；这里复制模块已经完成 string-pool 重映射的版本，不能直接复制
PMA110 或未重映射的原厂文件。
"""

import argparse
import hashlib
import json
import shutil
from pathlib import Path


OLD_PAYLOAD_REL = Path("module/payload_pkj110")
NEW_PAYLOAD_REL = Path("module/payload_pkj110_300")

# 防止拿错固件或其他机型的 decoded 目录生成 payload。
STOCK_SHA256 = {
    "oplus_camera_algo_switch_config":
        "22fa7e78e04e5e395ffee7af9c1bd39f41113b45c3914e85469f6b44840ddb77",
    "oplus_camera_preview_decision_config.json":
        "0694d21573e39fb721cd0fc7ae15d9032dd1d1637d71d648d3d65d2dc578cda1",
}


def fail(message):
    raise SystemExit(f"gen_pkj110_300_payload: {message}")


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_stock(stock):
    for name, expected in STOCK_SHA256.items():
        path = stock / name
        if not path.is_file():
            fail(f"缺少 300 原厂明文配置 {path}")
        actual = sha256(path)
        if actual != expected:
            fail(
                f"{path} 不是已验证的 17.0.2.300 配置："
                f"sha256={actual}，应为 {expected}"
            )


def load_json(path):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        fail(f"无法读取或解析 {path}: {exc}")


def dump_json(path, document):
    text = json.dumps(document, ensure_ascii=False, indent=2, separators=(",", ":"))
    path.write_text(text + "\n", encoding="utf-8", newline="\n")


def find_node(nodes, mode, path):
    matches = [node for node in nodes if node.get("mode") == mode]
    if len(matches) != 1:
        fail(f"{path} 中 {mode} 节点数量为 {len(matches)}，应为 1")
    return matches[0]


def generate_pop_decision(new_stock, old_payload, out_dir):
    old_pop = load_json(old_payload / "pop_decision.json")
    old_unlock = load_json(
        old_payload / "unlock25mp/oplus_camera_preview_decision_config.json"
    )
    document = load_json(new_stock)

    # 移轴：旧模块把 VIDEO 的下一节点插入 TILT_SHIFT_MFNR，再由它回到
    # QUADCFA。只复制这个节点和链接，不覆盖 300 原厂的其它前置节点。
    old_tilt = find_node(
        old_pop["multiAlgo"]["prerequisites"],
        "PREREQUISITES_TILT_SHIFT_MFNR",
        "旧模块",
    )
    new_prereq = document["multiAlgo"]["prerequisites"]
    video = find_node(new_prereq, "PREREQUISITES_VIDEO", "300 原厂")
    if video.get("nextMode") != "PREREQUISITES_QUADCFA":
        fail("300 原厂 PREREQUISITES_VIDEO 的 nextMode 不是 PREREQUISITES_QUADCFA")
    video["nextMode"] = "PREREQUISITES_TILT_SHIFT_MFNR"
    new_prereq.insert(new_prereq.index(video) + 1, old_tilt)

    # 大师入口与 POP/retro BasicTone 条件沿用旧模块已验证增量。
    for section, mode in (
        ("multiAlgo", "ALGO_HYBRIDRAW_MASTER_MODE"),
        ("singleAlgo", "SINGLE_ALGO_BASIC_TONE"),
    ):
        old_node = find_node(old_pop[section]["algo"], mode, "旧模块")
        new_node = find_node(document[section]["algo"], mode, "300 原厂")
        new_node.clear()
        new_node.update(old_node)

    # 300 原厂官方调色盘链路必须原样保留。
    deblur = find_node(
        document["singleAlgo"]["algo"], "SINGLE_ALGO_AI_DEBLUR", "300 原厂"
    )
    if deblur.get("nextMode") != "SINGLE_ALGO_COLOR_PALETTE":
        fail("300 原厂 SINGLE_ALGO_AI_DEBLUR 未指向 SINGLE_ALGO_COLOR_PALETTE")
    palette = find_node(
        document["singleAlgo"]["algo"], "SINGLE_ALGO_COLOR_PALETTE", "300 原厂"
    )
    if palette.get("condition", {}).get("eq") != [
        "paramsHolder->palette_capture_enable",
        True,
    ]:
        fail("300 原厂 SINGLE_ALGO_COLOR_PALETTE 的开启条件发生意外变化")

    dump_json(out_dir / "pop_decision.json", document)

    # 25MP 只改旧模块验证过的节点，其余节点与 300 原厂一致。
    old_target = find_node(
        old_unlock["multiAlgo"]["algo"],
        "ALGO_HYBRIDRAW_DAYTIME_2DOL",
        "旧模块 25MP",
    )
    target = find_node(
        document["multiAlgo"]["algo"], "ALGO_HYBRIDRAW_DAYTIME_2DOL", "300 原厂"
    )
    target.clear()
    target.update(old_target)

    unlock_dir = out_dir / "unlock25mp"
    unlock_dir.mkdir(parents=True, exist_ok=True)
    dump_json(
        unlock_dir / "oplus_camera_preview_decision_config.json", document
    )


def block_bounds(lines, start_index):
    """返回从 startIndex 开始的 JSON 对象的首尾行号（均包含）。"""
    depth = 0
    opened = False
    for index in range(start_index, len(lines)):
        stripped = lines[index].split("//", 1)[0]
        for char in stripped:
            if char == "{":
                depth += 1
                opened = True
            elif char == "}":
                depth -= 1
                if opened and depth == 0:
                    return start_index, index
    fail("未找到 JSON 对象块的结尾")


def mode_marker_indices(lines, mode):
    markers = (
        f'"mode" : "{mode}"',
        f'"mode": "{mode}"',
    )
    return [
        index for index, line in enumerate(lines)
        if any(marker in line for marker in markers)
    ]


def mode_block_range(lines, mode, start=0):
    for index in mode_marker_indices(lines, mode):
        if index < start:
            continue
        block_start = index - 1
        while block_start >= 0 and lines[block_start].strip() != "{":
            block_start -= 1
        if block_start < 0:
            fail(f"无法定位 {mode} 块的起始花括号")
        return block_bounds(lines, block_start)
    fail(f"配置中未找到 {mode} 块")


def extract_mode_block(lines, mode, start=0):
    begin, end = mode_block_range(lines, mode, start)
    return lines[begin : end + 1]


def insert_palette_into_mode(lines, mode, entity_ids):
    begin, end = mode_block_range(lines, mode)
    inserted = set()
    index = begin
    while index <= end and len(inserted) < len(entity_ids):
        stripped = lines[index].strip()
        if stripped.startswith('"id"'):
            try:
                entity_id = int(stripped.split(":", 1)[1].strip().rstrip(","))
            except ValueError:
                index += 1
                continue
            if entity_id in entity_ids and entity_id not in inserted:
                entity_end = index + 1
                while entity_end <= end and '"enable"' not in lines[entity_end]:
                    entity_end += 1
                if entity_end > end:
                    fail(f"{mode} entity {entity_id} 缺少 enable 字段")
                # aps_algo_color_palette 属于该 entity 的算法开关，紧跟 enable。
                # 已经由原厂写入时保持原值，不能重复插入。
                if not any(
                    '"aps_algo_color_palette"' in line
                    for line in lines[index : entity_end + 2]
                ):
                    lines.insert(
                        entity_end + 1,
                        '                    "aps_algo_color_palette" : 1,',
                    )
                    end += 1
                inserted.add(entity_id)
                index = entity_end + 1
                continue
        index += 1
    if inserted != set(entity_ids):
        fail(f"{mode} 缺少 entity {sorted(set(entity_ids) - inserted)}")


def array_bounds(lines, section_name):
    marker = f'"{section_name}"'
    section = next(
        (index for index, line in enumerate(lines) if marker in line), None
    )
    if section is None:
        fail(f"未找到 {section_name}")
    depth = 0
    opened = False
    for index in range(section, len(lines)):
        code = lines[index].split("//", 1)[0]
        for char in code:
            if char == "[":
                depth += 1
                opened = True
            elif char == "]":
                depth -= 1
                if opened and depth == 0:
                    return section, index
    fail(f"未找到 {section_name} 的闭合方括号")


def append_mode_block(target_lines, section_name, block):
    section, close = array_bounds(target_lines, section_name)
    previous = close - 1
    while previous > section and not target_lines[previous].strip():
        previous -= 1
    if not target_lines[previous].rstrip().endswith(","):
        target_lines[previous] = target_lines[previous].rstrip() + ","
    target_lines[close:close] = list(block)


def generate_algo_switch_config(new_stock, old_payload, out_dir):
    stock_text = new_stock.read_text(encoding="utf-8")
    old_lines = (old_payload / "oplus_camera_algo_switch_config").read_text(
        encoding="utf-8"
    ).splitlines()

    lines = stock_text.splitlines()
    # common、portrait 与 night 的官方调色盘条目在 300 原厂已经存在；
    # 只有 master 和 aiHighPixel 仍缺模块所需的开关。
    insert_palette_into_mode(lines, "master", [0, 1])
    insert_palette_into_mode(lines, "aiHighPixel", [0])

    # 旧模块新增的 retroCamera 同时存在于 capture 与 preview 两张表。
    capture_begin, capture_end = mode_block_range(old_lines, "retroCamera")
    capture = old_lines[capture_begin : capture_end + 1]
    preview_begin, preview_end = mode_block_range(
        old_lines, "retroCamera", capture_end + 1
    )
    preview = old_lines[preview_begin : preview_end + 1]

    append_mode_block(lines, "aps_capture_configs", capture)
    append_mode_block(lines, "aps_preview_configs", preview)
    output = "\n".join(lines) + "\n"

    # 保留原厂注释和人可读格式；同时用结构化解析确认结果仍是合法 JSONC。
    # 直接复用 stock_diff 的去注释逻辑，避免误删字符串中的 //。
    from stock_diff import strip_json_comments

    try:
        parsed = json.loads(strip_json_comments(output), strict=False)
    except json.JSONDecodeError as exc:
        fail(f"生成的 oplus_camera_algo_switch_config 不是合法 JSONC: {exc}")
    for section, required_entities in (
        ("aps_capture_configs", {"master": [0, 1], "aiHighPixel": [0]}),
        ("aps_preview_configs", {}),
    ):
        modes = {item.get("mode"): item for item in parsed[section]}
        for mode, ids in required_entities.items():
            entities = {
                item.get("id"): item for item in modes.get(mode, {}).get("entity", [])
            }
            for entity_id in ids:
                if entities.get(entity_id, {}).get("aps_algo_color_palette") != 1:
                    fail(f"{section} {mode} entity {entity_id} 未开启官方调色盘")
        if sum(1 for item in parsed[section] if item.get("mode") == "retroCamera") != 1:
            fail(f"{section} 中 retroCamera 块数量不是 1")

    (out_dir / "oplus_camera_algo_switch_config").write_text(
        output, encoding="utf-8", newline="\n"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "stock_decoded",
        type=Path,
        help="17.0.2.300 解包后的 decoded 目录，包含两个明文配置文件",
    )
    parser.add_argument(
        "--repo", type=Path, default=Path(__file__).resolve().parents[1]
    )
    args = parser.parse_args()

    repo = args.repo.resolve()
    stock = args.stock_decoded.resolve()
    old_payload = repo / OLD_PAYLOAD_REL
    out_dir = repo / NEW_PAYLOAD_REL
    verify_stock(stock)
    out_dir.mkdir(parents=True, exist_ok=True)

    for name in ("camera_unit_config", "camera_unit_feature_config.protobuf"):
        source = old_payload / name
        if not source.is_file():
            fail(f"缺少已重映射的容器文件 {source}")
        shutil.copyfile(source, out_dir / name)

    generate_algo_switch_config(
        stock / "oplus_camera_algo_switch_config", old_payload, out_dir
    )
    generate_pop_decision(
        stock / "oplus_camera_preview_decision_config.json", old_payload, out_dir
    )
    print(f"已生成 {out_dir}")


if __name__ == "__main__":
    main()
