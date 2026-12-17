# -*- coding: utf-8 -*-
"""
从 libretro/libretro-thumbnails 匹配并下载真实盒绘，替换 D:\\RetroTV-Library\\covers 里的占位图。

用法：
    python tools/fetch_covers.py            # 只处理尚未替换过的游戏
    python tools/fetch_covers.py --all      # 全部重新处理
    python tools/fetch_covers.py --retry    # 只重试上次未匹配的游戏

标题通常形如「中文名 - 英文原名[汉化组](简)(JP)(容量)」，
匹配时先剥离括号/尾部分类与容量，优先用英文原名去比对盒绘文件名。

通过 GitHub API 读取文件名与文件内容（raw.githubusercontent.com 在本机 TLS 握手失败）。
匹配不到的游戏保留现有封面，并把标题写入 covers_unmatched.txt。
"""
import argparse
import base64
import io
import json
import os
import re
import subprocess
import sys
import urllib.parse

from PIL import Image

LIBRARY = r"D:\RetroTV-Library"
REPO = "libretro/libretro-thumbnails"
PLATFORMS = {
    "gba": "Nintendo - Game Boy Advance",
    "gbc": "Nintendo - Game Boy Color",
    "gb": "Nintendo - Game Boy Color",
    "nes": "Nintendo - Nintendo Entertainment System",
    "fc": "Nintendo - Nintendo Entertainment System",
    "snes": "Nintendo - Super Nintendo Entertainment System",
    "sfc": "Nintendo - Super Nintendo Entertainment System",
    "md": "Sega - Mega Drive - Genesis",
    "genesis": "Sega - Mega Drive - Genesis",
    "megadrive": "Sega - Mega Drive - Genesis",
    "arcade": "Arcade",
}

# 常见中文游戏名到英文名的映射，用于提高匹配率。
ZH_EN = [
    ("超级马里奥兄弟", "supermariobros"), ("超级马里奥", "supermario"), ("马里奥兄弟", "mariobros"),
    ("马里奥", "mario"), ("魂斗罗", "contra"), ("俄罗斯方块", "tetris"),
    ("勇者斗恶龙", "dragonquest"), ("最终幻想", "finalfantasy"), ("洛克人", "megaman"),
    ("恶魔城", "castlevania"), ("塞尔达传说", "thelegendofzelda"), ("塞尔达", "zelda"),
    ("合金装备", "metalgear"), ("街头霸王", "streetfighter"), ("拳皇", "kingoffighters"),
    ("双截龙", "doubledragon"), ("忍者龙剑传", "ninjagaiden"), ("沙罗曼蛇", "salamander"),
    ("炸弹人", "bomberman"), ("泡泡龙", "bubblebobble"), ("雪人兄弟", "snowbros"),
    ("坦克大战", "battletank"), ("小蜜蜂", "galaga"), ("大蜜蜂", "galaga"),
    ("三国志", "romanceofthethreekingdoms"), ("三国", "threekingdoms"),
    ("水浒传", "watermargin"), ("西游记", "journeytothewest"), ("封神榜", "investitureofthegods"),
    ("超级", "super"), ("中文版", ""), ("汉化版", ""), ("汉化", ""),
]

# 标题里要剥掉的噪声：地区/版本/容量/汉化标记。
NOISE_RE = re.compile(
    r"[\(\（\[【][^\)）\]】]*[\)）\]】]"       # 任意括号块
    r"|\b\d+(\.\d+)?\s*[Mm][Bb]\b"           # 32Mb / 64.00Mb
    r"|\b\d+\.\d+\b"                        # 裸小数（容量）
    r"|\bv\d+(\.\d+)*\b"                    # v1.1
    r"|\b\d{4}[-/]\d{1,2}[-/]\d{1,2}\b"     # 日期
)


def gh_json(endpoint, jq=None):
    cmd = ["gh", "api", "repos/" + REPO + endpoint]
    if jq:
        cmd += ["--jq", jq]
    r = subprocess.run(cmd, text=True, capture_output=True)
    if r.returncode:
        raise RuntimeError(r.stderr.strip()[:200])
    return r.stdout.strip()


def norm(s):
    s = s.lower()
    return re.sub(r"[^0-9a-z]+", "", s)


def zh_norm(s):
    """保留中文，用于同语言标题之间的比较。"""
    s = s.lower()
    return re.sub(r"[^0-9a-z\u4e00-\u9fff]+", "", s)


def translate(s):
    for zh, en in ZH_EN:
        s = s.replace(zh, en)
    return s


def cover_path(g):
    """封面目标路径：优先用 index.json 里的 cover 字段（中文游戏名命名），兼容旧的 id 命名。"""
    rel = g.get("cover") or f"covers/{g['id']}.png"
    return os.path.join(LIBRARY, urllib.parse.unquote(rel.replace("/", os.sep)))


