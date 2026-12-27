#!/usr/bin/env python3
"""把 Neoforge OBJ 模型体素化成 **CraftEngine 能吃的 cube JSON 模型**。

为什么需要体素化，而不是直接用 bbmodel：
  CraftEngine 的 `BBModelConverter` 最终产出的是 Minecraft 方块 JSON 模型，
  其 `elements` 只能是**轴对齐长方体**（cube），装不下任意三角网格。
  而 Create 的 OBJ 零件（链轮 / 水车 / 飞轮 / 阀门手轮）就是任意网格，
  所以必须先在工具侧把它离散成小方块，CE 才能渲染出来。

做法：
  1. 读 OBJ 顶点/面/UV/材质；
  2. 在 N³ 网格上判断每个体素是否被三角面**穿过**（表面体素，不是实心）；
  3. 相邻同类体素贪心合并成大长方体，减少 elements 数量；
  4. 每个合并块的每个外露面，取它覆盖的所有小面片里居中的那个 UV，
     贴图取该面片的材质 —— 颜色/花纹位置正确，细节按体素尺度退化。

输出：与 `assets/create/models/block/*.json` 同格式的方块模型，
可直接写进 CE 资源包，或作为 item 模型被 furniture 引用。

用法：
    python tools/obj_to_cubes_json.py --obj valve_handle            # 单个
    python tools/obj_to_cubes_json.py --all                        # 全部
    python tools/obj_to_cubes_json.py --obj crushing_wheel --res 40 --lint
"""

from __future__ import annotations

import argparse
import base64
import json
import math
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
JAR = ROOT / "upstream" / "create-1.21.1-6.0.10.jar"
RP = ROOT / "craftengine" / "create" / "resourcepack" / "assets" / "create"
OUT_MODELS = RP / "models" / "block"
TEX_BLOCK = RP / "textures" / "block"
VANILLA_DIRS = [Path("E:/模型/output")]

# OBJ → 输出模型名（与 obj_to_bbmodel 的命名表保持一致）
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


def load_model_json(z: zipfile.ZipFile, names: set[str], ref: str, depth: int = 0) -> dict | None:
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


def resolve_texture(path: str) -> Path | None:
    ns, rest = path.split(":", 1) if ":" in path else ("minecraft", path)
    if ns == "minecraft":
        for base in VANILLA_DIRS:
            p = base / "assets" / ns / "textures" / f"{rest}.png"
            if p.is_file():
                return p
        return None
    cands = [RP / "textures" / f"{rest}.png", TEX_BLOCK / f"{rest.split('/')[-1]}.png"]
    for c in cands:
        if c.is_file():
            return c
    return None


def match_material(mat: str, tex: dict[str, str]) -> str | None:
    """材质名 → 贴图路径；匹配不到时退到 textures.particle，再退到第一张可用贴图。

    Create 的 OBJ 里 `usemtl Material` 这种通用名匹配不上任何纹理键（如
    valve_handle 只有 `"3": "create:block/valve_handle/valve_handle_copper"`），
    此时按「唯一一张贴图」兜底 —— 和 Neoforge OBJ loader 的行为一致。

    blaze_burner/campfire.obj 使用 Blender 导出的具名材质（Blazier / Campfire），
    它们的名字与 block_with_fire.json 的数字贴图槽（0 / 1）对不上，需要显式映射。
    """
    usable = [v for v in tex.values() if isinstance(v, str) and not v.startswith("#")]
    key = _norm(mat[2:] if mat.startswith("m_") else mat)
    if key == "blazier":
        return "create:block/blaze_heater_brazier"
    if key == "campfire":
        return "minecraft:block/campfire_fire"
    best = None
    for cand, val in tex.items():
        if not isinstance(val, str) or val.startswith("#"):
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
    # particle 引用链
    seen = set()
    slot = "particle"
    while slot not in seen:
        seen.add(slot)
        v = tex.get(slot)
        if not isinstance(v, str):
            break
        if v.startswith("#"):
            slot = v[1:]
            continue
        return v
    return usable[0] if len(usable) == 1 else None


