"""Lumix S9 PhotoStyles, film lattices and the other master LMT looks: packer and reference renderer.

Lumix is a port of PhotonCamera-bjzhou (third_party/PhotonCamera-bjzhou); films are baked by fotufilm_looks.py. Both take the same
scene input: white-balanced linear ProPhoto (D50) with 18 % grey = 0.18.
master_lmt.render_look builds that input from the verified X9U decode and feeds the output (linear
sRGB) through the same HDRTransform inverse as HNCS.

Lumix (raw/LumixToneAlgorithm.kt, LumixProfile.kt, LumixColorTemperature.kt, EquivalentCameraCalibration.kt)
  ProPhoto -> S9 white-balanced camera RGB through the S9 DCP ColorMatrix1/2 (A / D65) interpolated
  at the scene white, x style gain -> clamp [0, 1] -> per-channel 2048-point curve -> 33^3 low and
  high cubes (red fastest, trilinear) blended by highWeight = clamp((coord - 256) / 256) with the
  Kelvin -> coordinate knots 3000/5000/6500/7500 -> 256/512/618/725 (truncated) -> clamp [0, clip]
  -> floor(x * 4095) / 4095 -> sRGB decode.
  Exposure: PhotonCamera feeds S9 camera RGB at its scene scale. The scale here puts 18 % grey where
  S9 Standard renders it as sRGB 118/255 (the standard 18 % -> 118 camera convention; HNCS anchors
  18 % -> display 0.18 and the films are baked around 0.18, so all three share one exposure).
Film (fotufilm_looks.py)
  ProPhoto / 2.88 -> ProPhoto 1.8 encode -> 65^3 lattice -> ProPhoto 1.8 decode -> linear ProPhoto.

All non-Log Lumix styles are included; Flat and Cinelike preserve their original output.
Basic (kind 12): only a transfer after the front stage.
  type 0 pass-through (sRGB), 1 Rec.709 OETF, 2 power gamma: the scene luma (P3) goes through the curve and the colour is
  scaled by the luma ratio (hue preserving); a channel above 1 is pulled toward the grey of the same luma instead of clipping. A pixel is
  written as display code = curve(luma) and the HDRTransform decodes it with the sRGB EOTF.
  type 3 standard: the tone of Lightroom's rendering of a DNG with an Adobe Standard profile: the ACR3 default tone curve
  (the Adobe DNG SDK's dng_tone_curve_acr3_default, a linear result) after the HueSatMap, which the front stage already
  applied. The curve acts on the scene luma and the colour is scaled by the luma ratio like the other basic types, so the
  chroma ratios are kept: the SDK's per-channel RGBTone changes them (a 1.2 to 1.9 times larger chroma than the luma
  ratio on the same colour), which Lightroom's own engine does not show. The SDK's exposure ramp black point (Shadows
  5.0) is not applied: Lightroom does not apply it either. The scene is first scaled by a gain so that 18 % grey comes
  out at display 0.18 like every other engine of the master LMT (the curve alone would put it at 0.388):
  standard_gain_ev. Layout: curve u32 count + f32[count], f32 gain EV.

Licences: Lumix tables are Panasonic data; fotufilm engine Apache-2.0, its data CC BY-SA 4.0.

Usage: python looks.py <out dir>   (writes <out>/<id>.bin except the films)
"""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import refs  # noqa: E402
import json
import struct
import sys
from pathlib import Path

import numpy as np

import engines_dt as D

PHOTON = refs.PHOTONCAMERA / "app/src/main/assets"

LUMIX_STYLES = ["standard", "vivid", "natural", "landscape", "portrait", "l_classicneo", "709like",
                "monochrome", "l_monochrome", "l_monochrome_d", "l_monochrome_s", "leica_monochrome",
                "flat", "cinelike_d2", "cinelike_v2"]
