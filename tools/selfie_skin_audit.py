"""程序化审计前置自拍的 BT.601 Cr 分布，不输出或打开原图。

用法：
    python tools/selfie_skin_audit.py

脚本只读取指定 JPEG 的像素与 EXIF 方向，使用 OpenCV 人脸检测框出最大人脸，
然后输出肤色像素、高 Cr 尾部以及当前算法模拟后的统计。所有结果均为数值。
"""

from __future__ import annotations

from pathlib import Path
import sys

import cv2
import numpy as np
from PIL import Image, ImageCms


ROOT = Path(__file__).resolve().parents[1]
REFERENCE = ROOT / "device-artifacts/reference/IMG20261210152341.jpg"
TARGETS = (
    ROOT / "device-artifacts/20261210-1755-newpack/IMG20261210175508.jpg",
    ROOT / "device-artifacts/20261210-1755-newpack/IMG20261210175626.jpg",
    ROOT / "device-artifacts/20261210-latest/IMG20261210174743.jpg",
    ROOT / "device-artifacts/20261210-latest/IMG20261210174756.jpg",
)
CEILING = 148.0
AMOUNT = 1.0
CANDIDATES = (
    # knee, shoulder, max Cb lift, Cb lift per unit of Cr reduction
    (147.0, 20.0, 4.0, 0.28),
    (148.0, 24.0, 4.0, 0.30),
    (148.0, 30.0, 4.5, 0.32),
    (149.0, 32.0, 5.0, 0.34),
)
CHROMA_FACTORS = (0.60, 0.65, 0.70, 0.75)


def read_image(path: Path) -> np.ndarray:
    with Image.open(path) as source:
        image = source.convert("RGB")
        profile = source.info.get("icc_profile")
        if profile:
            source_profile = ImageCms.ImageCmsProfile(__import__("io").BytesIO(profile))
            image = ImageCms.profileToProfile(
                image,
                source_profile,
                ImageCms.createProfile("sRGB"),
                outputMode="RGB",
            )
        rgb = np.asarray(image)
    return cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)


def face_box(image: np.ndarray) -> tuple[int, int, int, int]:
    height, width = image.shape[:2]
    scale = min(1.0, 960.0 / max(height, width))
    small = cv2.resize(
        image,
        (max(1, round(width * scale)), max(1, round(height * scale))),
        interpolation=cv2.INTER_AREA,
    )
    cascade_path = Path(cv2.data.haarcascades) / "haarcascade_frontalface_default.xml"
    cascade = cv2.CascadeClassifier(str(cascade_path))
    gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY)
    boxes = cascade.detectMultiScale(gray, scaleFactor=1.08, minNeighbors=5)
    if len(boxes) == 0:
        raise RuntimeError("未检测到人脸，无法建立统计区域")
    x, y, w, h = max(boxes, key=lambda box: int(box[2]) * int(box[3]))
    inverse = 1.0 / scale
    x = max(0, round(x * inverse))
    y = max(0, round(y * inverse))
    w = min(width - x, round(w * inverse))
    h = min(height - y, round(h * inverse))
    return x, y, w, h


def rgb_planes(image: np.ndarray) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    blue = image[:, :, 0].astype(np.int32)
    green = image[:, :, 1].astype(np.int32)
    red = image[:, :, 2].astype(np.int32)
    return red, green, blue


def ycbcr(red: np.ndarray, green: np.ndarray, blue: np.ndarray) -> tuple[np.ndarray, ...]:
    luma = (77 * red + 151 * green + 28 * blue) >> 8
    cb = 128 + ((-43 * red - 85 * green + 128 * blue) >> 8)
    cr = 128 + ((128 * red - 107 * green - 21 * blue) >> 8)
    return luma, cb, cr


def fade(value: np.ndarray | float, low_edge: float, low_full: float,
         high_full: float, high_edge: float) -> np.ndarray:
    value = np.asarray(value, dtype=np.float32)
    result = np.zeros_like(value, dtype=np.float32)
    rising = (value > low_edge) & (value < low_full)
    plateau = (value >= low_full) & (value <= high_full)
    falling = (value > high_full) & (value < high_edge)
    result[rising] = (value[rising] - low_edge) / (low_full - low_edge)
    result[plateau] = 1.0
    result[falling] = (high_edge - value[falling]) / (high_edge - high_full)
    return result


def current_weight(red: np.ndarray, green: np.ndarray, blue: np.ndarray) -> np.ndarray:
    luma, cb, cr = ycbcr(red, green, blue)
    weight = (
        fade(luma, 24, 38, 244, 254)
        * fade(cb, 66, 78, 126, 136)
        * fade(cr, 124, 134, 190, 200)
    )
    weak = (red < green * 0.94) | (red <= blue)
    weight[weak] *= 0.18
    return weight


