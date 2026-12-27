#!/usr/bin/env python3
"""把 Create 的 OBJ 零件转成 **CraftEngine / Minecraft 方块 JSON 模型**（cube 几何）。

为什么是「每个面片一个薄 cube」而不是体素化：
  CE 与 BetterModel 最终都渲染 item model JSON，JSON 的 elements 只能是轴对齐
  长方体。体素化（把模型离散成小方块）会把薄片断开成碎块 —— 阀门手轮 60 个面片
  体素化后断成 87 个不连通的块。而 Create 的 OBJ 面片本身大多是矩形面，
  直接给每个面片一个 1px 厚的长方体就能**精确**还原形状：
      阀门手轮 60 面片 → 60 个 cube（比体素化还少），无缝隙、不断裂。

面片分三类处理：
  1. 轴对齐（某轴坐标恒定）→ 1px 薄 cube，几何精确；
  2. 单轴 45° 斜面       → 薄 cube + `rotation`（angle 必须是 22.5 的倍数）；
  3. 其余                 → 退化用包围盒薄 cube，并在报告里计数。

坐标：OBJ 用「格」为单位（1 = 一格），JSON 模型用 0..16 像素，故 ×16。

用法：
    python tools/obj_to_panes_json.py --obj valve_handle
    python tools/obj_to_panes_json.py --all
"""

from __future__ import annotations

import argparse
import json
import math
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
JAR = ROOT / "upstream" / "create-1.21.1-6.0.10.jar"
RP = ROOT / "craftengine" / "create" / "resourcepack" / "assets" / "create"
OUT_MODELS = RP / "models" / "block"
VANILLA_DIRS = [Path("E:/模型/output")]

TARGETS: list[tuple[str, str]] = [
    ("models/block/blaze_burner/blaze_cage.obj", "create_blaze_cage"),
    ("models/block/blaze_burner/blaze_flame.obj", "create_blaze_flame"),
    ("models/block/blaze_burner/blaze_rods_large.obj", "create_blaze_rods_large"),
    ("models/block/blaze_burner/blaze_rods_small.obj", "create_blaze_rods_small"),
    ("models/block/blaze_burner/campfire.obj", "create_blaze_campfire"),
    ("models/block/blaze_burner/item.obj", "create_blaze_burner_item"),
    ("models/block/chain_conveyor/conveyor_ports.obj", "create_chain_conveyor_ports"),
    ("models/block/chain_conveyor/conveyor_shaft.obj", "create_chain_conveyor_shaft"),
    ("models/block/chain_conveyor/conveyor_wheel.obj", "create_chain_conveyor_wheel"),
    ("models/block/chain_conveyor/item.obj", "create_chain_conveyor_item"),
    ("models/block/crushing_wheel/crushing_wheel.obj", "create_crushing_wheel"),
    ("models/block/flywheel/flywheel.obj", "create_flywheel"),
    ("models/block/flywheel/flywheel_shaftless.obj", "create_flywheel_shaftless"),
    ("models/block/large_water_wheel/waterwheel_large.obj", "create_large_water_wheel"),
    ("models/block/large_water_wheel/waterwheel_large_extension.obj", "create_large_water_wheel_extension"),
    ("models/block/mechanical_roller/item.obj", "create_mechanical_roller_item"),
    ("models/block/mechanical_roller/wheel.obj", "create_mechanical_roller_wheel"),
    ("models/block/valve_handle/valve_handle.obj", "create_valve_handle"),
    ("models/block/water_wheel/water_wheel.obj", "create_water_wheel"),
    ("models/block/water_wheel/water_wheel_item.obj", "create_water_wheel_item"),
]

# 薄片厚度（像素）：1px 足够避免 z-fighting，又不会明显增厚
THICKNESS = 1.0

# Minecraft 方块模型 UV 恒为 0..16，与贴图像素尺寸无关（32px 贴图也不乘 2）。
UV_SPACE = 16.0


def _norm(s: str) -> str:
    return "".join(ch for ch in s.lower() if ch.isalnum())


