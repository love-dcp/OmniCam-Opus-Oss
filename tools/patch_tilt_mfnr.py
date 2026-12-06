"""Tilt-shift photos take the plain MFNR chain: the four decision files shipped in module/payload.

The models that ship tilt-shift keep it out of the TurboHDR / HybridRaw families and let it fall to the
plain MFNR chain (ISP-rendered NV12, no HDR-referred intermediate). Here the same is done with one
prerequisite placed after PREREQUISITES_PRIVACY_NOLINT: a tilt-shift photo goes straight to ALGO_MFNR.
BasicTone is no longer needed to turn a 10-bit buffer into 8 bit, so its tilt-shift branch
(SINGLE_ALGO_BASIC_TONE, REAR_NORMAL with tiltshift_open) is removed.

The tilt-shift mode also has to ask for the use case that carries the capture_yuv streams
(hook/tilt/TiltShiftCapture).
"""
from __future__ import annotations

import json
import re
from pathlib import Path

PROJECT = Path(__file__).resolve().parent.parent
PAYLOAD = PROJECT / "module/payload"
DECISION = "oplus_camera_preview_decision_config.json"
FILES = [
    PAYLOAD / DECISION,
    PAYLOAD / "unlock25mp" / DECISION,
    PAYLOAD / "face200m" / DECISION,
    PAYLOAD / "face200m/unlock25mp" / DECISION,
]

# X8U keeps a different tree: no PREREQUISITES_PRIVACY_NOLINT and no BasicTone tilt branch, and the
# chain starts PREREQUISITES_VIDEO -> PREREQUISITES_QUADCFA. There the node is spliced right after
# PREREQUISITES_VIDEO and the chain resumes at QUADCFA, so the only request whose route changes is
# the tilt-shift one (REAR_NORMAL with tiltshift_open != 0). The unlock25mp copy is the one the
# camera reads while the 25MP switch is on, so it needs the same node.
PKJ110 = PROJECT / "module/payload_pkj110"
PKJ110_FILES = [
    PKJ110 / "pop_decision.json",
    PKJ110 / "unlock25mp" / DECISION,
]
PKJ110_ANCHOR = "PREREQUISITES_VIDEO"
PKJ110_RESUME = "PREREQUISITES_QUADCFA"

ENTRY = {
    "mode": "PREREQUISITES_TILT_SHIFT_MFNR",
    "condition": {"and": {
        "eq": ["captureMode", "APS_CAPMODE_REAR_NORMAL"],
        # tiltshift_open is the decision parameter, and the only one that works: the engine's own
        # parameter table in /odm/lib64/libAlgoInterface.so lists it, and a capture taken with this
        # condition comes out of the tree as ALGO_MFNR with aps_algo_hybridraw gone (measured on the
        # device). tilt_shift_type is NOT a decision parameter - it is one of the request metadata
        # keys the app writes (alongside tilt_shift_center_position, tilt_shift_rotate_angle and
        # tilt_shift_preview_size), so a condition on it never matched and every tilt-shift photo
        # kept falling through to HybridRaw.
        "not_eq": ["paramsHolder->tiltshift_open", 0],
    }},
    "prerequisiteResult": None,
    "nextMode": "PREREQUISITES_MFNR_CHDR_NOLINT",
    "childMode": "ALGO_MFNR",
}

# Copies patched while the parameter name was believed to be tilt_shift_type; rewrite them in place.
STALE_PARAM = "paramsHolder->tilt_shift_type"
GOOD_PARAM = "paramsHolder->tiltshift_open"

BASIC_TONE_TILT_BRANCH = re.compile(
    r'\s*"and5"\s*:\s*\{\s*"eq"\s*:\s*\[\s*"captureMode",\s*"APS_CAPMODE_REAR_NORMAL"\s*\],'
    r'\s*"not_eq"\s*:\s*\[\s*"paramsHolder->tiltshift_open",\s*0\s*\]\s*\},')
PRIVACY_TAIL = re.compile(
    r'("mode"\s*:\s*"PREREQUISITES_PRIVACY_NOLINT".*?"nextMode"\s*:\s*")PREREQUISITES_MFNR_CHDR_NOLINT'
    r'(",\s*"childMode"\s*:\s*"ALGO_PRIVACY_BK_MFNR"\s*\},)', re.S)


def entry_text(colon: str) -> str:
    """The new node in the file's own style: the shipped base file has no space after the colon, the generated ones do."""
    lines = json.dumps(ENTRY, indent=2, separators=(",", colon)).split("\n")
    return "\n".join("      " + line for line in lines)


def patch(text: str) -> str:
    if '"PREREQUISITES_TILT_SHIFT_MFNR"' in text:
        return text.replace(STALE_PARAM, GOOD_PARAM)  # already patched
    colon = ": " if '"mode": ' in text else ":"
    start = re.search(r'"mode"\s*:\s*"SINGLE_ALGO_BASIC_TONE"', text).start()
    branch = BASIC_TONE_TILT_BRANCH.search(text, start)
    text = text[:branch.start()] + text[branch.end():]
    return PRIVACY_TAIL.sub(
        lambda m: m.group(1) + ENTRY["mode"] + m.group(2) + "\n" + entry_text(colon) + ",", text, count=1)


def node_end(text: str, mode: str) -> tuple[int, int]:
    """Span of the prerequisite object whose "mode" is `mode`, by brace matching (strings skipped)."""
    at = re.search(r'"mode"\s*:\s*"' + re.escape(mode) + r'"', text).start()
    start = text.rindex("{", 0, at)
    depth, i, in_string = 0, start, False
    while i < len(text):
        ch = text[i]
        if in_string:
            if ch == "\\":
                i += 2
                continue
            if ch == '"':
                in_string = False
        elif ch == '"':
            in_string = True
        elif ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return start, i + 1
        i += 1
    raise ValueError(f"unbalanced object for {mode}")


def patch_pkj110(text: str) -> str:
    """Splice the tilt node after PREREQUISITES_VIDEO; the chain resumes at PREREQUISITES_QUADCFA."""
    if '"PREREQUISITES_TILT_SHIFT_MFNR"' in text:
        return text.replace(STALE_PARAM, GOOD_PARAM)
    colon = ": " if '"mode": ' in text else ":"
    start, end = node_end(text, PKJ110_ANCHOR)
    node = text[start:end]
    tail = f'"nextMode"{colon}"{PKJ110_RESUME}"'
    if tail not in node:
        raise ValueError(f"{PKJ110_ANCHOR} does not resume at {PKJ110_RESUME}")
    entry = dict(ENTRY, nextMode=PKJ110_RESUME)
    lines = json.dumps(entry, indent=2, separators=(",", colon)).split("\n")
    # Same indentation as the anchor object it is inserted next to.
    pad = text[text.rindex("\n", 0, start) + 1:start]
    block = "\n".join(pad + line for line in lines)
    node = node.replace(tail, f'"nextMode"{colon}"{ENTRY["mode"]}"')
    return text[:start] + node + ",\n" + block + text[end:]


if __name__ == "__main__":
    for path in FILES:
        path.write_text(patch(path.read_text(encoding="utf-8")), encoding="utf-8", newline="\n")
        print("tilt-shift MFNR:", path.relative_to(PROJECT))
    for path in PKJ110_FILES:
        path.write_text(patch_pkj110(path.read_text(encoding="utf-8")), encoding="utf-8", newline="\n")
        print("tilt-shift MFNR (X8U):", path.relative_to(PROJECT))