def percentiles(values: np.ndarray) -> str:
    points = (50, 75, 90, 95, 97, 99)
    return ", ".join(
        f"p{point}={np.percentile(values, point):.2f}" for point in points
    )


def print_balance(image: np.ndarray, x: int, y: int, w: int, h: int) -> None:
    """Print colour-balance values for the central face area.

    The broad face box also contains hair, glasses and background. A centred patch keeps those
    influences lower while still covering both cheeks and the nose. LAB a/b makes a cyan cast
    visible even when the Cr ceiling has flattened the usual red-difference statistic.
    """
    left = x + round(w * 0.22)
    top = y + round(h * 0.24)
    right = x + round(w * 0.78)
    bottom = y + round(h * 0.76)
    patch = image[top:bottom, left:right]
    red, green, blue = rgb_planes(patch)
    luma, cb, cr = ycbcr(red, green, blue)
    lab = cv2.cvtColor(patch, cv2.COLOR_BGR2LAB)
    lab_a = lab[:, :, 1].astype(np.int16)
    lab_b = lab[:, :, 2].astype(np.int16)
    mask = (luma >= 30) & (luma <= 248) & (cb >= 70) & (cb <= 145) & (cr >= 120) & (cr <= 190)
    if not mask.any():
        print("  中央脸部色平衡: 没有可用肤色像素")
        return
    print(
        "  中央脸部色平衡: "
        f"R={red[mask].mean():.2f} G={green[mask].mean():.2f} B={blue[mask].mean():.2f}, "
        f"Cb={cb[mask].mean():.2f} Cr={cr[mask].mean():.2f}, "
        f"LAB a={lab_a[mask].mean():.2f} b={lab_b[mask].mean():.2f}"
    )
    print(
        "  中央脸部尾部: "
        f"a<128={np.mean(lab_a[mask] < 128) * 100:.2f}%, "
        f"a<124={np.mean(lab_a[mask] < 124) * 100:.2f}%, "
        f"b>140={np.mean(lab_b[mask] > 140) * 100:.2f}%, "
        f"Cr>=150={np.mean(cr[mask] >= 150) * 100:.2f}%"
    )


def apply_current(image: np.ndarray) -> np.ndarray:
    red, green, blue = rgb_planes(image)
    cr = ycbcr(red, green, blue)[2]
    weight = current_weight(red, green, blue)
    dcr = np.maximum(0.0, cr.astype(np.float32) - CEILING) * AMOUNT * weight
    new_red = np.clip(np.rint(red - 1.402 * dcr), 0, 255).astype(np.uint8)
    new_green = np.clip(np.rint(green + 0.714 * dcr), 0, 255).astype(np.uint8)
    new_blue = blue.astype(np.uint8)
    return cv2.merge((new_blue, new_green, new_red))


def apply_candidate(
    image: np.ndarray,
    knee: float,
    shoulder: float,
    max_cb_lift: float,
    cb_ratio: float,
) -> np.ndarray:
    """Compress the red tail continuously and lift Cb slightly to avoid a green cast.

    The old transform maps every Cr above 148 to exactly 148. That removes the red tail but also
    removes the relative differences among most facial pixels. This candidate uses a rational
    shoulder, so corrections remain monotonic and retain local contrast. A small Cb lift puts a
    little blue back into the skin instead of leaving the reduced red chroma as a yellow-green cast.
    """
    red, green, blue = rgb_planes(image)
    cr_value = ycbcr(red, green, blue)[2].astype(np.float32)
    weight = current_weight(red, green, blue)
    excess = np.maximum(0.0, cr_value - knee)
    reduction = excess * shoulder / (excess + shoulder) * weight * AMOUNT
    dcb = np.minimum(max_cb_lift, reduction * cb_ratio) * weight
    new_red = np.clip(np.rint(red - 1.402 * reduction), 0, 255).astype(np.uint8)
    new_green = np.clip(
        np.rint(green + 0.714 * reduction - 0.344 * dcb), 0, 255
    ).astype(np.uint8)
    new_blue = np.clip(np.rint(blue + 1.772 * dcb), 0, 255).astype(np.uint8)
    return cv2.merge((new_blue, new_green, new_red))


