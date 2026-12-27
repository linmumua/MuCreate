#!/usr/bin/env python3
"""把 Create 的 Neoforge OBJ 模型原样解析成 Blockbench .bbmodel（mesh 几何）。

背景：Create 有 24 个模型走 `neoforge:obj` 加载器，JSON 里没有 elements，
只指向 .obj。CraftEngine 的方块 / 家具只认 JSON 模型，所以这批方块
（粉碎轮 / 水车 / 飞轮 / 烈焰人燃烧室 / 18 色阀门手轮 …）无法直接托管。

本工具只做「解析」，不做任何近似：把 .obj 的顶点、三角面、UV、材质原样
写成 bbmodel 的 mesh 元素，贴图以 base64 内嵌，产出自包含文件，可直接用
Blockbench 打开检查、或后续交给 BetterModel。

坐标约定与 models/ 下另外 30 个齿轮模型一致：方块中心为原点，
即 OBJ 的方块空间 [0,16] 平移 −8，落到 [−8,8]。

用法：
    python tools/obj_to_bbmodel.py              # 生成全部
    python tools/obj_to_bbmodel.py --list       # 只列出待转换的 OBJ
    python tools/obj_to_bbmodel.py --only crushing_wheel
"""

from __future__ import annotations

import argparse
import base64
import json
import re
import struct
import sys
import uuid
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
JAR = ROOT / "upstream" / "create-1.21.1-6.0.10.jar"
RP = ROOT / "craftengine" / "create" / "resourcepack" / "assets" / "create"
OUT = ROOT / "models"

