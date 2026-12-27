#!/usr/bin/env python3
"""预览 Minecraft 方块模型（models/block/*.json）的几何形状，用纯 numpy+PIL 做正交投影。

用途：核对体素化 / 自建模型「看起来像不像一个完整的部件」，尤其用于诊断碎片化。
不上真实贴图，仅按贴图槽给不同底色 + 法线明暗，另外描出每个元素的边框，方便看拼缝。

用法：
    python tools/preview_block_model.py <model.json> [--out out.png] [--yaw 35 --pitch 25]
    python tools/preview_block_model.py <model.json> --view top    # 沿 -Y 看（轮盘平面 XZ）
    python tools/preview_block_model.py <model.json> --view side   # 沿 Z 看（看轮厚）
"""
from __future__ import annotations

import argparse
import json
import math
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parent.parent
PACK_TEX = ROOT / "craftengine/create/resourcepack/assets/create/textures"
VANILLA_TEX_DIRS = [Path("E:/模型/output/assets/minecraft/textures")]


def resolve_texture_slot(value: str):
    """textures 槽值 -> PNG 路径（create:block/x / block/x / minecraft:block/x）。"""
    if not isinstance(value, str):
        return None
    ns, rest = value.split(":", 1) if ":" in value else ("minecraft", value)
    if ns == "create":
        p = PACK_TEX / (rest + ".png")
        return p if p.is_file() else None
    for base in VANILLA_TEX_DIRS:
        p = base / (rest + ".png")
        if p.is_file():
            return p
    return None


def load_texture_slots(doc):
    out = {}
    for slot, value in (doc.get("textures") or {}).items():
        if not isinstance(value, str) or value.startswith("#"):
            continue
        p = resolve_texture_slot(value)
        if p is not None:
            out[slot] = np.asarray(Image.open(p).convert("RGBA"))
    return out

FACES = {
    "north": (np.array([0, 0, -1.0]), np.array([1.0, 0, 0]), np.array([0, -1.0, 0])),
    "south": (np.array([0, 0, 1.0]), np.array([-1.0, 0, 0]), np.array([0, -1.0, 0])),
    "east": (np.array([1.0, 0, 0]), np.array([0, 0, 1.0]), np.array([0, -1.0, 0])),
    "west": (np.array([-1.0, 0, 0]), np.array([0, 0, -1.0]), np.array([0, -1.0, 0])),
    "up": (np.array([0, 1.0, 0]), np.array([1.0, 0, 0]), np.array([0, 0, 1.0])),
    "down": (np.array([0, -1.0, 0]), np.array([1.0, 0, 0]), np.array([0, 0, -1.0])),
}

PALETTE = {
    "#t0": (150, 120, 80),
    "#t1": (90, 90, 90),
    "#t2": (110, 110, 110),
    "#t3": (170, 150, 110),
    "#t4": (120, 120, 120),
}


def axis_rot(angle_deg: float, axis: str) -> np.ndarray:
    a = math.radians(angle_deg)
    c, s = math.cos(a), math.sin(a)
    if axis == "x":
        return np.array([[1, 0, 0], [0, c, -s], [0, s, c]], float)
    if axis == "y":
        return np.array([[c, 0, s], [0, 1, 0], [-s, 0, c]], float)
    return np.array([[c, -s, 0], [s, c, 0], [0, 0, 1]], float)


def element_corners(el):
    lo = np.array(el["from"], float)
    hi = np.array(el["to"], float)
    corners = []
    signs = [(-1, -1, -1), (1, -1, -1), (1, 1, -1), (-1, 1, -1),
             (-1, -1, 1), (1, -1, 1), (1, 1, 1), (-1, 1, 1)]
    c0 = (lo + hi) / 2
    half = (hi - lo) / 2
    for sx, sy, sz in signs:
        corners.append(c0 + half * np.array([sx, sy, sz]))
    rot = el.get("rotation")
    if isinstance(rot, dict):
        R = axis_rot(float(rot["angle"]), str(rot["axis"]))
        o = np.array(rot.get("origin", c0), float)
        corners = [R @ (p - o) + o for p in corners]
    return corners


def face_quads(el):
    corners = element_corners(el)
    # 顶点顺序按 signs: 0..7, 每个面对应 4 个顶点索引
    face_idx = {
        "north": [0, 1, 5, 4], "south": [3, 2, 6, 7],
        "west": [0, 3, 7, 4], "east": [1, 2, 6, 5],
        "down": [0, 1, 2, 3], "up": [4, 5, 6, 7],
    }
    out = []
    for fname, f in (el.get("faces") or {}).items():
        if fname not in face_idx:
            continue
        idx = face_idx[fname]
        quad = [corners[i] for i in idx]
        tex = f.get("texture", "#t0")
        uv = f.get("uv")
        n = FACES[fname][0]
        rot = el.get("rotation")
        if isinstance(rot, dict):
            R = axis_rot(float(rot["angle"]), str(rot["axis"]))
            n = R @ n
        out.append((quad, n, tex, uv))
    return out


