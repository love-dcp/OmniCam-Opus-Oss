"""Leica M10-R in-camera JPEG look (firmware 40.26.35.51), kind 17: packer and reference renderer.

The M10-R imaging pipeline (`IMG-System` B2Y + `IMG-CA9 System` ColorSpec), without noise reduction, white balance, or sharpening:
  - Contrast has 3 steps (low / medium / high = -1..1, 0 = default medium): isotropic RGB multiplier in ProPhoto D50 linear
    domain, indexed by `Y = tone_weights · pro >> 1` (`10240 x u16` per step, `32768 = 1.0`).
  - Saturation has 3 steps in Color (`low / medium / high = -1..1`, `0.8501 / 1.0000 / 1.19995`) and 1 fixed step in Monochrome (`0.0`).
  - CC0 is recomputed per frame from the white the camera itself would see (AnyCam anycam/engines/m10r.py, --wb camera): the frame's
    white meets the M10-R Adobe Standard ColorMatrix, which gives the white-balance gain; the firmware's own `cm_lt` (2850 K) /
    `cm_ht` (6807 K), interpolated in 1/T, turn that gain back into the firmware white and CCT (a fixed point), which drive CC0 with
    the Bradford CAT from D50
    to scene white; CC1 maps ProPhoto D50 to linear sRGB; DIFF_GAMMA maps `[0..32767]` to `[0..16383]` sRGB code; BT.601 YCbCr
    scales `(Cb, Cr)` by `sat_scale`.
Exposure (AnyCam anycam/engines): the camera's raw = scene (18 % grey at 0.18) x 2^(EV - BE) in [0, 1] of its white level, the
same for its AWB and its rendering. BE_M10R = 0.75 (the firmware puts the 18 % grey at 1602 of 15000, 10.7 %), white level 15000 (14 bits). On the device the
14-bit WB camera RGB is the sensor RGB bridged into the M10-R raw (leica_sensor.py); `render` takes a scene (ProPhoto D50) under the
white of a CCT: the M10-R Adobe Standard HueSatMap inverted, the Adobe forward matrix to the camera RGB.

Binary layout (kind = 17):
  8B  "MCOLLOOK", u32 version = 1, u32 kind = 17
  u32 sat_steps (3 color, 1 monochrome), f32 t_lt, f32 t_ht
  f32[9] fm1 (2856 K), f32[9] fm2 (6504 K)
  f32[9] cm_lt, f32[9] cm_ht, f32[9] xyz_to_pro, f32[9] pro_to_srgb
  f32[3] tone_weights, u16[3 * 10240] tone_gain, u16[32768] diff_gamma
  f32[9] yc_matrix, f32[sat_steps] sat_scales
  u32 hue_divs, u32 sat_divs, f32 dcp_t1, f32 dcp_t2, f32 hs1[hue*sat*3], f32 hs2[hue*sat*3]
"""
import struct
from pathlib import Path
import numpy as np

MODES = ("color", "monochrome")
KIND = 17
TONE_LEN = 10240
DG_LEN = 32768
BE = 0.75
WHITE_LEVEL = 15000.0


def pack(params_npz, out, mode="color"):
    p = np.load(params_npz)
    assert mode in MODES, mode
    sat_scales = p["sat_scales"][:3] if mode == "color" else p["sat_scales"][3:4]
    sat_steps = len(sat_scales)
    tone = p["tone_gain"]
    assert tone.shape == (3, TONE_LEN) and int(tone.max()) <= 65535
    dg = p["diff_gamma"]
    assert dg.shape == (DG_LEN,) and int(dg.max()) <= 65535

    hs1 = p["hsm1"].astype("<f4")
    hs2 = p["hsm2"].astype("<f4")
    _, hd, sd, _ = hs1.shape

    b = bytearray(b"MCOLLOOK")
    b += struct.pack("<II", 1, KIND)
    b += struct.pack("<Iff", sat_steps, float(p["t_lt"]), float(p["t_ht"]))
    for m in (p["fm1"], p["fm2"], p["cm_lt"], p["cm_ht"], p["xyz_to_pro"], p["pro_to_srgb"]):
        b += np.asarray(m, dtype="<f4").tobytes()
    b += np.asarray(p["tone_weights"], dtype="<f4").tobytes()
    b += tone.astype("<u2").tobytes()
    b += dg.astype("<u2").tobytes()
    b += np.asarray(p["yc_matrix"], dtype="<f4").tobytes()
    b += np.asarray(sat_scales, dtype="<f4").tobytes()
    b += struct.pack("<IIff", hd, sd, float(p["dcp_t1"]), float(p["dcp_t2"]))
    b += hs1.tobytes() + hs2.tobytes()
    Path(out).write_bytes(bytes(b))


