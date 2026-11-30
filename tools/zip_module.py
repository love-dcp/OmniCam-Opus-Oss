import re, sys, zipfile, shutil
from pathlib import Path

# Big binaries (.so/.bin/.apk/fonts) are stored raw: deflate on this machine's G: drive runs
# ~50 KB/s on them (measured 2026-11-30: 75 MB .so took >10 min) and they barely compress
# anyway. Everything else deflates as before.
STORED_EXT = {".so", ".bin", ".apk", ".ttf", ".otf", ".webp", ".png", ".jpg", ".cube", ".mslut", ".idsig"}

src, out = Path(sys.argv[1]), Path(sys.argv[2])
if out.exists():
    out.unlink()

# The module dir carries every APK this tree ever shipped; a zip that embeds all of them is
# needlessly heavy AND broken: customize.sh picks the APK with `ls | head -n 1`, which sorts
# alphabetically and lands on the oldest version (3.1.27), not the one this zip was built from.
# Ship exactly the APK named by module.prop and nothing else. module.prop says "Opus 3.1.55";
# the file spells it "omnicam-muse-Opus-3.1.55.apk" -- normalise spaces to dashes.
version = re.search(r"^version=(.+)$", (src / "module.prop").read_text(), re.M).group(1).strip()
version = re.sub(r"\s+", "-", version)
apks = sorted(src.glob(f"omnicam-muse-{version}.apk"))
if not apks:
    sys.exit(f"no APK named omnicam-muse-{version}.apk in {src}")
apk = apks[0]
EXCLUDE_PREFIXES = ("omnicam-muse-",)

with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    for p in sorted(src.rglob("*")):
        if not p.is_file():
            continue
        rel = p.relative_to(src).as_posix()
        if p.suffix == ".idsig":
            continue
        # The output zip sits in src and sorts between the APKs and payload/: reaching it as an
        # entry would copy the file into ITSELF -- the reader follows the writer's tail and the
        # zip inflates without bound (measured: 37 GB before the kill). Never pack any zip.
        if p.suffix == ".zip":
            continue
        if rel.startswith(EXCLUDE_PREFIXES) and p != apk:
            continue
        info = zipfile.ZipInfo.from_file(p, rel)
        # ZipFile.write() records the host's st_mode, and on Windows that is 0666 for every
        # file: the module scripts would land non-executable and post-fs-data.sh would never
        # run. Record real Unix modes instead (create_system 3 = Unix).
        info.create_system = 3
        info.external_attr = (0o100000 | (0o755 if p.suffix == ".sh" else 0o644)) << 16
        info.compress_type = (zipfile.ZIP_STORED if p.suffix in STORED_EXT
                              else zipfile.ZIP_DEFLATED)
        with open(p, "rb") as source, z.open(info, "w") as entry:
            shutil.copyfileobj(source, entry, 4 << 20)
        print(f"packed {rel}", flush=True)

with zipfile.ZipFile(out) as z:
    assert z.testzip() is None
    assert all("\\" not in n for n in z.namelist())
    names = z.namelist()
    assert f"omnicam-muse-{version}.apk" in names, "module APK missing from zip"
    shipped = [n for n in names if n.startswith(EXCLUDE_PREFIXES)]
    assert shipped == [f"omnicam-muse-{version}.apk"], f"stray APKs in zip: {shipped}"
print(out, out.stat().st_size, f"apk={apk.name}")