# 需要转换的 OBJ → 输出名（显式列表：三个 item.obj 若按文件名推导会互相覆盖）
# 列车 / 轨道系按既定规则不落地，故不列入。
TARGET_OBJ = [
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

NS = uuid.UUID("6f9c1e2a-4d3b-5a71-9c8e-2b1f0a7d4c33")

# 原版贴图来源（服务端 jar 不含 textures/block）。第一个存在的会被使用。
VANILLA_DIRS: list[Path] = [Path("E:/模型/output")]


def det_uuid(*parts: str) -> str:
    return str(uuid.uuid5(NS, "/".join(parts)))


# ---------------------------------------------------------------- jar 索引
class Jar:
    def __init__(self, path: Path) -> None:
        self.z = zipfile.ZipFile(path)
        self.names = set(self.z.namelist())

    def read(self, name: str) -> bytes:
        return self.z.read(name)

    def json(self, name: str) -> dict:
        return json.loads(self.read(name))


def resolve_model(jar: Jar, ns_path: str, depth: int = 0) -> dict:
    """沿 parent 链合并 textures / flip_v / 发现 .obj 引用。

    返回 {"textures": {...}, "flip_v": bool, "obj": "assets/.../x.obj"}。
    """
    if depth > 12:
        return {"textures": {}, "flip_v": True, "obj": None}
    ns, rest = ns_path.split(":", 1) if ":" in ns_path else ("minecraft", ns_path)
    f = f"assets/{ns}/models/{rest}.json"
    if f not in jar.names:
        return {"textures": {}, "flip_v": True, "obj": None}
    d = jar.json(f)
    out = {"textures": {}, "flip_v": True, "obj": None}
    par = d.get("parent")
    if isinstance(par, str) and not par.startswith("block/"):
        merged = resolve_model(jar, par, depth + 1)
        out["textures"].update(merged["textures"])
        out["obj"] = out["obj"] or merged["obj"]
        out["flip_v"] = merged["flip_v"]
    if isinstance(d.get("textures"), dict):
        out["textures"].update(d["textures"])
    if "flip_v" in d:
        out["flip_v"] = bool(d["flip_v"])
    m = d.get("model")
    if isinstance(m, str) and m.endswith(".obj"):
        # "create:models/block/x/y.obj" → "assets/create/models/block/x/y.obj"
        mns, mpath = m.split(":", 1)
        out["obj"] = f"assets/{mns}/{mpath}"
    return out


# ---------------------------------------------------------------- OBJ 解析
_FACE_RE = re.compile(r"^(-?\d+)(?:/(-?\d*))?(?:/(-?\d+))?$")


class ObjMesh:
    def __init__(self) -> None:
        self.verts: list[tuple[float, float, float]] = []
        self.uvs: list[tuple[float, float]] = []
        # (object_name, material, [(vi, ti), ...])
        self.faces: list[tuple[str, str, list[tuple[int, int | None]]]] = []
        self.objects: list[str] = []
        self.materials: list[str] = []


def parse_obj(text: str) -> ObjMesh:
    mesh = ObjMesh()
    obj_name = "mesh"
    material = ""
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line[0] == "#":
            continue
        head, _, rest = line.partition(" ")
        if head == "v":
            x, y, z = (float(t) for t in rest.split()[:3])
            mesh.verts.append((x, y, z))
        elif head == "vt":
            parts = rest.split()
            u = float(parts[0]) if parts else 0.0
            v = float(parts[1]) if len(parts) > 1 else 0.0
            mesh.uvs.append((u, v))
        elif head == "o" or head == "g":
            name = rest.strip() or "mesh"
            if name not in mesh.objects:
                mesh.objects.append(name)
            obj_name = name
        elif head == "usemtl":
            material = rest.strip()
            if material and material not in mesh.materials:
                mesh.materials.append(material)
        elif head == "f":
            corner: list[tuple[int, int | None]] = []
            for tok in rest.split():
                m = _FACE_RE.match(tok)
                if not m:
                    break
                vi = int(m.group(1))
                ti = int(m.group(2)) if m.group(2) else None
                vi = vi - 1 if vi > 0 else len(mesh.verts) + vi
                if ti is not None:
                    ti = ti - 1 if ti > 0 else len(mesh.uvs) + ti
                corner.append((vi, ti))
            if len(corner) >= 3:
                mesh.faces.append((obj_name, material, corner))
    return mesh


# ---------------------------------------------------------------- 贴图
def png_size(data: bytes) -> tuple[int, int]:
    if data[:8] == b"\x89PNG\r\n\x1a\n":
        w, h = struct.unpack(">II", data[16:24])
        return int(w), int(h)
    return 16, 16


def load_texture(jar: Jar, ns_path: str) -> tuple[str, int, int] | None:
    """create:block/a/b → (data URL, 宽, 高)；找不到返回 None。

    minecraft: 开头的原版贴图不在服务端 jar 里，改从本机原版资源导出目录取
    （见 VANILLA_DIRS，可用 --vanilla 覆盖）。取不到就返回 None，由调用方
    记为「未贴图面」而不是静默编造。
    """
    ns, rest = ns_path.split(":", 1) if ":" in ns_path else ("minecraft", ns_path)
    local = ROOT / "craftengine" / "create" / "resourcepack" / "assets" / ns / "textures" / f"{rest}.png"
    if local.is_file():
        data = local.read_bytes()
    else:
        arc = f"assets/{ns}/textures/{rest}.png"
        if arc in jar.names:
            data = jar.read(arc)
        else:
            data = None
            for base in VANILLA_DIRS:
                p = Path(base) / "assets" / ns / "textures" / f"{rest}.png"
                if p.is_file():
                    data = p.read_bytes()
                    break
            if data is None:
                return None
    w, h = png_size(data)
    return "data:image/png;base64," + base64.b64encode(data).decode("ascii"), w, h


# ---------------------------------------------------------------- 生成 bbmodel
def build_bbmodel(name: str, mesh: ObjMesh, mat_tex: dict[str, dict], flip_v: bool) -> tuple[dict, float]:
    # Create 的 .obj 单位不统一：多数按「1 = 一格」写（0..1），
    # 个别（mechanical_roller/wheel.obj）直接按像素写（0..76）。按最大坐标判。
    peak = max((abs(c) for v in mesh.verts for c in v), default=1.0)
    scale = 1.0 if peak > 4 else 16.0

    # 方块中心为原点（与 models/ 下齿轮模型一致）
    def to_px(v: tuple[float, float, float]) -> list[float]:
        return [round(v[0] * scale - 8, 4), round(v[1] * scale - 8, 4), round(v[2] * scale - 8, 4)]

    tex_index: dict[str, int] = {}
    textures: list[dict] = []
    for mat in mesh.materials or [""]:
        ent = mat_tex.get(mat)
        if not ent:
            continue
        # 同一张贴图被多个材质引用时只存一份
        same = next((i for i, t in enumerate(textures) if t["source"] == ent["source"]), None)
        if same is not None:
            tex_index[mat] = same
            continue
        tex_index[mat] = len(textures)
        textures.append({
            "name": Path(ent["path"]).name,
            "path": "",
            "folder": "",
            "namespace": "",
            "id": str(len(textures)),
            "group": "",
            "width": ent["width"],
            "height": ent["height"],
            "uv_width": ent["width"],
            "uv_height": ent["height"],
            "particle": len(textures) == 0,
            "use_as_default": len(textures) == 0,
            "layers_enabled": False,
            "sync_to_project": "",
            "render_mode": "default",
            "render_sides": "auto",
            "pbr_channel": "color",
            "frame_time": 1,
            "frame_order_type": "loop",
            "frame_order": "",
            "frame_interpolate": False,
            "visible": True,
            "internal": True,
            "saved": False,
            "uuid": det_uuid(name, "tex", str(len(textures))),
            "source": ent["source"],
        })

    # 按 OBJ 对象名分组，每组一个 mesh 元素
    default_tex = next(iter(tex_index.values()), None)
    by_obj: dict[str, list[tuple[str, list[tuple[int, int | None]]]]] = {}
    for obj_name, material, corner in mesh.faces:
        by_obj.setdefault(obj_name, []).append((material, corner))

    elements: list[dict] = []
    for obj_name, faces in by_obj.items():
        vmap: dict[int, str] = {}
        vertices: dict[str, list[float]] = {}
        out_faces: dict[str, dict] = {}
        for fi, (material, corner) in enumerate(faces):
            # 首个 usemtl 之前的面 material 为空，落到第一张有效贴图
            tex = tex_index.get(material, default_tex)
            for vi, _ti in corner:
                if vi not in vmap:
                    key = str(len(vmap))
                    vmap[vi] = key
                    vertices[key] = to_px(mesh.verts[vi])
            keys = [vmap[vi] for vi, _ti in corner]
            uvs: dict[str, list[float]] = {}
            for k, (_vi, ti) in zip(keys, corner):
                if ti is None or ti >= len(mesh.uvs):
                    uvs[k] = [0.0, 0.0]
                    continue
                u, v = mesh.uvs[ti]
                if tex is not None:
                    w = textures[tex]["uv_width"]
                    h = textures[tex]["uv_height"]
                    # Neoforge flip_v：V 轴翻转后再换算成像素
                    vv = (1.0 - v) if flip_v else v
                    uvs[k] = [round(u * w, 4), round(vv * h, 4)]
                else:
                    uvs[k] = [round(u, 4), round(v, 4)]
            tris = [keys] if len(keys) == 3 else [[keys[0], keys[i], keys[i + 1]] for i in range(1, len(keys) - 1)]
            for t_i, tri in enumerate(tris):
                fid = str(len(out_faces))
                out_faces[fid] = {
                    "vertices": tri,
                    "uv": {k: uvs[k] for k in tri},
                    "texture": tex,
                }
        if not out_faces:
            continue
        elements.append({
            "type": "mesh",
            "name": obj_name,
            "uuid": det_uuid(name, "elem", obj_name),
            "origin": [0, 0, 0],
            "vertices": vertices,
            "faces": out_faces,
            "visibility": True,
            "export": True,
        })

    group = {
        "name": name,
        "uuid": det_uuid(name, "group"),
        "origin": [0, 0, 0],
        "color": 0,
        "children": [e["uuid"] for e in elements],
        "isOpen": True,
        "locked": False,
        "visibility": True,
        "export": True,
        "autouv": 0,
    }
    return {
        "meta": {"format_version": "5.0", "model_format": "free", "box_uv": False},
        "name": name,
        "model_identifier": name,
        "visible_box": [1, 1, 0],
        "variable_placeholders": "",
        "variable_placeholder_buttons": [],
        "timeline_setups": [],
        "unhandled_root_fields": {},
        "resolution": {"width": 16, "height": 16},
        "elements": elements,
        "groups": [group],
        "outliner": [group],
        "textures": textures,
        "animations": [],
    }, scale


def _norm(s: str) -> str:
    return re.sub(r"[^a-z0-9]", "", s.lower())


def _match_key(key: str, tex: dict[str, str]) -> str | None:
    """在 textures 里找 key 对应的纹理键，带宽容匹配。

    规则（按优先级取分最高者）：
      1. 归一化后完全相等        —— `casing` ↔ `Casing`
      2. 材质名以纹理键结尾      —— `crushing_wheel_insert` ↔ `insert`
      3. 纹理键以材质名结尾      —— `axis` ↔ `m_axis`（已截前缀）
      4. 忽略复数 s 后的结尾匹配 —— `waterwheel_plank` ↔ `planks`
    """
    k = _norm(key)
    best: tuple[int, str] | None = None
    for cand in tex:
        c = _norm(cand)
        if not c:
            continue
        if k == c:
            score = 4000 + len(c)
        elif k.endswith(c):
            score = 3000 + len(c)
        elif c.endswith(k) and len(k) >= 3:
            score = 2000 + len(k)
        elif c.rstrip("s") and k.endswith(c.rstrip("s")) and len(c.rstrip("s")) >= 3:
            score = 1000 + len(c)
        else:
            continue
        if best is None or score > best[0]:
            best = (score, cand)
    return best[1] if best else None


def _particle_texture(raw_tex: dict) -> str | None:
    """解析 textures.particle（可能是 "#planks" 这类槽位引用）。"""
    seen = set()
    key = "particle"
    while True:
        v = raw_tex.get(key)
        if not isinstance(v, str) or key in seen:
            return None
        if v.startswith("#"):
            seen.add(key)
            key = v[1:]
            continue
        return v


def resolve_materials(jar: Jar, mesh: ObjMesh, resolved: dict) -> tuple[dict[str, dict | None], list[str]]:
    """把 OBJ 的 usemtl 名映射到具体贴图。

    Create 的 .obj 材质名是语义名（`crushing_wheel_insert` / `m_axis` /
    `Casing`），而模型 `textures` 的键是短名（`insert` / `axis` / `casing`），
    匹配规则见 `_match_key`。匹配不到时退到 `textures.particle`（Neoforge 的
    OBJ loader 对未知材质就是这么兜底的），仍取不到才留空并报出来。
    """
    tex = {k: v for k, v in (resolved.get("textures") or {}).items()
           if isinstance(v, str) and not v.startswith("#")}
    fallback_path = _particle_texture(resolved.get("textures") or {})
    out: dict[str, dict | None] = {}
    missing: list[str] = []
    for mat in mesh.materials:
        if not mat:
            continue
        key = mat[2:] if mat.startswith("m_") else mat
        hit_key = _match_key(key, tex) or _match_key(mat, tex)
        path = tex[hit_key] if hit_key else fallback_path
        if path is None:
            out[mat] = None
            missing.append(f"{mat}: 无对应纹理键，且无 particle 兜底（可用键 {sorted(tex)}）")
            continue
        ent = load_texture(jar, path)
        if ent is None:
            out[mat] = None
            missing.append(f"{mat} → {path}: 贴图不在本机资源内（原版贴图，需 --vanilla）")
            continue
        note = "" if hit_key else "（particle 兜底）"
        out[mat] = {"source": ent[0], "width": ent[1], "height": ent[2], "path": path, "note": note}
    return out, missing


def find_obj_model(jar: Jar, obj_arc: str) -> list[str]:
    """反查哪些模型 JSON 引用了这个 OBJ。"""
    hits = []
    for n in sorted(jar.names):
        if not (n.startswith("assets/create/models/") and n.endswith(".json")):
            continue
        try:
            d = jar.json(n)
        except Exception:
            continue
        m = d.get("model")
        if isinstance(m, str) and m.endswith(".obj"):
            mns, mpath = m.split(":", 1)
            if f"assets/{mns}/{mpath}" == obj_arc:
                hits.append(n.removeprefix("assets/create/models/").removesuffix(".json"))
    return hits


def main() -> int:
    global ObJar
    ap = argparse.ArgumentParser()
    ap.add_argument("--list", action="store_true")
    ap.add_argument("--only", default="")
    ap.add_argument("--vanilla", default="", help="原版 assets 目录（内含 assets/minecraft/textures）")
    args = ap.parse_args()

    if args.vanilla:
        VANILLA_DIRS.insert(0, Path(args.vanilla))
    ObJar = Jar(JAR)
    OUT.mkdir(exist_ok=True)

    targets = [t for t in TARGET_OBJ if not args.only or args.only in t[0]]
    if args.list:
        for rel, name in targets:
            print(f"{rel:60s} → {name}")
        return 0

    ok = 0
    failures: list[str] = []
    for rel, name in targets:
        arc = f"assets/create/{rel}"
        if arc not in ObJar.names:
            failures.append(f"{rel}: jar 内不存在")
            continue
        owners = find_obj_model(ObJar, arc)
        if not owners:
            failures.append(f"{rel}: 没有模型引用它")
            continue
        resolved = resolve_model(ObJar, "create:" + owners[0])
        mesh = parse_obj(ObJar.read(arc).decode("utf-8", "replace"))
        mesh.materials = mesh.materials or [""]
        mat_tex, missing = resolve_materials(ObJar, mesh, resolved)
        if not any(mat_tex.values()):
            # usemtl 名（"Material"）与任何纹理键都匹配不上：模型只有一张可用贴图时兜底
            only = next(((k, v) for k, v in (resolved.get("textures") or {}).items()
                         if isinstance(v, str) and not v.startswith("#")), None)
            ent = load_texture(ObJar, only[1]) if only else None
            if ent is None:
                failures.append(f"{rel}: 材质无贴图（{mesh.materials}）")
                continue
            entry = {"source": ent[0], "width": ent[1], "height": ent[2], "path": only[1]}
            mesh.materials = [only[0]]
            mesh.faces = [(o, only[0], c) for o, _m, c in mesh.faces]
            mat_tex = {only[0]: entry}
            missing = []

        doc, scale = build_bbmodel(name, mesh, mat_tex, bool(resolved.get("flip_v", True)))
        path = OUT / f"{name}.bbmodel"
        path.write_text(json.dumps(doc, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
        nf = sum(len(e["faces"]) for e in doc["elements"])
        nv = sum(len(e["vertices"]) for e in doc["elements"])
        unit = "格" if scale == 16.0 else "像素"
        print(f"{path.name:42s} 单位={unit} 元素 {len(doc['elements'])} / 面 {nf} / 顶点 {nv} / 贴图 {len(doc['textures'])}  引用模型 {owners[0]}")
        for m in missing:
            print(f"    ! 未贴图面：{m}")
        ok += 1

    print(f"\n生成 {ok} 个，失败 {len(failures)}")
    for f in failures:
        print("  -", f)
    return 0 if not failures else 1


if __name__ == "__main__":
    sys.exit(main())
