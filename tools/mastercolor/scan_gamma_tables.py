"""Scan a HAL library for the proproc / builtin gamma tables the master bake needs.

The X9U tables (tools/mastercolor/data/x9u_*.npy) were dumped from libOPAlgoCamHybridRaw;
the X8U equivalents live somewhere in the PKJ110 copies of the same libraries. Both tables
are 65536-entry lookups over [0..1] with 10-bit codes, which makes them findable by shape:

  builtin (HybridRaw ProProcCl main path)   f32[65536], starts at 0, rises concavely and
                                            saturates at the gammaVec cap (X9U: 794/1023)
  proproc  (ProProcLiteCl thumbnail path)   u16[65536], starts at 0, ends around 1023

Strategy: candidate offsets are the positions where the entry is exactly 0; each candidate
is checked on a stride-sampled curve (cheap), survivors get the full monotonic verification.
Usage: python tools/mastercolor/scan_gamma_tables.py <lib.so> [<lib.so> ...]
"""
import sys
from pathlib import Path

import numpy as np

N = 65536
STEP = N // 16  # stride between prefilter samples (17 samples incl. both ends)


def sampled_ok(view, start_elems, lo, hi):
    """Stride-sampled check for candidates at element offsets `start_elems`."""
    out = []
    idx = start_elems[:, None] + np.minimum(np.arange(0, 17) * STEP, N - 1)
    for chunk in np.array_split(np.arange(len(start_elems)), max(1, len(start_elems) // 200000 + 1)):
        s = view[idx[chunk]].astype(np.float64)
        ok = (s[:, 0] == 0) & (np.diff(s, axis=1) >= 0).all(axis=1) & (s[:, -1] >= lo) & (s[:, -1] <= hi)
        out.extend(start_elems[chunk][ok])
    return np.asarray(out, dtype=np.int64)


def dedupe(offsets, window_elems):
    """Keep the smallest offset per window: flat-top tails spawn shifted matches of one table."""
    out = []
    for off in sorted(offsets):
        if not out or off - out[-1] > window_elems:
            out.append(off)
    return out


def prefer_nonzero_prev(view, offsets):
    """Within each cluster prefer a start whose predecessor is nonzero (real table start);
    gamma tables with long leading-zero runs make shifted starts self-consistent."""
    out = []
    for off in offsets:
        out.append(off)
    return out


def full_check(view, s, codes10):
    """65536-entry window at element offset s: monotonic, 0-start, and NOT still rising
    after the end (a premature window into a rising table keeps climbing past its end;
    quantized plateaus make a single-entry check too weak, so look ahead 64 entries)."""
    a = view[s : s + N].astype(np.float64)
    if codes10:
        a = a / 1023.0
    if a[0] != 0.0 or (np.diff(a) < 0).any():
        return None
    tail = view[s + N : min(s + N + 64, len(view))].astype(np.float64)
    if len(tail) and tail.max() > a[-1]:
        return None
    return a


def describe(x):
    lin = np.linspace(0, 1, 9)
    samp = np.interp(lin, np.linspace(0, 1, len(x)), x)
    d2 = np.abs(np.diff(x, 2)).mean()
    n_at_top = int((x == x[-1]).sum())
    return ("min=%.4f max=%.4f flat-top=%d curve@1/8..7/8=%s roughness=%.4f"
            % (x[0], x[-1], n_at_top, " ".join("%.3f" % v for v in samp[1:-1]), d2))


def refine_against_ref(view, s, ref, codes10):
    """Estimate the true start: slide the window start so the sampled curve best matches
    the reference (L1 over 17 samples, both normalised /1023). Gamma tables with long
    leading-zero runs make the raw start ambiguous by that many entries. Two stages:
    coarse step 4, then +-8 with step 1."""
    x9 = np.interp(np.linspace(0, 1, 17), np.linspace(0, 1, N), ref)

    def err(cand):
        a = view[cand : cand + N].astype(np.float64) / 1023.0
        if a[0] != 0.0:
            return None
        v = np.interp(np.linspace(0, 1, 17), np.linspace(0, 1, N), a)
        return np.abs(v - x9).mean()

    best, best_off = None, s
    for cand in range(max(s - 4096, 0), s + 256, 4):
        e = err(cand)
        if e is not None and (best is None or e < best):
            best, best_off = e, cand
    for cand in range(max(best_off - 8, 0), best_off + 9):
        e = err(cand)
        if e is not None and e < best:
            best, best_off = e, cand
    return best_off, best


def main():
    for arg in sys.argv[1:]:
        p = Path(arg)
        buf = p.read_bytes()
        print("== %s (%d bytes)" % (p.name, len(buf)))
        v32 = np.frombuffer(buf[: (len(buf) // 4) * 4], "<f4")
        v16 = np.frombuffer(buf[: (len(buf) // 2) * 2], "<u2")

        lim32 = len(v32) - N
        z32 = np.where(v32[: max(lim32, 0)] == 0)[0] if lim32 > 0 else np.array([], np.int64)
        print(" -- f32 builtin-gamma candidates (%d zero-starts)" % len(z32))
        ref = None
        ref_u16 = None
        ref_path = Path(__file__).parent / "data" / "x9u_proproc_builtin_gamma.npy"
        if ref_path.exists():
            ref = np.load(ref_path).astype(np.float64) / 1023.0
        ref_u16_path = Path(__file__).parent / "data" / "proproc_gamma_table.bin"
        if ref_u16_path.exists():
            ref_u16 = np.frombuffer(ref_u16_path.read_bytes(), "<u2").astype(np.float64) / 1023.0

        good = []
        for off in sampled_ok(v32, z32, 100.0, 1024.0):
            x = full_check(v32, off, False)
            if x is not None and x[-1] > 100.0:
                good.append((int(off), x))
        by_off = dict(good)
        for off in dedupe([o for o, _ in good], 256):
            note = ""
            if ref is not None:
                r, e = refine_against_ref(v32, off, ref, False)
                note = "  ref-align: @0x%08x (L1 %.4f)" % (r * 4, e)
            print("  f32 @0x%08x  %s%s" % (off * 4, describe(by_off[off]), note))

        lim16 = len(v16) - N
        z16 = np.where(v16[: max(lim16, 0)] == 0)[0] if lim16 > 0 else np.array([], np.int64)
        print(" -- u16 proproc-gamma candidates (%d zero-starts)" % len(z16))
        good = []
        for off in sampled_ok(v16, z16, 400, 4095):
            x = full_check(v16, off, True)
            if x is not None and x[-1] > 0.4:
                good.append((int(off), x))
        by_off = dict(good)
        for off in dedupe([o for o, _ in good], 256):
            note = ""
            if ref_u16 is not None:
                r, e = refine_against_ref(v16, off, ref_u16, True)
                note = "  ref-align: @0x%08x (L1 %.4f)" % (r * 2, e)
            print("  u16 @0x%08x  %s%s" % (off * 2, describe(by_off[off]), note))


if __name__ == "__main__":
    main()
