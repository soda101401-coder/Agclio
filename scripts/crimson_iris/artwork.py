"""Split the original six illustrations into ink, character and gesture layers."""

from dataclasses import dataclass
from pathlib import Path

import cv2
import numpy as np
from PIL import Image

SIZE = 512
Y, X = np.indices((SIZE, SIZE), np.float32)
SEAT = 410
SOLE = 470
REFERENCE = Path(__file__).with_name("reference.png")


@dataclass(frozen=True)
class Pose:
    name: str
    cx: int
    seat: int
    sole: int
    scale: float
    fps: int
    # Inner horizontal limits of the exposed hair gaps. Keep white skin,
    # cuffs, tie, fingers and reflections inside these limits opaque.
    hair: tuple[int, int]
    # Floating marks can be animated independently of the head.
    symbol: tuple[int, int, int, int] | None = None


POSES = (
    Pose("idle", 286, 425, 474, 1.05, 8, (201, 367)),
    Pose("thinking", 263, 425, 474, 1.05, 8, (181, 342), (347, 179, 409, 219)),
    Pose("working", 230, 425, 474, 1.05, 10, (150, 318)),
    Pose("error", 288, 394, 438, 1.105, 10, (206, 366), (213, 66, 345, 127)),
    Pose("done", 259, 394, 438, 1.12, 8, (177, 335), (346, 149, 380, 194)),
    Pose("surprised", 238, 393, 438, 1.12, 10, (164, 316), (326, 146, 356, 179)),
)


def smooth(value):
    t = np.clip(value, 0, 1)
    return t * t * (3 - 2 * t)


def mask(points, blur=0):
    m = np.zeros_like(X)
    cv2.fillPoly(m, [np.int32(points)], 1)
    return cv2.GaussianBlur(m, (0, 0), blur) if blur else m


def ink(rgb):
    # Color measured over white, solved for coverage of near-black ink.
    a = np.clip((251 - rgb.mean(2)) / 242, 0, 1)
    return np.dstack((a * 8, a * 7, a * 11, a * 255))


def matte(rgb, pose):
    """Extract exterior white, including gaps enclosed by individual curls.

    Work in premultiplied RGBA so a fractional pixel never samples white
    during bone transforms or downsampling. Only unmix the narrow edge.
    """
    intensity = rgb.min(2)
    count, ids, stats, centers = cv2.connectedComponentsWithStats(
        np.uint8(intensity > 225), connectivity=4
    )
    clear = np.zeros(count, bool)
    clear[ids[0, 0]] = True
    left, right = pose.hair
    for i, (cx, cy) in enumerate(centers[1:], 1):
        if cx < left or cx > right or (cy > pose.seat and stats[i, 3] >= 15):
            clear[i] = True
        if pose.seat - 100 < cy < pose.seat - 27 and abs(cx - pose.cx) >= 58:
            clear[i] = True
        if pose.name == "working" and 360 <= cy < 400 and 138 <= cx <= 318:
            clear[i] = False
        if pose.name == "working" and cy > 400 and cx > 295:
            clear[i] = True
        if pose.name == "error" and cy > 360 and (cx > 354 or cx < 225):
            clear[i] = True
    background = np.uint8(clear[ids])
    edge = cv2.dilate(background, np.ones((5, 5), np.uint8)).astype(bool)
    # Small enclosed pinholes and subpixel gaps between strands.
    fringe = cv2.dilate(background, np.ones((9, 9), np.uint8)).astype(bool)
    fine = fringe & (intensity > 181) & ((X < left) | (X > right)) & (Y < pose.seat)
    edge |= fine
    # A light anti-aliased flyaway has black pigment and low coverage.
    # Solid ink should keep its original hue.
    k = np.ones((3, 3), np.uint8)
    pigment = np.minimum(cv2.erode(intensity, k), 28)
    a = np.where(edge, np.clip((251 - intensity) / (251 - pigment), 0, 1), 1)
    # Remove isolated, very low contrast flecks without cutting flyaways.
    _, components, stats, _ = cv2.connectedComponentsWithStats(np.uint8(a > 0.055))
    a[components != 1 + stats[1:, 4].argmax()] = 0
    premul = np.clip(rgb - 253 * (1 - a[..., None]), 0, 255 * a[..., None])
    # Bound chroma of near-transparent ink to suppress white matte fringes.
    premul[edge] = np.minimum(premul[edge], 65 * a[edge, None])
    return np.dstack((premul, a * 255))


def source(pose):
    i = POSES.index(pose)
    x, y = (i % 3) * SIZE, (i // 3) * SIZE
    with Image.open(REFERENCE) as sheet:
        rgb = np.array(sheet.crop((x, y, x + SIZE, y + SIZE)), np.float32)
    mark = np.zeros((SIZE, SIZE, 4), np.float32)
    if pose.symbol:
        l, t, r, b = pose.symbol
        region = np.s_[t:b, l:r]
        mark[region] = ink(rgb[region])
        if pose.name == "error":
            # The tangle almost touches the crown. Keep the top of the
            # head on the body layer instead of rotating it with the ink.
            area = mark[region]
            _, ids, stats, _ = cv2.connectedComponentsWithStats(np.uint8(area[..., 3] > 16))
            tangle = ids == 1 + stats[1:, 4].argmax()
            area[~tangle] = 0
            rgb[region][tangle] = 255
        else:
            rgb[region] = 255
    return matte(rgb, pose), mark


def rgba(premul):
    out = np.clip(premul, 0, 255)
    a = out[..., 3:]
    out[..., :3] *= 255 / np.maximum(a, 0.5)
    out[a[..., 0] < 5] = 0
    return np.uint8(np.clip(out + 0.5, 0, 255))


def over(bottom, top):
    return top + bottom * (1 - top[..., 3:] / 255)


def project(layer, x, y):
    return cv2.remap(layer, x.astype(np.float32), y.astype(np.float32),
                     cv2.INTER_CUBIC, borderMode=cv2.BORDER_CONSTANT)
