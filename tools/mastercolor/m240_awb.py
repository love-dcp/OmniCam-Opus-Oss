"""Leica M (Typ 240) AWB parameter block (IMG_PARA + 0x518, firmware 2.1.0.0) for the native firmware twin (leica_wb.cpp M240Awb).

The values come from the experiment's m240_awb_params.npz (Leica-M240引擎/白平衡/extract_awb_params.py); the reference algorithm is that
experiment's firmware.py (IMG-DSP-212 0xd232c0..0xd267ff, bit exact against the camera on MakerNote 0x0301).

Binary layout, little endian:
  8B "M240AWB1"
  i16 axis[4] (x0, x1, y0, y1), pct_weight[3] (hi, lo, th), def_x[16], def_y[16], bv_curves[8][7], presets_xy[8][2] (menu order),
      kelvin_xy[64][2], z0[3] (w0_max, pct_lo, pct_hi), locus[7]
  u16 thresh[6], default_calib[8] (High R Gr Gb B, Low R Gr Gb B)
  i32 nx, x_bounds[nx], ptr_tbl[nx + 1], ny, y_bounds[ny], zones[ny]
"""
import struct
import sys
from pathlib import Path

import numpy as np


def pack(params, out):
    d = np.load(params)
    i16 = lambda k, n: np.asarray(d[k], np.int64).reshape(-1).astype("<i2").tobytes() if np.asarray(d[k]).size == n else (_ for _ in ()).throw(ValueError(k))
    b = b"M240AWB1"
    b += i16("axis", 4) + i16("pct_weight", 3) + i16("def_x", 16) + i16("def_y", 16) + i16("bv_curves", 56)
    b += i16("presets_xy", 16) + i16("kelvin_xy", 128) + i16("z0_params", 3) + i16("locus_params", 7)
    b += np.asarray(d["thresh"], np.int64).astype("<u2").tobytes() + np.asarray(d["default_calib"], np.int64).astype("<u2").tobytes()
    xb, pt, yb, zn = (np.asarray(d[k], np.int64) for k in ("x_bounds", "ptr_tbl", "y_bounds", "zones"))
    assert pt.size == xb.size + 1 and yb.size == zn.size == int(pt[-1])
    b += struct.pack("<i", xb.size) + xb.astype("<i4").tobytes() + pt.astype("<i4").tobytes()
    b += struct.pack("<i", yb.size) + yb.astype("<i4").tobytes() + zn.astype("<i4").tobytes()
    Path(out).write_bytes(b)


if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
    import refs

    pack(refs.M240_AWB_PARAMS, sys.argv[1])