def apply_chroma_scale(image: np.ndarray, factor: float) -> np.ndarray:
    """Move both chroma axes a constant fraction toward neutral while preserving their order.

    Portrait mode's skin sits around Cr 143 and Cb 119 in the reference sample. Plain photo sits
    around Cr 154 and Cb 114. Scaling the distance from neutral on both axes removes the red tail
    and the yellow-green shift together. Unlike a ceiling, two pixels ten units apart stay ten
    units apart after scaling, so cheek shading, blush and dark patches remain distinguishable.
    """
    red, green, blue = rgb_planes(image)
    cb_value = ycbcr(red, green, blue)[1].astype(np.float32)
    cr_value = ycbcr(red, green, blue)[2].astype(np.float32)
    weight = current_weight(red, green, blue) * AMOUNT
    target_cr = 128.0 + (cr_value - 128.0) * factor
    target_cb = 128.0 + (cb_value - 128.0) * factor
    delta_cr = (target_cr - cr_value) * weight
    delta_cb = (target_cb - cb_value) * weight
    new_red = np.clip(np.rint(red + 1.402 * delta_cr), 0, 255).astype(np.uint8)
    new_green = np.clip(
        np.rint(green - 0.714 * delta_cr - 0.344 * delta_cb), 0, 255
    ).astype(np.uint8)
    new_blue = np.clip(np.rint(blue + 1.772 * delta_cb), 0, 255).astype(np.uint8)
    return cv2.merge((new_blue, new_green, new_red))


def candidate_balance(image: np.ndarray, x: int, y: int, w: int, h: int) -> None:
    left = x + round(w * 0.22)
    top = y + round(h * 0.24)
    right = x + round(w * 0.78)
    bottom = y + round(h * 0.76)
    original = image[top:bottom, left:right]
    print("  候选软肩曲线（像素数值全部在本地计算）")
    for knee, shoulder, max_cb_lift, cb_ratio in CANDIDATES:
        changed = apply_candidate(original, knee, shoulder, max_cb_lift, cb_ratio)
        red, green, blue = rgb_planes(changed)
        luma, cb_value, cr_value = ycbcr(red, green, blue)
        lab = cv2.cvtColor(changed, cv2.COLOR_BGR2LAB)
        lab_a = lab[:, :, 1].astype(np.int16)
        lab_b = lab[:, :, 2].astype(np.int16)
        mask = (
            (luma >= 30)
            & (luma <= 248)
            & (cb_value >= 70)
            & (cb_value <= 145)
            & (cr_value >= 120)
            & (cr_value <= 190)
        )
        print(
            f"    knee={knee:.0f} shoulder={shoulder:.0f} Cb+={max_cb_lift:.1f}: "
            f"Cr={cr_value[mask].mean():.2f} p95={np.percentile(cr_value[mask], 95):.2f} "
            f"p99={np.percentile(cr_value[mask], 99):.2f}, "
            f"Cb={cb_value[mask].mean():.2f}, "
            f"LAB a={lab_a[mask].mean():.2f} b={lab_b[mask].mean():.2f}, "
            f"b>140={np.mean(lab_b[mask] > 140) * 100:.2f}%"
        )
    for factor in CHROMA_FACTORS:
        changed = apply_chroma_scale(original, factor)
        red, green, blue = rgb_planes(changed)
        luma, cb_value, cr_value = ycbcr(red, green, blue)
        lab = cv2.cvtColor(changed, cv2.COLOR_BGR2LAB)
        lab_a = lab[:, :, 1].astype(np.int16)
        lab_b = lab[:, :, 2].astype(np.int16)
        mask = (
            (luma >= 30)
            & (luma <= 248)
            & (cb_value >= 70)
            & (cb_value <= 145)
            & (cr_value >= 120)
            & (cr_value <= 190)
        )
        print(
            f"    chroma scale={factor:.2f}: Cr={cr_value[mask].mean():.2f} "
            f"p95={np.percentile(cr_value[mask], 95):.2f} "
            f"p99={np.percentile(cr_value[mask], 99):.2f}, "
            f"Cb={cb_value[mask].mean():.2f}, "
            f"LAB a={lab_a[mask].mean():.2f} b={lab_b[mask].mean():.2f}, "
            f"b>140={np.mean(lab_b[mask] > 140) * 100:.2f}%"
        )