def png_size(p: Path) -> tuple[int, int]:
    h = p.read_bytes()[:24]
    if h[:8] != b"\x89PNG\r\n\x1a\n":
        return 16, 16
    return int.from_bytes(h[16:20], "big"), int.from_bytes(h[20:24], "big")


def voxelize(verts, uvs, faces, tex_map, flip_v, res: int):
    """表面体素化：返回 (grid, offset)。

    `res` 是**每格的细分格数**，不是总网格数：OBJ 坐标已是方块单位（1 = 一格），
    所以索引 = 坐标 × res。不能把 bbox 归一化到 0..1，否则最长轴会被拉伸成整格
    （实测阀门手轮高度被从 0..0.5 格拉到 4..11）。
    返回的 `offset` 是网格原点相对方块原点的体素偏移，输出时用来还原坐标。
    """
    xs = [v[0] for v in verts]
    ys = [v[1] for v in verts]
    zs = [v[2] for v in verts]
    lo = (min(xs), min(ys), min(zs))
    hi = (max(xs), max(ys), max(zs))
    off = tuple(math.floor(c * res) for c in lo)

    def to_idx(p):
        return [int(p[i] * res) - off[i] for i in range(3)]

    grid: dict[tuple[int, int, int], dict[str, tuple]] = {}

    for mat, corner in faces:
        texpath = match_material(mat, tex_map)
        if texpath is None:
            continue
        png = resolve_texture(texpath)
        if png is None:
            # 原版 campfire_fire / soul_campfire_fire 未随当前客户端资源导出，但它们是
            # 16×16 的火焰贴图；这里只需要尺寸来换算 UV，实际贴图交给客户端原版资源解析。
            if texpath in ("minecraft:block/campfire_fire", "minecraft:block/soul_campfire_fire"):
                tw, th = 16, 16
            else:
                continue
        else:
            tw, th = png_size(png)
        pts = [verts[vi] for vi, _ in corner]
        uvpts = []
        for _vi, ti in corner:
            if ti is None or ti >= len(uvs):
                uvpts.append((0.0, 0.0))
            else:
                u, v = uvs[ti]
                uvpts.append((u, (1.0 - v) if flip_v else v))
        # 三角化
        tris = [(0, 1, 2)] if len(pts) == 3 else [(0, i, i + 1) for i in range(1, len(pts) - 1)]
        for a, b, c in tris:
            pa, pb, pc = pts[a], pts[b], pts[c]
            n = [
                (pb[1] - pa[1]) * (pc[2] - pa[2]) - (pb[2] - pa[2]) * (pc[1] - pa[1]),
                (pb[2] - pa[2]) * (pc[0] - pa[0]) - (pb[0] - pa[0]) * (pc[2] - pa[2]),
                (pb[0] - pa[0]) * (pc[1] - pa[1]) - (pb[1] - pa[1]) * (pc[0] - pa[0]),
            ]
            mag = math.sqrt(sum(x * x for x in n)) or 1.0
            n = [x / mag for x in n]
            # 该三角在网格上的包围盒（网格索引 = 坐标 × res − offset）
            mn = [min(pa[i], pb[i], pc[i]) for i in range(3)]
            mx = [max(pa[i], pb[i], pc[i]) for i in range(3)]
            i0 = [max(0, math.floor(mn[i] * res) - off[i] - 1) for i in range(3)]
            i1 = [math.ceil(mx[i] * res) - off[i] + 1 for i in range(3)]
            # 用体素中心到三角面的距离判定命中
            for ix in range(i0[0], i1[0] + 1):
                for iy in range(i0[1], i1[1] + 1):
                    for iz in range(i0[2], i1[2] + 1):
                        cpt = ((ix + off[0] + 0.5) / res,
                               (iy + off[1] + 0.5) / res,
                               (iz + off[2] + 0.5) / res)
                        if dist_point_tri(cpt, pa, pb, pc) > (0.5 / res) * 1.05:
                            continue
                        # 面朝向：记录命中该体素的**所有**方向（内部面在输出阶段剔除）
                        ax = max(range(3), key=lambda i: abs(n[i]))
                        dirs = [("+-"[n[ax] > 0]) + "xyz"[ax]]
                        cen = ((uvpts[a][0] + uvpts[b][0] + uvpts[c][0]) / 3.0,
                               (uvpts[a][1] + uvpts[b][1] + uvpts[c][1]) / 3.0)
                        su = min(max(cen[0], 0.0), 1.0) * tw
                        sv = min(max(cen[1], 0.0), 1.0) * th
                        key = (ix, iy, iz)
                        cur = grid.setdefault(key, {})
                        for d in dirs:
                            cur.setdefault(d, (texpath, su, sv))
    return grid, off


