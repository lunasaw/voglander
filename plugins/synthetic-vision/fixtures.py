"""Procedural robots only. No external datasets, identities, or photographs."""
from random import Random

from PIL import Image, ImageDraw

SIZE = 192
FPS = 4
FRAMES = 40
CHARACTERS = {"atlas": ("阿特拉斯", "#f69c3d"), "nova": ("诺瓦", "#a78bfa"), "orion": ("猎户", "#5eead4")}
SOURCES = {"north": ("北门", "一层 · 北侧入口", "atlas", "nova"),
           "studio": ("实验室", "一层 · 研发区", "orion", "atlas"),
           "south": ("南厅", "一层 · 南侧大厅", "nova", "orion")}


def draw_scene(seed, robots):
    rng = Random(seed)
    bg = (rng.randrange(15, 48), rng.randrange(24, 53), rng.randrange(42, 78))
    img = Image.new("RGB", (SIZE, SIZE), bg)
    d = ImageDraw.Draw(img)
    for i in range(0, SIZE, 16):
        d.line((i, 0, i, SIZE), fill=tuple(v+14 for v in bg))
        d.line((0, i, SIZE, i), fill=tuple(v+14 for v in bg))
    labels = []
    for name, x, y, r in robots:
        color = CHARACTERS[name][1]
        d.rounded_rectangle((x-r, y-r, x+r, y+r), radius=r//3, fill=color, outline="#ffffff", width=2)
        if name == "atlas":
            for k in (-1, 1):
                d.rectangle((x+k*r//3-4, y-r//4, x+k*r//3+4, y+r//5), fill="#16213d")
        elif name == "nova":
            d.ellipse((x-r//2, y-r//3, x+r//2, y+r//4), fill="#16213d")
            d.ellipse((x-4, y-5, x+4, y+3), fill="#ffffff")
        else:
            d.polygon([(x-r//2,y-r//3),(x+r//2,y-r//3),(x,y+r//3)], fill="#16213d")
        d.line((x-r//4, y+r//2, x+r//4, y+r//2), fill="#16213d", width=4)
        labels.append((list(CHARACTERS).index(name), x/SIZE, y/SIZE, 2*r/SIZE, 2*r/SIZE))
    return img, labels


def scene(source, frame):
    first, second = SOURCES[source][2:]
    robots = []
    if 10 <= frame < 31:
        robots.append((first, 42 + (frame-10)*4, 86, 24))
    if 18 <= frame < 37:
        robots.append((second, 147 - (frame-18)*4, 144, 22))
    img, _ = draw_scene(4000 + list(SOURCES).index(source), robots)
    d = ImageDraw.Draw(img)
    d.text((10, 10), f"SYNTH / {source.upper()}", fill="#d4e5ff")
    d.text((10, 172), f"{frame/FPS:05.2f}s", fill="#d4e5ff")
    return img