def report(path: Path) -> None:
    image = read_image(path)
    height, width = image.shape[:2]
    x, y, w, h = face_box(image)
    red, green, blue = rgb_planes(image)
    luma, cb, cr = ycbcr(red, green, blue)
    roi = (slice(y, y + h), slice(x, x + w))
    red_roi = red[roi]
    green_roi = green[roi]
    blue_roi = blue[roi]
    luma_roi = luma[roi]
    cb_roi = cb[roi]
    cr_roi = cr[roi]
    weight_roi = current_weight(red_roi, green_roi, blue_roi)
    skin = (
        (luma_roi >= 30)
        & (luma_roi <= 248)
        & (cb_roi >= 72)
        & (cb_roi <= 132)
        & (cr_roi >= 127)
        & (cr_roi <= 182)
        & (red_roi >= np.rint(green_roi * 0.96))
        & (red_roi > blue_roi)
    )

    print(f"\n{path.name}: {width}x{height}, face=({x},{y},{w},{h}), "
          f"roi={w * h:,}, skin={int(skin.sum()):,}")
    for label, mask in (
        ("全脸", np.ones_like(skin, dtype=bool)),
        ("肤色", skin),
        ("Cr>=150", skin & (cr_roi >= 150)),
        ("Cr>=160", skin & (cr_roi >= 160)),
        ("Cr>=170", skin & (cr_roi >= 170)),
    ):
        count = int(mask.sum())
        if count == 0:
            continue
        values = cr_roi[mask]
        print(
            f"  {label:<8} n={count:8,} ({count / skin.sum() * 100:6.2f}% 肤色) "
            f"mean={values.mean():6.2f} {percentiles(values)}"
        )

    high = skin & (cr_roi >= 150)
    if high.any():
        high_weight = weight_roi[high]
        print(
            "  高 Cr 权重: "
            f"mean={high_weight.mean():.3f}, min={high_weight.min():.3f}, "
            f"p10={np.percentile(high_weight, 10):.3f}, "
            f"p50={np.percentile(high_weight, 50):.3f}, "
            f"<=0.05={np.mean(high_weight <= 0.05) * 100:.2f}%, "
            f"<=0.20={np.mean(high_weight <= 0.20) * 100:.2f}%"
        )
        for channel, values in (
            ("R", red_roi[high]),
            ("G", green_roi[high]),
            ("B", blue_roi[high]),
            ("Y", luma_roi[high]),
            ("Cb", cb_roi[high]),
            ("Cr", cr_roi[high]),
        ):
            print(
                f"  high {channel:<2} mean={values.mean():6.2f} "
                f"p10={np.percentile(values, 10):6.2f} "
                f"p50={np.percentile(values, 50):6.2f} "
                f"p90={np.percentile(values, 90):6.2f}"
            )

    excess = np.maximum(0.0, cr_roi.astype(np.float32) - CEILING)
    dcr = excess * AMOUNT * weight_roi
    simulated_cr = cr_roi.astype(np.float32) - dcr
    simulated_skin = skin
    print(
        "  当前算法模拟: "
        f"mean {cr_roi[simulated_skin].mean():.2f} -> "
        f"{simulated_cr[simulated_skin].mean():.2f}, "
        f">=150 {np.mean(simulated_cr[simulated_skin] >= 150) * 100:.2f}%, "
        f">=160 {np.mean(simulated_cr[simulated_skin] >= 160) * 100:.2f}%"
    )

    applied = apply_current(image)
    ok, encoded = cv2.imencode(
        ".jpg", applied, [cv2.IMWRITE_JPEG_QUALITY, 97]
    )
    if ok:
        round_trip = cv2.imdecode(encoded, cv2.IMREAD_COLOR)
        round_red, round_green, round_blue = rgb_planes(round_trip)
        round_luma, round_cb, round_cr = ycbcr(round_red, round_green, round_blue)
        round_skin = (
            (round_luma[roi] >= 30)
            & (round_luma[roi] <= 248)
            & (round_cb[roi] >= 72)
            & (round_cb[roi] <= 132)
            & (round_cr[roi] >= 127)
            & (round_cr[roi] <= 182)
            & (round_red[roi] >= np.rint(round_green[roi] * 0.96))
            & (round_red[roi] > round_blue[roi])
        )
        print(
            "  模拟编码回读: "
            f"mean {round_cr[roi][round_skin].mean():.2f}, "
            f">=150 {np.mean(round_cr[roi][round_skin] >= 150) * 100:.2f}%, "
            f">=160 {np.mean(round_cr[roi][round_skin] >= 160) * 100:.2f}%, "
            f"bytes={len(encoded):,}"
        )
    print_balance(image, x, y, w, h)
    candidate_balance(image, x, y, w, h)


def main() -> None:
    requested = [Path(value) for value in sys.argv[1:]]
    paths = requested or ([REFERENCE] if REFERENCE.is_file() else []) + list(TARGETS)
    for target in paths:
        if target.is_file():
            report(target)
        else:
            print(f"\n{target}: 文件不存在，已跳过")


if __name__ == "__main__":
    main()