def hit_tri(p, a, b, c, half: float) -> bool:
    """体素中心 p 是否属于三角面（投影到平面 + 重心测试 + 距离阈值）。

    之前只用「到平面距离」，既不判断投影点是否落在三角形内，阈值也过紧，
    结果阀门手轮从 2176 个体素掉到 27 个（模型只剩中心一小块）。
    """
    ab = [b[i] - a[i] for i in range(3)]
    ac = [c[i] - a[i] for i in range(3)]
    n = [ab[1] * ac[2] - ab[2] * ac[1],
         ab[2] * ac[0] - ab[0] * ac[2],
         ab[0] * ac[1] - ab[1] * ac[0]]
    mag = math.sqrt(sum(x * x for x in n))
    if mag < 1e-12:
        return False
    n = [x / mag for x in n]
    d = (p[0] - a[0]) * n[0] + (p[1] - a[1]) * n[1] + (p[2] - a[2]) * n[2]
    if abs(d) > half:
        return False
    q = [p[i] - d * n[i] for i in range(3)]
    # 三条边的叉积必须同号（含边界）
    signs = []
    for u, v in ((a, b), (b, c), (c, a)):
        e = [v[i] - u[i] for i in range(3)]
        w = [q[i] - u[i] for i in range(3)]
        cr = [e[1] * w[2] - e[2] * w[1],
              e[2] * w[0] - e[0] * w[2],
              e[0] * w[1] - e[1] * w[0]]
        signs.append(sum(cr[i] * n[i] for i in range(3)))
    eps = -1e-9
    return all(s >= eps for s in signs) or all(s <= -eps for s in signs)


def dist_seg(p, a, b) -> float:
    ab = [b[i] - a[i] for i in range(3)]
    denom = sum(x * x for x in ab)
    if denom < 1e-18:
        return math.dist(p, a)
    t = sum((p[i] - a[i]) * ab[i] for i in range(3)) / denom
    t = max(0.0, min(1.0, t))
    q = [a[i] + ab[i] * t for i in range(3)]
    return math.dist(p, q)


def dist_point_tri(p, a, b, c) -> float:
    """点到三角形的**真实最短距离**（投影在内部取平面距离，否则取到最近边的距离）。

    体素化薄片模型必须用这个：只做重心包含测试会大量漏掉体素中心
    （阀门手轮从 2176 个直接掉到 3 个）。
    """
    ab = [b[i] - a[i] for i in range(3)]
    ac = [c[i] - a[i] for i in range(3)]
    n = [ab[1] * ac[2] - ab[2] * ac[1],
         ab[2] * ac[0] - ab[0] * ac[2],
         ab[0] * ac[1] - ab[1] * ac[0]]
    mag = math.sqrt(sum(x * x for x in n))
    if mag < 1e-12:
        return min(dist_seg(p, a, b), dist_seg(p, b, c), dist_seg(p, c, a))
    n = [x / mag for x in n]
    d = (p[0] - a[0]) * n[0] + (p[1] - a[1]) * n[1] + (p[2] - a[2]) * n[2]
    q = [p[i] - d * n[i] for i in range(3)]
    signs = []
    for u, v in ((a, b), (b, c), (c, a)):
        e = [v[i] - u[i] for i in range(3)]
        w = [q[i] - u[i] for i in range(3)]
        cr = [e[1] * w[2] - e[2] * w[1],
              e[2] * w[0] - e[0] * w[2],
              e[0] * w[1] - e[1] * w[0]]
        signs.append(sum(cr[i] * n[i] for i in range(3)))
    if all(s >= -1e-9 for s in signs) or all(s <= 1e-9 for s in signs):
        return abs(d)
    return min(dist_seg(p, a, b), dist_seg(p, b, c), dist_seg(p, c, a))