BASIC_LOOKS = {"basic_standard": (3, 2.2), "basic_passthrough": (0, 2.2), "basic_rec709": (1, 2.2), "basic_gamma": (2, 2.4)}
# S9 "Panasonic DC-S9 Adobe Standard.dcp": ColorMatrix1 (illuminant 17 = A), ColorMatrix2 (21 = D65).
S9_CM1 = np.array([1.2599, -0.7524, 0.072, -0.4116, 1.1989, 0.2399, -0.0184, 0.076, 0.698]).reshape(3, 3)
S9_CM2 = np.array([0.9983, -0.389, -0.0841, -0.418, 1.2164, 0.2263, -0.0249, 0.1139, 0.5766]).reshape(3, 3)
S9_IL1, S9_IL2 = 2856.0, 6504.0
LUMIX_GREY_SRGB = 118.0 / 255.0
FILM_IN_SCALE = 1.0 / 2.88

D50 = np.array([0.96422, 1.0, 0.82521])
D65 = np.array([0.95047, 1.0, 1.08883])
BRADFORD = np.array([[0.8951, 0.2664, -0.1614], [-0.7502, 1.7135, 0.0367], [0.0389, -0.0685, 1.0296]])
PROPHOTO_TO_XYZ = np.array([[0.7976749, 0.1351917, 0.0313534], [0.2880402, 0.7118741, 0.0000857],
                            [0.0, 0.0, 0.8252100]])
SRGB_TO_XYZ = np.array([[0.4124564, 0.3575761, 0.1804375], [0.2126729, 0.7151522, 0.0721750],
                        [0.0193339, 0.1191920, 0.9503041]])
P3_TO_XYZ = np.array([[0.4865709, 0.2656677, 0.1982173], [0.2289746, 0.6917385, 0.0792869],
                      [0.0, 0.0451134, 1.0439444]])


def cat(src, dst):
    s, d = BRADFORD @ src, BRADFORD @ dst
    return np.linalg.inv(BRADFORD) @ np.diag(d / s) @ BRADFORD


SRGB_TO_P3 = np.linalg.inv(P3_TO_XYZ) @ SRGB_TO_XYZ
PROPHOTO_TO_P3 = np.linalg.inv(P3_TO_XYZ) @ cat(D50, D65) @ PROPHOTO_TO_XYZ


def white_xyz(t):
    """Same locus as master_core.cpp whiteXyz."""
    if t < 4000:
        x = -0.2661239e9 / t ** 3 - 0.2343589e6 / t ** 2 + 0.8776956e3 / t + 0.179910
        y = (-1.1063814 * x ** 3 - 1.34811020 * x ** 2 + 2.18555832 * x - 0.20219683 if t < 2222
             else -0.9549476 * x ** 3 - 1.37418593 * x ** 2 + 2.09137015 * x - 0.16748867)
    else:
        x = (-4.6070e9 / t ** 3 + 2.9678e6 / t ** 2 + 0.09911e3 / t + 0.244063 if t <= 7000
             else -2.0064e9 / t ** 3 + 1.9018e6 / t ** 2 + 0.24748e3 / t + 0.237040)
        y = -3.0 * x * x + 2.87 * x - 0.275
    return np.array([x / y, 1.0, (1 - x - y) / y])


def prophoto_to_s9(cct):
    """Linear ProPhoto (D50) -> S9 white-balanced camera RGB at the scene white (DNG convention)."""
    g = np.clip((1 / cct - 1 / S9_IL1) / (1 / S9_IL2 - 1 / S9_IL1), 0, 1)
    cm = S9_CM1 * (1 - g) + S9_CM2 * g
    white = white_xyz(cct)
    cam_to_xyz = cat(white, D50) @ np.linalg.inv(cm) @ np.diag(cm @ white)
    return np.linalg.inv(cam_to_xyz) @ PROPHOTO_TO_XYZ


def lumix_coordinate(kelvin):
    kp, cp = [3000.0, 5000.0, 6500.0, 7500.0], [256.0, 512.0, 618.0, 725.0]
    seg = 0 if kelvin < kp[1] else (1 if kelvin < kp[2] else 2)
    c = cp[seg] + (kelvin - kp[seg]) * (cp[seg + 1] - cp[seg]) / (kp[seg + 1] - kp[seg])
    return int(np.clip(c, 0, 65535))


