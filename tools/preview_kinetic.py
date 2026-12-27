#!/usr/bin/env python3
"""渲染动力部件 bbmodel 在某个 clip 第 0 帧的姿态，用于核对转轴与朝向。

与 preview_bbmodel.py 的区别：
* 坐标按 MC 约定（+Y 向上），套用 clip 第 0 帧 root 骨骼的固定旋转；
* 面贴图按 face.rotation（顺时针 0/90/180/270）采样；
* 叠加：白色线框 = 方块 -8..8；红线 = spin 骨骼自转轴（骨骼本地 Y 经 root 旋转后）；
  蓝点 = 自转轴 -Y 端（单向部件的接轴端/背面），绿点 = +Y 端（工作面）。

用法：
    python tools/preview_kinetic.py models/create_clutch.bbmodel --clips spin,spin_x
"""

from __future__ import annotations

import argparse
import base64
import io
import json
import math
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw

FACE_UV = {  # 与 gen_kinetic_parts.FACE_UV 相同：rotation=0 时贴图 右 / 下 的世界方向
    "north": ((-1, 0, 0), (0, -1, 0)), "south": ((1, 0, 0), (0, -1, 0)),
    "east": ((0, 0, -1), (0, -1, 0)), "west": ((0, 0, 1), (0, -1, 0)),
    "up": ((1, 0, 0), (0, 0, 1)), "down": ((1, 0, 0), (0, 0, -1)),
}
NORMAL = {"north": (0, 0, -1), "south": (0, 0, 1), "east": (1, 0, 0),
          "west": (-1, 0, 0), "up": (0, 1, 0), "down": (0, -1, 0)}


def rot_mat(r) -> np.ndarray:
    rx, ry, rz = (math.radians(float(v)) for v in r)
    cx, sx, cy, sy, cz, sz = math.cos(rx), math.sin(rx), math.cos(ry), math.sin(ry), math.cos(rz), math.sin(rz)
    X = np.array([[1, 0, 0], [0, cx, -sx], [0, sx, cx]])
    Y = np.array([[cy, 0, sy], [0, 1, 0], [-sy, 0, cy]])
    Z = np.array([[cz, -sz, 0], [sz, cz, 0], [0, 0, 1]])
    return Z @ Y @ X  # 与 BetterModel 一致：Quaternionf.rotateZYX(z,y,x)，R = Rz·Ry·Rx