def point_tri_dist(p, a, b, c) -> float:
    """点到三角形距离（用于体素命中判定）。"""
    ab = [b[i] - a[i] for i in range(3)]
    ac = [c[i] - a[i] for i in range(3)]
    n = [ab[1] * ac[2] - ab[2] * ac[1], ab[2] * ac[0] - ab[0] * ac[2], ab[0] * ac[1] - ab[1] * ac[0]]
    mag = math.sqrt(sum(x * x for x in n))
    if mag < 1e-12:
        return 9e9
    n = [x / mag for x in n]
    d = (p[0] - a[0]) * n[0] + (p[1] - a[1]) * n[1] + (p[2] - a[2]) * n[2]
    return abs(d)


def merge_boxes(grid, res):
    """3D 贪心合并：把签名一致的相邻体素并成长方体（x → y → z 三轮扩展）。

    之前只在 x 方向合并，阀门手轮 2176 个体素碎成 1424 个 elements，进游戏就是
    一堆渣。签名取「该体素命中的方向→(贴图, u, v)」的完整映射，签名一致才能合。
    """
    done: set[tuple[int, int, int]] = set()
    boxes: list[tuple[int, int, int, int, int, int, dict]] = []

    def same(p, sig) -> bool:
        return p in grid and p not in done and grid[p] == sig

    for k in sorted(grid):
        if k in done:
            continue
        ix, iy, iz = k
        sig = grid[k]
        # x 方向
        x1 = ix
        while same((x1 + 1, iy, iz), sig):
            x1 += 1
        # y 方向：整排 x 都同签名才扩
        y1 = iy
        while all(same((x, y1 + 1, iz), sig) for x in range(ix, x1 + 1)):
            y1 += 1
        # z 方向：整片 xy 都同签名才扩
        z1 = iz
        while all(same((x, y, z1 + 1), sig)
                  for x in range(ix, x1 + 1) for y in range(iy, y1 + 1)):
            z1 += 1
        for x in range(ix, x1 + 1):
            for y in range(iy, y1 + 1):
                for z in range(iz, z1 + 1):
                    done.add((x, y, z))
        boxes.append((ix, iy, iz, x1, y1, z1, sig))
    return boxes


def _dir_step(d: str) -> tuple[int, int, int]:
    return {"+x": (1, 0, 0), "-x": (-1, 0, 0), "+y": (0, 1, 0),
            "-y": (0, -1, 0), "+z": (0, 0, 1), "-z": (0, 0, -1)}[d]


def _face_inside(grid, box, d: str) -> bool:
    """该方向的整面是否全被相邻体素挡住（是则属内部面，不用输出）。"""
    x0, y0, z0, x1, y1, z1 = box[:6]
    dx, dy, dz = _dir_step(d)
    if d in ("+x", "-x"):
        nx = (x1 + 1) if d == "+x" else (x0 - 1)
        return all((nx, y, z) in grid for y in range(y0, y1 + 1) for z in range(z0, z1 + 1))
    if d in ("+y", "-y"):
        ny = (y1 + 1) if d == "+y" else (y0 - 1)
        return all((x, ny, z) in grid for x in range(x0, x1 + 1) for z in range(z0, z1 + 1))
    nz = (z1 + 1) if d == "+z" else (z0 - 1)
    return all((x, y, nz) in grid for x in range(x0, x1 + 1) for y in range(y0, y1 + 1))


