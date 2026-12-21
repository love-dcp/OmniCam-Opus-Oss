import os
import hashlib
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

from check_gr_neutral_luts import validate as validate_gr_neutral_luts
from check_pkj110_25mp_config import validate as validate_pkj110_25mp_config

def fail(message):
    raise SystemExit(f"zip_module: {message}")


def properties(path):
    text = path.read_text(encoding="utf-8")
    if "\r" in text:
        fail(f"{path} has CRLF line endings; module properties must stay LF-only")
    result = {}
    for line in text.splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            result[key] = value
    return result


def sdk_dir(repo):
    for name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(name)
        if value:
            return Path(value)
    local = repo / "local.properties"
    if local.is_file():
        for line in local.read_text(encoding="utf-8").splitlines():
            if line.startswith("sdk.dir="):
                value = line.split("=", 1)[1].strip()
                # Gradle properties escape the Windows drive colon as "\:".
                return Path(value.replace("\\:", ":"))
    fail("ANDROID_HOME/ANDROID_SDK_ROOT is unset and local.properties has no sdk.dir")


def build_tool(repo, name):
    tools = sdk_dir(repo) / "build-tools"
    directories = []
    if tools.is_dir():
        for path in tools.iterdir():
            if path.is_dir() and re.fullmatch(r"\d+(?:\.\d+)+", path.name):
                directories.append((tuple(int(x) for x in path.name.split(".")), path))
    for _, directory in sorted(directories, reverse=True):
        candidate = directory / name
        if candidate.is_file():
            return candidate
    fail(f"cannot find {name} under {tools}")


def run(command):
    return subprocess.run(
        [str(part) for part in command],
        text=True,
        encoding="utf-8",
        errors="replace",
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
    )


def validate_apk(apk, package, version, version_code, repo):
    signer = build_tool(repo, "apksigner.bat" if os.name == "nt" else "apksigner")
    signature = run([signer, "verify", "--verbose", "--print-certs", apk])
    if signature.returncode:
        fail(f"APK signature verification failed:\n{signature.stdout}")

    aapt2 = build_tool(repo, "aapt2.exe" if os.name == "nt" else "aapt2")
    badging = run([aapt2, "dump", "badging", apk])
    if badging.returncode:
        fail(f"aapt2 cannot read APK:\n{badging.stdout}")
    match = re.search(
        r"package: name='([^']+)' versionCode='([^']+)' versionName='([^']*)'",
        badging.stdout,
    )
    if not match:
        fail("cannot parse APK package metadata")
    actual = match.groups()
    expected = (package, version_code, version)
    if actual != expected:
        fail(f"APK metadata mismatch: got {actual}, expected {expected}")

    with zipfile.ZipFile(apk) as z:
        if z.testzip() is not None:
            fail("APK ZIP integrity check failed")
        names = set(z.namelist())
        required = {
            "classes.dex",
            "lib/arm64-v8a/libjiege_native.so",
            "assets/native_init",
        }
        missing = sorted(required - names)
        if missing:
            fail(f"APK is missing required entries: {', '.join(missing)}")
    return signature.stdout.strip()


