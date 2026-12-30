"""Write a self-contained local index next to the launcher."""
from html import escape


def render(out):
    index = out / "device/materials/index.tsv"
    cards = []
    for line in index.read_text().splitlines():
        key, label, _, movie = map(escape, line.split("\t"))
        media = "device/materials/" + key
        if movie == "-":
            preview = f'<img loading="lazy" alt="{label}" src="{media}.jpg">'
        else:
            preview = (f'<video controls playsinline preload="none" aria-label="{label}" '
                       f'poster="{media}.jpg" src="{media}.mp4"></video>')
        cards.append(f'<article>{preview}<h2>{label}</h2><a href="{media}.jpg">{key} ↗</a></article>')
    page = """<!doctype html>
<html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Voglander · 模拟机位素材</title>
<style>
body{background:#10191d;color:#f6f4ef;font:16px/1.5 system-ui,sans-serif;margin:4vw auto;padding:0 5vw;max-width:1440px}
header{border-bottom:1px solid #415059;margin-bottom:32px;padding-bottom:24px}
small{color:#89dbc1;letter-spacing:2px;font-weight:700}h1{font-size:clamp(26px,4vw,48px);margin:8px 0}
p{color:#becbd1;margin:0}main{display:grid;grid-template-columns:repeat(auto-fill,minmax(min(300px,100%),1fr));gap:32px 20px}
img,video{width:100%;aspect-ratio:16/9;border-radius:8px;background:#080e10;object-fit:contain}
h2{font-size:18px;margin:8px 0 2px}a{color:#89dbc1;text-underline-offset:4px;font:14px monospace}
</style><header><small>VOGLANDER / P0</small><h1>模拟机位素材</h1>
<p>27 张静帧 · 23 段录像　点击播放录像，或点击素材编号查看原图。人员检测默认使用前两张图。</p>
</header><main>"""
    (out / "Materials.html").write_text(page + "\n".join(cards) + "</main></html>\n", encoding="utf-8")
