"""Reference of the Leica styles' sensor-RGB chain (app/src/main/cpp/leica_frame.h) on AnyCam's dual-DCP bridge.

The device bakes the Leica looks from the sensor RGB (the frame's post-CCM linear light through the inverse CCM, divided by the frame's
AWB gains), puts the frame's 18 % grey at 0.18, bridges it into the Leica camera's raw under the scene white (lens Adobe Standard ->
Leica Adobe Standard, AnyCam anycam/core/bridge.py) at the camera's exposure (2^(EV - BE) of its white level, AnyCam's) and applies the
camera's white-balance gain of that white before its kernel. Here:
the frame's own white (the lens profile's white of the sensor neutral), as the device's white balance "follow the frame".
"""
import sys
from pathlib import Path

import numpy as np
import torch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import refs  # noqa: E402

sys.path.insert(0, str(refs.ANYCAM))
from anycam.core.bridge import DualDcpBridge  # noqa: E402
from anycam.core.dcp import DcpProfile  # noqa: E402

import export_scene  # noqa: E402

# Adobe Standard ColorMatrix1 / 2 of the Leica cameras (leica_wb.cpp kM9Cm1 .. kM240Cm2; AnyCam engines).
M9_CM = [np.array([[0.6433, -0.2244, 0.0626], [-0.2873, 0.9694, 0.3728], [-0.0204, 0.1456, 0.8029]]),
         np.array([[0.6687, -0.1751, -0.0291], [-0.3556, 1.1373, 0.2492], [-0.0548, 0.2204, 0.7146]])]
M10R_CM = [np.array([[0.6341, -0.3301, 0.0255], [-0.4841, 1.2726, 0.2354], [-0.0687, 0.1987, 0.6538]]),
           np.array([[0.5296, -0.1881, -0.0423], [-0.5483, 1.3367, 0.2327], [-0.1226, 0.2594, 0.555]])]
M240_CM = [np.array([[0.7943, -0.2597, -0.0716], [-0.4639, 1.4357, 0.0141], [-0.0587, 0.2188, 0.7608]]),
           np.array([[0.7199, -0.2140, -0.0712], [-0.4005, 1.3327, 0.0649], [-0.0810, 0.2521, 0.6673]])]


def lens_profile(lens):
    for name, _, file in export_scene.LENSES:
        if name == lens:
            return DcpProfile(refs.ADOBE_DCP / file)
    raise KeyError(lens)


def camera_profile(cm, p):
    """A Leica camera's Adobe Standard profile from its ColorMatrix and a decoded look's ForwardMatrix and HueSatMap."""
    h = p["hsm"]
    return DcpProfile(cm=cm, fm=[p["fm"][0], p["fm"][1]], hsm=[h["table1"].reshape(h["hd"], h["sd"], 3), h["table2"].reshape(h["hd"], h["sd"], 3)],
                      t1=h["t1"], t2=h["t2"])


def to_camera(sensor, src, dst, white, gain, k, rounds):
    """Sensor RGB (grey at 0.18) -> the camera's white-balanced raw under `white`, times k."""
    bridge = DualDcpBridge(src, dst, white, k, True, torch.device("cpu"), inverse="iterate", rounds=rounds)
    out = bridge(torch.as_tensor(np.asarray(sensor, np.float64), dtype=torch.float32)).numpy().astype(np.float64)
    return out * np.asarray(gain, np.float64)


def frame_white(src, dst, neutral):
    """The frame's own white (XYZ, Y = 1) and the camera's gain of it."""
    white, _ = src.white_of_neutral(np.asarray(neutral, np.float64))
    n, _ = dst.neutral_of_white(white)
    return white, 1.0 / n


def render(kind, p, sensor, lens, neutral, path, param):
    """Sensor RGB with the frame's grey at 0.18 (n, 3) -> linear P3, the frame's own white, the look's default exposure."""
    rounds = 4 if path == "preview" else 24
    at = lambda i: 0.0 if (param is None or len(param) <= i or param[i] is None or not np.isfinite(param[i])) else float(param[i])
    src = lens_profile(lens)
    if kind == 10:
        import m9_engine as M
        dst = camera_profile(M9_CM, p)
        white, gain = frame_white(src, dst, neutral)
        cam = to_camera(sensor, src, dst, white, gain, 2.0 ** -M.BE, rounds)
        return M.render_camera(p, cam, contrast=at(0), saturation=at(1), mono=at(2))
    if kind == 16:
        import m240_engine as M
        dst = camera_profile(M240_CM, p)
        white, gain = frame_white(src, dst, neutral)
        cam = to_camera(sensor, src, dst, white, gain, 2.0 ** -M.BE * M.WHITE_LEVEL, rounds)
        return M.render_camera(p, cam, contrast=at(0), saturation=at(1))
    if kind == 17:
        import m10r_engine as M
        dst = camera_profile(M10R_CM, p)
        white, gain = frame_white(src, dst, neutral)
        fw = DcpProfile(cm=[p["cm"][0], p["cm"][1]], t1=p["t_lt"], t2=p["t_ht"])
        white_fw, cct_fw = fw.white_of_neutral(1.0 / gain)
        cam = to_camera(sensor, src, dst, white, gain, 2.0 ** -M.BE * M.WHITE_LEVEL, rounds)
        return M.render_camera(p, cam, M.cc0_of(p, white_fw, cct_fw), contrast=at(0), saturation=at(1))
    raise ValueError(kind)
