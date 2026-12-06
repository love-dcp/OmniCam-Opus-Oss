"""Build the LOG engine looks (native style "log", kind 20) and the ARRI look fingerprints.

Usage: python log_engine.py --out <looks directory> --fingerprints <app assets file>

The LOG engine encodes the scene (linear ProPhoto D50 out of the scene front stage, 18 % grey = 0.18) into a camera log
the way the camera maker publishes it, then applies the maker's own LUTs:
  base           encoding                          display LUT
  arri_c3        ARRI LogC3 EI 800, AWG3           LogC3 -> Rec.709 Classic (K1S1)
  arri_c4        ARRI LogC4, AWG4                  LogC4 -> Rec.709 v1
  applelog       Apple Log, Rec.2020               Apple Log -> Rec.709 (Apple, Apple Log LUTs v1.0)
  applelog2      Apple Log, Apple Wide Gamut       - (the log picture itself)
  dlog           DJI D-Log, D-Gamut                D-Log -> Rec.709 (DJI, Zenmuse X7)
The engine renders SDR only; the master HDR model takes it to HDR like every other style, so the SDR picture is the
maker's rendering exactly.
Sources: ARRI "ALEXA Log C Curve - Usage in VFX" and "ARRI LogC4 Specification"; Apple "Apple Log Profile White Paper"
(Sept 2023) and Apple's Apple Log LUTs v1.0 (the Rec.709 3D LUT takes Apple Log in Rec.2020 primaries; Apple publishes none
for Apple Log 2, whose base stays the log picture itself); the Apple Wide Gamut primaries as OpenColorIO carries them
(AppleCameras.cpp, from Apple's Apple Log 2 white paper); DJI "White Paper on D-Log and D-Gamut" (2017). The SDR LUTs output Rec.709 for a BT.1886 (gamma 2.4) display; a base
without one shows the log code itself as that signal.

Files (all "MCOLLOOK", version 1, kind 20, then a u32 type):
  type 0, a base      log_<base>.bin: u32 encoding, f32[9] ProPhoto D50 -> log gamut (row major), u32 has display LUT,
                      [cube display]
  type 1, a look      log_<base>_<code>.bin: u32 length + base name, cube (log -> log, the ARRI Look Library)
  cube: u32 n, u16[n^3 * 3] (value * 65535), red fastest.
Fingerprints (app assets/log_fingerprints.bin, for imports): "MCLOGFP1", u32 count, then per ARRI Look Library look:
u32 base (0 arri_c3, 1 arri_c4), u16[5^3 * 3] the look sampled on the 5^3 grid (red fastest).
"""
import argparse
import struct
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import refs  # noqa: E402

KIND = 20
ENCODING = {"arri_c3": 0, "arri_c4": 1, "applelog": 2, "applelog2": 2, "dlog": 3}
# The looks the LOG engine ships for ARRI (HONOR's built-in set of the ARRI Look Library).
ARRI_LOOKS = ["1111", "2130", "3110", "3220", "3221", "3411", "5121", "5210", "6311"]

PROPHOTO_TO_XYZ = np.array([[0.7976749, 0.1351917, 0.0313534], [0.2880402, 0.7118741, 0.0000857], [0.0, 0.0, 0.8252100]])
D50 = np.array([0.96422, 1.0, 0.82521])
D65 = np.array([0.95047, 1.0, 1.08883])
BRADFORD = np.array([[0.8951, 0.2664, -0.1614], [-0.7502, 1.7135, 0.0367], [0.0389, -0.0685, 1.0296]])


def cat(src, dst):
    s, d = BRADFORD @ src, BRADFORD @ dst
    return np.linalg.inv(BRADFORD) @ np.diag(d / s) @ BRADFORD


def rgb_to_xyz(prim, white=(0.3127, 0.3290)):
    xyz = lambda x, y: np.array([x / y, 1.0, (1 - x - y) / y])
    m = np.stack([xyz(*p) for p in prim], 1)
    w = xyz(*white)
    return m * np.linalg.solve(m, w)


# log gamut RGB -> XYZ (D65), as each maker publishes it
TO_XYZ = {
    "arri_c3": np.array([[0.638008, 0.214704, 0.097744], [0.291954, 0.823841, -0.115795], [0.002798, -0.067034, 1.153294]]),
    "arri_c4": np.array([[0.704858320407232064, 0.129760295170463003, 0.115837311473976537],
                         [0.254524176404027025, 0.781477732712002049, -0.036001909116029039],
                         [0.0, 0.0, 1.089057750759878429]]),
    "applelog": rgb_to_xyz([(0.708, 0.292), (0.170, 0.797), (0.131, 0.046)]),
    "applelog2": rgb_to_xyz([(0.725, 0.301), (0.221, 0.814), (0.068, -0.076)]),
    "dlog": np.array([[0.6482, 0.1940, 0.1082], [0.2830, 0.8132, -0.0962], [-0.0183, -0.0832, 1.1903]]),
}


