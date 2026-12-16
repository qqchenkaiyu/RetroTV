# -*- coding: utf-8 -*-
"""生成中文首字母表 app/src/main/assets/pinyin_initials.txt（仅含多音字读音与 GB2312 一级字）。

格式：每行 `字 首字母(可多个) 拼音(可多个)`，只收录多音字和非常规读音，其余汉字由
GB2312 一级汉字按区位推算首字母（见 Pinyin.kt），所以文件很小。
需要：pip install pypinyin
"""
import io
import os

from pypinyin import Style, pinyin

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "app", "src", "main", "assets", "pinyin_initials.txt")

chars = []
for hi in range(0xB0, 0xD8):  # GB2312 一级汉字 16 区~55 区
    for lo in range(0xA1, 0xFF):
        try:
            c = bytes([hi, lo]).decode("gb2312")
        except UnicodeDecodeError:
            continue
        chars.append(c)

# 少量二级汉字里游戏名常见字，补进表里
extra = "喆堃犇淼焱鑫镕燚昇峯冇凪冴"
chars.extend(extra)

lines = []
for c in chars:
    py = pinyin(c, style=Style.NORMAL, heteronym=True, errors="ignore")
    if not py:
        continue
    readings = []
    for r in py[0]:
        r = r.lower().strip()
        if r and r not in readings and r[0].isalpha():
            readings.append(r)
    if not readings:
        continue
    letters = []
    for r in readings:
        if r[0] not in letters:
            letters.append(r[0])
    lines.append("%s %s %s" % (c, "".join(letters), " ".join(readings)))

os.makedirs(os.path.dirname(OUT), exist_ok=True)
with io.open(OUT, "w", encoding="utf-8", newline="\n") as f:
    f.write("\n".join(lines) + "\n")
print("chars", len(chars), "lines", len(lines), "->", OUT)
multi = sum(1 for l in lines if len(l.split()[1]) > 1)
print("polyphonic", multi)
for probe in "口重行长乐厦啊嗯噢":
    for l in lines:
        if l[0] == probe:
            print(l)
            break
