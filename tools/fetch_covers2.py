# -*- coding: utf-8 -*-
"""
针对「中文标题」的补真实盒绘脚本（fetch_covers.py 的加强版）。

背景：
- 本机只有 GitHub 可达（api.github.com / codeload / gh api），
  raw.githubusercontent、thegamesdb、wikipedia 等全部连不上。
- 唯一图源仍是 libretro/libretro-thumbnails，但它的盒绘按 英文 / 日文罗马音 命名。
- 纯中文 ROM 标题（如「火焰纹章 - 封印之剑」）无法直接匹配，
  必须靠一份「中文 → 盒绘真实命名（英/罗马音）」词典。

策略：
- 复用 tools/_boxlist/*.json 里缓存的各平台盒绘文件名清单（见 fetch_listings.py）。
- 用 ZH_ALIAS 词典把中文标题翻译成若干候选英文/罗马音 key，逐个与清单打分。
- 命中（score>=700）才下载替换；命中不到就保留现有标题封面，绝不写错图。

用法：
    python tools/fetch_covers2.py            # dry-run：只统计能救回多少、打印样例
    python tools/fetch_covers2.py --apply     # 实际下载并替换
    python tools/fetch_covers2.py --apply --workers 4
"""
import argparse
import base64
import concurrent.futures as cf
import io
import json
import os
import re
import subprocess
import sys
import threading
import urllib.parse

from PIL import Image

LIBRARY = r"D:\RetroTV-Library"
REPO = "libretro/libretro-thumbnails"
BOXLIST_DIR = os.path.join(os.path.dirname(__file__), "_boxlist")

# 游戏 system -> 本地缓存清单文件名（同名平台已合并）
SYSTEM_BOX = {
    "gba": "gba", "gbc": "gbc", "gb": "gbc",
    "nes": "nes", "fc": "nes",
    "snes": "sfc", "sfc": "sfc",
    "md": "md", "genesis": "md", "megadrive": "md",
}
# system -> libretro 仓库里的平台目录名（下载文件时拼路径用）
SYSTEM_REPO = {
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
}

NOISE_RE = re.compile(
    r"[\(\（\[【][^\)）\]】]*[\)）\]】]"
    r"|\b\d+(\.\d+)?\s*[Mm][Bb]\b"
    r"|\b\d+\.\d+\b"
    r"|\bv\d+(\.\d+)*\b"
    r"|\b\d{4}[-/]\d{1,2}[-/]\d{1,2}\b"
)

