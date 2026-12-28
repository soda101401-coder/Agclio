"""Export and verify the two Crimson Iris asset packs. No Android build required."""

import json
import shutil
from pathlib import Path
from zipfile import ZipFile

import cv2
import numpy as np
from PIL import Image

from artwork import POSES, SEAT, SIZE, SOLE
from motion import COUNT, IDLE_TICKS, frames
from preview import make_preview

HERE = Path(__file__).resolve().parent
OUTPUT = HERE.parents[1] / "output" / "crimson-iris"
MOBILE = OUTPUT / "android-256"


NATURAL = "extras/idle_natural.webp"


def save_animation(path, images, fps):
    images[0].save(
        path, save_all=True, append_images=images[1:],
        duration=1000 // fps, lossless=True, method=4, loop=0,
        background=(0, 0, 0, 0),
    )


def write_state(folder, pose, images):
    side = images[0].width
    state = {
        "id": pose.name,
        "sheet": f"sprites/{pose.name}_sheet.webp",
        "webp": f"webp/{pose.name}.webp",
        "frameWidth": side,
        "frameHeight": side,
        "frameCount": COUNT,
        "fps": pose.fps,
        "loop": True,
        "anchor": [0.5, 0.92],
        "seatAnchor": [0.5, SEAT / SIZE],
        "ticks": IDLE_TICKS if pose.name == "idle" else list(range(COUNT)),
    }
    sheet = Image.new("RGBA", (side * COUNT, side))
    for i, image in enumerate(images):
        sheet.paste(image, (i * side, 0))
    if folder == OUTPUT:
        white = Image.new("RGB", sheet.size, "white")
        white.paste(sheet, mask=sheet.getchannel("A"))
        white.save(folder / "white" / f"{pose.name}_sheet.png")
    sheet.save(folder / state["sheet"], format="WEBP", lossless=True, method=6)
    save_animation(folder / state["webp"], images, pose.fps)
    if pose.name == "idle":
        save_animation(folder / NATURAL, [images[i] for i in IDLE_TICKS], pose.fps)
    return state


def decode(webp, index):
    webp.seek(index)
    frame = np.array(webp.convert("RGBA"))
    # libwebp may discard RGB where coverage is precisely zero.
    frame[frame[..., 3] == 0] = 0
    return frame


def verify_idle(path, sequence):
    with Image.open(path) as image:
        assert image.info["loop"] == 0
        expected = [sequence[i] for i in IDLE_TICKS]
        pos = 0
        for i in range(image.n_frames):
            frame = decode(image, i)
            ticks, remainder = divmod(image.info["duration"], 125)
            assert remainder == 0 and ticks > 0
            for _ in range(ticks):
                assert np.array_equal(frame, expected[pos])
                pos += 1
        assert pos == len(expected) == 24


def verify(folder):
    states = json.loads((folder / "manifest.json").read_text())["states"]
    assert [s["id"] for s in states] == [p.name for p in POSES]
    for state in states:
        w, h = state["frameWidth"], state["frameHeight"]
        assert state["loop"] and state["anchor"] == [0.5, 0.92]
        assert w == h and state["frameCount"] == COUNT
        assert 8 <= state["fps"] <= 10 and set(state["ticks"]) == set(range(COUNT))
        with Image.open(folder / state["sheet"]) as sheet, Image.open(folder / state["webp"]) as webp:
            assert sheet.size == (w * COUNT, h) and sheet.mode == "RGBA"
            assert webp.size == (w, h) and webp.n_frames == COUNT and webp.info["loop"] == 0
            sequence = []
            for i in range(COUNT):
                frame = decode(webp, i)
                assert webp.info["duration"] * state["fps"] == 1000
                cell = np.asarray(sheet.crop((i * w, 0, (i + 1) * w, h)))
                assert np.array_equal(cell, frame), (state["id"], i, "decode mismatch")
                alpha = frame[..., 3]
                y, x = np.nonzero(alpha)
                pad = int(np.ceil(0.08 * w))
                assert min(y.min(), x.min(), w - x.max() - 1, h - y.max() - 1) >= pad
                assert np.count_nonzero((alpha > 0) & (alpha < 255)) > w
                assert abs(np.nonzero(alpha > 127)[0].max() + 1 - 0.92 * h) < 2
                sequence.append(frame)
            if state["id"] == "idle":
                verify_idle(folder / NATURAL, sequence)
            # Everything from the seat to the soles remains fixed at the centre.
            seat = np.array(sequence)[:, int(h * 0.81):, w * 2 // 5:w * 3 // 5]
            assert np.all(seat == seat[0]), state["id"]
            assert len({a.tobytes() for a in sequence}) == COUNT
            deltas = [cv2.norm(a, b, cv2.NORM_L1) for a, b in zip(sequence, sequence[1:] + sequence[:1])]
            assert deltas[-1] < 1.6 * max(deltas[:-1]), state["id"]
            print(f"{w}  {state['id']:10}  {COUNT} frames, {state['fps']} fps  OK")


def compact(image):
    # Downsample in premultiplied colour, then suppress Lanczos ringing.
    a = np.array(image.resize((256, 256), Image.Resampling.LANCZOS))
    a[a[..., 3] < 5] = 0
    a[SOLE // 2:] = 0
    return Image.fromarray(a)


def export():
    packs = {OUTPUT: [], MOBILE: []}
    for folder in packs:
        for sub in ["sprites", "webp", "extras"]:
            (folder / sub).mkdir(parents=True, exist_ok=True)
    (OUTPUT / "white").mkdir(exist_ok=True)
    for pose in POSES:
        master = [Image.fromarray(a) for a in frames(pose)]
        packs[OUTPUT].append(write_state(OUTPUT, pose, master))
        packs[MOBILE].append(write_state(MOBILE, pose, [compact(img) for img in master]))
    for folder, states in packs.items():
        content = {"version": 1, "states": states}
        (folder / "manifest.json").write_text(json.dumps(content, indent=2) + "\n")
        verify(folder)
        shutil.copyfile(HERE / "README.md", folder / "README.md")
    make_preview(OUTPUT, MOBILE)
    proofs = [f"white/{p.name}_sheet.png" for p in POSES]
    archive(OUTPUT, "crimson-iris-512.zip", ["preview.gif", "preview.html", *proofs])
    archive(MOBILE, "crimson-iris-256.zip")


def archive(folder, name, extras=()):
    files = ["manifest.json", "README.md", NATURAL, *extras]
    states = json.loads((folder / "manifest.json").read_text())["states"]
    files += [s[k] for s in states for k in ("sheet", "webp")]
    path = OUTPUT.parent / name
    with ZipFile(path, "w") as archive:
        for file in files:
            archive.write(folder / file, file)
    with ZipFile(path) as archive:
        assert archive.testzip() is None
        print(name, path.stat().st_size, "bytes")


if __name__ == "__main__":
    export()