def parse_obj(text: str):
    verts: list[tuple[float, float, float]] = []
    uvs: list[tuple[float, float]] = []
    faces: list[tuple[str, list[tuple[int, int | None]]]] = []
    material = ""
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line[0] == "#":
            continue
        head, _, rest = line.partition(" ")
        if head == "v":
            p = rest.split()
            verts.append((float(p[0]), float(p[1]), float(p[2])))
        elif head == "vt":
            p = rest.split()
            uvs.append((float(p[0]), float(p[1]) if len(p) > 1 else 0.0))
        elif head == "usemtl":
            material = rest.strip()
        elif head == "f":
            corner: list[tuple[int, int | None]] = []
            for tok in rest.split():
                bits = tok.split("/")
                vi = int(bits[0])
                ti = int(bits[1]) if len(bits) > 1 and bits[1] else None
                vi = vi - 1 if vi > 0 else len(verts) + vi
                if ti is not None:
                    ti = ti - 1 if ti > 0 else len(uvs) + ti
                corner.append((vi, ti))
            if len(corner) >= 3:
                faces.append((material, corner))
    return verts, uvs, faces


def load_model_json(z, names, ref: str, depth: int = 0) -> dict | None:
    if depth > 12:
        return None
    ns, rest = ref.split(":", 1) if ":" in ref else ("minecraft", ref)
    f = f"assets/{ns}/models/{rest}.json"
    if f not in names:
        return None
    d = json.loads(z.read(f))
    out = {"textures": {}, "obj": None, "flip_v": True}
    par = d.get("parent")
    if isinstance(par, str):
        sub = load_model_json(z, names, par, depth + 1)
        if sub:
            out["textures"].update(sub["textures"])
            out["obj"] = out["obj"] or sub["obj"]
            out["flip_v"] = sub["flip_v"]
    if isinstance(d.get("textures"), dict):
        out["textures"].update(d["textures"])
    if "flip_v" in d:
        out["flip_v"] = bool(d["flip_v"])
    m = d.get("model")
    if isinstance(m, str) and m.endswith(".obj"):
        mns, mpath = m.split(":", 1)
        out["obj"] = f"assets/{mns}/{mpath}"
    return out


def resolve_slot(tex: dict, slot: str, depth: int = 0) -> str | None:
    if depth > 8:
        return None
    v = tex.get(slot)
    if not isinstance(v, str):
        return None
    if v.startswith("#"):
        return resolve_slot(tex, v[1:], depth + 1)
    return v if ":" in v else None


def match_material(mat: str, tex: dict) -> str | None:
    usable = [v for v in tex.values() if isinstance(v, str) and v.startswith("#") is False and ":" in v]
    key = _norm(mat[2:] if mat.startswith("m_") else mat)
    # blaze_burner/campfire.obj 的 Blender 材质名与数字贴图槽（0 / 1）对不上，显式映射。
    if key == "blazier":
        return "create:block/blaze_heater_brazier"
    if key == "campfire":
        return "minecraft:block/campfire_fire"
    best = None
    for cand, val in tex.items():
        if not isinstance(val, str) or val.startswith("#") or ":" not in val:
            continue
        c = _norm(cand)
        if not c:
            continue
        if key == c:
            sc = 4000 + len(c)
        elif key.endswith(c):
            sc = 3000 + len(c)
        elif c.endswith(key) and len(key) >= 3:
            sc = 2000 + len(key)
        elif len(c.rstrip("s")) >= 3 and key.endswith(c.rstrip("s")):
            sc = 1000 + len(c)
        else:
            continue
        if best is None or sc > best[0]:
            best = (sc, val)
    if best:
        return best[1]
    part = resolve_slot(tex, "particle")
    if part:
        return part
    return usable[0] if len(usable) == 1 else None


def tex_png(path: str) -> Path | None:
    ns, rest = path.split(":", 1) if ":" in path else ("minecraft", path)
    if ns == "minecraft":
        for base in VANILLA_DIRS:
            p = base / "assets" / ns / "textures" / f"{rest}.png"
            if p.is_file():
                return p
    for c in (RP / "textures" / f"{rest}.png", RP / "textures" / "block" / f"{rest.split('/')[-1]}.png"):
        if c.is_file():
            return c
    return None


def tex_size(p: Path) -> tuple[int, int]:
    h = p.read_bytes()[:24]
    if h[:8] != b"\x89PNG\r\n\x1a\n":
        return 16, 16
    return int.from_bytes(h[16:20], "big"), int.from_bytes(h[20:24], "big")