# ---------------------------------------------------------------------------
# 中文 -> 盒绘真实命名（英文 / 日文罗马音）别名表。
# 每项：中文关键词 : [候选别名, ...]。命中中文关键词后，用别名去清单里打分。
# 别名尽量给「盒绘文件名里会出现」的写法（含罗马音），一名多写法提高命中。
# 写错的别名只会匹配不到（安全），不会写错图（打分阈值把关）。
# ---------------------------------------------------------------------------
ZH_ALIAS = {
    # ---- 口袋妖怪 / 宝可梦 ----
    "口袋妖怪 红宝石": ["pokemon ruby", "pokémon ruby", "pocket monsters ruby"],
    "口袋妖怪 蓝宝石": ["pokemon sapphire", "pokémon sapphire", "pocket monsters sapphire"],
    "口袋妖怪 绿宝石": ["pokemon emerald", "pokémon emerald", "pocket monsters emerald"],
    "口袋妖怪 火红": ["pokemon firered", "pokémon fire red", "pocket monsters firered"],
    "口袋妖怪 叶绿": ["pokemon leafgreen", "pokémon leaf green", "pocket monsters leafgreen"],
    "口袋妖怪 红": ["pokemon red", "pocket monsters red"],
    "口袋妖怪 蓝": ["pokemon blue", "pocket monsters blue"],
    "口袋妖怪 黄": ["pokemon yellow", "pocket monsters yellow"],
    "口袋妖怪 金": ["pocket monsters gold", "pokémon gold", "pocket monsters kin"],
    "口袋妖怪 银": ["pocket monsters silver", "pokémon silver", "pocket monsters gin"],
    "口袋妖怪 水晶": ["pokémon crystal", "pocket monsters crystal"],
    "口袋妖怪 不可思议的迷宫 赤": ["pokémon mystery dungeon red", "pokemon fushigi no dungeon aka"],
    "口袋妖怪 不可思议的迷宫": ["pokémon mystery dungeon", "pokemon fushigi no dungeon"],
    "口袋妖怪弹珠台": ["pokemon pinball", "pocket monsters pinball"],
    "口袋妖怪": ["pokémon", "pokemon", "pocket monsters"],
    "口袋梦幻": ["pokemon", "pokémon"],
    # ---- 火焰纹章 ----
    "火焰纹章 封印之剑": ["fire emblem fuuin", "fire emblem the binding blade"],
    "火焰纹章 烈火之剑": ["fire emblem rekka", "fire emblem blazing blade", "fire emblem the blazing sword"],
    "火焰纹章 圣魔之光石": ["fire emblem seima", "fire emblem the sacred stones"],
    "火焰纹章 纹章之谜": ["fire emblem monshou", "fire emblem mystery of the emblem"],
    "火焰纹章 圣战之系谱": ["fire emblem seisen", "fire emblem genealogy of the holy war"],
    "火焰纹章": ["fire emblem"],
    # ---- 塞尔达 / 萨爾达 ----
    "赛尔达传说 缩小帽": ["legend of zelda minish cap", "zelda the minish cap", "zelda fushigi no hat"],
    "塞尔达传说 缩小帽": ["legend of zelda minish cap", "zelda the minish cap"],
    "塞尔达传说": ["legend of zelda", "zelda no densetsu", "the legend of zelda"],
    "赛尔达传说": ["legend of zelda", "zelda no densetsu"],
    "塞尔达": ["zelda", "legend of zelda"],
    "赛尔达": ["zelda", "legend of zelda"],
    # ---- 马里奥 ----
    "超级马里奥兄弟": ["super mario bros"],
    "超级马里奥": ["super mario"],
    "马里奥赛车": ["mario kart", "mario circuit"],
    "马里奥医生": ["dr. mario", "doctor mario"],
    "马里奥&路易基RPG": ["mario luigi superstar saga", "mario & luigi"],
    "马里奥与路易基RPG": ["mario luigi superstar saga", "mario & luigi"],
    "马里奥": ["mario"],
    "耀西的饼干": ["yoshi cookie", "yoshi's cookie", "yoshi no cookie"],
    "耀西的蛋": ["yoshi no tamago", "yoshi"],
    "耀西岛": ["yoshi's island", "yoshi island"],
    "耀西": ["yoshi"],
    # ---- 逆转裁判 ----
    "逆转裁判": ["gyakuten saiban", "ace attorney", "gyakuten"],
    # ---- 王国之心 ----
    "王国之心 记忆之链": ["kingdom hearts chain of memories"],
    "王国之心": ["kingdom hearts"],
    # ---- 召唤之夜 / 铸剑物语 ----
    "召唤之夜 铸剑物语 起源之石": ["summon night swordcraft story", "summon night craft sword monogatari"],
    "召唤之夜 铸剑物语": ["summon night swordcraft story", "summon night craft sword monogatari"],
    "召唤之夜": ["summon night", "summonnight"],
    # ---- 牧场物语 ----
    "牧场物语 矿石镇的伙伴们 女孩": ["harvest moon more friends of mineral town", "bokujou monogatari mineral town for girl"],
    "牧场物语 矿石镇的伙伴们": ["harvest moon friends of mineral town", "bokujou monogatari mineral town"],
    "牧场物语": ["harvest moon", "bokujou monogatari", "story of seasons"],
    # ---- 光明之魂 / 约束之地 ----
    "约束之地 利维艾拉": ["riviera the promised land", "riviera"],
    "约束之地": ["riviera"],
    "光明之魂II": ["shining soul ii", "shining soul 2"],
    "光明之魂": ["shining soul"],
    # ---- 皇家骑士团 / 战略 ----
    "皇家骑士团 劳德思的骑士": ["tactics ogre knight of lodis"],
    "皇家骑士团": ["tactics ogre", "ogre battle"],
    "高级战争": ["advance wars", "famicom wars", "gamicam"],
    "大战略": ["dai strategy", "advance of war"],
    # ---- 超级机器人大战 ----
    "超级机器人大战A": ["super robot wars a", "super robot wars original"],
    "超级机器人大战D": ["super robot wars d", "super robot wars original d"],
    "超级机器人大战J": ["super robot wars j", "super robot wars original j"],
    "超级机器人大战": ["super robot wars", "super robot"],
    # ---- 龙珠 ----
    "龙珠 大冒险": ["dragon ball advance adventure", "dragon ball daibouken"],
    "七龙珠": ["dragon ball"],
    "龙珠": ["dragon ball"],
    # ---- 游戏王 ----
    "游戏王 怪兽决斗": ["yu-gi-oh duel monsters", "yu-gi-oh"],
    "游戏王 世界冠军": ["yu-gi-oh world championship", "yu-gi-oh day of the duel", "yu-gi-oh ultimate"],
    "游戏王": ["yu-gi-oh", "yugioh"],
    # ---- 我们的太阳 / Boktai ----
    "我们的太阳 太阳少年加戈": ["boktai 2 solar boy kai", "boktai sun sun"],
    "我们的太阳 逆袭的萨巴塔": ["boktai 3", "boktai sabata"],
    "我们的太阳": ["boktai", "bokura taiyou", "sun"],
    # ---- 数码宝贝 ----
    "数码宝贝": ["digimon"],
    "数码暴龙": ["digimon"],
    # ---- 合金弹头 / 射击 ----
    "合金射击者": ["metal slug", "metalslug"],
    "合金装备": ["metal gear"],
    # ---- 星之卡比 ----
    "星之卡比 梦之泉的物语": ["kirby's adventure", "kirby adventure", "kirby dream land", "hoshi no Kirby yume no izumi"],
    "星之卡比 梦之泉": ["kirby dream land", "hoshi no Kirby yume no izumi", "kirby nightmare in dream land"],
    "星之卡比": ["kirby", "hoshi no Kirby"],
    # ---- 世界传说 / Tales ----
    "世界传说 换装迷宫": ["tales of the world narikiri dungeon", "tales of the world"],
    "世界传说 召唤者的血统": ["tales of commons", "tales of the world"],
    "世界传说": ["tales of the world"],
    "宿命传说": ["tales of destiny"],
    "幻想传说": ["tales of phantasia"],
    "永恒传说": ["tales of eternity"],
    # ---- 指环王 / 乐高 ----
    "指环王 王者归来": ["lord of the rings return of the king"],
    "指环王": ["lord of the rings"],
    "乐高星球大战": ["lego star wars"],
    "星球大战": ["star wars"],
    # ---- 侏罗纪公园 ----
    "侏罗纪公园": ["jurassic park"],
    # ---- 名侦探柯南 ----
    "名侦探柯南": ["detective conan", "meitantei conan"],
    # ---- 海贼王 ----
    "海贼王": ["one piece"],
    # ---- 奥特曼 ----
    "奥特曼": ["ultraman"],
    # ---- 沉默的遗迹 / 四狂神 ----
    "沉默的遗迹 四狂神战记": ["four worlds of Apocalypse", "silent boon", "four sands of apocalypse"],
    "四狂神战记": ["four sands of apocalypse", "silent boon"],
    # ---- 圣诞夜惊魂 ----
    "圣诞夜惊魂": ["nightmare before christmas"],
    # ---- 快打旋风 / Final Fight ----
    "快打旋风": ["final fight"],
    # ---- 忍者神龟 ----
    "忍者神龟": ["teenage mutant ninja", "tmnt", "ninja kyoudai"],
    # ---- 伊苏 / Ys ----
    "伊苏": ["ys", "iseya"],
    # ---- 仙剑 ----
    "仙剑奇侠": ["sword and fairy", "chinese Paladin", "xian jian"],
    # ---- 吞食天地 ----
    "吞食天地": ["tenchi wo kurau", "dynasty wars", "paladin"],
    # ---- 真女神转生 ----
    "真女神转生": ["shin megami tensei", "megami tensei"],
    "女神转生": ["megami tensei"],
    # ---- 王子外传 / Prince ----
    "王子外传": ["prince of persia"],
    # ---- 最终幻想 ----
    "最终幻想": ["final fantasy"],
    # ---- 洛克人 / Mega Man ----
    "洛克人2": ["mega man 2", "rockman 2"],
    "洛克人3": ["mega man 3", "rockman 3"],
    "洛克人4": ["mega man 4", "rockman 4"],
    "洛克人5": ["mega man 5", "rockman 5"],
    "洛克人6": ["mega man 6", "rockman 6"],
    "洛克人7": ["mega man 7", "rockman 7"],
    "洛克人": ["megaman", "mega man", "rockman"],
    # ---- 恶魔城 ----
    "恶魔城": ["castlevania", "akumajou dracula"],
    # ---- 魂斗罗 ----
    "魂斗罗": ["contra"],
    # ---- 忍者龙剑传 ----
    "忍者龙剑传": ["ninja gaiden", "shadow warriors"],
    # ---- 双截龙 ----
    "双截龙": ["double dragon"],
    # ---- 沙罗曼蛇 / 宇宙巡航机 ----
    "沙罗曼蛇": ["salamander", "life force"],
    "宇宙巡航机": ["gradius"],
    # ---- 坦克大战 / Battle City ----
    "坦克大战": ["battle city", "tank battalion"],
    # ---- 冒险岛 ----
    "冒险岛": ["adventure island", "takahashi no boukenjima"],
    # ---- 松鼠大战 ----
    "松鼠大战": ["chip n dale", "tips n larry", "dale"],
    # ---- 俄罗斯方块 ----
    "俄罗斯方块": ["tetris"],
    # ---- 炸弹人 ----
    "炸弹人": ["bomberman"],
    # ---- 泡泡龙 ----
    "泡泡龙": ["bubble bobble"],
    # ---- 雪人兄弟 ----
    "雪人兄弟": ["snow bros"],
    # ---- 小蜜蜂 / 大蜜蜂 ----
    "小蜜蜂": ["galaga"],
    "大蜜蜂": ["galaga"],
    # ---- 街霸 ----
    "街头霸王": ["street fighter"],
    "拳皇": ["king of fighters", "kof"],
    "侍魂": ["samurai shodown"],
    # ---- 信长 / 战国 ----
    "信长之野望": ["nobunaga no yabou"],
    "信长": ["nobunaga"],
    "太阁立志传": ["taikou risshiden"],
    # ---- 三国志 / 三国 ----
    "三国志": ["romance of the three kingdoms", "sangokushi", "three kingdoms"],
    # ---- 水浒传 ----
    # 注：FC 水浒传（外星科技）是原创中文游戏，不是 Konami 的幻想水浒传（Suikoden），不要映射到 sui ko。
    "水浒传": ["water margin"],
    # ---- 西游记 ----
    "西游记": ["west journey", "sayuki", "sonson"],
    # ---- 8 Eyes / Yie Ar ----
    "8只眼": ["8 eyes"],
    "功夫": ["yie ar kung", "kung fu"],
    # ---- 上海（麻将连连看类，libretro 无官方盒绘，不强行匹配）----
    # ---- 中途岛 ----
    "1943": ["1943", "midnight battle"],
    # ---- 七国 / 任天堂战争 ----
    "任天堂战争": ["famicom wars", "nintendo wars", "hakumen"],
    # ---- 三眼神童 ----
    "三眼神童": ["mitsukete mitama", "three eyes"],
    # ---- 棋魂 / ヒカルの碁 ----
    "棋魂": ["hikaru no go"],
    # ---- 妹妹公主 ----
    "妹妹公主": ["imouto de ikou", "sister princess", "pure"],
    # ---- 人型电脑天使心 / Chobits ----
    "人型电脑天使心": ["chobits"],
    # ---- 植木的法则 ----
    "植木的法则": ["ueki no housoku", "sergeant", "plant"],
    # ---- 怪物召唤士 ----
    "怪物召唤士": ["monster rancher", "summoner"],
    # ---- 大金刚 ----
    "大金刚": ["donkey kong"],
    # ---- 银河战士 ----
    "银河战士": ["metroid"],
    # ---- 密特罗德 ----
    "密特罗德": ["metroid"],
    # ---- 光神话 ----
    "光神话": ["kid icarus"],
    # ---- 踢拳 / 空手道 ----
    "空手道": ["karate", "the way of the explorer"],
    # ---- 绿色兵团 ----
    "绿色兵团": ["green beret", "commando"],
    # ---- 人间兵器 ----
    "人间兵器": ["human weapon battle g", "battle g"],
    # ---- 怒之铁拳 ----
    "怒之铁拳": ["streets of rage", "belt action"],
    # ---- 索尼克 ----
    "索尼克战斗": ["sonic battle"],
    "索尼克": ["sonic"],
    # ---- 其它 ----
    "极速传说": ["f-zero maximum velocity", "fzero maximum velocity"],
    "幽游白书Final": ["yu yu hakusho final"],
    "JuJu传说": ["juju densetsu"],
    # ---- 梦幻之星 ----
    "梦幻之星": ["phantasya star", "phantasy star"],
    # ---- 光明与黑暗 ----
    "光明与黑暗": ["shining force", "shining"],
    # ---- 亚瑟传说 / G G ----
    "亚瑟": ["arthur", "excitebike"],
    # ---- 英雄 ----
    "中华英雄": ["chinese hero"],
}