def trilinear(table, v):
    """table [n][n][n][3] indexed [b][g][r]; v (..., 3) in [0, 1]."""
    n = table.shape[0]
    p = np.clip(v, 0, 1) * (n - 1)
    i0 = np.minimum(np.floor(p).astype(np.int64), n - 2)
    f = p - i0
    out = np.zeros(v.shape)
    for db in (0, 1):
        for dg in (0, 1):
            for dr in (0, 1):
                w = ((f[..., 0] if dr else 1 - f[..., 0]) * (f[..., 1] if dg else 1 - f[..., 1])
                     * (f[..., 2] if db else 1 - f[..., 2]))
                out += w[..., None] * table[i0[..., 2] + db, i0[..., 1] + dg, i0[..., 0] + dr]
    return out


def srgb_decode(e):
    return np.where(e < 0.04045, e / 12.92, ((e + 0.055) / 1.055) ** 2.4)


def pp_encode(x):
    x = np.maximum(x, 0)
    return np.where(x >= 0.001953125, x ** (1 / 1.8), 16 * x)


def pp_decode(x):
    x = np.clip(x, 0, 1)
    return np.where(x >= 0.03125, x ** 1.8, x / 16)


# ---------------------------------------------------------------- look data
def read_psl1(path, kind, dim):
    b = path.read_bytes()
    assert b[:4] == b"PSL1" and b[4] == kind and struct.unpack("<i", b[5:9])[0] == dim, path
    fmt = b[9]
    count = dim if kind == 0 else dim ** 3 * 3
    return np.frombuffer(b[88:88 + count * (2 if fmt == 1 else 4)], "<f2" if fmt == 1 else "<f4").astype(np.float32)


class Lumix:
    kind = 1

    def __init__(self, style, grey=None):
        base = PHOTON / "lumix" / "s9" / f"lut_{style}"
        self.style = style
        self.curve = read_psl1(Path(f"{base}.bin"), 0, 2048).astype(np.float64)
        self.low = read_psl1(Path(f"{base}_low.bin"), 1, 33).astype(np.float64).reshape(33, 33, 33, 3)
        self.high = read_psl1(Path(f"{base}_high.bin"), 1, 33).astype(np.float64).reshape(33, 33, 33, 3)
        self.gain = 2.0 ** (-7.0 / 6.0 if style in ("cinelike_d2", "cinelike_v2") else 0.0)
        self.clip = 1.0
        self.grey = grey if grey is not None else lumix_grey()

    def render_camera(self, cam, cct):
        """S9 white-balanced camera RGB -> linear sRGB (LumixToneShader.applyEngineTone)."""
        hw = np.clip((lumix_coordinate(cct) - 256) / 256.0, 0, 1)
        cam = np.clip(cam * self.gain, 0, 1)
        shaped = np.interp(cam, np.linspace(0, 1, 2048), self.curve)
        enc = np.clip(trilinear(self.low, shaped) * (1 - hw) + trilinear(self.high, shaped) * hw, 0, self.clip)
        return srgb_decode(np.floor(enc * 4095) / 4095)

    def render(self, prophoto, cct):
        """Scene ProPhoto (18 % grey = 0.18) -> display-linear P3."""
        cam = prophoto @ prophoto_to_s9(cct).T * (self.grey / 0.18)
        return np.clip(self.render_camera(cam, cct) @ SRGB_TO_P3.T, 0, 1)


def lumix_grey():
    """S9 camera level that Standard renders as sRGB 118/255 (green channel, 5000 K); bisection."""
    std = Lumix.__new__(Lumix)
    Lumix.__init__(std, "standard", grey=1.0)
    lo, hi = 0.01, 0.5
    for _ in range(60):
        q = (lo + hi) / 2
        g = std.render_camera(np.array([[q, q, q]]), 5000.0)[0, 1]
        e = 12.92 * g if g < 0.0031308 else 1.055 * g ** (1 / 2.4) - 0.055
        lo, hi = (q, hi) if e < LUMIX_GREY_SRGB else (lo, q)
    return (lo + hi) / 2


class Film:
    kind = 2

    def render(self, prophoto, cct=None):
        return np.clip(pp_decode(trilinear(self.film, pp_encode(prophoto * FILM_IN_SCALE))) @ PROPHOTO_TO_P3.T, 0, 1)