def decode(b):
    at = 16
    sat_steps, t_lt, t_ht = struct.unpack_from("<Iff", b, at)
    at += 12
    mats = []
    for _ in range(6):
        mats.append(np.frombuffer(b, "<f4", 9, at).astype(np.float64).reshape(3, 3))
        at += 36
    fm1, fm2, cm_lt, cm_ht, xyz_to_pro, pro_to_srgb = mats
    tone_weights = np.frombuffer(b, "<f4", 3, at).astype(np.float64)
    at += 12
    tone = np.frombuffer(b, "<u2", 3 * TONE_LEN, at).reshape(3, TONE_LEN).astype(np.float64) / 32768.0
    at += 3 * TONE_LEN * 2
    dg = np.frombuffer(b, "<u2", DG_LEN, at).astype(np.float64)
    at += DG_LEN * 2
    yc_matrix = np.frombuffer(b, "<f4", 9, at).astype(np.float64).reshape(3, 3)
    at += 36
    sat_scales = np.frombuffer(b, "<f4", sat_steps, at).astype(np.float64)
    at += sat_steps * 4
    hd, sd, dcp_t1, dcp_t2 = struct.unpack_from("<IIff", b, at)
    at += 16
    n = hd * sd * 3
    hs1 = np.frombuffer(b, "<f4", n, at).astype(np.float64).reshape(1, hd, sd, 3)
    at += 4 * n
    hs2 = np.frombuffer(b, "<f4", n, at).astype(np.float64).reshape(1, hd, sd, 3)
    at += 4 * n
    assert at == len(b), (at, len(b))
    return dict(
        sat_steps=sat_steps,
        t_lt=t_lt,
        t_ht=t_ht,
        fm=(fm1, fm2),
        cm=(cm_lt, cm_ht),
        xyz_to_pro=xyz_to_pro,
        pro_to_srgb=pro_to_srgb,
        tone_weights=tone_weights,
        tone=tone,
        diff_gamma=dg,
        yc_matrix=yc_matrix,
        yc_inv=np.linalg.inv(yc_matrix),
        sat_scales=sat_scales,
        hsm=dict(hd=hd, sd=sd, t1=dcp_t1, t2=dcp_t2, table1=hs1, table2=hs2),
    )


# M10-R Adobe Standard ColorMatrix1 / 2 (XYZ -> camera), as leica_wb.cpp kM10rCm1 / kM10rCm2.
ADOBE_CM = (np.array([0.6341, -0.3301, 0.0255, -0.4841, 1.2726, 0.2354, -0.0687, 0.1987, 0.6538]).reshape(3, 3),
            np.array([0.5296, -0.1881, -0.0423, -0.5483, 1.3367, 0.2327, -0.1226, 0.2594, 0.555]).reshape(3, 3))
_MIRED = np.linspace(1e6 / 25000.0, 1e6 / 1667.0, 20001)
_T = 1e6 / _MIRED
_U = (0.860117757 + 1.54118254e-4 * _T + 1.28641212e-7 * _T ** 2) / (1.0 + 8.42420235e-4 * _T + 7.08145163e-7 * _T ** 2)
_V = (0.317398726 + 4.22806245e-5 * _T + 4.20481691e-8 * _T ** 2) / (1.0 - 2.89741816e-5 * _T + 1.61456053e-7 * _T ** 2)


def _cct(xyz):
    d = max(1e-12, xyz[0] + 15.0 * xyz[1] + 3.0 * xyz[2])
    return float(_T[int(np.argmin((_U - 4.0 * xyz[0] / d) ** 2 + (_V - 6.0 * xyz[1] / d) ** 2))])


def _cm(cms, t1, t2, cct):
    w = float(np.clip((1.0 / cct - 1.0 / t1) / (1.0 / t2 - 1.0 / t1), 0.0, 1.0)) if abs(t2 - t1) > 1e-6 else 0.5
    return cms[0] * (1.0 - w) + cms[1] * w


