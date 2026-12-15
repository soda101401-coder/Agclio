"""Motion proofs for the pack. The interactive viewer is fully offline."""

import base64
import json
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont


def preview_tiles(sheet, label):
    # The upper edge of each input pill must meet the skirt, not the shoes.
    w, h = 254, 248
    base = Image.new("RGB", (w, h), "#f4f5f4")
    d = ImageDraw.Draw(base)
    d.rounded_rectangle((9, 192, w - 10, 234), 21, fill="white", outline="#d9dddc")
    d.text((25, 213), label, fill="#273335", font=ImageFont.load_default(size=15), anchor="lm")
    d.ellipse((211, 201, 235, 225), fill="#157c68")
    d.line([(223, 219), (223, 207), (218, 212)], width=2, fill="white")
    d.line([(223, 207), (228, 212)], width=2, fill="white")
    frames = []
    for i in range(6):
        tile = base.copy()
        img = sheet.crop((i * 256, 0, (i + 1) * 256, 256))
        tile.paste(img, (-1, -13), img)
        frames.append(tile)
    return frames


def make_preview(folder, mobile):
    states = json.loads((mobile / "manifest.json").read_text())["states"]
    tiles = []
    sources = []
    for state in states:
        path = mobile / state["sheet"]
        with Image.open(path) as sheet:
            tiles.append(preview_tiles(sheet, state["id"].capitalize()))
        sources.append("data:image/png;base64," + base64.b64encode(path.read_bytes()).decode())
    template = Path(__file__).with_name("viewer.html").read_text()
    page = template.replace("/*STATES*/[]", json.dumps(states)).replace("/*IMAGES*/[]", json.dumps(sources))
    (folder / "preview.html").write_text(page)

    # Sample the union of the two clocks. GIF delays are in centiseconds.
    events = sorted({ms for s in states for ms in range(0, 3000, 1000 // s["fps"])} | {3000})
    frames, durations = [], []
    for start, end in zip(events, events[1:]):
        board = Image.new("RGB", (3 * 254, 2 * 248))
        for i, s in enumerate(states):
            ticks = s["ticks"]
            frame = ticks[(start * s["fps"] // 1000) % len(ticks)]
            board.paste(tiles[i][frame], ((i % 3) * 254, (i // 3) * 248))
        if not frames:
            palette = board.quantize(256)
        frames.append(board.quantize(palette=palette, dither=Image.Dither.NONE))
        durations.append(10 * ((end + 5) // 10 - (start + 5) // 10))
    frames[0].save(folder / "preview.gif", save_all=True, append_images=frames[1:],
                   duration=durations, loop=0, optimize=False, disposal=1)
