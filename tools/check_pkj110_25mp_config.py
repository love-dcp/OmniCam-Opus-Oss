import json
import sys
from pathlib import Path


CONFIG = Path(
    "module/payload_pkj110/unlock25mp/"
    "oplus_camera_preview_decision_config.json"
)
REFERENCE = Path("module/payload_pkj110/pop_decision.json")
TARGET_MODE = "ALGO_HYBRIDRAW_DAYTIME_2DOL"
EXPECTED_NODE_COUNT = 46
REQUIRED_QBC_TYPES = (
    "APS_FEATURE_HYBRIDRAW_IZOOM_2EXP_QBC",
    "APS_FEATURE_HYBRIDRAW_2EXP_FULL_QBC",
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


def validate(repo):
    repo = Path(repo).resolve()
    config_path = repo / CONFIG
    reference_path = repo / REFERENCE
    config = load(config_path)
    reference = load(reference_path)

    config_nodes = algorithm_nodes(config, config_path)
    reference_nodes = algorithm_nodes(reference, reference_path)
    if len(config_nodes) != EXPECTED_NODE_COUNT:
        fail(
            f"{config_path} 包含 {len(config_nodes)} 个算法节点，"
            f"应为 {EXPECTED_NODE_COUNT}"
        )
    if len(reference_nodes) != EXPECTED_NODE_COUNT:
        fail(
            f"{reference_path} 包含 {len(reference_nodes)} 个算法节点，"
            f"应为 {EXPECTED_NODE_COUNT}"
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

    return (
        f"{CONFIG} 回归检查通过：{EXPECTED_NODE_COUNT} 个节点，"
        f"{TARGET_MODE} 前置门槛与参考配置一致，后摄 QBC 结果保留"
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