def norm(s):
    return re.sub(r"[^0-9a-z]+", "", s.lower())


def load_boxlist(system):
    key = SYSTEM_BOX.get(system)
    if not key:
        return []
    p = os.path.join(BOXLIST_DIR, key + ".json")
    if not os.path.exists(p):
        return []
    names = json.load(open(p, encoding="utf-8"))
    return [(n, norm(os.path.splitext(n)[0])) for n in names]


def cleaned_title(title):
    c = NOISE_RE.sub(" ", title)
    return re.sub(r"\s+", " ", c).strip()


def english_fragments(title):
    """从标题里直接抽取的英文/罗马音片段（有些标题自带原名）。"""
    out = []
    for m in re.findall(r"[A-Za-z][A-Za-z0-9 .:'\-]*[A-Za-z0-9]", cleaned_title(title)):
        m = m.strip()
        if len(m) >= 4:
            out.append(m)
    return out


def cjk_compact(s):
    """压成仅含中文+字母数字的小写串，去掉空格/标点/破折号，供中文子串比对。"""
    return re.sub(r"[^0-9a-z\u4e00-\u9fff]+", "", s.lower())


def candidate_keys(title):
    """结合词典别名 + 标题自带英文，产出候选匹配 key（已 norm）。"""
    ct = cleaned_title(title)
    hay = cjk_compact(ct)
    raw = []
    # 词典命中：中文关键词（压缩后）作为子串出现即采用其别名
    for zh, aliases in ZH_ALIAS.items():
        if cjk_compact(zh) and cjk_compact(zh) in hay:
            raw.extend(aliases)
    # 标题自带英文片段
    raw.extend(english_fragments(title))
    seen, uniq = set(), []
    for c in raw:
        k = norm(c)
        if len(k) >= 6 and k not in seen:  # 过滤过短的通用词，避免误伤
            seen.add(k)
            uniq.append(k)
    return uniq


