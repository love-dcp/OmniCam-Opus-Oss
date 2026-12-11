import struct
import sys
from pathlib import Path


RELATIVE_DIR = Path("module/payload/gr_adjustment_lmt")
FAMILIES = ("SC", "CWCM")
SIZES = (16, 32)
INDICES = range(9)
MAX_NEUTRAL_SPREAD = 1e-6


def fail(message):
    raise SystemExit(f"check_gr_neutral_luts: {message}")


def validate(repo):
    repo = Path(repo).resolve()
    directory = repo / RELATIVE_DIR
    checked = 0
    worst_spread = 0.0

    for family in FAMILIES:
        for size in SIZES:
            count = size ** 3
            for index in INDICES:
                path = directory / f"{family}{size}Lut{index}"
                try:
                    blob = path.read_bytes()
                except OSError as exc:
                    fail(f"无法读取 {path}: {exc}")
                if len(blob) != count * 3 * 4:
                    fail(f"{path} 大小 {len(blob)} 字节，应为 {count * 3 * 4} 字节")

                for level in range(size):
                    offset = level * size * size + level * size + level
                    byte_offset = offset * 4
                    channels = []
                    for channel in range(3):
                        channels.append(struct.unpack_from(
                            "<f", blob, channel * count * 4 + byte_offset)[0])
                    spread = max(channels) - min(channels)
                    worst_spread = max(worst_spread, spread)
                    if spread > MAX_NEUTRAL_SPREAD:
                        fail(
                            f"{path.name} 中性输入 ({level},{level},{level}) 的 "
                            f"R/G/B 最大差值 {spread:.9g} 超过 {MAX_NEUTRAL_SPREAD}"
                        )
                checked += 1

    if checked != 36:
        fail(f"只检查了 {checked} 张 GR 表，应为 36 张")
    return f"GR 中性 LUT 检查通过：36 张表全部保持 R=G=B，最大差值 {worst_spread:.9g}"


def main():
    repo = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else Path.cwd()
    print(validate(repo))


if __name__ == "__main__":
    main()
