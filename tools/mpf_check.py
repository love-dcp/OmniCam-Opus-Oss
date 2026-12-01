#!/usr/bin/env python3
"""Check the multi-picture (MPF) layout of a camera JPEG.

The stock camera writes a live photo as one .jpg holding the main still, a
secondary frame, and the short video as trailing data. The frame table lives
in an APP2 "MPF\\0" segment: a big-endian TIFF whose IFD carries tag 0xB002,
a flat run of 16-byte entries (attribute, size, offset). Offsets are relative
to the "MM" that starts the TIFF, except the primary image, which every writer
in practice stores as offset 0 to mean "the file itself".

That table is exactly what FillLightBake.splice()/shiftMpf() rewrites, so a
regression there shows up as frames that no longer start on FFD8, run past the
end of the file, or overlap. Run this on a sample before and after a bake.

Usage:
    python tools/mpf_check.py work/samples/749.jpg [754.jpg ...]
"""

import io
import sys

from PIL import Image

MP_ENTRY = 0xB002
MP_COUNT = 0xB001


def mpf_tiff(data):
    """Offset of the TIFF header inside the first APP2 MPF segment, or None."""
    at = 0
    while True:
        at = data.find(b"MPF\x00", at)
        if at < 0:
            return None
        # Must sit in an APP2 segment: marker right before the payload length.
        if at >= 4 and data[at - 4] == 0xFF and data[at - 3] == 0xE2:
            return at + 4
        at += 1


def entries(data, tiff):
    """Return [(attr, size, offset)] from the MP entry table."""
    big = data[tiff:tiff + 2] == b"MM"
    order = "big" if big else "little"

    def u16(at):
        return int.from_bytes(data[at:at + 2], order)

    def u32(at):
        return int.from_bytes(data[at:at + 4], order)

    ifd = tiff + u32(tiff + 4)
    table = None
    declared = None
    for k in range(u16(ifd)):
        e = ifd + 2 + k * 12
        tag, typ, count = u16(e), u16(e + 2), u32(e + 4)
        if tag == MP_COUNT:
            declared = u32(e + 8)
        if tag != MP_ENTRY:
            continue
        at = e + 8 if count <= 4 else tiff + u32(e + 8)
        table = [data[at:at + count]][0]
    if table is None:
        return None, None
    out = []
    for k in range(len(table) // 16):
        b = table[k * 16:k * 16 + 16]
        out.append((int.from_bytes(b[0:4], order),
                    int.from_bytes(b[4:8], order),
                    int.from_bytes(b[8:12], order)))
    return out, declared


def extents(data, start):
    """(end of first scan, end of last scan) found by walking markers."""
    i, first, last = start + 2, None, None
    while i + 4 <= len(data):
        if data[i] != 0xFF:
            i += 1
            continue
        marker = data[i + 1]
        if marker == 0xD9:
            last = i + 2
            if first is None:
                first = last
            i += 2
            continue
        if marker == 0xDA:
            if first is None:
                first = i
            # Skip the entropy coded data to the next real marker.
            i += 2 + ((data[i + 2] << 8) | data[i + 3])
            while i + 1 < len(data):
                if data[i] == 0xFF and data[i + 1] not in (0x00,) and not (0xD0 <= data[i + 1] <= 0xD7):
                    break
                i += 1
            continue
        if marker == 0x01 or 0xD0 <= marker <= 0xD7 or marker == 0xD8:
            i += 2
            continue
        i += 2 + ((data[i + 2] << 8) | data[i + 3])
    return first, last


def describe(data, at, size):
    try:
        with Image.open(io.BytesIO(data[at:at + size])) as im:
            return "%dx%d %s" % (im.size[0], im.size[1], im.format), True
    except Exception as exc:                                  # noqa: BLE001
        return "decode failed: %s" % exc, False


def check(path):
    data = open(path, "rb").read()
    print("=" * 70)
    print("%s  %d B" % (path, len(data)))

    if data[:2] != b"\xff\xd8":
        print("  FAIL not a JPEG")
        return False

    tiff = mpf_tiff(data)
    if tiff is None:
        shape, ok = describe(data, 0, len(data))
        print("  no MPF segment, single frame: %s" % shape)
        print("  RESULT %s" % ("ok" if ok else "BROKEN"))
        return ok

    table, declared = entries(data, tiff)
    if table is None:
        print("  FAIL MPF segment at %d has no MP entry table" % (tiff - 4))
        return False

    print("  MPF at %d, TIFF base %d, %d entries (header declares %s)"
          % (tiff - 4, tiff, len(table), declared))

    ok = declared == len(table)
    if not ok:
        print("  FAIL header says %s images, table holds %d" % (declared, len(table)))

    spans = []
    print("  %-3s %-6s %-13s %-13s %s" % ("#", "attr", "size", "abs", "frame"))
    for k, (attr, size, offset) in enumerate(table):
        # The primary image is the file itself; every writer stores offset 0.
        at = 0 if (k == 0 and offset == 0) else tiff + offset
        magic = data[at:at + 2]
        good = magic == b"\xff\xd8"
        if good:
            shape, good = describe(data, at, size)
        else:
            shape = "no FFD8, magic %s" % (magic.hex() or "--")
        inside = at + size <= len(data)
        if not inside:
            shape += ", runs past end of file"
            good = False
        print("  %-3d %-6x %-13d %-13d %s" % (k, attr, size, at, shape))
        spans.append((at, size))
        ok = ok and good

    for (a, a_size), (b, _) in zip(spans, spans[1:]):
        if a + a_size > b:
            print("  FAIL frame at %d overlaps the next one at %d" % (a, b))
            ok = False
    if spans and spans[0][0] != 0:
        print("  note main image starts at %d, not at 0" % spans[0][0])

    tail = spans[-1][0] + spans[-1][1] if spans else 0
    extra = len(data) - tail
    if extra > 0:
        head = data[tail:tail + 24]
        box = head[4:8]
        kind = "mp4 box %r" % box.decode("ascii", "replace") if box.isalnum() else head[:8].hex()
        print("  %d B trailing data after the last frame (%s)" % (extra, kind))

    print("  RESULT %s" % ("ok" if ok else "BROKEN"))
    return ok


def main(argv):
    if not argv:
        print(__doc__)
        return 2
    results = [check(p) for p in argv]
    print("=" * 70)
    print("%d/%d files ok" % (sum(1 for r in results if r), len(results)))
    return 0 if all(results) else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
