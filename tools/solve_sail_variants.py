#!/usr/bin/env python3
"""推算帆的 wall / ceiling 变体元素姿态，并渲染验证图。

坐标系（与 tools/gen_ce_config.py display_translation 同源，已由 CE 默认资源实证）：
    item_display + display_transform:none 下，
    世界偏移 = (模型像素 - 8) / 16 + translation        （模型绕实体原点居中）
    元素 rotation 为欧拉角（度），绕实体原点（= 模型中心）旋转。

帆模型（models/block/white_sail.json）几何：
    frame : y 5..9   全 x/z 铺边
    canvas: y 9..10  全 x/z
    => 包围盒 y 5..10，其余 x/z 0..16

目标：
    wall    竖直帆面、贴墙（局部 +Z 指向格内，几何落在 z 0..5/16），y/x 满格居中
    ceiling 水平帆面、贴顶（几何落在 y -5/16..0），x/z 居中
"""
from __future__ import annotations

import json
import math
import sys
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parent.parent
MODEL = ROOT / "craftengine/create/resourcepack/assets/create/models/block/white_sail.json"


def rot_matrix(euler_deg):
    """Rx*Ry*Rz 组合（与 CE ConfigValue.getAsQuaternion -> toQuaternionf 一致的 Tait-Bryan 顺序）。

    这里只用到单轴，顺序无关，保留通用形式便于核对。
    """
    x, y, z = (math.radians(v) for v in euler_deg)
    rx = np.array([[1, 0, 0], [0, math.cos(x), -math.sin(x)], [0, math.sin(x), math.cos(x)]])
    ry = np.array([[math.cos(y), 0, math.sin(y)], [0, 1, 0], [-math.sin(y), 0, math.cos(y)]])
    rz = np.array([[math.cos(z), -math.sin(z), 0], [math.sin(z), math.cos(z), 0], [0, 0, 1]])
    return rx @ ry @ rz


def bbox_after(model_doc, euler_deg):
    """模型元素 8 角点经 (居中 + 旋转) 后的包围盒，单位=格，相对实体原点。"""
    R = rot_matrix(euler_deg)
    pts = []
    for el in model_doc.get("elements") or []:
        if not isinstance(el, dict) or "from" not in el:
            continue
        f, t = el["from"], el["to"]
        for x in (f[0], t[0]):
            for y in (f[1], t[1]):
                for z in (f[2], t[2]):
                    p = (np.array([x, y, z], dtype=float) - 8.0) / 16.0
                    pts.append(R @ p)
    pts = np.array(pts)
    return pts.min(axis=0), pts.max(axis=0)


def solve(model_doc, euler_deg, target_min, target_max, axes):
    """求 translation，使指定轴上的旋转后包围盒对齐到目标区间。"""
    lo, hi = bbox_after(model_doc, euler_deg)
    t = np.zeros(3)
    for ax in axes:
        t[ax] = target_min[ax] - lo[ax]
    return t, (lo + t, hi + t)


def main():
    doc = json.loads(MODEL.read_text(encoding="utf-8"))

    cases = [
        ("ground", (0, 0, 0), {"y": (0.0, None)}, (0.0, 5 / 16)),
        ("wall", (90, 0, 0), {"z": (0.0, None), "y": (-0.5, 0.5)}, (0.0, 5 / 16)),
        ("ceiling", (180, 0, 0), {"y": (None, 0.0)}, (-5 / 16, 0.0)),
    ]

    print(f"{'variant':9} {'euler':12} {'translation':22} 旋转后包围盒 (x,y,z)")
    for name, euler, targets, want in cases:
        lo, hi = bbox_after(doc, euler)
        t = np.zeros(3)
        # y / z 按目标区间对齐；x 已居中不动
        if "y" in targets:
            tmin, tmax = targets["y"]
            if tmin is not None:
                t[1] = tmin - lo[1]
            else:
                t[1] = tmax - hi[1]
        if "z" in targets:
            tmin, _ = targets["z"]
            if tmin is not None:
                t[2] = tmin - lo[2]
        lo2, hi2 = lo + t, hi + t
        ts = ",".join(f"{v:g}" for v in t)
        print(
            f"{name:9} {str(euler):12} {ts:22} "
            f"x {lo2[0]:+.4f}..{hi2[0]:+.4f}  "
            f"y {lo2[1]:+.4f}..{hi2[1]:+.4f}  "
            f"z {lo2[2]:+.4f}..{hi2[2]:+.4f}"
        )
    return 0


if __name__ == "__main__":
    sys.exit(main())