def candidate_keys(title):
    """
    从原始标题生成若干匹配候选，按优先级排列。
    典型标题：「中文名 - 英文原名[组名](简)(JP)(容量)」
    """
    out = []

    # 1) 去掉噪声后的主体
    cleaned = NOISE_RE.sub(" ", title)
    cleaned = re.sub(r"\s+", " ", cleaned).strip()

    # 2) 「中文 - English」中的英文部分通常是原名，优先尝试
    if " - " in cleaned:
        for part in cleaned.split(" - "):
            part = part.strip()
            if not part:
                continue
            if re.search(r"[A-Za-z]{2}", part):
                out.append(part)
            else:
                out.append(part)
    else:
        out.append(cleaned)

    # 3) 整体标题的英文片段（如 "F-Zero"、"Z.O.E. 2173"）
    for m in re.findall(r"[A-Za-z][A-Za-z0-9 .:'’\-]*[A-Za-z0-9]", cleaned):
        m = m.strip()
        if len(m) >= 2:
            out.append(m)

    # 4) 去掉尾部数字后的英文主体
    stripped = re.sub(r"[0-9]+.*$", "", cleaned).strip()
    if stripped:
        out.append(stripped)

    # 5) 原始标题（归一化后仍可能有值）
    out.append(title)

    seen, uniq = set(), []
    for c in out:
        if not c:
            continue
        k = norm(c)
        if not k or k in seen:
            continue
        seen.add(k)
        uniq.append((k, c))
    return uniq


def match_score(game_key, thumb_key):
    """完全一致 1000；一方包含另一方 800/780；否则用较长公共子串兜底。"""
    if not game_key or not thumb_key:
        return 0
    if game_key == thumb_key:
        return 1000
    if len(game_key) >= 4 and game_key in thumb_key:
        return 800
    if len(thumb_key) >= 4 and thumb_key in game_key:
        return 780
    best = 0
    for i in range(len(game_key)):
        if len(game_key) - i <= best:
            break
        for j in range(len(thumb_key)):
            k = 0
            while (i + k < len(game_key) and j + k < len(thumb_key)
                   and game_key[i + k] == thumb_key[j + k]):
                k += 1
            if k > best:
                best = k
    return best if best >= 7 else 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--all", action="store_true", help="重新处理全部游戏")
    ap.add_argument("--retry", action="store_true", help="只重试未匹配的游戏")
    args = ap.parse_args()

    index_path = os.path.join(LIBRARY, "index.json")
    with open(index_path, encoding="utf-8") as f:
        doc = json.load(f)
    covers_dir = os.path.join(LIBRARY, "covers")
    os.makedirs(covers_dir, exist_ok=True)

    unmatched_path = os.path.join(LIBRARY, "covers_unmatched.txt")
    prev_unmatched = []
    if os.path.exists(unmatched_path):
        with open(unmatched_path, encoding="utf-8") as f:
            prev_unmatched = [ln.split("\t")[0] for ln in f if ln.strip()]

    if args.retry and prev_unmatched:
        target = [g for g in doc["games"] if g.get("title") in set(prev_unmatched)]
    elif args.all:
        target = list(doc["games"])
    else:
        target = []
        for g in doc["games"]:
            out = cover_path(g)
            if not os.path.exists(out):
                target.append(g)

    print(f"待处理 {len(target)} / {len(doc['games'])} 个游戏", flush=True)

    listing_cache = {}

    def listing(platform):
        if platform not in listing_cache:
            endpoint = "/contents/" + urllib.parse.quote(platform + "/Named_Boxarts", safe="/")
            names = [x for x in gh_json(endpoint, ".[].name").splitlines()
                     if x.lower().endswith((".png", ".jpg"))]
            listing_cache[platform] = [(n, norm(os.path.splitext(n)[0])) for n in names]
            print(f"  {platform}: {len(names)} 张盒绘", flush=True)
        return listing_cache[platform]

    matched, unmatched = [], []
    for idx, g in enumerate(target, 1):
        platform = PLATFORMS.get(g.get("system", ""))
        if not platform:
            unmatched.append((g.get("title", ""), "不支持的平台"))
            continue

        best_name, best_score = None, 0
        for gkey, _orig in candidate_keys(g.get("title", "")):
            for name, tkey in listing(platform):
                s = match_score(gkey, tkey)
                if s > best_score:
                    best_name, best_score = name, s
                if best_score >= 1000:
                    break
            if best_score >= 1000:
                break

        if not best_name or best_score < 700:
            unmatched.append((g.get("title", ""), "未找到匹配盒绘"))
            if idx % 100 == 0:
                print(f"  已处理 {idx}/{len(target)}，成功 {len(matched)}", flush=True)
            continue

        endpoint = "/contents/" + urllib.parse.quote(
            platform + "/Named_Boxarts/" + best_name, safe="/"
        )
        try:
            b64 = gh_json(endpoint, ".content")
            data = base64.b64decode("".join(b64.splitlines()))
            img = Image.open(io.BytesIO(data)).convert("RGB")
            img = img.resize((200, 120), Image.LANCZOS)
            out = cover_path(g)
            os.makedirs(os.path.dirname(out), exist_ok=True)
            img.save(out, "PNG", optimize=True)
            matched.append((g.get("title", ""), best_name))
        except Exception as e:  # noqa: BLE001
            unmatched.append((g.get("title", ""), f"下载/解码失败: {e}"))
        if idx % 100 == 0:
            print(f"  已处理 {idx}/{len(target)}，成功 {len(matched)}", flush=True)

    # 未匹配清单：本次未匹配 + 之前未匹配且本次未覆盖的
    if args.retry:
        still = prev_unmatched + [t for t, _ in unmatched]
    else:
        done = {t for t, _ in matched}
        still = [t for t in prev_unmatched if t not in done] + [t for t, _ in unmatched]
    seen = set()
    with open(unmatched_path, "w", encoding="utf-8") as f:
        for t in still:
            if t in seen:
                continue
            seen.add(t)
            f.write(t + "\t未找到匹配盒绘\n")

    print(f"\n完成：匹配并替换 {len(matched)} 张，仍未匹配 {len(seen)} 张")
    print("未匹配清单：", unmatched_path)


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        print("ERROR:", repr(e), file=sys.stderr)
        raise
