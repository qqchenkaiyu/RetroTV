# -*- coding: utf-8 -*-
"""离线预生成「立即选图」候选封面；并可将仍是标题卡的封面自动替换为候选第一张。

背景：
  - 客户端「换一张封面（立即选图）」走服务端 /cover_candidates：候选图下载依赖 gh api
    （GitHub API 限速 5000 次/小时），首次点开某个游戏可能要等十几秒。
  - 本脚本批量跑完匹配与缩略图缓存（candidates/<id>/meta.json），之后客户端点开秒回。
  - 对 covers_unmatched.txt 里仍是标题卡的封面：若该游戏有候选，把第 1 张候选覆盖到封面文件，
    并在 reports/cover_reports.jsonl 追加 reason=pregen_pick 记录；已手动选过封面的
    （reports 里有 picked_cover 或 pregen_pick）跳过。共享同一封面文件的版本包只替换一次。
  - 同一盒绘文件按 (system, filename) 在 candidates/_src/ 做全局源缓存，多个游戏共用时
    只调用一次 gh api。

用法：
  python tools/pregen_candidates.py --stats          # 只统计匹配/预估请求数，不下载
  python tools/pregen_candidates.py                  # 预生成未匹配标题卡游戏的候选 + 自动换封面
  python tools/pregen_candidates.py --all            # 全部游戏预生成（只对标题卡做封面替换）
  python tools/pregen_candidates.py --no-replace     # 只预生成候选，不替换封面
  python tools/pregen_candidates.py --max-fetch 4500 # 本次 gh api 下载上限（防限速，默认 4500）
  python tools/pregen_candidates.py --limit-games 5  # 只处理前 N 个（调试）
"""
import argparse
import hashlib
import json
import os
import shutil
import sys
import time
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import serve_library as sl  # noqa: E402

DEFAULT_DIR = sl.DEFAULT_DIR
MAXC = sl.MAX_CANDIDATES


def _fn_for(idx, name):
    """与 serve_library.build_candidates 的候选文件名规则保持一致。"""
    return "%d_%s.png" % (idx, hashlib.sha1(name.encode("utf-8")).hexdigest()[:8])


def _src_path(lib, system, name):
    """与 serve_library._download_boxart_png 的全局源缓存路径保持一致。"""
    return os.path.join(
        lib, "candidates", "_src",
        "%s_%s.png" % (system, hashlib.sha1(name.encode("utf-8")).hexdigest()[:12]),
    )


