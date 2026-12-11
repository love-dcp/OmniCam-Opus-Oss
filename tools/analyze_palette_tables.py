"""离线分析：把相册 SDK 的调色表 smali 解析成键 -> 配方行的清单。"""

import re
import sys
from pathlib import Path


def main():
    path = Path(sys.argv[1])
    src = path.read_text(encoding="utf-8")
    for match in re.finditer(
        r"\.method private static (populate\w+)\(.*?\.end method", src, re.S
    ):
        name, body = match.group(1), match.group(0)
        keys = re.findall(r'const-string v\d+, "([^"]+)"', body)
        rows = re.findall(
            r"PaletteSeekbarColorTable;->(RECIPE_\w+):", body
        )
        print(name, len(keys), "keys; rows:", sorted(set(rows)))


if __name__ == "__main__":
    main()
