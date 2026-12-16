# -*- coding: utf-8 -*-
"""生成 RetroTV 的 TV banner (320x180) 与启动图标 (192x192)，纯标准库写 PNG。"""
import struct, zlib, os, math

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "app", "src", "main", "res", "drawable")


def write_png(path, w, h, pixels):
    """pixels: list of rows, each row list of (r,g,b,a)."""
    raw = bytearray()
    for y in range(h):
        raw.append(0)
        for x in range(w):
            r, g, b, a = pixels[y][x]
            raw += bytes((r & 255, g & 255, b & 255, a & 255))

    def chunk(tag, data):
        c = struct.pack(">I", len(data)) + tag + data
        return c + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    png = b"\x89PNG\r\n\x1a\n"
    png += chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0))
    png += chunk(b"IDAT", zlib.compress(bytes(raw), 9))
    png += chunk(b"IEND", b"")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(png)
    print("wrote", path, w, "x", h)


def lerp(a, b, t):
    return int(a + (b - a) * t)


def bg_pixel(x, y, w, h):
    t = (x / max(1, w - 1) * 0.45 + y / max(1, h - 1) * 0.55)
    r = lerp(26, 7, t)
    g = lerp(40, 11, t)
    b = lerp(84, 20, t)
    # subtle vignette
    cx, cy = w / 2, h / 2
    d = math.hypot((x - cx) / (w / 2), (y - cy) / (h / 2))
    k = max(0.0, 1.0 - 0.25 * d * d)
    return (int(r * k), int(g * k), int(b * k), 255)


def fill_rect(px, x0, y0, x1, y1, color):
    h = len(px); w = len(px[0])
    for y in range(max(0, y0), min(h, y1)):
        for x in range(max(0, x0), min(w, x1)):
            px[y][x] = color


def rounded_rect(px, x0, y0, x1, y1, r, color):
    for y in range(y0, y1):
        for x in range(x0, x1):
            dx = max(x0 + r - x, 0, x - (x1 - 1 - r))
            dy = max(y0 + r - y, 0, y - (y1 - 1 - r))
            if dx * dx + dy * dy <= r * r:
                px[y][x] = color


def draw_banner():
    w, h = 320, 180
    px = [[bg_pixel(x, y, w, h) for x in range(w)] for y in range(h)]
    # TV body
    rounded_rect(px, 36, 30, 172, 128, 10, (255, 200, 87, 255))
    rounded_rect(px, 42, 36, 166, 120, 6, (11, 15, 28, 255))
    # screen: pixel "R" made of blocks + scanline accent
    for by in range(4):
        for bx in range(4):
            on = (bx == 0) or (by == 0 and bx < 3) or (by == 2 and bx < 3) or (by == 1 and bx == 3) or (by == 3 and bx < 3) or (by == 3 and bx == 0)
            if on:
                fill_rect(px, 58 + bx * 22, 46 + by * 16, 58 + bx * 22 + 18, 46 + by * 16 + 12, (124, 77, 255, 255) if bx % 2 else (79, 195, 247, 255))
    # TV stand
    fill_rect(px, 96, 128, 112, 140, (255, 200, 87, 255))
    fill_rect(px, 76, 140, 132, 146, (255, 200, 87, 255))
    # gamepad
    rounded_rect(px, 178, 92, 300, 142, 18, (38, 52, 90, 255))
    rounded_rect(px, 180, 94, 298, 140, 16, (42, 58, 102, 255))
    # d-pad
    fill_rect(px, 198, 112, 228, 120, (255, 255, 255, 255))
    fill_rect(px, 209, 101, 217, 131, (255, 255, 255, 255))
    # buttons
    for cx, cy, col in ((270, 108, (255, 200, 87, 255)), (284, 122, (255, 107, 107, 255))):
        for yy in range(cy - 6, cy + 7):
            for xx in range(cx - 6, cx + 7):
                if (xx - cx) ** 2 + (yy - cy) ** 2 <= 36:
                    px[yy][xx] = col
    # label blocks "RETROTV" as simple bars
    for i, c in enumerate([(255, 200, 87), (79, 195, 247), (124, 77, 255), (255, 107, 107), (255, 200, 87), (79, 195, 247), (124, 77, 255)]):
        fill_rect(px, 44 + i * 32, 156, 44 + i * 32 + 22, 166, c + (255,))
    write_png(os.path.join(RES, "banner.png"), w, h, px)


def draw_icon():
    w, h = 192, 192
    px = [[bg_pixel(x, y, w, h) for x in range(w)] for y in range(h)]
    rounded_rect(px, 22, 40, 170, 140, 16, (255, 200, 87, 255))
    rounded_rect(px, 30, 48, 162, 130, 10, (11, 15, 28, 255))
    # 3 pixel bars
    fill_rect(px, 46, 66, 82, 86, (79, 195, 247, 255))
    fill_rect(px, 46, 92, 110, 112, (124, 77, 255, 255))
    fill_rect(px, 90, 66, 110, 86, (255, 107, 107, 255))
    fill_rect(px, 118, 66, 146, 86, (255, 200, 87, 255))
    fill_rect(px, 120, 92, 146, 112, (79, 195, 247, 255))
    fill_rect(px, 84, 140, 108, 152, (255, 200, 87, 255))
    fill_rect(px, 66, 152, 126, 162, (255, 200, 87, 255))
    write_png(os.path.join(RES, "ic_launcher.png"), w, h, px)


if __name__ == "__main__":
    draw_banner()
    draw_icon()