def _est_new_fetches(lib, g, names, limit=MAXC):
    """估算该游戏生成候选还需要多少次 gh api 下载。"""
    system = g.get("system", "")
    cdir = os.path.join(lib, "candidates", sl._safe_id(g["id"]))
    n = 0
    for idx, name in enumerate(names[:limit]):
        if os.path.isfile(os.path.join(cdir, _fn_for(idx, name))):
            continue
        if os.path.isfile(_src_path(lib, system, name)):
            continue
        n += 1
    return n


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", default=DEFAULT_DIR)
    ap.add_argument("--all", action="store_true", help="处理 index.json 全部游戏（默认只处理未匹配清单里的标题卡游戏）")
    ap.add_argument("--stats", action="store_true", help="只统计，不下载不替换")
    ap.add_argument("--no-replace", action="store_true", help="只预生成候选，不替换标题卡封面")
    ap.add_argument("--max-fetch", type=int, default=4500, help="本次 gh api 下载上限")
    ap.add_argument("--limit-games", type=int, default=0, help="只处理前 N 个目标（调试用）")
    args = ap.parse_args()
    lib = args.dir

    with open(os.path.join(lib, "index.json"), encoding="utf-8") as f:
        doc = json.load(f)
    games = doc["games"]

    upath = os.path.join(lib, "covers_unmatched.txt")
    unmatched = {}  # title -> reason（保持原文件顺序）
    if os.path.exists(upath):
        for ln in open(upath, encoding="utf-8"):
            ln = ln.strip()
            if not ln:
                continue
            parts = ln.split("\t")
            unmatched[parts[0]] = parts[1] if len(parts) > 1 else "词典未覆盖"

    picked_ids, picked_targets = set(), set()
    rp = os.path.join(lib, "reports", "cover_reports.jsonl")
    if os.path.exists(rp):
        for ln in open(rp, encoding="utf-8-sig"):
            ln = ln.strip()
            if not ln:
                continue
            try:
                r = json.loads(ln)
            except Exception:
                continue
            if r.get("reason") in ("picked_cover", "pregen_pick"):
                if r.get("id"):
                    picked_ids.add(str(r["id"]))
                if r.get("target"):
                    picked_targets.add(str(r["target"]))
                if r.get("cover"):
                    picked_targets.add(urllib.parse.unquote(str(r["cover"]).split("?", 1)[0]).lstrip("/"))

    if args.all:
        targets = list(games)
    else:
        targets = [g for g in games if g.get("title") in unmatched]
    if args.limit_games > 0:
        targets = targets[:args.limit_games]
    print("目标游戏 %d（未匹配标题 %d，已有手动/自动选图记录 %d 个 id、%d 个封面）"
          % (len(targets), len(unmatched), len(picked_ids), len(picked_targets)), flush=True)

    fc = sl._load_fc()

    # ---------- 匹配 + 预算规划（纯本地，不下载） ----------
    plan = []          # [(game, names, est, strong_first)]
    no_match = 0
    strong_n = 0
    total_cands = 0
    uniq_src = set()
    uniq_src_new = set()
    est_total = 0
    t0 = time.time()
    for i, g in enumerate(targets, 1):
        title = g.get("title", "")
        system = g.get("system", "")
        detail = sl._rank_candidates_detail(fc, title, system, limit=MAXC * 3)
        if not detail:
            no_match += 1
            continue
        names = [name for name, _ in detail]
        strong_first = bool(detail[0][1])
        if strong_first:
            strong_n += 1
        cand_names = names[:MAXC]
        total_cands += len(cand_names)
        for nm in cand_names:
            uniq_src.add((system, nm))
        est = _est_new_fetches(lib, g, names)
        if est:
            cdir = os.path.join(lib, "candidates", sl._safe_id(g["id"]))
            for idx, nm in enumerate(names[:MAXC]):
                if not os.path.isfile(os.path.join(cdir, _fn_for(idx, nm))) \
                        and not os.path.isfile(_src_path(lib, system, nm)):
                    uniq_src_new.add((system, nm))
        est_total += est
        plan.append((g, names, est, strong_first))
        if i % 200 == 0:
            print("  匹配进度 %d/%d ... (%.1fs)" % (i, len(targets), time.time() - t0), flush=True)

    print("匹配完成 %.1fs：有候选 %d（其中高置信首候选 %d），无候选 %d；候选名 %d 个（唯一盒绘 %d），预估下载 %d 次（唯一新盒绘 %d）"
          % (time.time() - t0, len(plan), strong_n, no_match, total_cands, len(uniq_src),
             est_total, len(uniq_src_new)), flush=True)

    if args.stats:
        for g, names, est, strong_first in plan[:30]:
            print("  [%s] %s -> %s%s%s" % (
                g.get("system"), g.get("title", "")[:30], names[0],
                " [high]" if strong_first else " [low]",
                "" if est <= 0 else "  (new fetch %d)" % est))
        print("  ... 共 %d 个有候选" % len(plan))
        return

    # ---------- 生成候选（受 gh api 预算约束） ----------
    budget = args.max_fetch
    used = 0
    ok_games = {}   # gid -> (game, items, strong_first)
    failed = 0
    consec_fail = 0
    stopped = False
    for gi, (g, names, est, strong_first) in enumerate(plan, 1):
        if est > 0 and used + est > budget:
            stopped = True
            print("  预算用尽：已用约 %d / %d，停在第 %d 个（剩余 %d 个留待下次重跑）"
                  % (used, budget, gi - 1, len(plan) - gi + 1), flush=True)
            break
        items, note = sl.build_candidates(lib, g["id"], g.get("title", ""), g.get("system", ""), names=names)
        if items:
            used += est
            ok_games[g["id"]] = (g, items, strong_first)
            consec_fail = 0
        else:
            failed += 1
            consec_fail += 1
            if failed <= 10:
                print("  失败 %s %s: %s" % (g.get("id"), g.get("title", "")[:24], note), flush=True)
            if consec_fail >= 30:
                stopped = True
                print("  连续失败 %d 次（可能 gh api 限速/不可用），中止；稍后重跑即可断点续传" % consec_fail, flush=True)
                break
        if gi % 50 == 0 or gi == len(plan):
            print("  进度 %d/%d：已有候选 %d，失败 %d，估算已用请求 %d"
                  % (gi, len(plan), len(ok_games), failed, used), flush=True)

    print("候选预生成结束：成功 %d，失败 %d，无匹配 %d，估算消耗 gh api %d%s"
          % (len(ok_games), failed, no_match, used, "（因预算/限速提前停止）" if stopped else ""), flush=True)

    # ---------- 标题卡自动替换为候选第一张 ----------
    if args.no_replace or not unmatched:
        return
    by_cover = {}
    for g in games:
        if g.get("title") not in unmatched:
            continue
        rel = urllib.parse.unquote((g.get("cover") or "").split("?", 1)[0]).lstrip("/")
        if rel:
            by_cover.setdefault(rel, []).append(g)

    replaced = 0
    replaced_titles = set()
    covers_root = os.path.normpath(os.path.join(lib, "covers"))
    for rel, group in sorted(by_cover.items()):
        if rel in picked_targets or any(g["id"] in picked_ids for g in group):
            continue
        chosen = None
        for g in group:
            ent = ok_games.get(g["id"])
            # 只自动替换高置信匹配（词边界命中且非泛用词），低置信的保留标题卡让用户手动选图
            if ent and ent[1] and ent[2]:
                chosen = (g, ent[1][0])
                break
        if not chosen:
            continue
        g, item = chosen
        target = os.path.normpath(os.path.join(lib, rel.replace("/", os.sep)))
        if not target.startswith(covers_root + os.sep):
            continue
        cand_full = os.path.normpath(os.path.join(lib, item["url"].replace("/", os.sep)))
        if not os.path.isfile(cand_full):
            continue
        os.makedirs(os.path.dirname(target), exist_ok=True)
        tmp = target + ".pregen.part"
        shutil.copyfile(cand_full, tmp)
        os.replace(tmp, target)
        rec = {
            "time": time.strftime("%Y-%m-%d %H:%M:%S"),
            "ip": "pregen",
            "id": g["id"],
            "title": g.get("title", ""),
            "system": g.get("system", ""),
            "cover": g.get("cover", ""),
            "reason": "pregen_pick",
            "chosen": item["url"],
            "chosen_name": item["name"],
            "target": "covers/" + os.path.basename(target),
            "note": "auto first candidate (pregen)",
        }
        os.makedirs(os.path.dirname(rp), exist_ok=True)
        with open(rp, "a", encoding="utf-8") as f:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
        replaced += 1
        for x in group:
            replaced_titles.add(x.get("title"))

    if replaced_titles:
        remaining = [(t, why) for t, why in unmatched.items() if t not in replaced_titles]
        with open(upath, "w", encoding="utf-8") as f:
            for t, why in remaining:
                f.write("%s\t%s\n" % (t, why))
        print("自动替换标题卡封面 %d 张（涉及 %d 个标题），未匹配清单剩余 %d"
              % (replaced, len(replaced_titles), len(remaining)), flush=True)
    else:
        print("没有可自动替换的标题卡封面", flush=True)


if __name__ == "__main__":
    main()