def detect_axis_rot(pts):
    """按法线求出「把该面片转成轴对齐」所需的单轴旋转，返回 (旋转轴, 角度) 或 None。

    Minecraft 的 element rotation 只支持单轴、-45..45、22.5° 步进，所以：
      1. 取法线绝对值最大的分量作目标轴（major），第二大且非零的作倾斜量（minor）；
      2. 倾斜角 = atan2(minor, major)，吸附到最近的 22.5° 倍数；
      3. 超过 45° 的吸附结果视为不可表示，返回 None。
    早期版本只认 45°，导致大型水车 432 个 22.5/67.5° 的倒角面全部退化。
    """
    n = face_normal(pts)
    if n is None:
        return None
    a = [abs(x) for x in n]
    order = sorted(range(3), key=lambda i: a[i], reverse=True)
    major, mid, minor = order
    if a[major] < 1e-6:
        return None
    if a[mid] > 0.02 * a[major] and a[mid] > 1e-6:
        # 有两个显著分量：major 与 mid 共同张成倾斜方向，旋转轴是 minor
        return None if a[minor] > 0.02 * a[major] else _finish(a, n, major, mid, minor)
    return None


def _finish(a, n, major, mid, minor):
    ang = math.degrees(math.atan2(a[mid] * (1 if n[mid] * n[major] > 0 else -1), a[major]))
    # 吸附到 22.5° 步进
    step = 22.5
    snapped = round(ang / step) * step
    if abs(snapped) > 45.0 + 1e-6:
        return None
    if abs(snapped) < 1e-6:
        return None
    # 旋转方向：绕 minor 轴转 -snapped 可把法线转到 major 方向
    return minor, -snapped


def detect_45_by_normal(pts):
    """按**法线**判定 45° 斜面，返回 (旋转轴索引, 角度) 或 None。

    之前的判据是「某轴跨度是否为 0」，但环状零件的倒角面三个轴跨度都不为 0，
    所以永远识别不出来。正确判据：法线有两个分量绝对值近似相等时，
    说明该面绕剩下那个轴旋转 45° 即可变成轴对齐。
    """
    n = face_normal(pts)
    if n is None:
        return None
    a = [abs(x) for x in n]
    order = sorted(range(3), key=lambda i: a[i], reverse=True)
    big1, big2, small = order[0], order[1], order[2]
    if a[big1] < 1e-6:
        return None
    if abs(a[big1] - a[big2]) / a[big1] > 0.08:
        return None  # 不是 45°
    if a[small] > 0.08 * a[big1]:
        return None  # 还有第三个分量，不是单轴 45°
    axis = small
    # 符号：绕 axis 转 +45 或 -45，取决于两个大分量的相对符号
    sign = 1.0 if n[big1] * n[big2] > 0 else -1.0
    angle = 45.0 * sign * (-1.0 if axis == 1 else 1.0)
    return axis, angle


def obb_to_axis_box(pts, axis: int, angle: float, thickness_px: float):
    """把有向薄片（OBB）转成「AABB + rotation」的表示。

    做法：以面片中心为原点，取面片两条边向量与法线向量作半轴，
    按 -angle 旋转到轴向，再取逐分量绝对值求和得到 AABB 半宽，
    渲染时 element.rotation 会把 AABB 转回去。
    """
    p0 = pts[0]
    e1 = [pts[1][i] - p0[i] for i in range(3)]
    e2 = [pts[3][i] - p0[i] for i in range(3)] if len(pts) > 3 else [pts[2][i] - p0[i] for i in range(3)]
    n = face_normal(pts) or [0.0, 1.0, 0.0]
    th = thickness_px / 16.0
    half = [[e1[i] / 2.0 for i in range(3)],
            [e2[i] / 2.0 for i in range(3)],
            [n[i] * th / 2.0 for i in range(3)]]
    c = [sum(p[i] for p in pts) / len(pts) for i in range(3)]

    # 把「把面片转回轴向」所需的逆旋转作用在三个半轴上
    def rot_vec(v, ax, ang):
        r = math.radians(-ang)
        ca, sa = math.cos(r), math.sin(r)
        if ax == 0:
            return [v[0], v[1] * ca - v[2] * sa, v[1] * sa + v[2] * ca]
        if ax == 1:
            return [v[0] * ca + v[2] * sa, v[1], -v[0] * sa + v[2] * ca]
        return [v[0] * ca - v[1] * sa, v[0] * sa + v[1] * ca, v[2]]

    hw = [0.0, 0.0, 0.0]
    for h in half:
        r = rot_vec(h, axis, angle)
        for i in range(3):
            hw[i] += abs(r[i])

    lo = [(c[i] - hw[i]) * 16.0 for i in range(3)]
    hi = [(c[i] + hw[i]) * 16.0 for i in range(3)]
    return lo, hi, [round(c[i] * 16.0, 3) for i in range(3)]


