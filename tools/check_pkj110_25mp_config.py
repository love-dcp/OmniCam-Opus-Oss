import json
import sys
from pathlib import Path


TARGET_MODE = "ALGO_HYBRIDRAW_DAYTIME_2DOL"
EXPECTED_MULTI_COUNT = 46
REQUIRED_QBC_TYPES = (
    "APS_FEATURE_HYBRIDRAW_IZOOM_2EXP_QBC",
    "APS_FEATURE_HYBRIDRAW_2EXP_FULL_QBC",
)

# (描述, payload 目录, singleAlgo 节点数, 是否验证 300 官方调色盘链路)
TREES = (
    ("PKJ110 17.0.1.x", "module/payload_pkj110", 23, False),
    ("PKJ110 17.0.2.300", "module/payload_pkj110_300", 24, True),
)


def fail(message):
    raise SystemExit(f"check_pkj110_25mp_config: {message}")


def load(path):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        fail(f"无法读取或解析 {path}: {exc}")


def algorithm_nodes(document, path):
    try:
        nodes = document["multiAlgo"]["algo"]
    except (KeyError, TypeError):
        fail(f"{path} 缺少 multiAlgo.algo")
    if not isinstance(nodes, list):
        fail(f"{path} 的 multiAlgo.algo 不是数组")
    return nodes


def target_node(nodes, path):
    matches = [node for node in nodes if node.get("mode") == TARGET_MODE]
    if len(matches) != 1:
        fail(f"{path} 中 {TARGET_MODE} 节点数量为 {len(matches)}，应为 1")
    node = matches[0]
    if not isinstance(node.get("condition"), dict):
        fail(f"{path} 的 {TARGET_MODE}.condition 不是对象")
    return node


def count_value(value, needle):
    if value == needle:
        return 1
    if isinstance(value, dict):
        return sum(count_value(item, needle) for item in value.values())
    if isinstance(value, list):
        return sum(count_value(item, needle) for item in value)
    return 0


def validate_tree(repo, label, directory, single_count, check_palette):
    directory = Path(directory)
    config_path = (
        repo / directory
        / "unlock25mp/oplus_camera_preview_decision_config.json"
    )
    reference_path = repo / directory / "pop_decision.json"
    config = load(config_path)
    reference = load(reference_path)

    config_nodes = algorithm_nodes(config, config_path)
    reference_nodes = algorithm_nodes(reference, reference_path)
    if len(config_nodes) != EXPECTED_MULTI_COUNT:
        fail(
            f"{config_path} 包含 {len(config_nodes)} 个算法节点，"
            f"应为 {EXPECTED_MULTI_COUNT}"
        )
    if len(reference_nodes) != EXPECTED_MULTI_COUNT:
        fail(
            f"{reference_path} 包含 {len(reference_nodes)} 个算法节点，"
            f"应为 {EXPECTED_MULTI_COUNT}"
        )
    for document, path in ((config, config_path), (reference, reference_path)):
        single_nodes = document.get("singleAlgo", {}).get("algo")
        if not isinstance(single_nodes, list):
            fail(f"{path} 缺少 singleAlgo.algo")
        if len(single_nodes) != single_count:
            fail(
                f"{path} 包含 {len(single_nodes)} 个 singleAlgo 节点，"
                f"应为 {single_count}"
            )

    config_target = target_node(config_nodes, config_path)
    reference_target = target_node(reference_nodes, reference_path)
    if config_target["condition"] != reference_target["condition"]:
        fail(
            f"{TARGET_MODE}.condition 与原厂 pop_decision.json 不一致；"
            "该节点误删前置门槛会让普通照片前置进入 5 帧 2DOL 链路"
        )

    condition = config_target["condition"]
    for field in ("turboRawNightLimiter", "isSupportHR2Dol"):
        count = count_value(condition, field)
        if count < 2:
            fail(f"{TARGET_MODE}.condition 中 {field} 门槛仅出现 {count} 次，应至少 2 次")

    result_text = json.dumps(
        config_target.get("algoResult"),
        ensure_ascii=False,
        separators=(",", ":"),
    )
    for required in REQUIRED_QBC_TYPES:
        if required not in result_text:
            fail(f"{TARGET_MODE}.algoResult 缺少后摄 25MP 所需的 {required}")

    if check_palette:
        check_palette_chain(reference, reference_path)
        check_palette_chain(config, config_path)
        check_module_nodes(reference, reference_path)
        check_module_nodes(config, config_path)

    return (
        f"{label}: {directory} 回归检查通过："
        f"multiAlgo {EXPECTED_MULTI_COUNT} 个、singleAlgo {single_count} 个节点，"
        f"{TARGET_MODE} 前置门槛与参考配置一致，后摄 QBC 结果保留"
    )


def single_node(document, mode, path):
    nodes = document.get("singleAlgo", {}).get("algo", [])
    matches = [node for node in nodes if node.get("mode") == mode]
    if len(matches) != 1:
        fail(f"{path} 中 singleAlgo {mode} 节点数量为 {len(matches)}，应为 1")
    return matches[0]


def check_palette_chain(document, path):
    palette = single_node(document, "SINGLE_ALGO_COLOR_PALETTE", path)
    if palette.get("condition") != {
        "eq": ["paramsHolder->palette_capture_enable", True]
    }:
        fail(f"{path} 的 SINGLE_ALGO_COLOR_PALETTE 开启条件与 300 原厂不一致")
    deblur = single_node(document, "SINGLE_ALGO_AI_DEBLUR", path)
    if deblur.get("nextMode") != "SINGLE_ALGO_COLOR_PALETTE":
        fail(
            f"{path} 的 SINGLE_ALGO_AI_DEBLUR.nextMode 应为 "
            "SINGLE_ALGO_COLOR_PALETTE"
        )


def check_module_nodes(document, path):
    prerequisites = document.get("multiAlgo", {}).get("prerequisites", [])
    prerequisite_modes = [item.get("mode") for item in prerequisites]
    if "PREREQUISITES_TILT_SHIFT_MFNR" not in prerequisite_modes:
        fail(f"{path} 缺少 PREREQUISITES_TILT_SHIFT_MFNR 前置节点")
    video = [
        item for item in prerequisites if item.get("mode") == "PREREQUISITES_VIDEO"
    ]
    if len(video) != 1 or video[0].get("nextMode") != "PREREQUISITES_TILT_SHIFT_MFNR":
        fail(f"{path} 的 PREREQUISITES_VIDEO 未接入移轴前置节点")

    modes = [node.get("mode") for node in algorithm_nodes(document, path)]
    if "ALGO_HYBRIDRAW_MASTER_MODE" not in modes:
        fail(f"{path} 缺少 ALGO_HYBRIDRAW_MASTER_MODE 节点")


def validate(repo):
    repo = Path(repo).resolve()
    return "\n".join(
        validate_tree(repo, *tree)
        for tree in TREES
    )


def main():
    repo = (
        Path(sys.argv[1]).resolve()
        if len(sys.argv) > 1
        else Path(__file__).resolve().parents[1]
    )
    print(validate(repo))


if __name__ == "__main__":
    main()
