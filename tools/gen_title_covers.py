# -*- coding: utf-8 -*-
"""
为没有真实盒绘的游戏生成中文标题封面（200x120 PNG）。

用法：
    python tools/gen_title_covers.py            # 只生成未匹配的游戏
    python tools/gen_title_covers.py --all      # 全部重新生成

真实盒绘优先；只有下载不到盒绘的游戏才用这里生成的标题封面兜底，
避免海报墙上出现无信息的纯色占位块。
"""
import argparse
import json
import os
import random
import re
import urllib.parse

from PIL import Image, ImageDraw, ImageFont

LIBRARY = r"D:\RetroTV-Library"

# 每个系统一组配色 (深色, 浅色, 强调色)
PALETTES = {
    "gba": ((26, 20, 54), (92, 60, 160), (168, 130, 255)),
    "gbc": ((10, 38, 44), (24, 106, 118), (110, 220, 230)),
    "gb": ((10, 38, 44), (24, 106, 118), (110, 220, 230)),
    "fc": ((48, 14, 14), (150, 44, 44), (255, 140, 120)),
    "nes": ((48, 14, 14), (150, 44, 44), (255, 140, 120)),
    "sfc": ((46, 32, 8), (150, 108, 20), (255, 200, 80)),
    "snes": ((46, 32, 8), (150, 108, 20), (255, 200, 80)),
    "md": ((8, 34, 46), (24, 110, 150), (110, 200, 255)),
    "genesis": ((8, 34, 46), (24, 110, 150), (110, 200, 255)),
    "megadrive": ((8, 34, 46), (24, 110, 150), (110, 200, 255)),
    "arcade": ((30, 12, 40), (110, 60, 140), (240, 150, 200)),
}
DEFAULT_PALETTE = ((24, 26, 34), (70, 76, 92), (170, 180, 205))

SYSTEM_LABEL = {
    "gba": "GBA", "gbc": "GBC", "gb": "GB",
    "fc": "FC", "nes": "NES",
    "sfc": "SFC", "snes": "SNES",
    "md": "MD", "genesis": "MD", "megadrive": "MD",
    "arcade": "ARC",
}

W, H = 200, 120


def load_font(size, bold=False):
    """优先用系统中文字体，退回 PIL 默认字体。"""
    candidates = [
        r"C:\Windows\Fonts\msyhbd.ttc" if bold else r"C:\Windows\Fonts\msyh.ttc",
        r"C:\Windows\Fonts\simhei.ttf",
        r"C:\Windows\Fonts\simsun.ttc",
        r"C:\Windows\Fonts\Deng.ttf",
        r"C:\Windows\Fonts\DengXian.ttf",
    ]
    for path in candidates:
        if os.path.exists(path):
            try:
                return ImageFont.truetype(path, size)
            except Exception:  # noqa: BLE001
                continue
    return ImageFont.load_default()


def clean_title(title):
    """去掉标题里的噪音后缀，只留可读的游戏名。"""
    t = re.sub(r"[\(\[【][^\)）\]】]*[\)）\]】]", " ", title)
    t = re.sub(r"\b\d+(\.\d+)?\s*[Mm][Bb]\b", " ", t)
    t = re.sub(r"\bv\d+(\.\d+)*\b", " ", t)
    t = re.sub(r"\s+", " ", t).strip(" -_·")
    return t or title


def wrap(text, font, max_w, draw):
    """按像素宽度折行。"""
    lines, cur = [], ""
    for ch in text:
        trial = cur + ch
        if draw.textlength(trial, font=font) > max_w and cur:
            lines.append(cur)
            cur = ch
        else:
            cur = trial
    if cur:
        lines.append(cur)
    return lines


def render(title, system, out_path):
    dark, mid, accent = PALETTES.get(system, DEFAULT_PALETTE)
    rnd = random.Random(title)
    img = Image.new("RGB", (W, H), dark)
    d = ImageDraw.Draw(img)

    # 斜向渐变底
    for y in range(H):
        t = y / H
        c = (
            int(dark[0] + (mid[0] - dark[0]) * (1 - t) * 0.9),
            int(dark[1] + (mid[1] - dark[1]) * (1 - t) * 0.9),
            int(dark[2] + (mid[2] - dark[2]) * (1 - t) * 0.9),
        )
        d.line([(0, y), (W, y)], fill=c)

    # 装饰几何块
    for _ in range(5):
        x = rnd.randint(-20, W - 10)
        y = rnd.randint(-10, H - 10)
        r = rnd.randint(18, 60)
        d.ellipse([x, y, x + r, y + r], fill=None,
                  outline=(accent[0] // 3, accent[1] // 3, accent[2] // 3), width=2)

    label = SYSTEM_LABEL.get(system, system.upper() or "ROM")
    name = clean_title(title)

    f_label = load_font(13, bold=True)
    f_name = load_font(17, bold=True)

    # 系统标签条（右上角）
    tag_w = int(d.textlength(label, font=f_label)) + 12
    d.rectangle([W - 8 - tag_w, 7, W - 8, 24], fill=accent)
    d.text((W - 8 - tag_w + 6, 9), label, font=f_label, fill=(16, 16, 20))

    # 游戏名（最多 3 行，底部居中）
    lines = wrap(name, f_name, W - 24, d)[:3]
    line_h = 21
    y0 = H - 10 - line_h * len(lines)
    if y0 < 30:
        y0 = 30
    for i, line in enumerate(lines):
        w = d.textlength(line, font=f_name)
        x = max(10, (W - w) / 2)
        # 文字描边，保证在渐变底上清晰
        d.text((x, y0 + i * line_h), line, font=f_name, fill=(10, 10, 14),
               stroke_width=2, stroke_fill=(10, 10, 14))
        d.text((x, y0 + i * line_h), line, font=f_name, fill=(246, 248, 255))

    img.save(out_path, "PNG", optimize=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--all", action="store_true")
    args = ap.parse_args()

    with open(os.path.join(LIBRARY, "index.json"), encoding="utf-8") as f:
        doc = json.load(f)
    covers = os.path.join(LIBRARY, "covers")
    os.makedirs(covers, exist_ok=True)

    unmatched_path = os.path.join(LIBRARY, "covers_unmatched.txt")
    unm = set()
    if os.path.exists(unmatched_path):
        with open(unmatched_path, encoding="utf-8") as f:
            unm = {ln.split("\t")[0] for ln in f if ln.strip()}

    targets = []
    for g in doc["games"]:
        rel = g.get("cover") or f"covers/{g['id']}.png"
        out = os.path.join(LIBRARY, urllib.parse.unquote(rel.replace("/", os.sep)))
        if args.all or g["title"] in unm or not os.path.exists(out):
            targets.append((g, out))

    print(f"待生成 {len(targets)} 张标题封面", flush=True)
    for i, (g, out) in enumerate(targets, 1):
        try:
            render(g.get("title", ""), g.get("system", ""), out)
        except Exception as e:  # noqa: BLE001
            print(f"  失败 {g.get('id')}: {e}")
        if i % 200 == 0:
            print(f"  已生成 {i}/{len(targets)}", flush=True)
    print(f"完成：生成 {len(targets)} 张标题封面")


if __name__ == "__main__":
    main()
