"""Builds module/payload/algo/libAlgoInterface_pkj110.so from the X8U stock engine library.

The X8U counterpart of patch_algo_interface.py. It patches the same two moments as the X9U build --
the store of filter_grain_amount in setMesheFilterParam and the empty-filter-type skip of
doFilterProcessV2 -- but the X8U library is a different one (60 442 256 B on 17.0.1.201, no X9U
filter names inside), so every address here was located on that file and is asserted before use.

  * grain_join  0x18eb170  str s0, [sp, #0x70]                     -> algo/grain_x8u.S
  * grain_recipe 0x18eb774 lsr w10, w8, #1   (name-length dispatch of the second chain)
  * skip_gate   0x18f09fc  cbnz w11, <process> (+ cbnz x8 at 0x18f0a00)

The added code goes into the zero slack after the execute-only segment (0x24bcaf0..0x24c0000), which
is extended over it, exactly like patch_algo_interface.py.

Run: python tools/patch_algo_interface_pkj110.py [--stock PATH]
"""
from __future__ import annotations

import argparse
import hashlib
import os
import struct
import subprocess
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
PROJECT = HERE.parent
STOCK = PROJECT / "work/x8u_algo/libAlgoInterface.so"
STOCK_SHA256 = "68e6f39a27b30904e446ab38981ab751ff0a7ad094c4da2f5a9c963eee4f27b7"
OUT = PROJECT / "module/payload/algo/libAlgoInterface_pkj110.so"
NDK = Path(os.environ.get("ANDROID_NDK", Path.home() / "AppData/Local/Android/Sdk/ndk/29.0.14206865"))
BIN = NDK / "toolchains/llvm/prebuilt/windows-x86_64/bin"

CAVE = 0x24BCB00          # zero slack after the R E LOAD segment (ends 0x24bcaf0, next one 0x24c0000)
SEGMENT_END = 0x24C0000
RX_PHDR = 2               # the R E LOAD segment of this file (0 PHDR, 1 R, 2 R E, 3 R W)

JOIN_SITE = (0x18EB170, 0xBD0073E0)   # setMesheFilterParam: str s0, [sp, #0x70]
RECIPE_SITE = (0x18EB774, 0x53017D0A)  # setMesheFilterParam: lsr w10, w8, #1
SKIP_SITE = (0x18F09FC, 0x3500092B)   # doFilterProcessV2: cbnz w11, <process>
SKIP_NEXT = (0x18F0A00, 0xB5000908)   # doFilterProcessV2: cbnz x8, <process>
TILT_SITE = (0x1B7C2FC, 0xD503233F)   # tiltShiftProcess: paciasp (entry)

SYMS = {
    "join_cont": 0x18EB174,           # after the displaced store and its string destructor check
    "recipe_entry": 0x18EB8F0,        # the stock film names' block: reads the recipe and pushes it to the effect
    "recipe_cont": 0x18EB778,         # after the displaced lsr
    "skip_after": 0x18F0A04,          # the path taken when the node really has nothing to do
    "skip_process": 0x18F0B20,        # filter node entry
    "skip_read_float": 0x142A944,     # metadata float getter (same helper setMesheFilterParam uses)
    "key_grain_amount": 0x1F178F,     # "filter_grain_amount"
    "tilt_global": 0x3B6BDC8,         # tiltShiftProcess/Register: the TiltShiftBokeh handle (.bss)
    "tilt_register": 0x1B7B1A8,       # tiltShiftRegister(AlgoProcessData*)
    "tilt_body": 0x1B7C304,           # tiltShiftProcess after paciasp + stp x29, x30
}
DEFS = {"SKIP_STRING_SLOT": 0x368}    # doFilterProcessV2: the filter_type string, dead by the gate


def branch(src: int, dst: int) -> int:
    assert (dst - src) % 4 == 0 and -(1 << 27) <= dst - src < (1 << 27)
    return 0x14000000 | (((dst - src) >> 2) & 0x3FFFFFF)


def run(args: list) -> str:
    done = subprocess.run([str(a) for a in args], capture_output=True, text=True)
    if done.returncode:
        raise SystemExit(done.stderr)
    return done.stdout


def build_cave() -> tuple[bytes, dict[str, int]]:
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        objects = []
        for name in ("grain_x8u", "tilt_x8u"):
            obj = tmp / f"{name}.o"
            run([BIN / "clang.exe", "--target=aarch64-linux-android31", "-c", HERE / f"algo/{name}.S", "-o", obj,
                 *[f"-D{k}={v}" for k, v in DEFS.items()]])
            objects.append(obj)
        elf = tmp / "cave.elf"
        run([BIN / "ld.lld.exe", "-nostdlib", "-e", "0", f"-Ttext=0x{CAVE:x}",
             *[f"--defsym={k}=0x{v:x}" for k, v in SYMS.items()], "-o", elf, *objects])
        raw = tmp / "cave.bin"
        run([BIN / "llvm-objcopy.exe", "-O", "binary", "--only-section=.text", elf, raw])
        nm = run([BIN / "llvm-nm.exe", elf])
        sym = {l.split()[2]: int(l.split()[0], 16) for l in nm.splitlines() if len(l.split()) == 3}
        blob = raw.read_bytes()
    return blob, sym


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--stock", default=str(STOCK))
    args = parser.parse_args()

    data = bytearray(Path(args.stock).read_bytes())
    assert hashlib.sha256(data).hexdigest() == STOCK_SHA256, "stock engine library differs from the analysed one"
    word = lambda at: struct.unpack_from("<I", data, at)[0]  # noqa: E731
    put = lambda at, value: struct.pack_into("<I", data, at, value)  # noqa: E731

    blob, sym = build_cave()
    assert CAVE + len(blob) <= SEGMENT_END and not any(data[CAVE:CAVE + len(blob)]), "no free slack for the added code"
    data[CAVE:CAVE + len(blob)] = blob

    for (at, original), target in ((JOIN_SITE, "grain_join"), (RECIPE_SITE, "grain_recipe"),
                                   (SKIP_SITE, "skip_gate"), (TILT_SITE, "tilt_entry")):
        assert word(at) == original, hex(at)
        put(at, branch(at, sym[target]))
    assert word(SKIP_NEXT[0]) == SKIP_NEXT[1], hex(SKIP_NEXT[0])

    phoff = struct.unpack_from("<Q", data, 0x20)[0]
    phentsize = struct.unpack_from("<H", data, 0x36)[0]
    typ, flags, _, va, _, filesz, memsz, _ = struct.unpack_from("<IIQQQQQQ", data, phoff + RX_PHDR * phentsize)
    assert typ == 1 and flags == 5 and va + filesz == 0x24BCAF0 and va + filesz < CAVE
    struct.pack_into("<QQ", data, phoff + RX_PHDR * phentsize + 32, SEGMENT_END - va, SEGMENT_END - va)

    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_bytes(data)
    print(f"cave {len(blob)} bytes at 0x{CAVE:x}, {hashlib.sha1(data).hexdigest()[:8]} {OUT.relative_to(PROJECT)}")


if __name__ == "__main__":
    main()
