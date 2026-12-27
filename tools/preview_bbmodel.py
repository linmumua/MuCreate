#!/usr/bin/env python3
"""把 .bbmodel 离屏渲染成 PNG，用于**肉眼核对贴图与 UV 是否正确**。

为什么需要：bbmodel 里的贴图是 base64 内嵌的，UV 是数字，光看 JSON 判断不了
「贴图对不对」。这个渲染器用 z-buffer 逐像素采样内嵌贴图，输出等轴视图，
和 Blockbench 里看到的效果一致（足够判断 UV 有无翻转 / 错位）。

支持两种元素：
  * cube —— `from` / `to` + 六面 uv 矩形
  * mesh —— 顶点表 + 三角面 + 逐顶点 uv

用法：
    python tools/preview_bbmodel.py models/create_valve_handle.bbmodel
    python tools/preview_bbmodel.py models/create_valve_handle.bbmodel --out build/p.png --size 700
"""

from __future__ import annotations

import argparse
import base64
import io
import json
import math
import sys
from pathlib import Path

import numpy as np
from PIL import Image

# Java 方块模型六面在 bbmodel 里的法线朝向（Blockbench 命名）
CUBE_FACES = ["north", "south", "east", "west", "up", "down"]


def load_textures(doc: dict) -> dict[int, np.ndarray]:
    out: dict[int, np.ndarray] = {}
    for i, t in enumerate(doc.get("textures") or []):
        src = t.get("source") or ""
        if "," not in src:
            continue
        raw = base64.b64decode(src.split(",", 1)[1])
        im = Image.open(io.BytesIO(raw)).convert("RGBA")
        out[i] = np.asarray(im)
    return out


def cube_face_quad(lo, hi, face: str) -> list[np.ndarray]:
    """返回该面的 4 个角（顺序：uv 左上、右上、右下、左下）。"""
    x0, y0, z0 = lo
    x1, y1, z1 = hi
    # y 向上为负（bbmodel 里 y 越大越靠下）
    if face == "north":  # z = z0, 朝 -z
        return [np.array([x0, y0, z0]), np.array([x1, y0, z0]),
                np.array([x1, y1, z0]), np.array([x0, y1, z0])]
    if face == "south":  # z = z1
        return [np.array([x1, y0, z1]), np.array([x0, y0, z1]),
                np.array([x0, y1, z1]), np.array([x1, y1, z1])]
    if face == "west":  # x = x0
        return [np.array([x0, y0, z1]), np.array([x0, y0, z0]),
                np.array([x0, y1, z0]), np.array([x0, y1, z1])]
    if face == "east":  # x = x1
        return [np.array([x1, y0, z0]), np.array([x1, y0, z1]),
                np.array([x1, y1, z1]), np.array([x1, y1, z0])]
    if face == "up":  # y = y0
        return [np.array([x0, y0, z0]), np.array([x1, y0, z0]),
                np.array([x1, y0, z1]), np.array([x0, y0, z1])]
    # down, y = y1
    return [np.array([x0, y1, z1]), np.array([x1, y1, z1]),
            np.array([x1, y1, z0]), np.array([x0, y1, z0])]


def cube_face_normal(face: str) -> np.ndarray:
    return {
        "north": np.array([0, 0, -1.0]), "south": np.array([0, 0, 1.0]),
        "east": np.array([1.0, 0, 0]), "west": np.array([-1.0, 0, 0]),
        "up": np.array([0, -1.0, 0]), "down": np.array([0, 1.0, 0]),
    }[face]


