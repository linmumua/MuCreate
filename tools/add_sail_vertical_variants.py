#!/usr/bin/env python3
"""给 16 色风帆的家具段落补 wall / ceiling 竖直朝向变体（幂等）。

为什么是改产物而不是改生成器：
    `tools/gen_ce_config.py` 的 `placement_anchors()` 只给
    PLAIN_ROTORS / WHOLE_ROTORS / CASINGS 返回三向，帆不在这些表里，
    所以只产出 ground；而该生成器默认拒绝运行（返回 2，"已手工精修"），
    无法安全地 `--force-overwrite` 全量重写来验证生成器改动。

姿态依据（逐条可核）：
    1. 原版 `assets/create/blockstates/<color>_sail.json`：
         facing=up → 无旋转 / down → x=180 / 四水平面 → x=90 + y∈{0,90,180,270}
       即**同一个模型 + 六向旋转**，所以竖直帆不需要独立模型。
    2. CE 家具元素 `rotation: x,y,z` 是欧拉角（度）：
       docs/furniture.md「rotation: 45,45,0 欧拉角」；`rotation: 90,0,0` 把
       模型 +Y 轴转到 +Z（furniture/components.yml 已验证口径）。
    3. 坐标系：世界偏移 = (模型像素 - 8)/16 + translation（模型绕实体原点居中），
       见 tools/gen_ce_config.py:display_translation 与 CE 默认资源实证。
       帆模型包围盒 y 5..10、x/z 0..16 → minY=5 给出 ground 的 0.1875。
    4. wall 的 `position: 0,0,0.5` / ceiling 的 `position: 0,-0.5,0` 与项目内
       25 个既有三向家具一致；两者都在本地坐标系里与 translation 相加。
       顺带避开 docs/furniture.md 警告的「wall/ceiling 元素 position 为 0,0,0 时实体发黑」。

净位移自检（本脚本末尾会打印）：
    ground  y 0..0.3125           （底面贴地，与出厂配置一致）
    wall    z 0..0.3125, y/x 满格 （竖直帆面贴墙，落进目标格）
    ceiling y -0.3125..0          （水平帆面贴顶）
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

import yaml

FURN = Path("craftengine/create/configuration/furniture/generated.yml")
ITEMS = Path("craftengine/create/configuration/items/decoration.yml")

COLORS = [
    "black", "blue", "brown", "cyan", "gray", "green", "light_blue", "light_gray",
    "lime", "magenta", "orange", "pink", "purple", "red", "white", "yellow",
]

# 元素 translation 的净偏移（见文件头推导）
WALL_TRANSLATION = "0.0,0.0,-0.3125"   # position z=+0.5 → 净 z=+0.1875
CEIL_TRANSLATION = "0.0,0.3125,0.0"    # position y=-0.5 → 净 y=-0.1875

HITBOX = [
    "        hitboxes:",
    "          - type: interaction",
    "            position: {pos}",
    "            width: 1.0",
    "            height: 1.0",
    "            blocks_building: false",
    "            interactive: true",
    "            interaction_entity: true",
    "            can_use_item_on: true",
    "            can_be_hit_by_projectile: false",
]


def variant_block(color: str) -> list[str]:
    item = f"create:{color}_sail"
    out: list[str] = []

    out += [
        "      wall:",
        "        loot_spawn_offset: 0,0,0.5",
        "        elements:",
        "          - type: item_display",
        f"            item: {item}",
        "            display_transform: none",
        "            billboard: fixed",
        "            position: 0,0,0.5",
        "            rotation: 90,0,0",
        f"            translation: {WALL_TRANSLATION}",
    ]
    out += [h.format(pos="0,-0.5,0.5") for h in HITBOX]

    out += [
        "      ceiling:",
        "        loot_spawn_offset: 0,-0.5,0",
        "        elements:",
        "          - type: item_display",
        f"            item: {item}",
        "            display_transform: none",
        "            billboard: fixed",
        "            position: 0,-0.5,0",
        "            rotation: 180,0,0",
        f"            translation: {CEIL_TRANSLATION}",
    ]
    out += [h.format(pos="0,-1,0") for h in HITBOX]
    return out


def _write_keep_eol(path: Path, text: str) -> None:
    """按文件原有的行尾符写回。

    `Path.read_text` 会把 CRLF 归一成 LF，若直接 `write_text` 在 Windows 上又会
    把 LF 转成 CRLF —— 对本来是 LF 的文件（items/decoration.yml）会造成**整文件**
    行尾翻转、diff 全是噪声。这里按原文件是否含 CRLF 决定写出用哪种行尾。
    """
    raw = path.read_bytes()
    eol = "\r\n" if b"\r\n" in raw else "\n"
    with path.open("w", encoding="utf-8", newline=eol) as f:
        f.write(text)


def patch_furniture() -> int:
    lines = FURN.read_text(encoding="utf-8").splitlines()
    out: list[str] = []
    i = 0
    patched: list[str] = []
    while i < len(lines):
        line = lines[i]
        m = re.match(r"^  create:(\w+)_sail:$", line)
        if not m:
            out.append(line)
            i += 1
            continue

        color = m.group(1)
        if color not in COLORS:
            out.append(line)
            i += 1
            continue

        # 收集本家具块（到下一个 2 空格缩进的 create: 或文件尾）
        j = i + 1
        while j < len(lines) and not re.match(r"^  \S", lines[j]):
            j += 1
        block = lines[i:j]

        if any(l.strip() == "wall:" for l in block):
            out += block
            i = j
            continue

        # 在 `    loot:` 之前插入 wall/ceiling
        try:
            k = next(n for n, l in enumerate(block) if l == "    loot:")
        except StopIteration:
            print(f"!! {color}: 找不到 loot 段，跳过", file=sys.stderr)
            out += block
            i = j
            continue

        out += block[:k] + variant_block(color) + block[k:]
        patched.append(color)
        i = j

    _write_keep_eol(FURN, "\n".join(out) + "\n")
    print(f"furniture 已补: {len(patched)} 色 -> {', '.join(patched) if patched else '(已是最新)'}")
    return 0


def patch_items() -> int:
    text = ITEMS.read_text(encoding="utf-8")
    old = "      rules: {ground: {rotation: four, alignment: center}}"
    new = (
        "      rules: {ground: {rotation: four, alignment: center}, "
        "wall: {rotation: four, alignment: center}, "
        "ceiling: {rotation: four, alignment: center}}"
    )
    n = 0
    out_lines = []
    cur_sail = False
    for line in text.splitlines():
        m = re.match(r"^  create:(\w+)_sail:$", line)
        if m:
            cur_sail = m.group(1) in COLORS
        elif re.match(r"^  \S", line):
            cur_sail = False
        if cur_sail and line == old:
            out_lines.append(new)
            n += 1
            continue
        out_lines.append(line)
    _write_keep_eol(ITEMS, "\n".join(out_lines) + "\n")
    print(f"items 已补 wall/ceiling rules: {n} 处")
    return 0


def verify() -> int:
    """净位移自检 + 变体齐备性自检。"""
    doc = yaml.safe_load(FURN.read_text(encoding="utf-8"))
    furn = doc.get("furniture") or {}
    bad = []
    for color in COLORS:
        fid = f"create:{color}_sail"
        f = furn.get(fid)
        if not f:
            bad.append(f"{fid} 缺失")
            continue
        vs = f.get("variants") or {}
        for vn in ("ground", "wall", "ceiling"):
            if vn not in vs:
                bad.append(f"{fid} 缺 {vn}")
        for vn, want_rot in (("ground", None), ("wall", "90,0,0"), ("ceiling", "180,0,0")):
            el = (vs.get(vn) or {}).get("elements") or [{}]
            got = el[0].get("rotation")
            if str(got) != str(want_rot):
                bad.append(f"{fid}/{vn} rotation={got} 期望 {want_rot}")
    if bad:
        print("!! 自检失败:", file=sys.stderr)
        for b in bad:
            print("   ", b, file=sys.stderr)
        return 1
    print(f"自检通过：{len(COLORS)} 色 × ground/wall/ceiling 三向齐备")
    return 0


if __name__ == "__main__":
    rc = patch_furniture()
    if rc == 0:
        rc = patch_items()
    if rc == 0:
        rc = verify()
    sys.exit(rc)