def tex_axes(face, rot):
    u, v = (np.array(a, float) for a in FACE_UV[face])
    seq = [u, v, -u, -v]
    k = (int(rot) // 90) % 4
    return seq[k], seq[(k + 1) % 4]


def load_textures(doc):
    out = {}
    for i, t in enumerate(doc.get("textures") or []):
        src = t.get("source") or ""
        if "," in src:
            im = Image.open(io.BytesIO(base64.b64decode(src.split(",", 1)[1]))).convert("RGBA")
            out[i] = (np.asarray(im), float(t.get("uv_width") or im.width), float(t.get("uv_height") or im.height))
    return out


def clip_pose(doc, clips):
    """多个 clip 叠加（后者覆盖前者同骨骼）在第 0 帧的各骨骼旋转。"""
    pose = {}
    for clip in clips:
        a = next((a for a in doc.get("animations") or [] if a["name"] == clip), None)
        if a is None:
            raise KeyError(clip)
        for bu, an in a["animators"].items():
            kf = min(an["keyframes"], key=lambda k: k["time"])
            dp = kf["data_points"][0]
            pose[bu] = [float(dp["x"]), float(dp["y"]), float(dp["z"])]
    return pose


def bone_chain(doc):
    """元素 uuid → 从自身骨骼到顶层的骨骼列表。"""
    parent, owner = {}, {}

    def walk(node, par):
        if isinstance(node, str):
            owner[node] = par
            return
        parent[node["uuid"]] = par
        for c in node.get("children") or []:
            walk(c, node["uuid"])
    for n in doc.get("outliner") or []:
        walk(n, None)
    chains = {}
    for el, b in owner.items():
        ch = []
        while b is not None:
            ch.append(b)
            b = parent.get(b)
        chains[el] = ch
    return chains


def make_xf(doc, pose):
    g = {x["uuid"]: x for x in doc.get("groups") or []}
    chains = bone_chain(doc)

    def xf(el_uuid, p):
        for b in chains.get(el_uuid, []):
            o = np.array(g[b].get("origin") or [0, 0, 0], float)
            p = rot_mat(pose.get(b, [0, 0, 0])) @ (p - o) + o
        return p
    return xf


def collect_tris(doc, texs, xf):
    tris = []  # (p0,p1,p2, uv0,uv1,uv2, tex, normal)
    for el in doc.get("elements") or []:
        if el.get("type") == "mesh":
            verts = {k: xf(el["uuid"], np.array(v, float)) for k, v in el["vertices"].items()}
            for f in el["faces"].values():
                ti = f.get("texture")
                if ti not in texs:
                    continue
                _, uw, uh = texs[ti]
                ks = f["vertices"]
                uvs = [(f["uv"][k][0] / uw, f["uv"][k][1] / uh) for k in ks]
                for i in range(1, len(ks) - 1):
                    tris.append((verts[ks[0]], verts[ks[i]], verts[ks[i + 1]], uvs[0], uvs[i], uvs[i + 1], ti, None))
            continue
        lo, hi = np.array(el["from"], float), np.array(el["to"], float)
        er = rot_mat(el.get("rotation") or [0, 0, 0])
        eo = np.array(el.get("origin") or [0, 0, 0], float)
        for face, f in el["faces"].items():
            ti = f.get("texture")
            if ti not in texs:
                continue
            u0, v0, u1, v1 = f["uv"]
            if u0 == u1 and v0 == v1:
                continue  # 退化面
            _, uw, uh = texs[ti]
            n = np.array(NORMAL[face], float)
            right, down = tex_axes(face, f.get("rotation", 0))
            c = (lo + hi) / 2 + n * (hi - lo) / 2
            ext_r = abs(right) @ (hi - lo) / 2
            ext_d = abs(down) @ (hi - lo) / 2
            pts, uvs = [], []
            for s, t in ((0, 0), (1, 0), (1, 1), (0, 1)):
                p = c + right * ext_r * (2 * s - 1) + down * ext_d * (2 * t - 1)
                pts.append(xf(el["uuid"], er @ (p - eo) + eo))
                uvs.append(((u0 + s * (u1 - u0)) / uw, (v0 + t * (v1 - v0)) / uh))
            nn = xf(el["uuid"], er @ n) - xf(el["uuid"], np.zeros(3))
            tris.append((pts[0], pts[1], pts[2], uvs[0], uvs[1], uvs[2], ti, nn))
            tris.append((pts[0], pts[2], pts[3], uvs[0], uvs[2], uvs[3], ti, nn))
    return tris


def render(doc, clip, out: Path, size=520, yaw=35.0, pitch=25.0):
    texs = load_textures(doc)
    pose = clip_pose(doc, clip.split("+"))
    root_u = doc["groups"][0]["uuid"]
    rr = pose.get(root_u, [0, 0, 0])
    R = rot_mat(rr)
    tris = collect_tris(doc, texs, make_xf(doc, pose))
    ya, pa = math.radians(yaw), math.radians(pitch)
    cam = np.array([[1, 0, 0], [0, math.cos(pa), -math.sin(pa)], [0, math.sin(pa), math.cos(pa)]]) @ \
        np.array([[math.cos(ya), 0, math.sin(ya)], [0, 1, 0], [-math.sin(ya), 0, math.cos(ya)]])
    allp = [p for t in tris for p in t[:3]] + [np.array([sx, sy, sz], float) * 8 for sx in (-1, 1) for sy in (-1, 1) for sz in (-1, 1)]
    extent = max(float(np.abs(cam @ p).max()) for p in allp) or 1.0
    scale = size * 0.45 / extent

    def scr(p):
        q = cam @ p
        return np.array([size / 2 + q[0] * scale, size / 2 - q[1] * scale]), -q[2]

    depth = np.full((size, size), np.inf)
    color = np.zeros((size, size, 4), np.uint8)
    color[..., :3] = 30
    color[..., 3] = 255
    light = cam.T @ np.array([0.3, 0.5, 1.0])
    light /= np.linalg.norm(light)
    for a, b, c, ua, ub, uc, ti, n in tris:
        tex, _, _ = texs[ti]
        th, tw = tex.shape[:2]
        geo = np.cross(b - a, c - a)
        nn = n if n is not None else (geo / (np.linalg.norm(geo) or 1))
        shade = 0.55 + 0.45 * abs(float(np.dot(nn, light)))
        (pa_, za), (pb, zb), (pc, zc) = scr(a), scr(b), scr(c)
        minx, maxx = max(int(min(pa_[0], pb[0], pc[0])), 0), min(int(max(pa_[0], pb[0], pc[0])) + 1, size - 1)
        miny, maxy = max(int(min(pa_[1], pb[1], pc[1])), 0), min(int(max(pa_[1], pb[1], pc[1])) + 1, size - 1)
        if maxx < minx or maxy < miny:
            continue
        den = (pb[1] - pc[1]) * (pa_[0] - pc[0]) + (pc[0] - pb[0]) * (pa_[1] - pc[1])
        if abs(den) < 1e-9:
            continue
        gx, gy = np.meshgrid(np.arange(minx, maxx + 1) + 0.5, np.arange(miny, maxy + 1) + 0.5)
        w0 = ((pb[1] - pc[1]) * (gx - pc[0]) + (pc[0] - pb[0]) * (gy - pc[1])) / den
        w1 = ((pc[1] - pa_[1]) * (gx - pc[0]) + (pa_[0] - pc[0]) * (gy - pc[1])) / den
        w2 = 1 - w0 - w1
        inside = (w0 >= -1e-6) & (w1 >= -1e-6) & (w2 >= -1e-6)
        if not inside.any():
            continue
        z = w0 * za + w1 * zb + w2 * zc
        u = w0 * ua[0] + w1 * ub[0] + w2 * uc[0]
        v = w0 * ua[1] + w1 * ub[1] + w2 * uc[1]
        tx = np.clip((u * tw).astype(int), 0, tw - 1)
        ty = np.clip((v * th).astype(int), 0, th - 1)
        rgba = tex[ty, tx].astype(float)
        d = depth[miny:maxy + 1, minx:maxx + 1]
        sel = inside & (rgba[..., 3] > 8) & (z < d)
        if not sel.any():
            continue
        cm = color[miny:maxy + 1, minx:maxx + 1]
        d[sel] = z[sel]
        cm[sel, :3] = np.clip(rgba[sel, :3] * shade, 0, 255).astype(np.uint8)

    im = Image.fromarray(color, "RGBA")
    dr = ImageDraw.Draw(im)
    # 方块线框
    corners = {(sx, sy, sz): scr(np.array([sx, sy, sz], float) * 8)[0] for sx in (-1, 1) for sy in (-1, 1) for sz in (-1, 1)}
    for k, p in corners.items():
        for i in range(3):
            if k[i] < 0:
                k2 = list(k); k2[i] = 1
                dr.line([tuple(p), tuple(corners[tuple(k2)])], fill=(200, 200, 200, 255), width=1)
    # 自转轴：spin 骨骼本地 Y 经 root 旋转
    ax = R @ np.array([0, 1.0, 0])
    p_neg, _ = scr(-ax * 12)
    p_pos, _ = scr(ax * 12)
    dr.line([tuple(p_neg), tuple(p_pos)], fill=(255, 40, 40, 255), width=3)
    for p, col in ((p_neg, (60, 120, 255, 255)), (p_pos, (60, 230, 90, 255))):
        dr.ellipse([p[0] - 7, p[1] - 7, p[0] + 7, p[1] + 7], fill=col)
    dr.text((8, 8), f"{doc['name']}  clip={clip}  root={rr}", fill=(255, 255, 255, 255))
    dr.text((8, 24), "red=spin axis  blue=-Y end(back)  green=+Y end(work)", fill=(200, 200, 200, 255))
    im.save(out)
    return ax


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("files", nargs="+")
    ap.add_argument("--clips", default="spin,spin_x")
    ap.add_argument("--out-dir", default="build/preview")
    ap.add_argument("--size", type=int, default=520)
    args = ap.parse_args()
    od = Path(args.out_dir)
    od.mkdir(parents=True, exist_ok=True)
    for f in args.files:
        doc = json.loads(Path(f).read_text(encoding="utf-8"))
        for clip in args.clips.split(","):
            out = od / f"{Path(f).stem}__{clip.replace('+', '__')}.png"
            ax = render(doc, clip, out, args.size)
            print(f"{out}  自转轴(世界)={np.round(ax, 3).tolist()}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