def _rot_point(p: np.ndarray, origin, rot) -> np.ndarray:
    """绕 origin 按 [rx,ry,rz]（度）旋转一点。bbmodel / Java 模型都是这个语义。"""
    rx, ry, rz = (float(rot[0]), float(rot[1]), float(rot[2]))
    if rx == 0.0 and ry == 0.0 and rz == 0.0:
        return p
    o = np.array(origin, dtype=float)
    q = p - o
    if rz:
        a = math.radians(rz)
        ca, sa = math.cos(a), math.sin(a)
        q = np.array([q[0] * ca - q[1] * sa, q[0] * sa + q[1] * ca, q[2]])
    if ry:
        a = math.radians(ry)
        ca, sa = math.cos(a), math.sin(a)
        q = np.array([q[0] * ca + q[2] * sa, q[1], -q[0] * sa + q[2] * ca])
    if rx:
        a = math.radians(rx)
        ca, sa = math.cos(a), math.sin(a)
        q = np.array([q[0], q[1] * ca - q[2] * sa, q[1] * sa + q[2] * ca])
    return q + o


def rotation_matrix(yaw_deg: float, pitch_deg: float) -> np.ndarray:
    ya, pa = math.radians(yaw_deg), math.radians(pitch_deg)
    ry = np.array([[math.cos(ya), 0, math.sin(ya)], [0, 1, 0],
                   [-math.sin(ya), 0, math.cos(ya)]])
    rp = np.array([[1, 0, 0], [0, math.cos(pa), -math.sin(pa)],
                   [0, math.sin(pa), math.cos(pa)]])
    return rp @ ry


