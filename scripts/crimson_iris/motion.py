"""Six exposure cycles with pinned seat, individual gesture timing and follow-through."""

from math import cos, pi, sin

import numpy as np

from artwork import SEAT, SIZE, SOLE, X, Y, over, project, rgba, smooth, source
from gestures import bead, blush, closed_eyes, type_keys, typing_layers

COUNT = 6
# Frame numbers sampled at the declared tick rate. Most loops simply advance.
# Idle uses the same drawings for a second breath, blinking only every 3s.
IDLE_TICKS = [0, 0, 1, 1, 2, 2, 2, 3, 3, 5, 5, 5,
              0, 0, 1, 1, 2, 2, 2, 3, 3, 4, 5, 5]


def posture(name, i, t):
    """Upper body: lift, sideways lean, clockwise rotation about the neck."""
    if name == "idle":
        return (1, 4, 5, 2, 0, -0.4)[i], 1.3 * sin(t - 0.7), 0.008 * sin(t)
    if name == "thinking":
        return 3 - 4 * cos(t), 2 * sin(t), -0.028 * cos(t - 0.5)
    if name == "working":
        return -1.7 * cos(2 * t), 1.8 * cos(t), 0.010 * cos(t)
    if name == "done":
        return 4 * sin(t), 4 * sin(t - 0.4), 0.047 * sin(t)
    if name == "surprised":
        recoil = (0, 1, 0.53, 0.76, 0.28, -0.07)[i]
        return 10 * recoil, -9 * recoil, -0.042 * recoil
    return 0, 0, 0


def skeleton(pose, i, t):
    # Inverse sampling maps for the reference art. The pelvis is locked
    # independently of the shoe baseline, even for crossed legs.
    x = (X - SIZE / 2) / pose.scale + pose.cx
    y = pose.seat + (Y - SEAT) / pose.scale
    lower = pose.seat + (Y - SEAT) * (pose.sole - pose.seat) / (SOLE - SEAT)
    y += (lower - y) * smooth((Y - SEAT + 8) / 16)
    lift, lean, angle = posture(pose.name, i, t)
    u, v = x - pose.cx, y - (pose.seat - 103)
    weight = smooth((pose.seat - 28 - y) / 79)
    if pose.name == "working":
        weight = smooth((347 - y) / 29)
    dx = weight * (lean + (cos(angle) - 1) * u - sin(angle) * v)
    dy = weight * (-lift + sin(angle) * u + (cos(angle) - 1) * v)

    # Hair ends trail the skull; the two sides are out of phase.
    tail = smooth((abs(u) - 73) / 40) * smooth((v + 77) / 158)
    lag = t - 0.7 - v * 0.006 + np.sign(u) * 0.55
    wind = dict(idle=8, thinking=5, working=3, error=0, done=8, surprised=10)[pose.name]
    if pose.name == "surprised":
        lag = (-0.1, 0.35, 1.6, -0.4, 0.35, 0.0)[i]
    dx += tail * wind * np.sin(lag)
    dy += tail * wind * 0.4 * np.sin(lag - 0.7)
    return x - dx, y - dy


def glance(x, y, t):
    # Slide pupils along the inclined eyelid without moving the eye corners.
    for cx, cy in [(234, 255), (304, 237)]:
        u = x - cx
        v = y - cy + 0.34 * u
        w = smooth((21 - abs(u)) / 11) * smooth((10 - abs(v)) / 5)
        shift = (2.0 * cos(t) + 0.5 * sin(t)) * w
        x += shift
        y -= 0.34 * shift


def tremble(x, y, i):
    for j, (cx, cy) in enumerate([(255.6, 241.3), (317.6, 239.5)]):
        u, v = x - cx, y - cy
        radius = np.hypot(u, v)
        w = smooth((16 - radius) / 3)
        jolt = (0.2, -1.7, 1.1, -1.3, 1.8, -0.5)[i]
        x -= w * (jolt + 0.035 * u * jolt)
        y -= w * (0.46 * jolt * (-1)**j + 0.035 * v * jolt)


def victory(x, y, t):
    # Pivot the V sign at the cuff; the fingers lag the head tilt.
    u, v = x - 219, y - 313
    hand = smooth((38 - abs(u + 7)) / 14) * smooth((57 - abs(v + 12)) / 18)
    angle = 0.124 * sin(t - 0.9)
    x += hand * v * angle
    y -= hand * u * angle
    # Lift only the high corner of the asymmetric smile.
    corner = np.exp(-(((x - 272) / 7) ** 2 + ((y - 259) / 7) ** 2))
    y += corner * (1 + 1.5 * sin(t))


def accent(name, mark, x, y, i, t):
    if name == "thinking":
        return project(bead(t), x, y)
    if name == "error":
        # Rotate in the plane of the flattened scribble instead of letting
        # a tall rotation hit the frame boundary. Keep head and chair still.
        u = x - 279 - (0, -3, 2, 0, 4, -2)[i]
        v = (y - 93 - 1.6 * sin(2 * t)) * 2.32
        return project(mark, 279 + u * cos(t) + v * sin(t),
                       98 + (v * cos(t) - u * sin(t)) / 2.32)
    if name == "done":
        size = (0.72, 1.25, 1.55, 1.05, 0.56, 0.34)[i]
        star = project(mark, 362 + (x - 367) / size, 171 + (y - 170) / size)
        return star * min(1, size * 1.38)
    if name == "surprised":
        rise = (0, 18, 7, 12, 3, 0)[i]
        size = (0.70, 1.38, 1.02, 1.20, 1, 0.65)[i]
        return project(mark, 339 + (x - 339 - 0.42 * rise) / size,
                       164 + (y - 164 + rise) / size) * min(1, size)
    return None


def frames(pose):
    body, mark = source(pose)
    if pose.name == "working":
        layers = typing_layers(body)
    for i in range(COUNT):
        t = 2 * pi * i / COUNT
        x, y = skeleton(pose, i, t)
        cel = body
        if pose.name == "idle" and i == 4:
            cel = closed_eyes(body)
        elif pose.name == "thinking":
            glance(x, y, t)
        elif pose.name == "working":
            cel = type_keys(layers, t)
        elif pose.name == "error":
            tremble(x, y, i)
        elif pose.name == "done":
            victory(x, y, t)
        elif pose.name == "surprised":
            cel = blush(body, (0, 0.52, 1, 0.90, 0.55, 0.19)[i])
        character = project(cel, x, y)
        if pose.symbol:
            character = over(character, accent(pose.name, mark, x, y, i, t))
        # Discard overshoot from cubic interpolation beyond the soles.
        character[SOLE + 1:] = 0
        yield rgba(character)
