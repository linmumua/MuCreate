#!/usr/bin/env python3
"""把帆的三个 CE 变体（ground/wall/ceiling）烘焙成等价方块模型，供 preview_block_model 出图。

烘焙口径与配置里元素姿态严格等价：
    世界像素 = 8 + R(欧拉角)·(p - 8) + 净位移像素
其中净位移 = 元素 position + translation（两者都在本地坐标系里相加），
     ground  净 y = +0.1875 → +3px
     wall    净 z = +0.5 - 0.3125 = +0.1875 → +3px
     ceiling 净 y = -0.5 + 0.3125 = -0.1875 → -3px

90°/180° 旋转下轴对齐盒仍轴对齐，因此可直接烘焙 from/to；同时按旋转重映射
六个面的朝向，保证贴图落在正确的面上。
"""
from __future__ import annotations

import json
from pathlib import Path

SRC = Path("craftengine/create/resourcepack/assets/create/models/block/white_sail.json")
OUT = Path(".tmp_sail/preview")

# 旋转轴 90°/180° 下的面朝向重映射
FACE_MAP = {
    90: {"north": "up", "south": "down", "up": "south", "down": "north",
         "east": "east", "west": "west"},
    180: {"north": "south", "south": "north", "up": "down", "down": "up",
          "east": "west", "west": "east"},
}

CASES = {
    "ground": (0, (0, 3, 0)),
    "wall": (90, (0, 0, 3)),
    "ceiling": (180, (0, -3, 0)),
}


def xform(p, angle, shift):
    x, y, z = p
    if angle == 0:
        r = (x, y, z)
    elif angle == 90:          # (x, 16-z, y)
        r = (x, 16 - z, y)
    elif angle == 180:         # (x, 16-y, 16-z)
        r = (x, 16 - y, 16 - z)
    else:
        raise ValueError(angle)
    return (r[0] + shift[0], r[1] + shift[1], r[2] + shift[2])


def bake(doc, angle, shift):
    els = []
    for el in doc["elements"]:
        f, t = el["from"], el["to"]
        c = [xform((x, y, z), angle, shift)
             for x in (f[0], t[0]) for y in (f[1], t[1]) for z in (f[2], t[2])]
        nf = [min(p[i] for p in c) for i in range(3)]
        nt = [max(p[i] for p in c) for i in range(3)]
        faces = {}
        for fname, fdef in (el.get("faces") or {}).items():
            nf_name = FACE_MAP.get(angle, {}).get(fname, fname) if angle else fname
            faces[nf_name] = fdef
        out = {"from": nf, "to": nt, "faces": faces}
        if el.get("name"):
            out["name"] = el["name"]
        els.append(out)
    return {"textures": doc["textures"], "elements": els}


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    doc = json.loads(SRC.read_text(encoding="utf-8"))
    for name, (angle, shift) in CASES.items():
        m = bake(doc, angle, shift)
        p = OUT / f"{name}.json"
        p.write_text(json.dumps(m, indent=1), encoding="utf-8")
        ys = [e["from"][1] for e in m["elements"]], [e["to"][1] for e in m["elements"]]
        zs = [e["from"][2] for e in m["elements"]], [e["to"][2] for e in m["elements"]]
        print(f"{name:8} y {min(ys[0])}..{max(ys[1])}  z {min(zs[0])}..{max(zs[1])}  -> {p}")


if __name__ == "__main__":
    main()