def build_json(name: str, grid, res: int, off, out_path: Path) -> dict:
    boxes = merge_boxes(grid, res)

    # 每张贴图 → 模型里的键
    tex_keys: dict[str, str] = {}
    textures: dict[str, str] = {}
    for box in boxes:
        for _d, (tp, _u, _v) in box[6].items():
            if tp not in tex_keys:
                ns_rel = tp.split(":", 1)
                key = f"t{len(tex_keys)}"
                tex_keys[tp] = key
                textures[key] = tp

    elements = []
    for x0, y0, z0, x1, y1, z1, faces in boxes:
        # 体素 → 方块单位（0..16），并落在原始 bbox 内
        # 体素索引 → 方块像素坐标（0..16 = 1 格），用 offset 还原原点
        def to_px(v, i):
            return round((v + off[i]) / res * 16, 3)

        fx0, fx1 = to_px(x0, 0), to_px(x1 + 1, 0)
        fy0, fy1 = to_px(y0, 1), to_px(y1 + 1, 1)
        fz0, fz1 = to_px(z0, 2), to_px(z1 + 1, 2)
        el_faces = {}
        dirmap = {
            "-x": "west", "+x": "east", "-y": "up", "+y": "down",
            "-z": "north", "+z": "south",
        }
        for d, (tp, su, sv) in faces.items():
            face = dirmap.get(d)
            if not face:
                continue
            # 内部面（整面被相邻体素挡住）不输出，否则面数会被内部结构撑爆
            if _face_inside(grid, (x0, y0, z0, x1, y1, z1), d):
                continue
            el_faces[face] = {
                "texture": "#" + tex_keys[tp],
                "uv": [round(su, 2), round(sv, 2), round(min(su + 1, 16), 2), round(min(sv + 1, 16), 2)],
            }
        if not el_faces:
            continue
        elements.append({"from": [fx0, fy0, fz0], "to": [fx1, fy1, fz1], "faces": el_faces})

    doc = {"textures": textures, "elements": elements}
    out_path.write_text(json.dumps(doc, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
    return doc


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--obj", default="")
    ap.add_argument("--all", action="store_true")
    ap.add_argument("--res", type=int, default=24)
    ap.add_argument("--lint", action="store_true")
    args = ap.parse_args()

    targets = TARGETS if args.all else [t for t in TARGETS if args.obj and args.obj in t[0]]
    if not targets:
        print("没有匹配的目标，用 --all 或 --obj <名字>", file=sys.stderr)
        return 2

    OUT_MODELS.mkdir(parents=True, exist_ok=True)
    z = zipfile.ZipFile(JAR)
    names = set(z.namelist())

    for rel, name in targets:
        arc = f"assets/create/{rel}"
        if arc not in names:
            print(f"跳过（jar 内无 {rel}）")
            continue
        info = load_model_json(z, names, "create:" + rel.replace("models/", "", 1).removesuffix(".obj"))
        # 直接按 OBJ 反查引用它的模型更稳
        tex_map, flip_v = {}, True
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
                        tex_map, flip_v = got["textures"], got["flip_v"]
                    break
        if not tex_map:
            print(f"跳过 {name}：无贴图映射")
            continue

        verts, uvs, faces = parse_obj(z.read(arc).decode("utf-8", "replace"))
        # OBJ 单位不统一：多数按「1 = 一格」写，个别（mechanical_roller/wheel）按像素写。
        # peak > 4 说明是像素单位，需除以 16 换成格；否则原样（之前这里写反了，
        # 把阀门手轮缩小 16 倍，整个模型只剩 1 个体素）。
        peak = max((abs(c) for v in verts for c in v), default=1.0)
        if peak > 4:
            verts = [tuple(c / 16.0 for c in v) for v in verts]

        grid, off = voxelize(verts, uvs, faces, tex_map, flip_v, args.res)
        out = OUT_MODELS / f"{name}.json"
        doc = build_json(name, grid, args.res, off, out)
        n_el = len(doc["elements"])
        n_f = sum(len(e["faces"]) for e in doc["elements"])
        print(f"{name:38s} 体素 {len(grid):6d} → elements {n_el:5d} / 面 {n_f:5d} / 贴图 {len(doc['textures'])}"
              f"  → {out.relative_to(ROOT)}")

    return 0


if __name__ == "__main__":
    sys.exit(main())