def uv_rect(uvs_pts, flip_v):
    """归一化 UV → 模型 UV 空间，返回 (u1, v1, u2, v2)。

    Minecraft 方块模型的面 UV **恒以 0..16 覆盖整张贴图，与贴图分辨率无关**。
    这里曾经乘的是贴图像素宽高（tw/th）：16px 贴图恰好等价于 ×16，所以一直没暴露；
    32px 贴图（如烈焰人燃烧室的 blaze_heater_brazier）UV 会被写到 0..32，
    在 0..16 空间里等于把整张图集平铺两遍，落到错误的图集格子甚至透明像素上
    —— 表现就是「外壳贴图不对 / 冒出一圈多余黑框」。
    """
    us = [u for u, _ in uvs_pts]
    vs = [v for _, v in uvs_pts]
    u1, u2 = min(us) * UV_SPACE, max(us) * UV_SPACE
    v1, v2 = min(vs) * UV_SPACE, max(vs) * UV_SPACE
    if flip_v:
        v1, v2 = UV_SPACE - v2, UV_SPACE - v1
    return u1, v1, u2, v2


def quad_to_pane(pts, uvs_pts, flip_v, tw, th):
    """把一个面片转成一组薄 cube 描述（退化斜面会切成阶梯，故返回列表）。

    每项为 (from, to, rotation|None, face_uv_map)。
    `face_uv_map` 是 {json面名: [u1,v1,u2,v2]}。
    """
    # 1) 判断轴对齐：某轴所有顶点坐标**近似**相同（必须带容差：浮点误差会让
    #    轴对齐面判定失败，从而被误判成退化面。实测大型水车 519 个面因此退化）
    fixed = [i for i in range(3)
             if max(p[i] for p in pts) - min(p[i] for p in pts) < 1e-4]
    mn = [min(p[i] for p in pts) * 16 for i in range(3)]
    mx = [max(p[i] for p in pts) * 16 for i in range(3)]
    rot = None

    if len(fixed) == 1:
        ax = fixed[0]
        half = THICKNESS / 2.0
        c = mn[ax]
        mn[ax], mx[ax] = c - half, c + half
    else:
        rot = detect_axis_rot(pts)
        if rot is not None:
            ax, angle = rot
            mn, mx, rot_origin = obb_to_axis_box(pts, ax, angle, THICKNESS)
        else:
            # 复合斜面：cube 表示不了任意朝向，沿两条边切成阶梯小块
            return _stairs(pts, uvs_pts, flip_v, tw, th, face_normal(pts))

    n = face_normal(pts)
    if n is None:
        return []
    ax_n = max(range(3), key=lambda i: abs(n[i]))
    name = {0: ("west", "east"), 1: ("up", "down"), 2: ("north", "south")}[ax_n][0 if n[ax_n] < 0 else 1]

    us = [u for u, _ in uvs_pts]
    vs = [v for _, v in uvs_pts]
    u1, u2 = min(us) * UV_SPACE, max(us) * UV_SPACE
    v1, v2 = min(vs) * UV_SPACE, max(vs) * UV_SPACE
    if flip_v:
        v1, v2 = UV_SPACE - v2, UV_SPACE - v1

    faces = {name: {"texture": "#tex", "uv": [round(u1, 2), round(v1, 2), round(u2, 2), round(v2, 2)]}}
    # 薄片必须**双面**输出：只给法线方向那个面的话，从背面看是透空的
    # （实测整个手轮千疮百孔）。对向面用同一张贴图与 UV 即可。
    opposite = {"north": "south", "south": "north", "east": "west",
                "west": "east", "up": "down", "down": "up"}[name]
    faces[opposite] = {"texture": "#tex", "uv": [round(u1, 2), round(v1, 2), round(u2, 2), round(v2, 2)]}

    rot_obj = None
    if rot is not None:
        ax, angle = rot
        # origin 必须是面片真实中心（渲染时绕它旋转才能落回原位）
        rot_obj = {"origin": rot_origin, "axis": "xyz"[ax], "angle": angle, "rescale": False}

    return [([round(v, 3) for v in mn], [round(v, 3) for v in mx], rot_obj, faces)]


