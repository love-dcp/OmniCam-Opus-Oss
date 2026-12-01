#!/usr/bin/env python3
"""Numeric comparison of an original still vs the light-rebaked still.

Usage: python tools/compare_bake.py orig.jpg baked.jpg
Prints tone-wise gain distribution, per-block gain stats, chroma drift and
high-frequency (detail) preservation, all computed in row bands to keep RAM low.
"""
import sys
import numpy as np
from PIL import Image

BAND = 256


def luma(a):
    # a: HxWx3 uint8 -> float32 luma
    return (0.299 * a[..., 0] + 0.587 * a[..., 1] + 0.114 * a[..., 2]).astype(np.float32)


def main(orig_p, baked_p):
    io = Image.open(orig_p)
    ib = Image.open(baked_p)
    print("size orig =", io.size, " baked =", ib.size)
    print("mode orig =", io.mode, " baked =", ib.mode)
    if io.size != ib.size:
        print("!! size mismatch, abort")
        return
    W, H = io.size

    # --- global accumulators ---
    tone_edges = np.array([0, 16, 32, 48, 64, 80, 96, 112, 128, 144, 160, 176, 192, 208, 224, 240, 256])
    tone_sum_o = np.zeros(len(tone_edges) - 1)
    tone_sum_b = np.zeros(len(tone_edges) - 1)
    tone_cnt = np.zeros(len(tone_edges) - 1)

    sum_o = 0.0
    sum_b = 0.0
    n = 0
    dsum = 0.0  # mean abs per-pixel luma diff

    block_gains = []
    chroma_delta = []

    lap_o_sum = 0.0
    lap_b_sum = 0.0

    for y0 in range(0, H, BAND):
        y1 = min(y0 + BAND, H)
        io.seek(0)
        # decode only the band: use crop on a per-band reload (PIL decodes whole
        # file but crop keeps the working set small)
        ao = np.asarray(io.crop((0, y0, W, y1)).convert("RGB"), dtype=np.uint8)
        ab = np.asarray(ib.crop((0, y0, W, y1)).convert("RGB"), dtype=np.uint8)
        lo = luma(ao)
        lb = luma(ab)

        sum_o += float(lo.sum())
        sum_b += float(lb.sum())
        n += lo.size
        dsum += float(np.abs(lb - lo).sum())

        idx = np.digitize(lo, tone_edges) - 1
        idx = np.clip(idx, 0, len(tone_edges) - 2)
        for k in range(len(tone_edges) - 1):
            m = idx == k
            if m.any():
                tone_cnt[k] += m.sum()
                tone_sum_o[k] += float(lo[m].sum())
                tone_sum_b[k] += float(lb[m].sum())

        # per 16x16 block gain
        bh, bw = (y1 - y0) // 16 * 16, W // 16 * 16
        if bh > 0 and bw > 0:
            bo = lo[:bh, :bw].reshape(bh // 16, 16, bw // 16, 16).mean(axis=(1, 3))
            bb = lb[:bh, :bw].reshape(bh // 16, 16, bw // 16, 16).mean(axis=(1, 3))
            ok = bo > 3.0
            g = np.where(ok, bb / np.maximum(bo, 1e-3), 1.0)
            block_gains.append(g.ravel())

        # chroma drift (R-B balance) on 16x16 blocks
        if bh > 0 and bw > 0:
            co = (ao[:bh, :bw, 0].astype(np.int16) - ao[:bh, :bw, 2].astype(np.int16))
            cb = (ab[:bh, :bw, 0].astype(np.int16) - ab[:bh, :bw, 2].astype(np.int16))
            chroma_delta.append((cb.astype(np.float32) - co.astype(np.float32)).ravel())

        # high-frequency energy via simple 4-neighbour laplacian on luma
        def lap(x):
            return np.abs(4 * x[1:-1, 1:-1] - x[:-2, 1:-1] - x[2:, 1:-1] - x[1:-1, :-2] - x[1:-1, 2:])

        po = lap(lo)
        pb = lap(lb)
        # compare only where original has structure (edges), avoids noise floor bias
        mask = po > 8
        if mask.any():
            lap_o_sum += float(po[mask].mean()) * mask.sum()
            lap_b_sum += float(pb[mask].mean()) * mask.sum()

    mo = sum_o / n
    mb = sum_b / n
    print("\n== global ==")
    print(f"mean luma      orig {mo:7.2f}   baked {mb:7.2f}   delta {mb - mo:+.2f}")
    print(f"mean |dLuma|   {dsum / n:.3f}")

    print("\n== tone-wise (orig luma bins) ==")
    print(" bin        pixels%    orig     baked    gain")
    for k in range(len(tone_edges) - 1):
        c = tone_cnt[k]
        if c < n * 0.001:
            continue
        ao_ = tone_sum_o[k] / c
        ab_ = tone_sum_b[k] / c
        print(f" {tone_edges[k]:3d}-{tone_edges[k+1]-1:3d}  {100*c/n:6.2f}%  {ao_:7.2f}  {ab_:7.2f}   {ab_/max(ao_,1e-6):5.3f}")

    g = np.concatenate(block_gains)
    print("\n== per-16px-block gain ==")
    print(f" blocks {g.size}   min {g.min():.3f}  p1 {np.percentile(g,1):.3f}  p50 {np.percentile(g,50):.3f}"
          f"  p99 {np.percentile(g,99):.3f}  max {g.max():.3f}")
    for th in (1.02, 1.05, 1.10, 1.20):
        print(f"   gain > {th:.2f} : {100.0*(g>th).mean():.2f}% of blocks")
    for th in (0.98, 0.95):
        print(f"   gain < {th:.2f} : {100.0*(g<th).mean():.2f}% of blocks")

    c = np.concatenate(chroma_delta)
    print("\n== chroma (R-B) drift ==")
    print(f" mean {c.mean():+.3f}   p1 {np.percentile(c,1):+.2f}  p99 {np.percentile(c,99):+.2f}  max|.| {np.abs(c).max():.1f}")

    print("\n== detail preservation (laplacian on edge pixels) ==")
    if lap_o_sum > 0:
        print(f" orig edge energy {lap_o_sum/lap_o_sum:.4f} (normalised)   ratio baked/orig {lap_b_sum/lap_o_sum:.4f}")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