def render(path: Path, out: Path, size: int = 640, yaw: float = 35.0, pitch: float = 25.0) -> dict:
    doc = json.loads(path.read_text(encoding="utf-8"))
    texs = load_textures(doc)

    tris: list[tuple[np.ndarray, np.ndarray, np.ndarray, int]] = []
    """(p0, p1, p2, tex_index) 已按 uv 做仿射对齐：见下方 sample 说明"""

    quads: list[dict] = []

    for el in doc.get("elements") or []:
        kind = el.get("type") or "cube"
        if kind == "cube":
            lo, hi = el["from"], el["to"]
            rot = el.get("rotation")
            origin = el.get("origin") or [0, 0, 0]
            for face, fd in (el.get("faces") or {}).items():
                ti = fd.get("texture")
                if ti is None or ti not in texs:
                    continue
                u0, v0, u1, v1 = fd["uv"]
                corners = cube_face_quad(lo, hi, face)
                if rot:
                    corners = [_rot_point(c, origin, rot) for c in corners]
                tex = texs[ti]
                h, w = tex.shape[:2]
                uv = [(u0 / w, v0 / h), (u1 / w, v0 / h), (u1 / w, v1 / h), (u0 / w, v1 / h)]
                quads.append({"p": corners, "uv": uv, "tex": ti, "n": cube_face_normal(face)})
        elif kind == "mesh":
            verts = {k: np.array(v, dtype=float) for k, v in (el.get("vertices") or {}).items()}
            for fd in (el.get("faces") or {}).values():
                ti = fd.get("texture")
                if ti is None or ti not in texs:
                    continue
                keys = fd["vertices"]
                tex = texs[ti]
                h, w = tex.shape[:2]
                pts = [verts[k] for k in keys]
                uvs = [(fd["uv"][k][0] / w, fd["uv"][k][1] / h) for k in keys]
                for i in range(1, len(keys) - 1):
                    quads.append({"p": [pts[0], pts[i], pts[i + 1]],
                                  "uv": [uvs[0], uvs[i], uvs[i + 1]],
                                  "tex": ti, "n": None})

    # 居中 + 变换到相机空间
    allp = np.array([p for q in quads for p in q["p"]])
    center = (allp.min(axis=0) + allp.max(axis=0)) / 2
    R = rotation_matrix(yaw, pitch)
    for q in quads:
        q["c"] = np.array([R @ (p - center) for p in q["p"]])
        q["n_cam"] = None if q["n"] is None else R @ q["n"]

    depth = np.full((size, size), np.inf)
    color = np.zeros((size, size, 4), dtype=np.uint8)
    color[..., :3] = 26

    span = np.abs(np.array([q["c"] for q in quads])) if quads else np.array([[[1.0]]])
    extent = float(span.max()) or 1.0
    scale = (size * 0.42) / extent

    def to_screen(p: np.ndarray) -> np.ndarray:
        return np.array([size / 2 + p[0] * scale, size / 2 + p[1] * scale])

    for q in quads:
        ncam = q["n_cam"]
        # 背面剔除（mesh 面没有法线，用几何法线）
        pts = q["c"]
        if len(pts) == 4:
            tri_list = [(pts[0], pts[1], pts[2], q["uv"][0], q["uv"][1], q["uv"][2]),
                        (pts[0], pts[2], pts[3], q["uv"][0], q["uv"][2], q["uv"][3])]
        else:
            tri_list = [(pts[0], pts[1], pts[2], q["uv"][0], q["uv"][1], q["uv"][2])]
        tex = texs[q["tex"]]
        th, tw = tex.shape[:2]
        for a, b, c, uva, uvb, uvc in tri_list:
            geo_n = np.cross(b - a, c - a)
            if ncam is not None and np.dot(geo_n, ncam) > 0:
                continue
            # 阴影简单打光
            shade = 1.0 if ncam is None else 0.65 + 0.35 * abs(float(np.dot(ncam, np.array([0, 0, -1.0]))))
            pa, pb, pc = to_screen(a), to_screen(b), to_screen(c)
            minx = max(int(np.floor(min(pa[0], pb[0], pc[0]))), 0)
            maxx = min(int(np.ceil(max(pa[0], pb[0], pc[0]))), size - 1)
            miny = max(int(np.floor(min(pa[1], pb[1], pc[1]))), 0)
            maxy = min(int(np.ceil(max(pa[1], pb[1], pc[1]))), size - 1)
            if maxx < minx or maxy < miny:
                continue
            xs = np.arange(minx, maxx + 1)
            ys = np.arange(miny, maxy + 1)
            gx, gy = np.meshgrid(xs, ys)
            denom = (pb[1] - pc[1]) * (pa[0] - pc[0]) + (pc[0] - pb[0]) * (pa[1] - pc[1])
            if abs(denom) < 1e-9:
                continue
            w0 = ((pb[1] - pc[1]) * (gx - pc[0]) + (pc[0] - pb[0]) * (gy - pc[1])) / denom
            w1 = ((pc[1] - pa[1]) * (gx - pc[0]) + (pa[0] - pc[0]) * (gy - pc[1])) / denom
            w2 = 1 - w0 - w1
            inside = (w0 >= -1e-6) & (w1 >= -1e-6) & (w2 >= -1e-6)
            if not inside.any():
                continue
            z = w0 * a[2] + w1 * b[2] + w2 * c[2]
            u = w0 * uva[0] + w1 * uvb[0] + w2 * uvc[0]
            v = w0 * uva[1] + w1 * uvb[1] + w2 * uvc[1]
            tx = np.clip((u % 1.0) * tw, 0, tw - 1).astype(int)
            ty = np.clip((v % 1.0) * th, 0, th - 1).astype(int)
            rgba = tex[ty, tx].astype(float)
            rgba[..., :3] *= shade
            sel = inside & (z < depth[miny:maxy + 1, minx:maxx + 1])
            if not sel.any():
                continue
            d = depth[miny:maxy + 1, minx:maxx + 1]
            cm = color[miny:maxy + 1, minx:maxx + 1]
            d[sel] = z[sel]
            cm[sel] = np.clip(rgba[sel], 0, 255).astype(np.uint8)

    Image.fromarray(color).save(out)
    n_quads = len(quads)
    return {"quads": n_quads, "textures": len(texs), "out": str(out)}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("files", nargs="+")
    ap.add_argument("--out", default="")
    ap.add_argument("--size", type=int, default=640)
    ap.add_argument("--yaw", type=float, default=35.0)
    ap.add_argument("--pitch", type=float, default=25.0)
    args = ap.parse_args()

    Path("build/preview").mkdir(parents=True, exist_ok=True)
    for f in args.files:
        p = Path(f)
        out = Path(args.out) if args.out else Path("build/preview") / (p.stem + ".png")
        r = render(p, out, args.size, args.yaw, args.pitch)
        print(f"{p.name} → {out}  面={r['quads']} 贴图={r['textures']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
