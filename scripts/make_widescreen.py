#!/usr/bin/env python3
"""Builds app/src/main/assets/widescreen.tsv from libretro-database and mupen64plus.ini.

usage: make_widescreen.py <libretro-database checkout> <mupen64plus.ini> <output>

Each line is: system, game key, code. DS key: game code + "-" + revision from the ROM header.
N64 key: the two header CRC words, which differ for every revision. Only codes for unmodified games are taken,
because a code written for another revision could corrupt memory.
"""
import os, re, sys

db, ini, out = sys.argv[1:]

def cheats(path):
    text = open(path, encoding="utf-8", errors="replace").read()
    names = dict(re.findall(r'cheat(\d+)_desc = "(.*?)"', text))
    codes = dict(re.findall(r'cheat(\d+)_code = "(.*?)"', text))
    return [(names[i], codes[i]) for i in names if i in codes]

lines = []

# DS: names follow No-Intro, whose list gives the game code of each name.
dat = open(os.path.join(db, "metadat/no-intro/Nintendo - Nintendo DS.dat"), encoding="utf-8").read()
serial = {n: s for n, s in re.findall(r'^\tname "(.*?)"\n(?:\t(?!rom).*\n)*?\tserial "(\w{4})"', dat, re.M)}
folder = os.path.join(db, "cht/Nintendo - Nintendo DS")

def game_code(name):
    """No-Intro now writes "(USA, Australia)" where older cheat files say "(USA)"."""
    if name in serial: return serial[name]
    m = re.fullmatch(r"(.*?) \((\w+)\)((?: \((?:Rev \d+|[A-Z][a-z](?:,[A-Z][a-z])*)\))*)", name)
    if not m: return None  # a hack, translation or demo
    rev = re.search(r"\(Rev \d+\)", m[3] or "")
    found = {s for n, s in serial.items() if n.startswith(m[1] + " (") and m[2] in re.split(r"[(), ]+", n[len(m[1]):n.index(")", len(m[1]))])
             and re.findall(r"\(Rev \d+\)", n) == ([rev[0]] if rev else []) and "Demo" not in n and "Virtual" not in n}
    return found.pop() if len(found) == 1 else None

seen = {}
for f in sorted(os.listdir(folder)):
    name = f[:-4]
    key = game_code(name)
    if not key: continue
    for d, code in cheats(os.path.join(folder, f)):
        if d not in ("Widescreen (16:9)", "Widescreen", "Widescreen v2.0"): continue
        if not re.fullmatch(r"[0-9A-Fa-f]{8}(\+[0-9A-Fa-f]{8})+", code) or code.count("+") % 2 == 0: continue
        rev = re.search(r"\(Rev (\d+)\)", name)
        seen.setdefault(f"{key}-{rev.group(1) if rev else 0}", code.upper())
        break
lines += [f"nds\t{k}\t{v}" for k, v in sorted(seen.items())]

# N64: file name in the cheat database, name in mupen64plus.ini, name of the code.
N64 = [
    ("Banjo-Tooie (USA)", "Banjo-Tooie (U) [!]", "Anamorphic Widescreen"),
    ("Beetle Adventure Racing! (USA) (En,Fr,De)", "Beetle Adventure Racing! (U) (M3) [!]", "Widescreen 16-9"),
    ("Bomberman Hero (USA)", "Bomberman Hero (U) [!]", "Widescreen"),
    ("Donkey Kong 64 (USA)", "Donkey Kong 64 (U) [!]", "Enable Widescreen"),
    ("F-Zero X (USA)", "F-ZERO X (U) [!]", "Widescreen"),
    ("Legend of Zelda, The - Ocarina of Time (USA) (Rev 2)", "Legend of Zelda, The - Ocarina of Time (U) (V1.2) [!]", "Widescreen"),
    ("Mario Kart 64 (USA)", "Mario Kart 64 (U) [!]", "Widescreen"),
    ("Mario Tennis (USA)", "Mario Tennis (U) [!]", "Widescreen"),
    ("Paper Mario (USA)", "Paper Mario (U) [!]", "Widescreen"),
    ("Pokemon Snap (USA)", "Pokemon Snap (U) [!]", "Widescreen"),
    ("Star Fox 64 (USA) (Rev 1)", "Star Fox 64 (U) (V1.1) [!]", "Widescreen"),
    ("Super Mario 64 (USA)", "Super Mario 64 (U) [!]", "Widescreen"),
    ("Super Smash Bros. (USA)", "Super Smash Bros. (U) [!]", "Widescreen"),
    ("Wave Race 64 - Kawasaki Jet Ski (USA) (Rev 1)", "Wave Race 64 (U) (V1.1) [!]", "Widescreen"),
]
crc = {n: a + b for n, a, b in re.findall(r"^GoodName=(.*?)\s*\nCRC=(\w{8}) (\w{8})", open(ini, encoding="latin-1").read(), re.M)}
for file, good, desc in N64:
    code = dict(cheats(os.path.join(db, "cht/Nintendo - Nintendo 64", file + ".cht")))[desc]
    if good not in crc:
        sys.exit(f"no CRC for {good}; close: " + ", ".join(n for n in crc if n[:9] == good[:9])[:600])
    parts = [p.split() for p in code.split("+")]
    # "00" is not a GameShark type; the database means a plain 8-bit write.
    parts = [("80" + a[2:] if a.startswith("00") else a, v) for a, v in parts]
    assert all(a[:2] in ("80", "81", "D0", "D1") and len(a) == 8 and len(v) == 4 for a, v in parts), (file, parts)
    lines.append(f"n64\t{crc[good]}\t" + "+".join(f"{a} {v}" for a, v in parts))

with open(out, "w", encoding="ascii", newline="\n") as o:
    o.write("\n".join(lines) + "\n")
print(len(seen), "DS,", len(N64), "N64")
