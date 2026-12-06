"""Leica M10-R CA9 AWB parameter block (firmware 40.26.35.51) for the native firmware twin (leica_wb.cpp M10rAwb).

The values come from the experiment's m10r_awb_params.npz (Leica-M10R引擎/tools/extract_awb_params.py); the reference algorithm is
Leica-M10R引擎/engine/m10r_awb.py (100_IMG-CA9 System ca9_wb_start 0x4000b13c, bit-exact against Unicorn ARM emulation).

Binary layout, little endian (40672 bytes):
  8B  "M10RAWB1"
  i16 axis[4] (x0, x1, y0, y1), pct_cfg[3] (m, min, cut), bv_diff[6] (b1, b2, b3, b4, w_pos, w_neg),
      z1_blend[3] (a, b, c), def_x[17], def_y[17]
  i32 bv_curves[8][8]
  i16 presets_xy[8][2] (menu order: daylight, cloudy, shade, tungsten, fluoro_warm, fluoro_cool, flash, slot7),
      kelvin_xy[63][2]
  u16 thresh[4] (lo_still, hi_still, lo_live, hi_live), default_calib[8] (B_h, G1_h, G2_h, R_h, B_l, G1_l, G2_l, R_l)
  u8  zone_lut[200 * 200]
"""
import sys
from pathlib import Path

import numpy as np


def pack(params, out):
    d = np.load(params)

    def i16(k, n):
        arr = np.asarray(d[k], np.int64).reshape(-1)
        if arr.size != n:
            raise ValueError(k)
        return arr.astype("<i2").tobytes()

    b = bytearray(b"M10RAWB1")
    b += i16("axis", 4) + i16("pct_cfg", 3) + i16("bv_diff", 6) + i16("z1_blend", 3)
    b += i16("def_x", 17) + i16("def_y", 17)
    bv = np.asarray(d["bv_curves"], np.int64).reshape(-1)
    assert bv.size == 64
    b += bv.astype("<i4").tobytes()
    b += i16("presets_xy", 16) + i16("kelvin_xy", 126)
    th = np.asarray(d["thresh"], np.int64).reshape(-1)
    cal = np.asarray(d["default_calib"], np.int64).reshape(-1)
    lut = np.asarray(d["zone_lut"], np.uint8).reshape(-1)
    assert th.size == 4 and cal.size == 8 and lut.size == 40000
    b += th.astype("<u2").tobytes() + cal.astype("<u2").tobytes() + lut.tobytes()
    Path(out).write_bytes(bytes(b))


if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    import refs

    out = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parents[2] / "module/payload/master_color/m10r_awb.bin"
    pack(refs.M10R_AWB_PARAMS, out)
    print(f"Packed {out} ({out.stat().st_size} bytes)")