def sources():
    a3, a4 = refs.ROOT / "第三方/ARRI-LogC3", refs.ROOT / "第三方/ARRI-LogC4"
    dji = refs.ROOT / "第三方/DJI-DLog"
    apple = refs.ROOT / "第三方/Apple-Log"
    return {
        "arri_c3": (a3 / "LUTs/ARRI_LogC3-to-Gamma24_Rec709_D65-Classic_33.cube", a3 / "LookLibrary"),
        "arri_c4": (a4 / "LUTs/ARRI_LogC4-to-Gamma24_Rec709-D65_v1_33.cube", a4 / "LookLibrary"),
        "applelog": (apple / "LUTs/AppleLogToRec709-v1.0.cube", None),   # 65^3, every second point is exact
        "applelog2": (None, None),
        "dlog": (dji / "D-Log to Rec709.cube", None),
    }


def read_cube(path):
    n, rows = None, []
    for line in Path(path).read_text(errors="replace").splitlines():
        s = line.strip()
        if not s or s[0] == "#" or s.startswith(("TITLE", "LUT_1D")):
            continue
        if s.startswith("LUT_3D_SIZE"):
            n = int(s.split()[1])
        elif s.startswith(("DOMAIN_MIN", "DOMAIN_MAX")):
            if [float(v) for v in s.split()[1:]] != ([0.0] * 3 if "MIN" in s else [1.0] * 3):
                raise ValueError(f"{path}: non-unit domain")
        elif s[0].isdigit() or s[0] in "-.":
            rows.append([float(v) for v in s.split()[:3]])
    t = np.asarray(rows, np.float64)
    if n is None or t.shape != (n ** 3, 3):
        raise ValueError(f"{path}: bad cube")
    return t.reshape(n, n, n, 3)   # [b][g][r]


def to33(cube):
    n = cube.shape[0]
    if n == 33:
        return cube
    if (n - 1) % 32:
        raise ValueError(f"cannot subsample {n}^3 to 33^3 exactly")
    s = (n - 1) // 32
    return cube[::s, ::s, ::s]


def pack_cube(cube):
    n = cube.shape[0]
    q = np.round(np.clip(cube, 0.0, 1.0) * 65535).astype("<u2")
    return struct.pack("<I", n) + q.tobytes()


def header(kind_type):
    return b"MCOLLOOK" + struct.pack("<III", 1, KIND, kind_type)


def sample5(cube):
    """The cube on the 5^3 grid (trilinear), [b][g][r][c]."""
    n = cube.shape[0]
    g = np.linspace(0, 1, 5) * (n - 1)
    i = np.minimum(g.astype(int), n - 2)
    f = g - i
    out = np.zeros((5, 5, 5, 3))
    for db in (0, 1):
        for dg in (0, 1):
            for dr in (0, 1):
                wb = (f if db else 1 - f)[:, None, None]
                wg = (f if dg else 1 - f)[None, :, None]
                wr = (f if dr else 1 - f)[None, None, :]
                out += (wb * wg * wr)[..., None] * cube[np.ix_(i + db, i + dg, i + dr)]
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--fingerprints", type=Path, required=True)
    a = ap.parse_args()
    a.out.mkdir(parents=True, exist_ok=True)
    pp_to_d65 = cat(D50, D65) @ PROPHOTO_TO_XYZ
    prints = []
    for base, (display, library) in sources().items():
        m = np.linalg.inv(TO_XYZ[base]) @ pp_to_d65
        body = header(0) + struct.pack("<I", ENCODING[base]) + m.astype("<f4").tobytes()
        body += struct.pack("<I", display is not None)
        if display is not None:
            body += pack_cube(to33(read_cube(display)))
        (a.out / f"log_{base}.bin").write_bytes(body)
        print(f"log_{base}.bin {len(body)} bytes")
        if library is None:
            continue
        name = base.encode("ascii")
        for code in ARRI_LOOKS:
            (path,) = library.glob(f"{code} *.cube")
            blob = header(1) + struct.pack("<I", len(name)) + name + pack_cube(to33(read_cube(path)))
            (a.out / f"log_{base}_{code}.bin").write_bytes(blob)
        for path in sorted(library.glob("*.cube")):
            q = np.round(np.clip(sample5(read_cube(path)), 0, 1) * 65535).astype("<u2")
            prints.append(struct.pack("<I", 0 if base == "arri_c3" else 1) + q.tobytes())
    a.fingerprints.parent.mkdir(parents=True, exist_ok=True)
    a.fingerprints.write_bytes(b"MCLOGFP1" + struct.pack("<I", len(prints)) + b"".join(prints))
    print(f"{a.fingerprints.name}: {len(prints)} looks")


if __name__ == "__main__":
    main()
