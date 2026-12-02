"""Offline mirror of FillLightBake.complete(byte[]).

The phone's camera posts a small draft under the final name and writes the full
picture over it a few seconds later. Both files carry the same headers, so the
draft announces the pictures that sit behind the still and does not carry them.
This script answers, for a file on disk, the same question settled() asks: does
the file hold everything it says it holds.

Usage: python tools/complete_check.py FILE [FILE ...]

Keep in step with FillLightBake.mainEnd / framesSane / containerInside. The
multi-picture block starts at the APP2 segment marker plus eight: two bytes of
marker, two of length, then four of "MPF\\0", and only then the TIFF header.
"""

import sys


def number(data, at, big, size):
    value = 0
    for i in range(size):
        byte = data[at + i]
        value = (value << 8) | byte if big else value | (byte << (8 * i))
    return value


def segments(data, limit):
    at = 2
    while at + 4 <= limit and data[at] == 0xFF:
        marker = data[at + 1]
        if marker == 0xDA:
            break
        length = (data[at + 2] << 8) | data[at + 3]
        if length < 2:
            break
        yield at, marker, length
        at += 2 + length


def main_end(data):
    scan = 2
    for at, _marker, length in segments(data, len(data)):
        scan = at + 2 + length
    at = scan
    while at + 1 < len(data):
        if data[at] == 0xFF and data[at + 1] == 0xD9:
            return at + 2
        at += 1
    return -1


def frames_sane(data):
    for at in range(2, min(len(data), 128 * 1024) - 4):
        if data[at:at + 4] != b"MPF\x00":
            continue
        base_tiff = at + 4
        big = data[base_tiff] == ord("M")
        ifd = base_tiff + number(data, base_tiff + 4, big, 4)
        if ifd + 2 > len(data):
            return False, "ifd outside the file"
        tags = number(data, ifd, big, 2)
        for i in range(tags):
            entry = ifd + 2 + i * 12
            if entry + 12 > len(data):
                return False, "entry %d outside the file" % i
            if number(data, entry, big, 2) != 0xB002:
                continue
            table = base_tiff + number(data, entry + 8, big, 4)
            count = number(data, entry + 4, big, 4) // 16
            for k in range(1, count):
                start = table + k * 16
                if start + 12 > len(data):
                    return False, "frame %d entry outside the file" % k
                size = number(data, start + 4, big, 4)
                where = base_tiff + number(data, start + 8, big, 4)
                if where + 2 > len(data):
                    return False, "frame %d starts past the end" % k
                if data[where] != 0xFF or data[where + 1] != 0xD8:
                    return False, "frame %d does not start at FFD8" % k
                if size <= 0 or where + size > len(data):
                    return False, "frame %d runs %d B past the end" % (k, where + size - len(data))
        return True, ""
    return True, ""


def announcement(data):
    for at, marker, length in segments(data, min(len(data), 512 * 1024)):
        if marker != 0xE1 or at + 2 + length > len(data):
            continue
        text = data[at + 4:at + 2 + length].decode("latin-1")
        if "<x:xmpmeta" not in text or "Container:Directory" not in text:
            continue
        promised = 0
        item = text.find('Semantic="')
        while item >= 0:
            close = text.find('"', item + 10)
            if close < 0:
                break
            if text[item + 10:close] != "Primary":
                size_at = text.find('Length="', close)
                next_item = text.find('Semantic="', close)
                if size_at >= 0 and (next_item < 0 or size_at < next_item):
                    digits = size_at + 8
                    stop = digits
                    while stop < len(text) and text[stop].isdigit():
                        stop += 1
                    promised += int(text[digits:stop] or 0)
            item = text.find('Semantic="', item + 1)
        return promised, True
    return 0, False


def complete(data):
    if data is None or len(data) < 4096:
        return False, "only %d B" % (0 if data is None else len(data))
    if data[0] != 0xFF or data[1] != 0xD8:
        return False, "not a jpeg"
    end = main_end(data)
    if end <= 0:
        return False, "no end-of-image mark"
    sane, why = frames_sane(data)
    if not sane:
        return False, why
    promised, declared = announcement(data)
    carried = len(data) - end
    if declared and carried < promised:
        return False, "announces %d B behind the still, carries %d" % (promised, carried)
    return True, "tail %d B, announces %d" % (carried, promised)


def main(paths):
    for path in paths:
        with open(path, "rb") as handle:
            data = handle.read()
        ok, why = complete(data)
        print("%-52s %9d B  %-6s %s"
              % (path.split("/")[-1].split("\\")[-1], len(data),
                 "PASS" if ok else "REJECT", why))


if __name__ == "__main__":
    main(sys.argv[1:])
