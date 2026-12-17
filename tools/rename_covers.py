# -*- coding: utf-8 -*-
"""
把 D:\\RetroTV-Library\\covers 里的封面从「按游戏 id 命名」改成「按中文游戏名命名」，
并重建 index.json 的 cover 关联关系。

用法：
    python tools/rename_covers.py           # 试运行，只打印统计与示例
    python tools/rename_covers.py --apply   # 真正改名并更新 index.json

规则：
1. 从标题剥离噪音（[组名](简)(JP)(容量) v1.1 等），得到「真正的中文游戏名」作为文件名；
   标题里「中文 - 英文原名」的纯英文段会被去掉。
2. 同一系统内清洗后同名的游戏（例：口袋妖怪火红[a版] / [b版]）复用同一张封面文件，
   即 index.json 里两条记录指向同一个 cover 路径。
3. 跨系统同名时文件名追加系统后缀，避免不同平台的同名游戏错误共用一张图。
4. 被替换下来的旧 id 命名的封面移入 covers_legacy/ 备份，不直接删除。
5. index.json 会先备份为 index_before_rename.json；cover 路径按 URL 规则百分号编码。
"""
import argparse
import json
import os
import re
import shutil
import sys
import urllib.parse
from collections import OrderedDict

LIBRARY = r"D:\RetroTV-Library"

# 标题开头用于排序的单个字母前缀（GBC：「K 口袋妖怪-银[...]」）
SORT_PREFIX_RE = re.compile(r"^[A-Za-z]\s+(?=[\u4e00-\u9fff])")

# 噪音：括号块 / 容量 / 版本 / 日期 / 裸小数
NOISE_RE = re.compile(
    r"[\(\（\[【][^\)）\]】]*[\)）\]】]"
    r"|[\u3010][^\u3011]*[\u3011]"
    r"|\b\d+(\.\d+)?\s*[Mm][Bb]\b"
    r"|\b\d+\.\d+\b"
    r"|\bv\d+(\.\d+)*\b"
    r"|\b\d{4}[-/]\d{1,2}[-/]\d{1,2}\b"
)

CJK_RE = re.compile(r"[\u4e00-\u9fff]")

ILLEGAL_RE = re.compile(r'[\\/:*?"<>|\x00-\x1f]')


def clean_title(title):
    """提取「真正的中文游戏名」。"""
    t = title.strip()
    t = SORT_PREFIX_RE.sub("", t)
    t = NOISE_RE.sub(" ", t)
    # 「中文 - English」结构：有中文段时丢掉纯英文段
    if " - " in t and CJK_RE.search(t):
        parts = [p.strip() for p in t.split(" - ") if p.strip()]
        kept = [p for p in parts if CJK_RE.search(p)]
        if kept:
            t = " - ".join(kept)
    t = re.sub(r"\s+", " ", t).strip(" -_·!！.。")
    return t