def _stairs(pts, uvs_pts, flip_v, tw, th, face_n=None, n: int = 4):
    """复合斜面 → n×n 阶梯薄片。每片仍是轴对齐薄 cube，位置贴合原面片。"""
    p0 = pts[0]
    e1 = [pts[1][i] - p0[i] for i in range(3)] if len(pts) > 1 else [0, 0, 0]
    e2 = [pts[3][i] - p0[i] for i in range(3)] if len(pts) > 3 else [0, 0, 0]
    out = []
    for a in range(n):
        for b in range(n):
            fa0, fa1 = a / n, (a + 1) / n
            fb0, fb1 = b / n, (b + 1) / n
            quad = []
            for fa, fb in ((fa0, fb0), (fa1, fb0), (fa1, fb1), (fa0, fb1)):
                quad.append([p0[i] + e1[i] * fa + e2[i] * fb for i in range(3)])
            mn = [min(p[i] for p in quad) * 16 for i in range(3)]
            mx = [max(p[i] for p in quad) * 16 for i in range(3)]
            spans = [mx[i] - mn[i] for i in range(3)]
            ax = spans.index(min(spans))
            half = THICKNESS / 2.0
            c = (mn[ax] + mx[ax]) / 2.0
            mn[ax], mx[ax] = c - half, c + half
            nrm = face_normal(quad)
            if nrm is None:
                continue
            ax_n = max(range(3), key=lambda i: abs(nrm[i]))
            name = {0: ("west", "east"), 1: ("up", "down"), 2: ("north", "south")}[ax_n][0 if nrm[ax_n] < 0 else 1]
            # UV 取该小片在整张贴图上的对应位置
            us = [u for u, _ in uvs_pts]
            vs = [v for _, v in uvs_pts]
            u1, u2 = min(us) * UV_SPACE, max(us) * UV_SPACE
            v1, v2 = min(vs) * UV_SPACE, max(vs) * UV_SPACE
            if flip_v:
                v1, v2 = UV_SPACE - v2, UV_SPACE - v1
            # 按小片在面片上的相对位置取一小段 UV
            du, dv = (u2 - u1) / n, (v2 - v1) / n
            pu1, pv1 = u1 + du * b, v1 + dv * a
            sub = [round(pu1, 2), round(pv1, 2), round(pu1 + du, 2), round(pv1 + dv, 2)]
            faces = {name: {"texture": "#tex", "uv": sub}}
            opp = {"north": "south", "south": "north", "east": "west",
                   "west": "east", "up": "down", "down": "up"}[name]
            faces[opp] = {"texture": "#tex", "uv": sub}
            out.append(([round(v, 3) for v in mn], [round(v, 3) for v in mx], None, faces))
    return out


def face_normal(pts):
    if len(pts) < 3:
        return None
    a, b, c = pts[0], pts[1], pts[2]
    ab = [b[i] - a[i] for i in range(3)]
    ac = [c[i] - a[i] for i in range(3)]
    n = [ab[1] * ac[2] - ab[2] * ac[1],
         ab[2] * ac[0] - ab[0] * ac[2],
         ab[0] * ac[1] - ab[1] * ac[0]]
    mag = math.sqrt(sum(x * x for x in n))
    if mag < 1e-12:
        return None
    return [x / mag for x in n]


def detect_45_tilt(pts):
    """检测 45° 单轴倾斜面，返回 (旋转轴索引, 角度)。"""
    if len(pts) < 4:
        return None
    for ax in range(3):
        others = [i for i in range(3) if i != ax]
        # 该轴跨度最小（近似恒定）
        span = [max(p[i] for p in pts) - min(p[i] for p in pts) for i in range(3)]
        if span[ax] > 1e-6 and span[ax] / 16.0 > 0.01:
            continue
        d0 = max(p[others[0]] for p in pts) - min(p[others[0]] for p in pts)
        d1 = max(p[others[1]] for p in pts) - min(p[others[1]] for p in pts)
        if d0 < 1e-6 or d1 < 1e-6:
            continue
        if abs(d0 - d1) / max(d0, d1) < 0.02:
            # 45°：绕恒定轴旋转 ±45°，符号由 x-z 或 x-y 的对角方向决定
            p0 = min(pts, key=lambda p: (p[others[0]], p[others[1]]))
            p1 = max(pts, key=lambda p: (p[others[0]], p[others[1]]))
            sign = 1.0 if (p1[others[0]] - p0[others[0]]) * (p1[others[1]] - p0[others[1]]) > 0 else -1.0
            ang = 45.0 * (-sign if ax == 1 else sign)
            return ax, ang
    return None