# ---------------------------------------------------------------- packing
# looks/<id>.bin, little endian:
#   char[8] "MCOLLOOK", u32 version 1, u32 kind (1 Lumix, 2 film)
#   Lumix: f32 grey, gain, clip, il1 K, il2 K, f32[9] CM1, f32[9] CM2, f16[2048] curve, f16[33^3*3] low, high
#   film:  u32 0, f32 inScale, f32 1, u16[65^3*3] lattice (/65535)
def pack_lumix(style, grey):
    lx = Lumix(style, grey)
    b = bytearray(b"MCOLLOOK") + struct.pack("<II", 1, 1)
    b += struct.pack("<5f", grey, lx.gain, lx.clip, S9_IL1, S9_IL2)
    b += S9_CM1.astype("<f4").tobytes() + S9_CM2.astype("<f4").tobytes()
    for t in (lx.curve, lx.low, lx.high):
        h = t.astype("<f2")
        assert np.array_equal(h.astype(np.float64), t), "PSL1 data is exactly half precision"
        b += h.tobytes()
    return bytes(b)


#   3 darktable sigmoid: no payload
#   4 AgX: f32 black EV, white EV, toe, shoulder
#   5 darktable filmic: f32 black EV, dynamic range, input min, input max, latitude min, max,
#     f32[5][3] spline M1..M5 (columns toe, shoulder, linear; engines_dt.filmic_uniforms)
DT_LOOKS = {"agx": 4, "sigmoid": 3, "filmic": 5}


def pack_dt(kind, parameters=None):
    b = bytearray(b"MCOLLOOK") + struct.pack("<II", 1, kind)
    if kind == 3:
        p = D.SIGMOID_DEFAULTS if parameters is None else parameters
        b += struct.pack("<2f", p["contrast"], p["hue"])
    elif kind == 4:
        p = D.AGX_DEFAULTS if parameters is None else parameters
        b += struct.pack("<4f", p["black"], p["white"], p["toe"], p["shoulder"])
    elif kind == 5:
        p = D.FILMIC_DEFAULTS if parameters is None else parameters
        b += struct.pack("<2f", p["black"], p["white"])
    return bytes(b)


def render_dt(kind, params, prophoto):
    """Scene ProPhoto -> BT.2020 engine working space -> engine -> display-linear P3."""
    x = prophoto @ D.PROPHOTO_TO_BT2020.T
    y = (D.sigmoid(x, params["contrast"], params["hue"]) if kind == 3 else D.agx(x, params) if kind == 4
         else D.filmic(x, D.filmic_uniforms(params)))
    return np.clip(y @ D.BT2020_TO_P3.T, 0, 1)


#   7 Canon EOS R5 Picture Style (engines_canon): f32 engine EV, il1 K, il2 K, f32[9] CM1, f32[9] CM2,
#     i32[0x168] kernel words, i32[1024*324] recipe atlas (gamma_y, gamma_c, gamma_uv, chroma weights),
#     u32 hasIcc; if 1: u32 grid, n, m, f32[3n] A curves, f32[grid^3*3] CLUT, f32[3m] B curves,
#     f32[9] XYZ->target (row major), f32[3] PCS white, u32[3] TRC sizes, f32[] TRCs
# Engine EV: Canon default 0 EV + canonExposureCompensationEv (-0.5), relative to the +0.7 engines.
CANON_LOOKS = {f"canon_{s}": s for s in ["standard", "portrait", "landscape", "neutral", "faithful", "monochrome"]}