def safe_filename(name):
    """Windows 文件名安全化。"""
    name = ILLEGAL_RE.sub("_", name)
    name = re.sub(r"\s+", " ", name).strip()
    name = name.rstrip(".")
    if len(name) > 80:
        name = name[:80].rstrip()
    return name


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apply", action="store_true", help="真正执行改名与索引更新")
    args = ap.parse_args()

    index_path = os.path.join(LIBRARY, "index.json")
    covers_dir = os.path.join(LIBRARY, "covers")
    legacy_dir = os.path.join(LIBRARY, "covers_legacy")

    with open(index_path, encoding="utf-8") as f:
        doc = json.load(f)
    games = doc["games"]
    print(f"游戏总数: {len(games)}")

    # 1) 按 (system, 清洗名) 分组 —— 同组共用一张封面
    groups = OrderedDict()   # (system, key) -> [game, ...]
    for g in games:
        name = clean_title(g.get("title", "")) or g["id"]
        fname = safe_filename(name) or g["id"]
        # 跨系统同名加后缀
        sysname = g.get("system", "")
        base = fname
        key = (sysname, fname)
        if key not in groups:
            # 检查是否与别的系统同名（同名不同游戏，加系统后缀区分）
            for k in groups:
                if k[1] == fname and k[0] != sysname:
                    fname = f"{base}-{sysname}"
                    key = (sysname, fname)
                    break
        groups.setdefault(key, []).append(g)

    reused = sum(len(v) - 1 for v in groups.values() if len(v) > 1)
    print(f"独立封面文件数: {len(groups)}（{reused} 个游戏与其它条目共用封面）")

    # 2) 每个分组选一个已有封面文件作为图片来源（优先真实盒绘所在文件）
    planned = {}      # id -> 新 cover 相对路径
    moves = []        # (src_abs, dst_abs)
    dst_paths = set()
    for (sysname, fname), members in groups.items():
        rel = "covers/" + urllib.parse.quote(fname + ".png", safe="")
        for g in members:
            planned[g["id"]] = rel
        dst = os.path.join(covers_dir, fname + ".png")
        if dst in dst_paths:
            continue
        dst_paths.add(dst)
        src = None
        for g in members:
            old = os.path.join(covers_dir, g["id"] + ".png")
            if os.path.exists(old):
                src = old
                break
        if src and os.path.abspath(src) != os.path.abspath(dst):
            moves.append((src, dst))

    # 3) 未被搬走、也不再被新名字引用的旧文件 → covers_legacy
    kept_old = {os.path.abspath(s) for s, _ in moves}
    referenced_new = {os.path.abspath(d) for _, d in moves} | \
                     {os.path.join(covers_dir, k[1] + ".png") for k in groups
                      if os.path.exists(os.path.join(covers_dir, k[1] + ".png"))}
    orphans = []
    for fn in os.listdir(covers_dir):
        p = os.path.join(covers_dir, fn)
        if not os.path.isfile(p):
            continue
        ap_ = os.path.abspath(p)
        if ap_ in kept_old or ap_ in referenced_new:
            continue
        # 已经是目标名（无需动）的跳过
        if any(ap_ == os.path.abspath(d) for _, d in moves):
            continue
        orphans.append(p)
    print(f"需改名的封面: {len(moves)} 张，旧 id 文件待归档: {len(orphans)} 张")

    # 示例输出
    print("\n改名示例：")
    for g in games[:3]:
        print(f"  {g['id']}  {clean_title(g['title'])}  ->  {planned[g['id']]}")
    # 展示共用封面的分组
    shown = 0
    print("\n共用同一封面的例子：")
    for (sysname, fname), members in groups.items():
        if len(members) > 1:
            print(f"  covers/{fname}.png  <-  " + " | ".join(m["title"][:30] for m in members))
            shown += 1
            if shown >= 5:
                break

    if not args.apply:
        print("\n（试运行，未做任何修改；加 --apply 执行）")
        return

    # 4) 落盘：备份索引 → 搬移旧文件 → 改名 → 归档孤儿 → 写新 index
    backup = os.path.join(LIBRARY, "index_before_rename.json")
    if not os.path.exists(backup):
        shutil.copy2(index_path, backup)
        print("已备份索引:", backup)

    for src, dst in moves:
        os.replace(src, dst)
    if orphans:
        os.makedirs(legacy_dir, exist_ok=True)
        for p in orphans:
            shutil.move(p, os.path.join(legacy_dir, os.path.basename(p)))

    for g in games:
        g["cover"] = planned[g["id"]]
    with open(index_path, "w", encoding="utf-8") as f:
        json.dump(doc, f, ensure_ascii=False, separators=(",", ":"))

    print(f"\n完成：{len(moves)} 张封面改为中文游戏名命名，"
          f"{len(orphans)} 张旧文件归档到 covers_legacy/，index.json 已更新。")


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        print("ERROR:", repr(e), file=sys.stderr)
        raise
