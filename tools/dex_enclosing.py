"""Tiny dexdump text parser: says which class/method a given line number falls in.

Used while hunting the still-save path in the OPPO camera: the field accesses we
care about (CameraPicture.i) sit in a dozen obfuscated classes, and the raw text
gives no hint which method owns an instruction.

usage: python tools/dex_enclosing.py <file.txt> <line> [<line> ...]
"""
import re
import sys

CLASS = re.compile(r"^\s*Class descriptor\s*:\s*'(?P<desc>.*)'")
SECTION = re.compile(r"^\s*(Virtual|Direct) methods\s*-")
METHOD_ID = re.compile(r"^\s*#\d+\s*:\s*\(in (?P<owner>.*)\)")
NAME = re.compile(r"^\s{6}name\s*:\s*'(?P<name>.*)'")
TYPE = re.compile(r"^\s{6}type\s*:\s*'(?P<type>.*)'")
CODE = re.compile(r"^\s*code\s*-")


def scan(path):
    """Returns a list of (start_line, class, method_name, method_type) in file order."""
    out = []
    cls = None
    in_methods = False
    pending = False
    name = None
    mtype = None
    for number, line in enumerate(open(path, encoding="utf-8", errors="replace"), 1):
        m = CLASS.match(line)
        if m:
            cls = m.group("desc")
            in_methods = False
            continue
        if SECTION.match(line):
            in_methods = True
            continue
        if in_methods:
            if METHOD_ID.match(line):
                pending = True
                name = None
                mtype = None
                continue
            m = NAME.match(line)
            if m and pending and name is None:
                name = m.group("name")
                continue
            m = TYPE.match(line)
            if m and pending and name is not None and mtype is None:
                mtype = m.group("type")
                continue
            if CODE.match(line) and pending and name is not None:
                out.append((number, cls, name, mtype))
                pending = False
                continue
    return out


def locate(path, line):
    best = None
    for start, cls, name, mtype in scan(path):
        if start <= line:
            best = (cls, name, mtype)
        else:
            break
    return best


if __name__ == "__main__":
    target = sys.argv[1]
    for raw in sys.argv[2:]:
        hit = locate(target, int(raw))
        print(f"{target}:{raw}  {hit[0]}  {hit[1]}{hit[2]}" if hit else f"{target}:{raw}  ?")