def render(model_path: Path, out_path: Path, size=640, yaw=35.0, pitch=25.0, view="iso", textured=True):
    doc = json.loads(model_path.read_text(encoding="utf-8"))
    elements = doc.get("elements") or []
    tex_slots = load_texture_slots(doc) if textured else {}
    if view == "top":
        yaw, pitch = 0.0, 89.0
    elif view == "side":
        yaw, pitch = 0.0, 0.0
    ya, pa = math.radians(yaw), math.radians(pitch)
    cam = np.array([[1, 0, 0], [0, math.cos(pa), -math.sin(pa)], [0, math.sin(pa), math.cos(pa)]]) @ \
        np.array([[math.cos(ya), 0, math.sin(ya)], [0, 1, 0], [-math.sin(ya), 0, math.cos(ya)]])
    # 转到以模型中心 (8,8,8) 为原点
    def center(p):
        return np.array(p, float) - np.array([8.0, 8.0, 8.0])

    quads = []
    for el in elements:
        for quad, n, tex, uv in face_quads(el):
            quads.append(([center(p) for p in quad], cam @ n, tex, uv))

    allp = [cam @ p for q, _, _, _ in quads for p in q]
    extent = max((float(np.abs(p).max()) for p in allp), default=1.0) or 1.0
    scale = size * 0.44 / extent

    def scr(p):
        q = cam @ p
        return np.array([size / 2 + q[0] * scale, size / 2 - q[1] * scale]), float(q[2])

    img = Image.new("RGB", (size, size), (25, 25, 30))
    draw = ImageDraw.Draw(img)
    light = np.array([0.3, 0.6, 1.0])
    light = light / np.linalg.norm(light)

    def depth_of(item):
        q = item[0]
        return np.mean([scr(p)[1] for p in q])

    def sample_color(tex, uv):
        """按 uv（0..16 贴图像素）取贴图区域平均色 + alpha。"""
        img_arr = tex_slots.get(tex.lstrip("#")) if tex else None
        if img_arr is None:
            return PALETTE.get(tex, (140, 140, 140)), 255
        th, tw = img_arr.shape[:2]
        if not uv or len(uv) != 4:
            patch = img_arr
        else:
            u0, v0, u1, v1 = uv
            x0, x1 = sorted((u0 / 16.0 * tw, u1 / 16.0 * tw))
            y0, y1 = sorted((v0 / 16.0 * th, v1 / 16.0 * th))
            x0, x1 = int(max(0, x0)), int(min(tw, max(x1, x0 + 1)))
            y0, y1 = int(max(0, y0)), int(min(th, max(y1, y0 + 1)))
            patch = img_arr[y0:y1, x0:x1]
            if patch.size == 0:
                patch = img_arr
        rgb = patch[..., :3].reshape(-1, 3).mean(0)
        a = patch[..., 3].reshape(-1).mean()
        return tuple(int(c) for c in rgb), int(a)

    for quad, n, tex, uv in sorted(quads, key=depth_of):
        nn = n / (np.linalg.norm(n) or 1)
        shade = 0.45 + 0.55 * abs(float(np.dot(nn, light)))
        base, alpha = sample_color(tex, uv)
        # 透明面（alpha 低）与背景混合：模拟「看不见 / 灰白」
        a = alpha / 255.0
        col = tuple(int(min(255, base[i] * shade) * a + 25 * (1 - a)) for i in range(3))
        pts = [scr(p)[0] for p in quad]
        draw.polygon([tuple(p) for p in pts], fill=col, outline=(20, 20, 20))
    img.save(out_path)
    n_trans = sum(1 for _, _, t, uv in quads if (lambda c: c[1] < 40)(sample_color(t, uv)))
    print(f"rendered {model_path.name} [{view}] -> {out_path}  ({len(elements)} elements, {len(quads)} faces, {n_trans} transparent faces)")
    lo = np.min([np.array(e["from"]) for e in elements], axis=0)
    hi = np.max([np.array(e["to"]) for e in elements], axis=0)
    print(f"  bbox from/to: {lo.tolist()} .. {hi.tolist()}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("model", type=Path)
    ap.add_argument("--out", type=Path, default=None)
    ap.add_argument("--size", type=int, default=640)
    ap.add_argument("--yaw", type=float, default=35.0)
    ap.add_argument("--pitch", type=float, default=25.0)
    ap.add_argument("--view", choices=["iso", "top", "side"], default="iso")
    a = ap.parse_args()
    out = a.out or a.model.with_suffix(f".{a.view}.png")
    render(a.model, out, a.size, a.yaw, a.pitch, a.view)


if __name__ == "__main__":
    main()
