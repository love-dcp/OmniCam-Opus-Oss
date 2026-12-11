"""Compare two photos numerically without rendering or exporting the originals.

The audit reads the JPEG metadata and a downsampled copy of the pixels, then reports the
global and luma-binned colour balance. It is intentionally print-only: the command line
shows statistics, never the image itself.
"""

from __future__ import annotations

import argparse
import io
import json
from pathlib import Path

import cv2
import numpy as np
from PIL import ExifTags, Image, ImageCms


EXIF_KEYS = (
    "DateTimeOriginal",
    "ExposureTime",
    "FNumber",
    "ISOSpeedRatings",
    "BrightnessValue",
    "ExposureBiasValue",
    "WhiteBalance",
    "FocalLengthIn35mmFilm",
    "LensModel",
    "ColorSpace",
)


def read_image(path: Path) -> np.ndarray:
    with Image.open(path) as source:
        image = source.convert("RGB")
        profile = source.info.get("icc_profile")
        if profile:
            image = ImageCms.profileToProfile(
                image,
                ImageCms.ImageCmsProfile(io.BytesIO(profile)),
                ImageCms.createProfile("sRGB"),
                outputMode="RGB",
            )
        rgb = np.asarray(image)
    return cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)


def exif_summary(path: Path) -> dict[str, str]:
    with Image.open(path) as image:
        exif = image.getexif()
        basic = {ExifTags.TAGS.get(k, k): v for k, v in exif.items()}
        detail = {
            ExifTags.TAGS.get(k, k): v
            for k, v in exif.get_ifd(ExifTags.IFD.Exif).items()
        }
    result: dict[str, str] = {}
    for key in EXIF_KEYS:
        value = detail.get(key, basic.get(key))
        if isinstance(value, bytes):
            value = value.decode("ascii", errors="replace").rstrip("\x00")
        result[key] = str(value)
    result["Model"] = str(basic.get("Model", ""))
    return result


def planes(image: np.ndarray) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    blue = image[:, :, 0].astype(np.float32)
    green = image[:, :, 1].astype(np.float32)
    red = image[:, :, 2].astype(np.float32)
    return red, green, blue


def color_metrics(image: np.ndarray, label: str) -> dict[str, float]:
    red, green, blue = planes(image)
    luma = 0.2627 * red + 0.6780 * green + 0.0593 * blue
    lab = cv2.cvtColor(image, cv2.COLOR_BGR2LAB)
    lab_a = lab[:, :, 1].astype(np.float32) - 128.0
    lab_b = lab[:, :, 2].astype(np.float32) - 128.0
    chroma = np.sqrt(lab_a * lab_a + lab_b * lab_b)
    return {
        "label": label,
        "R": float(red.mean()),
        "G": float(green.mean()),
        "B": float(blue.mean()),
        "G-R": float((green - red).mean()),
        "G-B": float((green - blue).mean()),
        "LAB_a": float(lab_a.mean()),
        "LAB_b": float(lab_b.mean()),
        "chroma": float(chroma.mean()),
        "luma": float(luma.mean()),
    }


def luma_bin_metrics(image: np.ndarray) -> list[dict[str, float | str]]:
    red, green, blue = planes(image)
    luma = 0.2627 * red + 0.6780 * green + 0.0593 * blue
    lab = cv2.cvtColor(image, cv2.COLOR_BGR2LAB)
    lab_a = lab[:, :, 1].astype(np.float32) - 128.0
    lab_b = lab[:, :, 2].astype(np.float32) - 128.0
    bins = ((0, 64), (64, 128), (128, 192), (192, 256))
    rows: list[dict[str, float | str]] = []
    for low, high in bins:
        mask = (luma >= low) & (luma < high)
        if not mask.any():
            continue
        rows.append(
            {
                "bin": f"{low}-{high}",
                "share": float(mask.mean() * 100.0),
                "luma": float(luma[mask].mean()),
                "R": float(red[mask].mean()),
                "G": float(green[mask].mean()),
                "B": float(blue[mask].mean()),
                "G-R": float((green[mask] - red[mask]).mean()),
                "G-B": float((green[mask] - blue[mask]).mean()),
                "LAB_a": float(lab_a[mask].mean()),
                "LAB_b": float(lab_b[mask].mean()),
            }
        )
    return rows


def print_row(label: str, values: dict[str, float]) -> None:
    print(
        f"{label:6s}  L={values['luma']:6.2f}  R={values['R']:6.2f}  "
        f"G={values['G']:6.2f}  B={values['B']:6.2f}  "
        f"G-R={values['G-R']:+6.2f}  G-B={values['G-B']:+6.2f}  "
        f"a*={values['LAB_a']:+6.2f}  b*={values['LAB_b']:+6.2f}  "
        f"C*={values['chroma']:6.2f}"
    )


def main() -> None:
    parser = argparse.ArgumentParser(description="Numeric colour audit for two photos")
    parser.add_argument("before")
    parser.add_argument("after")
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args()

    before_path = Path(args.before)
    after_path = Path(args.after)
    before = read_image(before_path)
    after = read_image(after_path)
    before_metrics = color_metrics(before, "before")
    after_metrics = color_metrics(after, "after")
    before_bins = luma_bin_metrics(before)
    after_bins = luma_bin_metrics(after)

    if args.json:
        print(
            json.dumps(
                {
                    "before": {
                        "file": str(before_path),
                        "exif": exif_summary(before_path),
                        "metrics": before_metrics,
                        "luma_bins": before_bins,
                    },
                    "after": {
                        "file": str(after_path),
                        "exif": exif_summary(after_path),
                        "metrics": after_metrics,
                        "luma_bins": after_bins,
                    },
                },
                ensure_ascii=False,
                indent=2,
            )
        )
        return

    print("元数据")
    for key in ("Model", "DateTimeOriginal", "ExposureTime", "FNumber",
                "ISOSpeedRatings", "BrightnessValue", "ExposureBiasValue",
                "WhiteBalance", "FocalLengthIn35mmFilm"):
        left = exif_summary(before_path).get(key, "")
        right = exif_summary(after_path).get(key, "")
        print(f"  {key:22s} before={left:26s} after={right}")

    print("\n整幅")
    print_row("before", before_metrics)
    print_row("after ", after_metrics)

    print("\n亮度分组")
    print("bin       before a* / b*            after a* / b*            before G-R,G-B    after G-R,G-B")
    for left, right in zip(before_bins, after_bins):
        if left["bin"] != right["bin"]:
            continue
        print(
            f"{str(left['bin']):8s}  {float(left['LAB_a']):+6.2f} / {float(left['LAB_b']):+6.2f}    "
            f"{float(right['LAB_a']):+6.2f} / {float(right['LAB_b']):+6.2f}    "
            f"{float(left['G-R']):+6.2f},{float(left['G-B']):+6.2f}    "
            f"{float(right['G-R']):+6.2f},{float(right['G-B']):+6.2f}"
        )


if __name__ == "__main__":
    main()