def pack_canon(style):
    import engines_canon as C
    s = C.load_style(style)
    cal = json.loads((C.ROOT / "calibration.json").read_text(encoding="utf-8"))
    assert cal["calibrationIlluminant1"] == 17 and cal["calibrationIlluminant2"] == 21   # CM1 = A, CM2 = D65
    b = bytearray(b"MCOLLOOK") + struct.pack("<II", 1, 7)
    b += struct.pack("<3f", C.ENGINE_EV - 0.7, 2856.0, 6504.0)
    b += np.array(cal["colorMatrix1"], "<f4").tobytes() + np.array(cal["colorMatrix2"], "<f4").tobytes()
    b += s["words"].astype("<i4").tobytes() + s["atlas"].astype("<i4").tobytes()
    mono = int(s["words"][0xf]) == 1
    b += struct.pack("<I", 0 if mono else 1)
    if not mono:
        icc = s["icc"]
        b += struct.pack("<3I", icc["grid"], icc["inp"].shape[1], icc["out"].shape[1])
        b += icc["inp"].astype("<f4").tobytes() + icc["clut"].astype("<f4").tobytes() + icc["out"].astype("<f4").tobytes()
        b += icc["xyz_to_target"].astype("<f4").tobytes() + icc["white"].astype("<f4").tobytes()
        b += struct.pack("<3I", *[len(t) for t in icc["trc"]])
        for t in icc["trc"]:
            b += t.astype("<f4").tobytes()
    return bytes(b)


def prophoto_to_camera(cm1, cm2, il1, il2, cct):
    """Linear ProPhoto (D50) -> white-balanced camera RGB of a DNG ColorMatrix pair at the scene white."""
    g = np.clip((1 / cct - 1 / il1) / (1 / il2 - 1 / il1), 0, 1)
    cm = cm1 * (1 - g) + cm2 * g
    white = white_xyz(cct)
    cam_to_xyz = cat(white, D50) @ np.linalg.inv(cm) @ np.diag(cm @ white)
    return np.linalg.inv(cam_to_xyz) @ PROPHOTO_TO_XYZ


def render_canon(p, prophoto, cct):
    import engines_canon as C
    cam = (prophoto * 2.0 ** p["engine_ev"]) @ prophoto_to_camera(p["cm1"], p["cm2"], p["il1"], p["il2"], cct).T
    return np.clip(C.canon(cam, p) @ SRGB_TO_P3.T, 0, 1)


# Look parameters of the key (master_core.cpp Key::param): per kind the names and the clamp ranges.
PARAM_NAMES = {3: ("contrast", "hue"), 4: ("black", "white", "toe", "shoulder"), 5: ("black", "white")}
PARAM_RANGES = {3: ((0.5, 5.0), (0.0, 1.0)), 4: ((-20.0, -0.5), (0.5, 20.0), (0.1, 10.0), (0.1, 10.0)),
                5: ((-16.0, -1.0), (0.5, 12.0))}


def acr3_curve():
    """ACR3 default tone curve: 1025 uniform samples over [0, 1]. The same table is in the DNG SDK (dng_render.cpp
    dng_tone_curve_acr3_default::Evaluate) and in Lightroom's libLrAndroid.so, bit for bit."""
    import re
    s = (PHOTON.parent / "java/com/hinnka/mycamera/raw/ACR3Curve.kt").read_text(encoding="utf-8")
    body = s[s.index("floatArrayOf(") + 13:s.index(")", s.index("floatArrayOf("))]
    curve = np.array([float(x.rstrip("f")) for x in re.findall(r"[0-9.]+f", body)])
    assert len(curve) == 1025 and curve[0] == 0 and curve[-1] == 1
    return curve


def standard_gain_ev(curve):
    """EV the scene needs before the ACR3 curve so that 18 % grey leaves it at display 0.18."""
    return float(np.log2(np.interp(0.18, curve, np.linspace(0, 1, len(curve))) / 0.18))


def pack_basic(kind, gamma):
    b = b"MCOLLOOK" + struct.pack("<IIIf", 1, 12, kind, gamma)
    if kind == 3:
        curve = acr3_curve()
        b += struct.pack("<I", len(curve)) + curve.astype("<f4").tobytes()
        b += struct.pack("<f", standard_gain_ev(curve))
    return b


def srgb_oetf(x):
    x = np.clip(x, 0, None)
    return np.where(x <= 0.0031308, 12.92 * x, 1.055 * x ** (1 / 2.4) - 0.055)


def pull_to_grey(out, white):
    """A channel above 1: pull the colour toward the grey of the same luma until the peak fits (tone survives)."""
    peak = out.max(-1, keepdims=True)
    k = np.where(white < 1.0, (1.0 - white) / np.maximum(peak - white, 1e-12), 0.0)
    return np.where(peak > 1.0, white + (out - white) * k, out)