def validate_payloads(src):
    required = {
        # Both device profiles use these camera files or the module's native hooks have no
        # matching camera endpoint. The PKJ110 profile deliberately leaves the encrypted
        # oplus_* files stock, so it needs its three regenerated files, not the PMA110 copies.
        "payload/camera_unit_config",
        "payload/camera_unit_feature_config.protobuf",
        "payload/oplus_camera_config",
        "payload/oplus_camera_algo_switch_config",
        "payload/oplus_camera_aps_config",
        "payload/oplus_camera_preview_decision_config.json",
        "payload/audio_policy_volumes.xml",
        "payload/gamma/gamma_preview_sdr_conf.json",
        "payload/gamma/gamma_quick_sdr_conf.json",
        "payload/gamma/gamma_preview_hdr_conf.json",
        "payload/isp/com.qti.tuned.lighthousemain.bin",
        "payload/isp/com.qti.tuned.lighthousewide.bin",
        "payload/isp/com.qti.tuned.lighthousetele.bin",
        "payload_pkj110/camera_unit_config",
        "payload_pkj110/camera_unit_feature_config.protobuf",
        "payload_pkj110/oplus_camera_algo_switch_config",
        "payload_pkj110/pop_decision.json",
        "payload_pkj110/unlock25mp/oplus_camera_preview_decision_config.json",
        # PKJ110 ColorOS 17.0.2.300：原厂 BasicTone 已带官方调色盘，
        # 必须使用从 300 原厂配置叠加重映射后的独立 payload。
        "payload_pkj110_300/camera_unit_config",
        "payload_pkj110_300/camera_unit_feature_config.protobuf",
        "payload_pkj110_300/oplus_camera_algo_switch_config",
        "payload_pkj110_300/pop_decision.json",
        "payload_pkj110_300/unlock25mp/oplus_camera_preview_decision_config.json",
        "payload_pkj110_201/baseline.json",
        "payload_pkj110_201/lib64/com.qti.stats.caflogicaldriver.so",
        "payload_pkj110_201/lib64/libextensionlayer.so",
        # staged by service.sh on every supported camera launch.
        "payload/master_color/hncs_engine.bin",
        "payload/master_color/scene.bin",
        "payload/master_color/fotufilm.bin",
        "payload/master_color/m9_awb_p3.bin",
        "payload/master_color/m240_awb.bin",
        "payload/master_color/m10r_awb.bin",
        "payload/monopan/leica_filter_param_m3.bin",
        "payload/algo/libAlgoInterface_pkj110.so",
        "payload/lib64/libBasicTonePhotoX10.so",
    }
    missing = []
    empty = []
    for name in sorted(required):
        path = src / name
        if not path.is_file():
            missing.append(name)
        elif path.stat().st_size == 0:
            empty.append(name)
    if missing:
        fail(f"module is missing required payloads: {', '.join(missing)}")
    if empty:
        fail(f"module payloads are empty: {', '.join(empty)}")

    # These are the verified PKJ110 camera payloads. camera_unit_config is locked to the 3.6.5
    # field-verified baseline: the later front_main mappings caused POP to submit two capture
    # starts for one shutter tap, leaving a foreground capture id behind even with all module
    # hooks disabled. Fail packaging instead of shipping an unverifiable camera config.
    verified_hashes = {
        "payload_pkj110/camera_unit_config":
            "a0fa07180906d0910030fc9082a15e82ca7034eeffd44d98d812a96a34c4e571",
        "payload_pkj110/camera_unit_feature_config.protobuf":
            "9554904fab18d20340b2058552b64f53f51be07066dc4fff6a55baea616b5797",
        "payload_pkj110/oplus_camera_algo_switch_config":
            "0667f181ea22a209f5fd3275942f21c1fcf2af5f5cd34d329e574770f3f1d026",
        "payload_pkj110_300/camera_unit_config":
            "a0fa07180906d0910030fc9082a15e82ca7034eeffd44d98d812a96a34c4e571",
        "payload_pkj110_300/camera_unit_feature_config.protobuf":
            "9554904fab18d20340b2058552b64f53f51be07066dc4fff6a55baea616b5797",
        "payload_pkj110_300/oplus_camera_algo_switch_config":
            "594ca7759fb3f34d293017985939c8917afdb047e0f30f152f4a8546de759147",
        "payload_pkj110_300/pop_decision.json":
            "d84a6d538b93ffaf40f899466ad4d236c4c02d6f9fb57e1d6c6202ff6d1c92a3",
        "payload_pkj110_300/unlock25mp/oplus_camera_preview_decision_config.json":
            "6a91283325f19997696b3ac5c39601eecb2ca1f8036c6c553aa9cb9d2af63e36",
    }
    mismatched = []
    for name, expected in verified_hashes.items():
        actual = hashlib.sha256((src / name).read_bytes()).hexdigest()
        if actual != expected:
            mismatched.append(f"{name}: expected {expected}, got {actual}")
    if mismatched:
        fail("unverified PKJ110 camera payload: " + "; ".join(mismatched))


