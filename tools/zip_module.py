import sys, zipfile, shutil
from pathlib import Path

src, out = Path(sys.argv[1]), Path(sys.argv[2])
if out.exists():
    out.unlink()

with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    for p in sorted(src.rglob("*")):
        if not p.is_file():
            continue
        info = zipfile.ZipInfo.from_file(p, p.relative_to(src).as_posix())
        # ZipFile.write() records the host's st_mode, and on Windows that is 0666 for every
        # file: the module scripts would land non-executable and post-fs-data.sh would never
        # run. Record real Unix modes instead (create_system 3 = Unix).
        info.create_system = 3
        info.external_attr = (0o100000 | (0o755 if p.suffix == ".sh" else 0o644)) << 16
        info.compress_type = zipfile.ZIP_DEFLATED
        with open(p, "rb") as source, z.open(info, "w") as entry:
            shutil.copyfileobj(source, entry, 1 << 20)

with zipfile.ZipFile(out) as z:
    assert z.testzip() is None
    assert all("\\" not in n for n in z.namelist())
print(out, out.stat().st_size)