def render_basic(kind, gamma, prophoto, curve=None, gain_ev=0.0):
    """Scene ProPhoto (18 % grey = 0.18) -> display-linear P3 in [0, 1] through a transfer curve."""
    p3 = np.maximum(np.asarray(prophoto, np.float64) @ PROPHOTO_TO_P3.T, 0)
    if kind == 3:
        p3 = p3 * 2.0 ** gain_ev
    y = p3 @ P3_TO_XYZ[1]
    if kind == 3:
        t = np.interp(y, np.linspace(0, 1, len(curve)), curve)   # display-linear luma (the curve ends at its white)
        out = p3 * (t / np.maximum(y, 1e-12))[..., None]
        out = np.where((y > 0)[..., None], out, 0.0)
        return pull_to_grey(out, t[..., None])
    if kind == 0:
        code = srgb_oetf(y)
    elif kind == 1:
        code = np.where(y < 0.018, 4.5 * y, 1.099 * np.maximum(y, 1e-12) ** 0.45 - 0.099)
    else:
        code = np.maximum(y, 0) ** (1 / gamma)
    t = srgb_decode(np.minimum(code, 1.0))
    out = p3 * (t / np.maximum(y, 1e-12))[..., None]
    out = np.where((y > 0)[..., None], out, 0.0)
    return pull_to_grey(out, t[..., None])