def firmware_white(p, cct):
    """The firmware white (XYZ, Y = 1) and CCT of the frame's white: Adobe gain, then the firmware CM fixed point (leica_wb m10rWb)."""
    import looks as L

    white = L.white_xyz(cct)
    n = _cm(ADOBE_CM, p["hsm"]["t1"], p["hsm"]["t2"], _cct(white)) @ white
    n = n / n[1]
    t, xyz = 5000.0, np.array([0.95047, 1.0, 1.08883])
    for _ in range(30):
        xyz = np.linalg.inv(_cm(p["cm"], p["t_lt"], p["t_ht"], t)) @ n
        xyz = xyz / xyz[1]
        nxt = _cct(xyz)
        if abs(1.0 / nxt - 1.0 / t) < 1e-9:
            break
        t = nxt
    return xyz, t


def render(p, pp, cct, contrast=0, saturation=0):
    """pp: linear ProPhoto D50 with 18% grey at 0.18 (n, 3). contrast: -1..1, saturation: -1..1. Returns linear P3."""
    import looks as L
    import x100vi_engine as X

    h = p["hsm"]
    w = float(np.clip((1.0 / cct - 1.0 / h["t1"]) / (1.0 / h["t2"] - 1.0 / h["t1"]), 0.0, 1.0))
    a = X.inverse_hue_sat(np.asarray(pp, np.float64), h["table1"] * (1.0 - w) + h["table2"] * w)
    xyz = a @ L.PROPHOTO_TO_XYZ.T
    fm = p["fm"][0] * (1.0 - w) + p["fm"][1] * w
    white, cct_fw = firmware_white(p, cct)
    return render_camera(p, (xyz @ np.linalg.inv(fm).T) * (2.0 ** -BE * WHITE_LEVEL), cc0_of(p, white, cct_fw), contrast, saturation)


def cc0_of(p, white, cct_fw):
    """The CA9 dynamic CC0 at the firmware's own white (XYZ, Y = 1) and CCT (leica_wb.cpp m10rCc0)."""
    import looks as L

    g_cm = float(np.clip((1.0 / cct_fw - 1.0 / p["t_ht"]) / (1.0 / p["t_lt"] - 1.0 / p["t_ht"]), 0.0, 1.0))
    ab = g_cm * p["cm"][0] + (1.0 - g_cm) * p["cm"][1]
    cam_w = ab @ white
    asn = cam_w / cam_w[1]
    ca = L.cat(L.D50, white)
    return p["xyz_to_pro"] @ np.linalg.inv(ab @ ca) @ np.diag(asn)


def render_camera(p, cam, cc0, contrast=0, saturation=0):
    """cam: the M10-R's 14-bit white-balanced raw (n, 3); cc0: its CA9 CC0. contrast, saturation: -1..1. Returns linear P3."""
    import looks as L

    cam = np.clip(cam, 0.0, None)
    pro = np.clip(cam @ cc0.T, 0.0, 16383.0)
    cs = int(np.clip(round(contrast), -1, 1)) + 1
    ss = int(np.clip(round(saturation), -1, 1)) + 1 if p["sat_steps"] == 3 else 0

    y = np.clip(pro @ p["tone_weights"], 0.0, 16383.0)
    t_idx = np.clip(np.floor(y * 0.5).astype(np.int64), 0, TONE_LEN - 1)
    pro_t = np.clip(pro * p["tone"][cs][t_idx, None], 0.0, 16383.0)

    lin = np.clip(pro_t @ p["pro_to_srgb"].T, 0.0, 32767.0)
    rgb = np.interp(lin, np.arange(DG_LEN), p["diff_gamma"]) / 16383.0

    sat_scale = float(p["sat_scales"][ss])
    if abs(sat_scale - 1.0) > 1e-6:
        ycc = rgb @ p["yc_matrix"].T
        ycc[:, 1:] *= sat_scale
        rgb = np.clip(ycc @ p["yc_inv"].T, 0.0, 1.0)
    else:
        rgb = np.clip(rgb, 0.0, 1.0)

    lin_srgb = L.srgb_decode(rgb)
    return np.clip(lin_srgb @ L.SRGB_TO_P3.T, 0.0, 1.0)
