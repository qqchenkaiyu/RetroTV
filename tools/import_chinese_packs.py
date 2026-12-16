# -*- coding: utf-8 -*-
"""
把 FC / MD / SFC 中文合集解压进 D:\\RetroTV-Library，去重后更新 index.json 与封面。

用法：
    python tools/import_chinese_packs.py

去重策略：
1. 标题规范化（去掉 (简)/(繁)/(版本)/(作者)/(容量) 等括号内容与分隔符）后，每个系统只保留一个游戏；
2. 优先保留简体版本、其次繁体版本，同级取体积较大的；
3. 与资源库现有游戏按规范化标题去重；
4. 再按内容 SHA-1 去重，避免不同文件名实际是同一个 ROM。
"""
import hashlib
import json
import math
import os
import re
import struct
import sys
import urllib.parse
import zipfile
import zlib

DOWNLOADS = r"C:\Users\Administrator\Downloads"
LIBRARY = r"D:\RetroTV-Library"
PACKS = {
    "fc": os.path.join(DOWNLOADS, "FC中文.zip"),
    "md": os.path.join(DOWNLOADS, "MD中文.zip"),
    "sfc": os.path.join(DOWNLOADS, "SFC中文.zip"),
}
EXTS = {
    "fc": {".nes"},
    "md": {".md", ".gen"},
    "sfc": {".sfc", ".smc"},
}
SYSTEM_COLORS = {
    "fc": (255, 82, 82),
    "md": (79, 195, 247),
    "sfc": (255, 179, 0),
}


def norm_title(name):
    base = os.path.splitext(os.path.basename(name))[0]
    base = re.sub(r"[（(\[【].*?[)）\]】]", "", base)
    base = re.sub(r"[\s\-_·]", "", base)
    return base.lower()


def score(name):
    s = 0
    if "简" in name:
        s += 100
    elif "繁" in name:
        s += 50
    if re.search(r"\(v1", name, re.I):
        s += 5
    return s


def write_png(path, w, h, rows):
    raw = bytearray()
    for row in rows:
        raw.append(0)
        for r, g, b, a in row:
            raw += bytes((r & 255, g & 255, b & 255, a & 255))

    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    png = b"\x89PNG\r\n\x1a\n"
    png += chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0))
    png += chunk(b"IDAT", zlib.compress(bytes(raw), 9))
    png += chunk(b"IEND", b"")
    with open(path, "wb") as f:
        f.write(png)


def make_cover(path, system, title):
    w, h = 200, 120
    base = SYSTEM_COLORS.get(system, (124, 77, 255))
    rows = []
    seed = sum(ord(c) for c in title) % 360
    for y in range(h):
        row = []
        for x in range(w):
            t = x / w * 0.5 + y / h * 0.5
            wave = (math.sin((x + seed) / 34.0) + math.cos((y + seed) / 27.0)) * 0.06
            k = max(0.25, min(1.0, 0.45 + t + wave))
            row.append((int(base[0] * k), int(base[1] * k), int(base[2] * k), 255))
        rows.append(row)
    write_png(path, w, h, rows)


def safe_name(name):
    return re.sub(r"[\\/:*?\"<>|]", "_", name).strip()


def main():
    index_path = os.path.join(LIBRARY, "index.json")
    with open(index_path, encoding="utf-8") as f:
        doc = json.load(f)
    games = []
    for g in doc.get("games", []):
        rel = urllib.parse.unquote(g.get("url", ""))
        if os.path.exists(os.path.join(LIBRARY, rel)):
            games.append(g)
    print("existing games kept:", len(games))

    # 现有游戏按系统建立规范化标题集合（FC 去重基线）
    # 老索引里 FC 写作 nes、SFC 写作 snes，这里统一映射到新分类名。
    existing_keys = {}
    for g in games:
        sysname = g.get("system", "")
        if sysname == "nes":
            sysname = "fc"
        elif sysname == "snes":
            sysname = "sfc"
        existing_keys.setdefault(sysname, set()).add(norm_title(g.get("title", "")))
        url_name = os.path.basename(urllib.parse.unquote(g.get("url", "")))
        existing_keys[sysname].add(norm_title(url_name))

    hashes = set()
    skipped = []
    added = []
    next_ids = {"fc": 1, "md": 1, "sfc": 1}

    for system, zip_path in PACKS.items():
        if not os.path.exists(zip_path):
            skipped.append((os.path.basename(zip_path), "源文件不存在"))
            continue
        zf = zipfile.ZipFile(zip_path)
        candidates = {}
        for info in zf.infolist():
            if info.is_dir():
                continue
            name = os.path.basename(info.filename)
            ext = os.path.splitext(name)[1].lower()
            if ext not in EXTS[system]:
                skipped.append((name, f"不支持的扩展名 {ext or '(无)'}"))
                continue
            key = norm_title(name)
            if not key:
                continue
            rank = (score(name), info.file_size, name)
            old = candidates.get(key)
            if old is None or rank > old[0]:
                candidates[key] = (rank, info)

        print(f"{system}: candidates after title dedupe = {len(candidates)}")
        keys = sorted(candidates)
        for key in keys:
            rank, info = candidates[key]
            name = os.path.basename(info.filename)
            if key in existing_keys.get(system, set()):
                skipped.append((name, "与现有游戏重复（标题去重）"))
                continue
            data = zf.read(info)
            sha = hashlib.sha1(data).hexdigest()
            if sha in hashes:
                skipped.append((name, "与已导入游戏内容相同（SHA-1 去重）"))
                continue
            hashes.add(sha)

            filename = safe_name(name)
            dest_dir = os.path.join(LIBRARY, "roms", system)
            os.makedirs(dest_dir, exist_ok=True)
            dest = os.path.join(dest_dir, filename)
            n = 2
            while os.path.exists(dest):
                stem, ext = os.path.splitext(filename)
                dest = os.path.join(dest_dir, f"{stem}_{n}{ext}")
                n += 1
            with open(dest, "wb") as f:
                f.write(data)

            gid = f"{system}_new_{next_ids[system]:04d}"
            next_ids[system] += 1
            cover = f"covers/{gid}.png"
            make_cover(os.path.join(LIBRARY, cover.replace('/', os.sep)), system, key)
            rel = "roms/" + system + "/" + urllib.parse.quote(os.path.basename(dest))
            games.append({
                "id": gid,
                "title": os.path.splitext(filename)[0],
                "system": system,
                "url": rel,
                "size": len(data),
                "cover": cover,
            })
            existing_keys.setdefault(system, set()).add(key)
            added.append((system, filename))

    doc["games"] = games
    with open(index_path, "w", encoding="utf-8") as f:
        json.dump(doc, f, ensure_ascii=False, separators=(",", ":"))

    with open(os.path.join(LIBRARY, "skipped.txt"), "a", encoding="utf-8") as f:
        f.write("\n\n=== 中文合集导入（FC 标题+SHA-1 去重） ===\n")
        for name, reason in skipped:
            f.write(f"{name}\t{reason}\n")

    print("\nimported:", len(added))
    for system in PACKS:
        print(" ", system, sum(1 for s, _ in added if s == system))
    print("skipped:", len(skipped))
    print("total games in index:", len(games))


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        print("ERROR:", repr(e), file=sys.stderr)
        raise
