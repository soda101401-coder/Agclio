"""Hand-drawn replacement cels and small foreground effects in reference space."""

import cv2
import numpy as np

from artwork import X, Y, mask, over, project, smooth


def closed_eyes(body):
    # Trace the lashes, leaving the hair fringe and the lid fold above intact.
    blink = body.copy()
    for socket, lashes in [
        ([(221, 265), (229, 264), (263, 266), (275, 269), (268, 281),
          (240, 287), (230, 284), (225, 273)],
         [(219, 273), (228, 276), (242, 278), (254, 277), (269, 273),
          (262, 277), (251, 280), (240, 282), (230, 281), (223, 279),
          (229, 279), (224, 277), (229, 278)]),
        ([(296, 268), (304, 259), (332, 252), (342, 252), (339, 268),
          (333, 275), (304, 276)],
         [(298, 269), (309, 269), (319, 268), (330, 265), (344, 257),
          (338, 264), (343, 262), (336, 267), (340, 266), (334, 269),
          (320, 272), (309, 272)]),
    ]:
        skin = mask(socket, 0.8)[..., None]
        blink += skin * (np.float32([251, 245, 243, 255]) - blink)
        # Taper the outer corners at four samples per pixel.
        path = np.zeros((4 * 48, 4 * 136), np.uint8)
        cv2.fillPoly(path, [4 * (np.int32(lashes) - (214, 246)).astype(np.int32)], 255)
        a = cv2.resize(path, (136, 48), interpolation=cv2.INTER_AREA) / np.float32(255)
        face = blink[246:294, 214:350]
        face += a[..., None] * (np.float32([20, 15, 21, 255]) - face)
    return blink


def orbit():
    # Rotating bead on the same tilted ellipse as in the reference.
    u, v = X - 375.5, Y - 200
    s, t = u * 0.954 - v * 0.300, u * 0.300 + v * 0.954
    ring = np.hypot(s / 27.5, t / 8.3)
    coverage = np.clip(1.14 - abs(ring - 1) * (8.3 + 8 * (s / 27.5) ** 6), 0, 1)
    return s, t, coverage


def bead(phase):
    s, t, line = orbit()
    angle = 5.1 + phase
    distance = np.hypot(s - 27.5 * np.cos(angle), t - 8.3 * np.sin(angle))
    dot = np.clip(5.3 + 0.65 * np.sin(angle) - distance, 0, 1)
    a = np.maximum(dot, line * smooth((distance - 5.4) / 2.3))
    return a[..., None] * np.float32([9, 7, 12, 255])


def blush(body, amount):
    out = body.copy()
    for x, y, width in [(214, 264, 18), (280, 246, 14)]:
        u, v = X - x, Y - y + (X - x) * 0.32
        cheeks = np.exp(-((u / width) ** 2 + (v / 8) ** 2))
        tint = np.minimum(1, (body[..., 1] / 230) ** 3) * cheeks
        out[..., :3] += (amount * tint[..., None]) * np.float32([5, -85, -67])
    return out


def typing_layers(body):
    # Isolate sleeves and trace each fingertip, including the gaps between
    # them. The keyboard behind the fingers must stay rigid when a key lifts.
    hands = []
    plate = body.copy()
    for polygon in [
        [(198, 325), (188, 329), (177, 351), (168, 366), (169, 376),
         (182, 377), (186, 373), (190, 373), (196, 376), (198, 375),
         (195, 366), (201, 376), (204, 376), (201, 366), (206, 379),
         (210, 379), (208, 362), (213, 375), (218, 375), (217, 370),
         (221, 370), (221, 367), (206, 354), (198, 356)],
        [(257, 324), (270, 327), (280, 349), (290, 363), (289, 375),
         (283, 378), (272, 376), (268, 375), (263, 380), (260, 380),
         (264, 366), (257, 382), (253, 382), (255, 365), (249, 380),
         (245, 380), (245, 371), (241, 374), (238, 374), (238, 371),
         (253, 355), (258, 357)],
    ]:
        cut = mask(polygon, 0.48)
        fingers = (Y >= 362) & (Y <= 382) & (X > 186) & (X < 275)
        # Inside the finger contour discard only the dark gaps, not nails.
        cut[fingers] *= 0.36 + 0.64 * smooth((body[fingers, 0] - 85) / 120)
        hands.append(body * cut[..., None])
        gap = cv2.dilate(cut, np.ones((7, 7), np.uint8))
        gap = cv2.GaussianBlur(gap, (0, 0), 1.6) * smooth((Y - 344) / 12)
        # Continue the waistcoat beneath the wrists, then patch the missing
        # back row using actual key centres from the unobstructed middle row.
        key = project(body, 230 + (X - 230) * 1.08, Y + 7)
        shade = (np.float32([31, 29, 35, 255])
                 + np.float32([31, 83, 67, 0]) * smooth((Y - 362) / 18)[..., None])
        patch = shade + (key - shade) * smooth((Y - 373) / 3)[..., None]
        plate += gap[..., None] * (patch - plate)
    return plate, hands


def type_keys(layers, phase):
    plate, hands = layers
    out = plate.copy()
    # The border and key caps stay crisp. The fill and exterior emission
    # are translucent. Bloom is drawn in premultiplied space.
    inside = (abs(X - 229) < (69 + (Y - 376) * 0.77)) & (Y >= 376) & (Y <= 396)
    light = 0.5 - 0.5 * np.cos(phase)
    aura = cv2.GaussianBlur(inside.astype(np.float32), (0, 0), 7)
    out = over(out, aura[..., None] * np.float32([56, 255, 202, 255]) * (0.10 + 0.26 * light))
    cap = inside * smooth((215 - plate[..., 0]) / 97)
    out *= 1 - cap[..., None] * (0.27 - 0.13 * light)
    for side, hand in enumerate(hands):
        # Alternate the wrists, with a separate index and middle finger arc.
        theta = phase + side * np.pi
        down = 0.5 + np.cos(theta) * 0.5
        sign = 1 if side == 0 else -1
        tip = 207 if side == 0 else 247
        bend = smooth((Y - 321) / 47)
        finger = np.exp(-((X - tip) / 5.5) ** 2) * smooth((Y - 354) / 17)
        dy = (-8.2 + 10 * down) * bend + finger * (3 * down - 1.6)
        dx = (1.7 * np.sin(theta) + sign * (1 - down) * 2) * bend
        key_x = tip + 5 * np.sin(theta)
        glow = np.exp(-(((X - key_x) / 11) ** 2 + ((Y - 382) / 5) ** 2))
        pulse = glow[..., None] * down**3
        out = over(out, pulse * np.float32([122, 255, 214, 255]))
        out = over(out, project(hand, X - dx, Y - dy))
    return out