def build(name: str, verts, uvs, faces, tex: dict, flip_v: bool, missing: list[str]) -> dict:
    # 材质 → 贴图 → 尺寸
    mat_tex: dict[str, tuple[str, int, int]] = {}
    for mat in {m for m, _ in faces}:
        tp = match_material(mat, tex)
        if not tp:
            continue
        png = tex_png(tp)
        if png is None:
            # 原版 campfire_fire / soul_campfire_fire 未随当前客户端资源导出；
            # 它们是 16×16 火焰贴图，实际像素交给客户端原版资源，这里只补 UV 尺寸。
            if tp in ("minecraft:block/campfire_fire", "minecraft:block/soul_campfire_fire"):
                tw, th = 16, 16
            else:
                missing.append(tp)
                continue
        else:
            tw, th = tex_size(png)
        mat_tex[mat] = (tp, tw, th)

    tex_keys: dict[str, str] = {}
    textures: dict[str, str] = {}
    for tp, _tw, _th in mat_tex.values():
        if tp not in tex_keys:
            k = f"t{len(tex_keys)}"
            tex_keys[tp] = k
            textures[k] = tp

    elements = []
    aligned = tilted = degenerate = 0
    for mat, corner in faces:
        if mat not in mat_tex:
            continue
        tp, tw, th = mat_tex[mat]
        pts = [verts[vi] for vi, _ in corner]
        uvpts = []
        for _vi, ti in corner:
            if ti is None or ti >= len(uvs):
                uvpts.append((0.0, 0.0))
            else:
                uvpts.append(uvs[ti])
        panes = quad_to_pane(pts, uvpts, flip_v, tw, th)
        if not panes:
            degenerate += 1
            continue
        key = tex_keys[tp]
        for fr, to, rot, fm in panes:
            for f in fm.values():
                f["texture"] = "#" + key
            el = {"from": fr, "to": to, "faces": fm}
            if rot:
                el["rotation"] = rot
                tilted += 1
            else:
                aligned += 1
            elements.append(el)

    doc = {"textures": textures, "elements": elements}
    return doc, aligned, tilted, degenerate


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--obj", default="")
    ap.add_argument("--all", action="store_true")
    args = ap.parse_args()

    targets = TARGETS if args.all else [t for t in TARGETS if args.obj and args.obj in t[0]]
    if not targets:
        print("没有匹配目标，用 --all 或 --obj <名字>", file=sys.stderr)
        return 2

    OUT_MODELS.mkdir(parents=True, exist_ok=True)
    z = zipfile.ZipFile(JAR)
    names = set(z.namelist())

    for rel, name in targets:
        arc = f"assets/create/{rel}"
        if arc not in names:
            print(f"跳过 {name}：jar 内无 {rel}")
            continue
        # 反查引用该 OBJ 的模型，取贴图
        tex, flip_v = {}, True
        for n in names:
            if not (n.startswith("assets/create/models/") and n.endswith(".json")):
                continue
            try:
                d = json.loads(z.read(n))
            except Exception:
                continue
            m = d.get("model")
            if isinstance(m, str) and m.endswith(".obj"):
                mns, mpath = m.split(":", 1)
                if f"assets/{mns}/{mpath}" == arc:
                    ref = "create:" + n.removeprefix("assets/create/models/").removesuffix(".json")
                    got = load_model_json(z, names, ref)
                    if got:
                        tex, flip_v = got["textures"], got["flip_v"]
                    break
        if not tex:
            print(f"跳过 {name}：无贴图映射")
            continue

        verts, uvs, faces = parse_obj(z.read(arc).decode("utf-8", "replace"))
        peak = max((abs(c) for v in verts for c in v), default=1.0)
        if peak > 4:  # 像素单位 → 换成格
            verts = [tuple(c / 16.0 for c in v) for v in verts]

        missing: list[str] = []
        doc, a, t, d = build(name, verts, uvs, faces, tex, flip_v, missing)
        out = OUT_MODELS / f"{name}.json"
        out.write_text(json.dumps(doc, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
        print(f"{name:38s} 面片 {len(faces):5d} → elements {len(doc['elements']):5d}"
              f"（轴对齐 {a} / 45°斜面 {t} / 退化 {d}）贴图 {len(doc['textures'])}"
              f" → {out.relative_to(ROOT)}")
        for m in missing:
            print(f"    ! 贴图缺失：{m}")

    return 0


if __name__ == "__main__":
    sys.exit(main())