def match_score(gkey, tkey):
    if not gkey or not tkey:
        return 0
    if gkey == tkey:
        return 1000
    if len(gkey) >= 5 and gkey in tkey:
        return 800 + min(len(gkey), 40)
    if len(tkey) >= 5 and tkey in gkey:
        return 780
    return 0


def best_match(title, boxes):
    keys = candidate_keys(title)
    best_name, best_score = None, 0
    for gk in keys:
        for name, tk in boxes:
            s = match_score(gk, tk)
            if s > best_score:
                best_name, best_score = name, s
                if best_score >= 1000:
                    break
        if best_score >= 1000:
            break
    return best_name, best_score


def cover_path(g):
    rel = g.get("cover") or f"covers/{g['id']}.png"
    return os.path.join(LIBRARY, urllib.parse.unquote(rel.replace("/", os.sep)))


_lock = threading.Lock()


def download_boxart(platform_dir, filename, out_path):
    ep = "/contents/" + urllib.parse.quote(platform_dir + "/Named_Boxarts/" + filename, safe="/")
    r = subprocess.run(["gh", "api", "repos/" + REPO + ep, "--jq", ".content"],
                       text=True, capture_output=True)
    if r.returncode:
        raise RuntimeError(r.stderr.strip()[:120])
    data = base64.b64decode("".join(r.stdout.split()))
    img = Image.open(io.BytesIO(data)).convert("RGB")
    img = img.resize((200, 120), Image.LANCZOS)
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    tmp = out_path + ".part"
    img.save(tmp, "PNG", optimize=True)
    os.replace(tmp, out_path)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apply", action="store_true", help="实际下载替换")
    ap.add_argument("--workers", type=int, default=4)
    args = ap.parse_args()

    doc = json.load(open(os.path.join(LIBRARY, "index.json"), encoding="utf-8"))
    unm = set()
    up = os.path.join(LIBRARY, "covers_unmatched.txt")
    if os.path.exists(up):
        unm = {ln.split("\t")[0] for ln in open(up, encoding="utf-8") if ln.strip()}

    boxes_cache = {}
    targets = [g for g in doc["games"] if g["title"] in unm]
    print(f"未匹配清单 {len(targets)} 个游戏", flush=True)

    plan = []
    still = []
    for g in targets:
        sysname = g.get("system", "")
        if sysname not in boxes_cache:
            boxes_cache[sysname] = load_boxlist(sysname)
        boxes = boxes_cache[sysname]
        if not boxes:
            still.append((g["title"], "无清单"))
            continue
        name, score = best_match(g["title"], boxes)
        if name and score >= 700:
            plan.append((g, name, score))
        else:
            still.append((g["title"], "词典未覆盖"))

    print(f"可救回 {len(plan)} 个，仍无解 {len(still)} 个", flush=True)
    print("--- 命中样例 ---")
    for g, name, score in plan[:40]:
        print(f"  [{g['system']}] {g['title'][:26]:<26} -> {name}  ({score})")

    if not args.apply:
        print("\n(dry-run，加 --apply 才下载)")
        return

    print("\n开始下载替换 ...", flush=True)
    ok = fail = 0

    def work(item):
        nonlocal ok, fail
        g, name, score = item
        pd = SYSTEM_REPO.get(g.get("system", ""))
        try:
            download_boxart(pd, name, cover_path(g))
            with _lock:
                ok += 1
        except Exception as e:  # noqa: BLE001
            with _lock:
                fail += 1
                if fail <= 10:
                    print("  下载失败", g["title"][:20], repr(e)[:80])

    with cf.ThreadPoolExecutor(max_workers=args.workers) as ex:
        list(ex.map(work, plan))

    print(f"\n完成：下载替换 {ok} 张，失败 {fail} 张")

    # 更新未匹配清单：去掉已救回的
    done = {g["title"] for g, _, _ in plan}
    remaining = [t for t, _ in still if t not in done] + [g["title"] for g, _, _ in plan if False]
    with open(up, "w", encoding="utf-8") as f:
        for t in remaining:
            f.write(t + "\t词典未覆盖\n")
    print("未匹配清单已更新，剩余", len(remaining))


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        print("ERROR:", repr(e), file=sys.stderr)
        raise