def main():
    if len(sys.argv) != 3:
        fail("usage: zip_module.py <module-dir> <output-zip>")
    src, out = Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve()
    repo = src.parent
    prop_path = src / "module.prop"
    if not prop_path.is_file():
        fail(f"missing {prop_path}")
    prop = properties(prop_path)
    package = prop.get("id")
    version = prop.get("version")
    version_code = prop.get("versionCode", "")
    if not version or not re.fullmatch(r"\d+", version_code):
        fail("module.prop must contain version and numeric versionCode")
    if not package:
        fail("module.prop must contain id")
    version_file = re.sub(r"\s+", "-", version.strip())
    apk_name = f"omnicam-muse-{version_file}.apk"
    apk = src / apk_name
    if not apk.is_file():
        fail(f"module APK is missing: {apk}")
    validate_payloads(src)

    try:
        print(validate_pkj110_25mp_config(repo), flush=True)
    except SystemExit as exc:
        fail(str(exc))

    try:
        print(validate_gr_neutral_luts(repo), flush=True)
    except SystemExit as exc:
        fail(str(exc))

    signature = validate_apk(
        apk, "local.jiege.camera", version, version_code, repo
    )
    print(f"validated {apk.name}: {signature.splitlines()[0]}")

    required_files = {
        "action.sh",
        "apply-now.sh",
        "customize.sh",
        "metamodule.sh",
        "module.prop",
        "namespace.sh",
        "post-fs-data.sh",
        "post-mount.sh",
        "pkj_gen.sh",
        "service.sh",
        "uninstall.sh",
        "uninstall_full.sh",
    }
    missing = sorted(name for name in required_files if not (src / name).is_file())
    if missing:
        fail(f"module is missing required files: {', '.join(missing)}")
    for script in sorted(src.rglob("*.sh")):
        data = script.read_bytes()
        relative = script.relative_to(src).as_posix()
        if b"\r\n" in data or b"\r" in data:
            fail(f"script {relative} has CR/CRLF line endings")
        if not data.startswith(b"#!/system/bin/sh"):
            fail(f"script {relative} must start with #!/system/bin/sh")

    if out.exists():
        out.unlink()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, allowZip64=True) as z:
        for path in sorted(src.rglob("*")):
            if not path.is_file():
                continue
            relative = path.relative_to(src).as_posix()
            if path == out or path.suffix in {".zip", ".idsig"}:
                continue
            if relative.startswith("omnicam-muse-") and path != apk:
                continue
            info = zipfile.ZipInfo.from_file(path, relative)
            info.create_system = 3
            info.external_attr = (
                0o100000 | (0o755 if path.suffix == ".sh" else 0o644)
            ) << 16
            info.compress_type = zipfile.ZIP_DEFLATED
            with path.open("rb") as source:
                with z.open(info, "w") as entry:
                    shutil.copyfileobj(source, entry, 4 << 20)
            print(f"packed {relative}", flush=True)

    with zipfile.ZipFile(out) as z:
        if z.testzip() is not None:
            fail("output ZIP integrity check failed")
        infos = {info.filename: info for info in z.infolist()}
        names = list(infos)
        if any("\\" in name or name.startswith("/") or ".." in Path(name).parts for name in names):
            fail("output ZIP contains an unsafe path")
        if apk_name not in names:
            fail("module APK is missing from output ZIP")
        shipped = sorted(name for name in names if name.startswith("omnicam-muse-"))
        if shipped != [apk_name]:
            fail(f"output ZIP contains stray module APKs: {shipped}")
        if any(name.lower().endswith((".zip", ".idsig")) for name in names):
            fail("output ZIP contains a nested ZIP or idsig")
        for name in names:
            if name.endswith(".sh"):
                mode = (infos[name].external_attr >> 16) & 0o777
                if mode != 0o755:
                    fail(f"script {name} has mode {mode:o}, expected 755")
        apk_info = infos[apk_name]
        if apk_info.file_size != apk.stat().st_size:
            fail("packed APK size differs from the validated source APK")

    print(out, out.stat().st_size, f"apk={apk.name}")


if __name__ == "__main__":
    main()