class Packed:
    """Reference renderer reading a packed look file (what the device reads)."""

    def __init__(self, path):
        b = Path(path).read_bytes()
        assert b[:8] == b"MCOLLOOK"
        _, self.kind = struct.unpack("<II", b[8:16])
        at = 16
        if self.kind == 10:
            import m9_engine as M
            self.params = M.decode(b)
        elif self.kind == 16:
            import m240_engine as M
            self.params = M.decode(b)
        elif self.kind == 17:
            import m10r_engine as M
            self.params = M.decode(b)
        elif self.kind == 11:
            import firmware_engines as F
            self.params = F.decode(self.kind, b)
        elif self.kind == 13:
            import x100vi_engine as X
            self.params = X.decode(b)
            self.params["mode_d"] = Path(path).stem == "x100vi_reala_ace"
        elif self.kind == 15:
            grid, count = struct.unpack("<II", b[at:at + 8]); at += 8
            self.adobe_temperatures = np.frombuffer(b[at:at + 4 * count], "<f4").astype(np.float64); at += 4 * count
            n_floats = grid ** 3 * 3
            self.adobe_tables = []
            for _ in range(count):
                self.adobe_tables.append(np.frombuffer(b[at:at + n_floats * 2], "<f2").astype(np.float64).reshape(grid, grid, grid, 3))
                at += n_floats * 2
            assert at == len(b)
        elif self.kind == 12:
            kind, gamma = struct.unpack("<If", b[at:at + 8])
            at += 8
            curve, gain_ev = None, 0.0
            if kind == 3:
                n = struct.unpack("<I", b[at:at + 4])[0]
                curve = np.frombuffer(b[at + 4:at + 4 + 4 * n], "<f4").astype(np.float64)
                gain_ev = struct.unpack("<f", b[at + 4 + 4 * n:at + 8 + 4 * n])[0]
                at += 8 + 4 * n
            assert at == len(b)
            self.params = (kind, gamma, curve, gain_ev)
        elif self.kind == 7:
            ev, il1, il2 = struct.unpack("<3f", b[at:at + 12]); at += 12
            cm1 = np.frombuffer(b[at:at + 36], "<f4").astype(np.float64).reshape(3, 3); at += 36
            cm2 = np.frombuffer(b[at:at + 36], "<f4").astype(np.float64).reshape(3, 3); at += 36
            words = np.frombuffer(b[at:at + 0x168 * 4], "<i4").astype(np.int64); at += 0x168 * 4
            atlas = np.frombuffer(b[at:at + 1024 * 324 * 4], "<i4").astype(np.int64); at += 1024 * 324 * 4
            has_icc = struct.unpack("<I", b[at:at + 4])[0]; at += 4
            icc = None
            if has_icc:
                grid, n, m = struct.unpack("<3I", b[at:at + 12]); at += 12
                f = lambda k: np.frombuffer(b[at:at + 4 * k], "<f4").astype(np.float64)
                inp = f(3 * n).reshape(3, n); at += 12 * n
                clut = f(3 * grid ** 3).reshape(grid, grid, grid, 3); at += 12 * grid ** 3
                out = f(3 * m).reshape(3, m); at += 12 * m
                x2t = f(9).reshape(3, 3); at += 36
                white = f(3); at += 12
                sizes = struct.unpack("<3I", b[at:at + 12]); at += 12
                trc = []
                for k in sizes:
                    trc.append(f(k)); at += 4 * k
                icc = dict(grid=grid, inp=inp, clut=clut, out=out, xyz_to_target=x2t, white=white, trc=trc)
            self.params = dict(engine_ev=ev, il1=il1, il2=il2, cm1=cm1, cm2=cm2, words=words, atlas=atlas, icc=icc)
        elif self.kind in (3, 4, 5):
            if self.kind == 3:
                self.params = dict(zip(("contrast", "hue"), struct.unpack("<2f", b[at:at + 8])))
            elif self.kind == 4:
                self.params = dict(zip(("black", "white", "toe", "shoulder"), struct.unpack("<4f", b[at:at + 16])))
            else:
                self.params = dict(zip(("black", "white"), struct.unpack("<2f", b[at:at + 8])))
        elif self.kind == 1:
            self.grey, self.gain, self.clip, il1, il2 = struct.unpack("<5f", b[at:at + 20]); at += 20
            at += 72
            take = lambda n: np.frombuffer(b[at:at + n * 2], "<f2").astype(np.float64)
            self.curve = take(2048); at += 4096
            self.low = take(33 ** 3 * 3).reshape(33, 33, 33, 3); at += 33 ** 3 * 6
            self.high = take(33 ** 3 * 3).reshape(33, 33, 33, 3)
        else:
            _, self.in_scale, _ = struct.unpack("<Iff", b[at:at + 12]); at += 12
            self.film = np.frombuffer(b[at:at + 65 ** 3 * 6], "<u2").astype(np.float64).reshape(65, 65, 65, 3) / 65535

    def sensor_input(self):
        """The Leica cameras render the sensor's own RGB (master_style.h sensorInput)."""
        return self.kind in (10, 16, 17)

    def render_sensor(self, sensor, lens, neutral, path, param=None):
        """Sensor RGB with the frame's grey at 0.18 (n, 3), the lens' scene profile and the sensor neutral of the frame's white."""
        import leica_sensor
        return leica_sensor.render(self.kind, self.params, sensor, lens, neutral, path, param)

    def render(self, prophoto, cct, param=None):
        """param: the key's look parameters (up to four, NaN / None = the file's default), clamped as master_core.cpp."""
        if self.kind == 16:
            import m240_engine as M
            at = lambda i: 0.0 if (param is None or len(param) <= i or param[i] is None or not np.isfinite(param[i])) else float(param[i])
            return M.render(self.params, prophoto, cct, contrast=at(0), saturation=at(1))
        if self.kind == 17:
            import m10r_engine as M
            at = lambda i: 0.0 if (param is None or len(param) <= i or param[i] is None or not np.isfinite(param[i])) else float(param[i])
            return M.render(self.params, prophoto, cct, contrast=at(0), saturation=at(1))
        if self.kind == 10:
            import m9_engine as M
            at = lambda i: 0.0 if (param is None or len(param) <= i or param[i] is None or not np.isfinite(param[i])) else float(param[i])
            return M.render(self.params, prophoto, cct, contrast=at(0), saturation=at(1), mono=at(2))
        if self.kind == 11:
            import firmware_engines as F
            return F.render(self.kind, self.params, prophoto, cct)
        if self.kind == 13:
            import x100vi_engine as X
            hi = 0.0 if (param is None or len(param) < 1 or param[0] is None or not np.isfinite(param[0])) else float(param[0])
            sh = 0.0 if (param is None or len(param) < 2 or param[1] is None or not np.isfinite(param[1])) else float(param[1])
            def at(i):
                return 0.0 if (param is None or len(param) <= i or param[i] is None or not np.isfinite(param[i])) else float(param[i])
            return X.render(self.params, prophoto, cct, highlight=hi, shadow=sh, wb_r=at(2), wb_b=at(3), color_step=at(4), color_chrome=at(5), color_chrome_blue=at(6), dr=200 if at(7) >= 0.5 else 100)
        if self.kind == 15:
            p3 = np.asarray(prophoto, np.float64) @ PROPHOTO_TO_P3.T
            lum = 0.2289746 * p3[..., 0] + 0.6917385 * p3[..., 1] + 0.0792869 * p3[..., 2]
            mn = p3.min(axis=-1)
            r = np.divide(lum - mn, lum, out=np.zeros_like(lum), where=lum > 0)
            th, margin = 0.95, 0.05
            u_gc = np.maximum(r - th, 0.0) / margin
            s = np.where(r > th, (th + margin * (u_gc / (1.0 + u_gc))) / np.maximum(r, 1e-12), 1.0)
            p3 = np.where(lum[..., None] > 0, lum[..., None] + s[..., None] * (p3 - lum[..., None]), 0.0)
            x = np.maximum(p3, 0.0)
            k_top, k_norm, k_stops = 2.88, 0.8, 7.0
            u = np.where(
                x <= k_top,
                k_norm * pp_encode(x / k_top),
                np.minimum(k_norm + (1.0 - k_norm) * np.log2(np.maximum(x, k_top) / k_top) / k_stops, 1.0),
            )
            t = self.adobe_temperatures
            k = float(np.clip(cct or 6504, t[0], t[-1]))
            hi = 0 if len(t) == 1 else int(min(max(np.searchsorted(t, k, side="left"), 1), len(t) - 1))
            lo = max(hi - 1, 0)
            w = 0.0 if hi == lo else (1.0 / k - 1.0 / t[lo]) / (1.0 / t[hi] - 1.0 / t[lo])
            table = self.adobe_tables[lo] * (1.0 - w) + self.adobe_tables[hi] * w
            return np.clip(trilinear(table, u), 0.0, 1.0)
        if self.kind == 12:
            kind, gamma, curve, gain_ev = self.params
            if kind == 2 and param is not None and param[0] is not None and np.isfinite(param[0]):
                gamma = float(np.clip(param[0], 1.0, 4.0))
            return render_basic(kind, gamma, prophoto, curve, gain_ev)
        if self.kind == 7:
            return render_canon(self.params, prophoto, cct)
        if self.kind in (3, 4, 5):
            params = dict(self.params)
            for name, v, (lo, hi) in zip(PARAM_NAMES[self.kind], param if param is not None else [], PARAM_RANGES[self.kind]):
                if v is not None and np.isfinite(v):
                    params[name] = float(np.clip(v, lo, hi))
            return render_dt(self.kind, params, prophoto)
        if self.kind == 1:
            lx = Lumix.__new__(Lumix)
            lx.curve, lx.low, lx.high, lx.gain, lx.clip, lx.grey = (self.curve, self.low, self.high,
                                                                  self.gain, self.clip, self.grey)
            return Lumix.render(lx, prophoto, cct)
        fm = Film()
        fm.film = self.film
        return Film.render(fm, prophoto)


if __name__ == "__main__":
    out = Path(sys.argv[1])
    out.mkdir(parents=True, exist_ok=True)
    grey = lumix_grey()
    print("Lumix 18 % grey (S9 camera units):", round(grey, 5))
    for style in LUMIX_STYLES:
        (out / f"lumix_{style}.bin").write_bytes(pack_lumix(style, grey))
    for name, kind in DT_LOOKS.items():
        (out / f"{name}.bin").write_bytes(pack_dt(kind))
    for name, style in CANON_LOOKS.items():
        (out / f"{name}.bin").write_bytes(pack_canon(style))
    for name, (kind, gamma) in BASIC_LOOKS.items():
        (out / f"{name}.bin").write_bytes(pack_basic(kind, gamma))
    for p in sorted(out.glob("*.bin")):
        print(p.name, p.stat().st_size)
