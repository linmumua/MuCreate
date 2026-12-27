#!/usr/bin/env python3
"""生成第 1 批动力部件的 BetterModel 转动件模型（只含转动部分，外壳由 CE 家具负责）。

骨骼结构与齿轮 / 手摇曲柄一致：

```
create_<id>_root   （朝向层，clip 里固定 rotation）
└── create_<id>_spin（自转层，绕自身 Y 轴 2 秒 0→360）
    └── 所有元素
```

* 双向部件：几何自转轴沿 Y、穿过原点；3 个 clip（spin / spin_x / spin_z），
  root 旋转与 merge_gear_axes.CLIPS 一致。
* 单向部件：几何自转轴沿 Y，**背面（接轴端）朝 -Y，工作面朝 +Y**；6 个 clip，
  root 旋转与 gen_hand_crank.CLIPS 一致。

## 上游几何的默认朝向（Create 渲染器把 partial 按 facing 旋转）

上游 partial 的默认朝向是「工作方向 = +Z（南）」：
* shaft_half：轴从中心伸到 z=16，即伸向 facing 方向。动力输出端 / 接轴端在 +Z。
* encased_fan/propeller、mechanical_drill/head：工作面在 +Z，接轴端在 -Z。
* mechanical_mixer/head：自转轴沿 Y，搅拌头在 -Y（向下伸进盆里），接 pole 的一端在 +Y。
* millstone/inner：自转轴沿 Y，轴从 y=0 进入，接轴端在 -Y。

把它们摆成契约姿态用到的刚体变换（Java 坐标，绕 (8,8,8)）：
* STAND  (x,y,z)->(x,-z,y)：+Z → -Y（shaft_half 的接轴端朝下）
* TIP    (x,y,z)->(x, z,-y)：+Z → +Y（扇叶 / 钻头工作面朝上，接轴端 -Z → -Y）
* FLIP   (x,y,z)->(x,-y,-z)：绕 X 180°（搅拌头朝上，接 pole 端朝下）
* IDENT  不变

元素级 rotation（±22.5/45°）随变换一起改 axis / angle / origin；面名与面贴图旋转
按 MC 的面 UV 基向量逐面推导（见 remap_face），不是查表。

用法：
    python tools/gen_kinetic_parts.py --dry-run
    python tools/gen_kinetic_parts.py
    python tools/gen_kinetic_parts.py --only clutch,encased_fan
"""

from __future__ import annotations

import argparse
import json
import shutil
import sys
import uuid
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(Path(__file__).resolve().parent))

from java_model_to_bbmodel import _missing_png, data_uri, find_png, png_size, resolve_slot  # noqa: E402

JAR = ROOT / "upstream" / "create-1.21.1-6.0.10.jar"
TEX_DIR = ROOT / "craftengine" / "create" / "resourcepack" / "assets" / "create" / "textures" / "block"
MODELS = ROOT / "models"
BACKUP = ROOT / "build" / "models-kinetic-backup"
NS = uuid.UUID("6f9c1e2a-4d3b-5a71-9c8e-2b1f0a7d4c33")

FACES = ("north", "south", "east", "west", "up", "down")

# 与 merge_gear_axes.CLIPS 完全一致
CLIPS_BI = {
    "spin": (0.0, 0.0, 0.0),
    "spin_x": (0.0, 0.0, 90.0),
    "spin_z": (90.0, 0.0, 0.0),
}
# 与 gen_hand_crank.CLIPS 完全一致
CLIPS_UNI = {
    "spin": (0.0, 0.0, 0.0),
    "spin_up": (180.0, 0.0, 0.0),
    "spin_x": (0.0, 0.0, 90.0),
    "spin_neg_x": (0.0, 0.0, -90.0),
    "spin_z": (90.0, 0.0, 0.0),
    "spin_neg_z": (-90.0, 0.0, 0.0),
}

# 3x3 整数矩阵（行优先），作用于以 (8,8,8) 为中心的 Java 坐标
IDENT = ((1, 0, 0), (0, 1, 0), (0, 0, 1))
STAND = ((1, 0, 0), (0, 0, -1), (0, 1, 0))   # +Z -> -Y
TIP = ((1, 0, 0), (0, 0, 1), (0, -1, 0))     # +Z -> +Y
FLIP = ((1, 0, 0), (0, -1, 0), (0, 0, -1))   # 绕 X 180°
# shaft_half 的另一半：先 STAND（朝 -Y）再 FLIP → 朝 +Y
STAND_UP = ((1, 0, 0), (0, 0, 1), (0, -1, 0))  # +Z -> +Y（与 TIP 相同矩阵，语义不同）

# ceId -> (类型, [(上游模型引用, 变换), ...])
PARTS: dict[str, tuple[str, list[tuple[str, tuple]]]] = {
    "encased_chain_drive": ("bi", [("create:block/shaft", IDENT)]),
    "adjustable_chain_gearshift": ("bi", [("create:block/shaft", IDENT)]),
    "clutch": ("bi", [("create:block/shaft_half", STAND), ("create:block/shaft_half", STAND_UP)]),
    "gearshift": ("bi", [("create:block/shaft_half", STAND), ("create:block/shaft_half", STAND_UP)]),
    "mechanical_press": ("bi", [("create:block/shaft", IDENT)]),
    "creative_motor": ("uni", [("create:block/shaft_half", STAND)]),
    # 上游 EncasedFanRenderer 用**同一个朝向**画 shaft_half(z 8..16，接轴端) 与扇叶
    # (Shaft z 1.2..8 + 只有 north 面的 Fan)，所以两者必须用同一个变换 STAND：
    # 接轴端 +Z → -Y，扇叶 north 面法线 -Z → +Y（工作面朝上）。
    "encased_fan": ("uni", [("create:block/shaft_half", STAND), ("create:block/encased_fan/propeller", STAND)]),
    "mechanical_drill": ("uni", [("create:block/mechanical_drill/head", TIP)]),
    "mechanical_saw": ("uni", [("create:block/shaft_half", STAND)]),
    "mechanical_mixer": ("uni", [("create:block/mechanical_mixer/head", FLIP)]),
    "millstone": ("uni", [("create:block/millstone/inner", IDENT)]),

    # ---------------- 第 2 批 ----------------
    # 依据上游 6.0.10 渲染器（类名见各行）；与 batch2 部件表不一致处已注明
    # SplitShaftRenderer：两根 shaft_half
    "sequenced_gearshift": ("bi", [("create:block/shaft_half", STAND), ("create:block/shaft_half", STAND_UP)]),
    # SpeedControllerRenderer：KINETIC_BLOCK 默认 shaft（bracket 不转）
    "rotation_speed_controller": ("bi", [("create:block/shaft", IDENT)]),
    # speedometer / stressometer：第 3 批起改由 build_gauge 生成（轴 + 表头 + 指针），见 GAUGES
    # 龙门轴整块随轴自转（上游以方块模型本身渲染），取 single 形态
    "gantry_shaft": ("bi", [("create:block/gantry_shaft/block_single", IDENT)]),
    "metal_girder_encased_shaft": ("bi", [("create:block/shaft", IDENT)]),
    # PumpRenderer：MECHANICAL_PUMP_COG，默认轴沿 Z → 转到 Y（齿轮两侧对称，用 STAND）
    "mechanical_pump": ("bi", [("create:block/mechanical_pump/cog", STAND)]),
    # MechanicalPistonRenderer：只画 shaft；活塞杆/头伸缩本批不做
    "mechanical_piston": ("bi", [("create:block/shaft", IDENT)]),
    "sticky_mechanical_piston": ("bi", [("create:block/shaft", IDENT)]),
    # AbstractPulleyRenderer：shaft + 绳卷（绳卷是 UV 滚动、不绕轴转，且属于收放，本批不做）
    "rope_pulley": ("bi", [("create:block/shaft", IDENT)]),
    "hose_pulley": ("bi", [("create:block/shaft", IDENT)]),
    "elevator_pulley": ("bi", [("create:block/shaft", IDENT)]),
    # 转盘：上游整块 turntable 模型随轴转（Axis 从 y=0 进入，顶盘在上），背面本来就是 -Y
    "turntable": ("uni", [("create:block/turntable", IDENT)]),
    # BearingRenderer：shaft_half 朝 facing 反方向（接轴端 -Y）+ 顶板（facing=UP 时在 y12..16）。
    # 上游顶板只在装配结构后随结构转；本批无结构体 → 顶板挂 root 层（随朝向、不自转），只有 shaft_half 转。
    "mechanical_bearing": ("uni", [("create:block/shaft_half", STAND), ("create:block/bearing/top", IDENT, "static")]),
    "clockwork_bearing": ("uni", [("create:block/shaft_half", STAND), ("create:block/bearing/top", IDENT, "static")]),
    "windmill_bearing": ("uni", [("create:block/shaft_half", STAND), ("create:block/bearing/top_wooden", IDENT, "static")]),
    # DeployerRenderer：上游画的是整根 SHAFT（轴垂直于 facing），不是表里写的 shaft_half
    "deployer": ("uni", [("create:block/shaft", IDENT)]),
    # MechanicalCrafterRenderer：SHAFTLESS_COGWHEEL，轴沿 facing，自身已沿 Y
    "mechanical_crafter": ("uni", [("create:block/cogwheel_shaftless", IDENT)]),
    # 弹射器：上游走 KineticBlockEntityRenderer 默认整根 shaft（水平轴），不是底部 shaft_half
    "weighted_ejector": ("uni", [("create:block/shaft", IDENT)]),
}
# 已有的 OBJ 静态模型：几何沿 Y 且居中，只套骨骼 + clip
MESH_PARTS = ["flywheel", "crushing_wheel", "water_wheel", "large_water_wheel"]


def det_uuid(*parts: str) -> str:
    return str(uuid.uuid5(NS, "/".join(parts)))


# ------------------------------------------------------------------ 线性代数
def mv(m, v):
    return [sum(m[r][c] * v[c] for c in range(3)) for r in range(3)]


AXIS_VEC = {"x": (1, 0, 0), "y": (0, 1, 0), "z": (0, 0, 1)}
NORMAL = {"north": (0, 0, -1), "south": (0, 0, 1), "east": (1, 0, 0),
          "west": (-1, 0, 0), "up": (0, 1, 0), "down": (0, -1, 0)}
# MC 面 UV 基向量（rotation=0 时）：u 增长方向、v 增长方向（v 向下）
FACE_UV = {
    "north": ((-1, 0, 0), (0, -1, 0)),
    "south": ((1, 0, 0), (0, -1, 0)),
    "east": ((0, 0, -1), (0, -1, 0)),
    "west": ((0, 0, 1), (0, -1, 0)),
    "up": ((1, 0, 0), (0, 0, 1)),
    "down": ((1, 0, 0), (0, 0, -1)),
}


def tex_axes(face: str, rot: int):
    """面贴图在世界中的 (右, 下) 方向。rotation 为顺时针 0/90/180/270。"""
    u, v = FACE_UV[face]
    neg = lambda a: tuple(-x for x in a)  # noqa: E731
    seq = [u, v, neg(u), neg(v)]  # 右 → 下 → 左 → 上（顺时针一格）
    k = (rot // 90) % 4
    # 顺时针转 k 格：贴图「右」落到 seq[k]，「下」落到 seq[k+1]
    return seq[k], seq[(k + 1) % 4]


def remap_face(m, face: str, rot: int) -> tuple[str, int]:
    n = tuple(mv(m, NORMAL[face]))
    target = next(f for f, v in NORMAL.items() if v == n)
    r, d = tex_axes(face, rot)
    r2, d2 = tuple(mv(m, r)), tuple(mv(m, d))
    for k in (0, 90, 180, 270):
        if tex_axes(target, k) == (r2, d2):
            return target, k
    raise RuntimeError(f"面 {face} 旋转 {rot} 无法映射（矩阵非刚体？）")


def transform_element(el: dict, m) -> dict:
    """把 Java 元素（0..16）按 m 绕 (8,8,8) 刚体变换；面与元素级 rotation 同步变换。"""
    def tp(p):
        q = mv(m, [float(p[i]) - 8.0 for i in range(3)])
        return [q[i] + 8.0 for i in range(3)]

    fr, to = tp(el.get("from") or [0, 0, 0]), tp(el.get("to") or [16, 16, 16])
    out = dict(el)
    out["from"] = [min(fr[i], to[i]) for i in range(3)]
    out["to"] = [max(fr[i], to[i]) for i in range(3)]
    faces = {}
    for name, f in (el.get("faces") or {}).items():
        target, rot = remap_face(m, name, int(f.get("rotation", 0)) % 360)
        nf = dict(f)
        nf["rotation"] = rot
        faces[target] = nf
    out["faces"] = faces
    r = el.get("rotation")
    if isinstance(r, dict) and float(r.get("angle", 0)) != 0.0:
        a = mv(m, AXIS_VEC[r.get("axis", "y")])
        axis = "xyz"[next(i for i in range(3) if a[i] != 0)]
        sign = sum(a)
        out["rotation"] = {**r, "axis": axis, "angle": float(r["angle"]) * sign,
                           "origin": tp(r.get("origin") or [8, 8, 8])}
    else:
        # angle=0 的 rotation 只是编辑器残留，去掉不影响几何
        out.pop("rotation", None)
    return out


# ------------------------------------------------------------------ 读上游
def load_model(z: zipfile.ZipFile, ref: str) -> dict:
    """读模型；自身没有 elements 的薄模型（如 bearing/top_wooden）沿 parent 取几何，
    子层 textures 覆盖父层同名槽位。"""
    ns, rest = ref.split(":", 1)
    d = json.loads(z.read(f"assets/{ns}/models/{rest}.json"))
    parent = d.get("parent")
    if not d.get("elements") and isinstance(parent, str) and parent.startswith("create:"):
        p = load_model(z, parent)
        d = {**p, **d, "elements": p.get("elements") or [],
             "textures": {**(p.get("textures") or {}), **(d.get("textures") or {})},
             "texture_size": d.get("texture_size") or p.get("texture_size")}
    return d


def tex_entry(name: str, idx: int, png_name: str, uri: str, w: int, h: int, uvw: int, uvh: int) -> dict:
    return {
        "name": png_name, "path": "", "folder": "", "namespace": "", "id": str(idx), "group": "",
        "width": w, "height": h, "uv_width": uvw, "uv_height": uvh,
        "particle": idx == 0, "use_as_default": idx == 0, "layers_enabled": False,
        "sync_to_project": "", "render_mode": "default", "render_sides": "auto",
        "pbr_channel": "color", "frame_time": 1, "frame_order_type": "loop", "frame_order": "",
        "frame_interpolate": False, "visible": True, "internal": True, "saved": False,
        "uuid": det_uuid(name, "tex", str(idx)), "source": uri,
    }


def build_cubes(name: str, z: zipfile.ZipFile, sources: list[tuple[str, tuple]], missing: list[str]):
    """合并多个上游模型 → (bbmodel 元素列表, 贴图列表, 分辨率)。"""
    tex_list: list[dict] = []
    key_to_index: dict[tuple, int] = {}
    out_els: list[dict] = []
    # 原版方块模型的 uv 恒为 16 空间（0..16 铺满整张贴图），与 texture_size 无关。
    # 上游 Create 的 texture_size 只声明主贴图像素（常为 32），其 uv 仍写在 16 空间
    # （实测 cogwheel / large_cogwheel / millstone 全部模型 max(uv) = 16），所以这里
    # 不能拿 texture_size 当 uv 缩放因子，否则 32 分辨率的模型会把 16 空间的 uv 缩半。
    resolution = [16, 16]
    for si, src in enumerate(sources):
        ref, m = src[0], src[1]
        static = len(src) > 2 and src[2] == "static"
        d = load_model(z, ref)
        traw = d.get("textures") or {}
        tsize = d.get("texture_size") or [16, 16]
        slot_idx: dict[str, int] = {}
        for slot in traw:
            if slot == "particle":
                continue
            val = resolve_slot(traw, slot)
            if not val:
                continue
            ns, rest = val.split(":", 1)
            key = val  # uv 空间统一为 16，同一张图只需一条贴图条目
            if key in key_to_index:
                slot_idx[slot] = key_to_index[key]
                continue
            png = find_png(ns, rest, TEX_DIR)
            if png is None:
                uri, w, h = _missing_png()
                if val not in missing:
                    missing.append(val)
            else:
                uri = data_uri(png)
                w, h = png_size(png) or (tsize[0], tsize[1])
            idx = len(tex_list)
            tex_list.append(tex_entry(name, idx, f"{rest.split('/')[-1]}.png", uri, w, h, 16, 16))
            key_to_index[key] = idx
            slot_idx[slot] = idx

        for ei, raw in enumerate(d.get("elements") or []):
            el = transform_element(raw, m)
            faces: dict[str, dict] = {}
            for fname in FACES:
                f = (el.get("faces") or {}).get(fname)
                if not isinstance(f, dict):
                    continue
                tex = f.get("texture")
                if not isinstance(tex, str) or not tex.startswith("#") or tex[1:] not in slot_idx:
                    continue
                uv = f.get("uv")
                if not isinstance(uv, list) or len(uv) != 4:
                    uv = [0.0, 0.0, 16.0, 16.0]
                # uv 原样保留：上游本来就写在 16 空间，不做任何缩放
                uv = [float(v) for v in uv]
                faces[fname] = {"uv": uv, "texture": slot_idx[tex[1:]], "rotation": float(f.get("rotation", 0))}
            if not faces:
                continue
            # BetterModel 3.6.0 的 ModelFace 要求 6 个方向都存在（读 north 等字段时不判空，
            # 缺一个整个 /bettermodel reload 失败）。缺面写成 texture=null：ModelUV.hasTexture()
            # 为 false → toJson 返回 null → 客户端不画这个面，也不会像"uv 收成一点"那样产生破洞。
            for fname in FACES:
                faces.setdefault(fname, {"uv": [0.0, 0.0, 0.0, 0.0], "texture": None})
            # 缺面保持缺面：BetterModel 的 ModelFace.toJson 对每个方向都做 null 判断，
            # 缺的方向连 key 都不写（客户端就不画这个面），与原版一致。早先这里给缺面
            # 补一个"uv 收成一点"的占位面，那个点若落在贴图透明处就会渲染成破洞
            # （encased_fan 扇叶 5 面 / mechanical_mixer 搅拌叶 8 面 就是这么来的）。
            cube = {
                "name": el.get("name") or f"part_{si}_{ei}",
                "box_uv": False, "render_order": "default", "locked": False,
                "allow_mirror_modeling": True,
                "from": [el["from"][i] - 8.0 for i in range(3)],
                "to": [el["to"][i] - 8.0 for i in range(3)],
                "autouv": 0, "color": 0, "origin": [0.0, 0.0, 0.0],
                "faces": faces, "type": "cube",
                "uuid": det_uuid(name, "elem", str(si), str(ei)),
                "visibility": True, "export": True,
            }
            r = el.get("rotation")
            if isinstance(r, dict):
                cube["origin"] = [float(r["origin"][i]) - 8.0 for i in range(3)]
                ang = float(r["angle"])
                cube["rotation"] = [ang if r["axis"] == ax else 0.0 for ax in "xyz"]
                cube["rescale"] = bool(r.get("rescale", False))
            if static:
                cube["_static"] = True  # wrap() 挂到 root 层，不随 spin 转
            cube["_src"] = si  # build_gauge 按来源分骨骼；wrap/build_gauge 会删掉
            out_els.append(cube)
    # 全部贴图的 uv 空间统一为 16（与 uv 数值一致）；resolution 同步为 16×16
    for t in tex_list:
        t["uv_width"], t["uv_height"] = resolution[0], resolution[1]
    return out_els, tex_list, {"width": resolution[0], "height": resolution[1]}


# ------------------------------------------------------------------ 骨骼 + clip
def wrap(name: str, elements: list[dict], textures: list[dict], resolution: dict, clips: dict) -> dict:
    # 带 _static 标记的元素直接挂在 root 下：随朝向放置但不自转
    static_ids: list[str] = []
    root_uuid = det_uuid(name, "root")
    spin_uuid = det_uuid(name, "spin")
    el_ids: list[str] = []
    for e in elements:
        e.pop("_src", None)
        (static_ids if e.pop("_static", False) else el_ids).append(e["uuid"])
    bone = lambda n, u, ch: {  # noqa: E731
        "name": n, "uuid": u, "origin": [0, 0, 0], "rotation": [0, 0, 0], "color": 0,
        "children": ch, "isOpen": True, "locked": False, "visibility": True, "export": True, "autouv": 0,
    }

    def kf(clip, tag, t, x, y, zz):
        return {"channel": "rotation", "uuid": det_uuid(name, "clip", clip, tag), "time": t,
                "color": -1, "interpolation": "linear",
                "data_points": [{"x": str(x), "y": str(y), "z": str(zz)}]}

    anims = []
    for clip, rr in clips.items():
        anims.append({
            "name": clip, "uuid": det_uuid(name, "clip", clip), "group_name": name,
            "loop": "loop", "length": 2.0, "snapping": 24, "override": False,
            "anim_time_update": "", "blend_weight": "", "start_delay": "", "loop_delay": "",
            "animators": {
                root_uuid: {"name": f"{name}_root", "type": "bone", "rotation_global": False,
                            "quaternion_interpolation": False,
                            "keyframes": [kf(clip, "r0", 0.0, *rr), kf(clip, "r1", 2.0, *rr)]},
                spin_uuid: {"name": f"{name}_spin", "type": "bone", "rotation_global": False,
                            "quaternion_interpolation": False,
                            "keyframes": [kf(clip, "s0", 0.0, "0", "0.0", "0"),
                                          kf(clip, "s1", 2.0, "0", "360.0", "0")]},
            },
        })
    return {
        "meta": {"format_version": "5.0", "model_format": "free", "box_uv": False},
        "name": name, "model_identifier": name, "visible_box": [1, 1, 0],
        "variable_placeholders": "", "variable_placeholder_buttons": [], "timeline_setups": [],
        "unhandled_root_fields": {}, "resolution": resolution,
        "elements": elements,
        "groups": [bone(f"{name}_root", root_uuid, [spin_uuid] + static_ids), bone(f"{name}_spin", spin_uuid, el_ids)],
        "outliner": [{"uuid": root_uuid, "isOpen": True,
                      "children": [{"uuid": spin_uuid, "isOpen": True, "children": el_ids}] + static_ids}],
        "textures": textures, "animations": anims,
    }


# ------------------------------------------------------------------ 第 4 批：收放 / 伸缩动件
#
# ## 为什么这三类件不能只有自转
#
# 45 个传动件的动件都是"绕单轴自转"，只有 `<id>_spin` 一层骨骼就够。但**滑轮与活塞的动件
# 是沿轴平移**，Create 上游也是这么画的：
#   * `AbstractPulleyRenderer` 画 轴 + 绳卷 + **一段随收放长度变化的绳**（绳卷靠 UV 滚动，
#     真正"看得见在动"的是绳的长度）；
#   * `MechanicalPistonRenderer` 只画轴，活塞杆与头由 `PistonExtensionPoleBlock` / `head`
#     两部分随 `LinearActuatorBlockEntity.offset` 平移（见 `LinearActuatorBlockEntity.tick`：
#     `offset += getMovementSpeed()`）。
# 本项目此前只生成了那根轴（见 `PARTS` 里 mechanical_piston / *_pulley 的注释），
# 于是这些方块"只有半根轴在转"，缺的正是这段平移。
#
# ## 为什么用离散档位而不是连续位移
#
# BetterModel 的 `position` 关键帧本身是连续的，但**插件只能按 clip 名切档**
# （与表盘指针同一套：`TrackerRegistry.applyGaugeNow` 先 `stopAnimation` 旧档再 `animate` 新档，
# 见 `GaugeDial`）。所以这里把位移量化成 N 段，每段一个 clip，播放侧按档位切换。
# 档位数是平滑度与 clip 数量的折中，见各条目的 `levels` 注释。
#
# ## 关键设计：0 档必须"什么也看不见"
#
# 5 个模型的 0 档几何全部**收在外壳内部**（滑轮收在轴里、活塞杆收在机壳里），
# 因此**没有任何 driver 接线时模型外观与改动前完全一致** —— 这条是硬要求：
# 本批只加骨骼与 clip，接线在插件侧（`state/`），模型不能因为"还没人驱动"就先把方块画错。
#
# ## 骨骼位置：绳不进 `_root`，杆必须进
#
# `_root` 在 `spin_x` / `spin_z` 里带 ±90° 朝向旋转（见 `merge_gear_axes.CLIPS`）。
#   * **绳**永远朝世界 -Y 下垂，与滑轮朝哪个轴**无关** → 必须挂在 `_root` 之外（顶层骨骼），
#     否则横放滑轮时绳子会被甩到侧面。这是本批唯一没有挂进 `_root` 的动件骨骼。
#   * **活塞杆**必须跟着轴 → 挂在 `_root` 下，`root` 一转身杆就沿轴伸出。
# 两者都不叫 `*_spin*`，所以 `SpinBones.resolve`（找 `<modelId>_spin`）与两个 clip 契约测试
# （`SpinClipContractTest` / `DriveClipContractTest` 只遍历 `spin*` clip）都不受影响。
#
# ## clip 只碰动件骨骼
#
# `rope_*` / `rod_*` 里**只有动件骨骼的 position 关键帧**，不含 root / spin：
# 自转与朝向仍然由 `spin` / `drive` 那套负责，两套 clip 在同一个 tracker 上并行
# （BetterModel 按骨骼取最高优先级，与指针 clip 的 `GAUGE_PRIORITY` 同一机制）。
ACTUATORS: dict[str, dict] = {
    # ---------------- 绳索 / 软管 / 电梯滑轮：绳向下垂 ----------------
    #
    # 几何：一根 2×2 的竖绳，静止时整根埋在 `_spin` 的轴里（轴是 4×4，绳 2×2 严格在内，
    # 不会共面 z-fighting），0 档完全不可见。
    # 位移向下 `-k` 个单位（1 单位 = 1/16 方块），k = 0..14 即最多垂下 14/16 = 0.875 方块；
    # 绳长 16 个单位，下移 14 后顶端仍在轴内（轴 y∈[-8,8]，绳顶 8-14 = -6 > -8），
    # 所以永远"从轴底伸出来"，不会与轴脱开。
    #
    # 15 档（0..14）的理由：单档 1 单位 = 1 px，是贴图分辨率下的最小可辨位移；
    # 再细分看不见差别，档位数会翻倍（每个模型 15 个 clip）。
    "rope_pulley": {
        "bone": "rope", "under_root": False, "levels": 15, "step": -1.0,
        "tex_side": "create:block/pulley_rope",
        "cubes": [{"name": "Rope", "from": [-1.0, -8.0, -1.0], "to": [1.0, 8.0, 1.0], "uv": 4}],
    },
    # 软管滑轮：Create 用的是更粗的 hose 贴图；本地资源包里没有 `create:block/hose`，
    # 用同款的 `hose_pulley_coil`（软管本体用的就是这张盘的近似色）代替，宽度仍取 2。
    "hose_pulley": {
        "bone": "rope", "under_root": False, "levels": 15, "step": -1.0,
        "tex_side": "create:block/hose_pulley_coil",
        "cubes": [{"name": "Hose", "from": [-1.0, -8.0, -1.0], "to": [1.0, 8.0, 1.0], "uv": 4}],
    },
    # 电梯滑轮：上游是两条皮带（`elevator_pulley_belt`），本地资源包同样没有，
    # 用 `elevator_pulley_coil`；两条 1 宽的带子分居轴心两侧，都不超出轴的 4×4。
    "elevator_pulley": {
        "bone": "rope", "under_root": False, "levels": 15, "step": -1.0,
        "tex_side": "create:block/elevator_pulley_coil",
        "cubes": [
            {"name": "BeltL", "from": [-1.0, -8.0, -2.0], "to": [1.0, 8.0, -1.0], "uv": 4},
            {"name": "BeltR", "from": [-1.0, -8.0, 1.0], "to": [1.0, 8.0, 2.0], "uv": 4},
        ],
    },
    # ---------------- 动力活塞 / 粘性动力活塞：活塞杆沿轴伸出 ----------------
    #
    # 几何（模型空间，方块 = -8..8）：
    #   杆 4×4  y∈[-6, 3.9]   静止时整根在机壳内芯（内芯 x/z∈[-6,6]、y∈[-6,4]）里
    #   头 15×4×15 y∈[3.9, 7.9] 静止时在顶板（y∈[4,8]）里；头 15 宽而不是 16，
    #                         是为了不与外壳的 ±8 外表面共面（共面会 z-fighting）
    # 位移向上 +k×1.5 单位，k = 0..8 即最多伸出 12 单位 = 0.75 方块。
    # 0 档时头刚好藏在顶板里（头顶 7.9 < 8），外观看不到任何东西。
    #
    # 9 档的理由：Create 的活塞是**二态**（有转速就伸出、没转速就收回，见
    # `LinearActuatorBlockEntity.tick` 里 `running` / `assemble` / `tryDisassemble` 的分支），
    # 不需要像绳那样细的中间档；9 档（每档 1.5 px）已足够让伸出过程看起来是连续推进。
    "mechanical_piston": {
        "bone": "rod", "under_root": True, "levels": 9, "step": 1.5,
        "tex_side": "create:block/piston_inner", "tex_cap": "create:block/piston_bottom",
        "cubes": [
            {"name": "Rod", "from": [-2.0, -6.0, -2.0], "to": [2.0, 3.9, 2.0], "uv": 4},
            {"name": "PistonHead", "from": [-7.5, 3.9, -7.5], "to": [7.5, 7.9, 7.5],
             "uv": 16, "head": True},
        ],
    },
    "sticky_mechanical_piston": {
        "bone": "rod", "under_root": True, "levels": 9, "step": 1.5,
        "tex_side": "create:block/piston_inner", "tex_cap": "create:block/piston_bottom",
        "cubes": [
            {"name": "Rod", "from": [-2.0, -6.0, -2.0], "to": [2.0, 3.9, 2.0], "uv": 4},
            {"name": "PistonHead", "from": [-7.5, 3.9, -7.5], "to": [7.5, 7.9, 7.5],
             "uv": 16, "head": True},
        ],
    },
}


def _texture_slot(name: str, tex_list: list[dict], ref: str, missing: list[str]) -> int:
    """把 `create:block/xxx` 解析成贴图槽位；同一张图（按 name 认）复用已有槽位。"""
    png_name = ref.split("/")[-1]
    for i, t in enumerate(tex_list):
        if t["name"] == f"{png_name}.png":
            return i
    ns, rest = ref.split(":", 1)
    png = find_png(ns, rest, TEX_DIR)
    if png is None:
        uri, w, h = _missing_png()
        if ref not in missing:
            missing.append(ref)
    else:
        uri = data_uri(png)
        w, h = png_size(png) or (16, 16)
    idx = len(tex_list)
    tex_list.append(tex_entry(name, idx, f"{png_name}.png", uri, w, h, 16, 16))
    return idx


def build_actuator(name: str, doc: dict, spec: dict, missing: list[str]) -> None:
    """给一个已 `wrap()` 好的模型补上动件骨骼、几何与档位 clip（就地修改 [doc]）。

    骨骼约定见 [ACTUATORS] 的说明。元素只挂在动件骨骼下，不进 `_spin`。
    """
    bone_key = spec["bone"]
    bone_name = f"{name}_{bone_key}"
    bone_uuid = det_uuid(name, bone_key)
    levels = spec["levels"]
    step = float(spec["step"])
    tex_list = doc["textures"]
    side = _texture_slot(name, tex_list, spec["tex_side"], missing)
    cap = _texture_slot(name, tex_list, spec["tex_cap"], missing) if spec.get("tex_cap") else None

    def faces(u: float, capped: bool) -> dict:
        """一个立方体的 6 面。

        `u` 是 uv 取样宽度：绳 / 杆取 4（贴图里 4 px 宽的一条竖条），活塞头取 16（铺满）。
        侧面统一用 [spec.tex_side]；`capped` 为真时上下两面换 [spec.tex_cap]
        （活塞头的金属端面，与侧面区分开才看得出"伸出来的是个头"）。
        """
        up_tex = cap if (capped and cap is not None) else side
        return {
            "north": {"uv": [0.0, 0.0, u, 16.0], "texture": side, "rotation": 0.0},
            "south": {"uv": [0.0, 0.0, u, 16.0], "texture": side, "rotation": 0.0},
            "east": {"uv": [0.0, 0.0, u, 16.0], "texture": side, "rotation": 0.0},
            "west": {"uv": [0.0, 0.0, u, 16.0], "texture": side, "rotation": 0.0},
            "up": {"uv": [0.0, 0.0, u, u], "texture": up_tex, "rotation": 0.0},
            "down": {"uv": [0.0, 0.0, u, u], "texture": up_tex, "rotation": 0.0},
        }

    cube_ids: list[str] = []
    for c in spec["cubes"]:
        uid = det_uuid(name, "act", bone_key, c["name"])
        cube_ids.append(uid)
        doc["elements"].append({
            "name": c["name"],
            "box_uv": False, "render_order": "default", "locked": False,
            "allow_mirror_modeling": True,
            "from": [float(v) for v in c["from"]],
            "to": [float(v) for v in c["to"]],
            "autouv": 0, "color": 0, "origin": [0.0, 0.0, 0.0],
            "faces": faces(float(c["uv"]), bool(c.get("head"))),
            "type": "cube", "uuid": uid, "visibility": True, "export": True,
        })

    doc["groups"].append({
        "name": bone_name, "uuid": bone_uuid, "origin": [0.0, 0.0, 0.0], "rotation": [0, 0, 0],
        "color": 0, "children": cube_ids, "isOpen": True, "locked": False,
        "visibility": True, "export": True, "autouv": 0,
    })
    bone_outliner = {"uuid": bone_uuid, "isOpen": True, "children": cube_ids}
    if spec["under_root"]:
        root_uuid = det_uuid(name, "root")
        next(g for g in doc["groups"] if g["uuid"] == root_uuid)["children"].append(bone_uuid)
        doc["outliner"][0]["children"].append(bone_outliner)
    else:
        doc["outliner"].append(bone_outliner)

    # 档位 clip：`loop: hold` + 单帧（t=0.25s），与表盘指针 clip 完全同构
    # （播放侧 HOLD_ON_LAST，换档靠 stop 旧档 + animate 新档）。
    for k in range(levels):
        clip = f"{bone_key}_{k}"
        doc["animations"].append({
            "name": clip, "uuid": det_uuid(name, "clip", clip), "group_name": name,
            "loop": "hold", "length": 0.25, "snapping": 24, "override": False,
            "anim_time_update": "", "blend_weight": "", "start_delay": "", "loop_delay": "",
            "animators": {
                bone_uuid: {
                    "name": bone_name, "type": "bone", "rotation_global": False,
                    "quaternion_interpolation": False,
                    "keyframes": [{
                        "channel": "position",
                        "uuid": det_uuid(name, "clip", clip, "p"),
                        "time": 0.25, "color": -1, "interpolation": "linear",
                        "data_points": [{"x": "0", "y": str(round(step * k, 4) + 0.0), "z": "0"}],
                    }],
                },
            },
        })


# ------------------------------------------------------------------ 第 3 批：速度表 / 应力表
#
# 上游 GaugeRenderer（6.0.10）：
# * 轴：KineticBlockEntityRenderer 默认 shaft，随转速转。
# * 表头 gauge/<type>/head + 指针 gauge/dial：画在「水平、且不沿轴」的两个侧面上，partial 按 east 面建模。
# * 指针绕侧面法线、以 dial 的 rotation.origin(16,5.75,5.75) 为轴心转 -90° × dial（0..1.125）。
# * 指针颜色是 gauge.png 固定贴图（GaugeBlockEntity.color 只给被观察时的粒子用）→ 不着色。
# * gauge/indicator 在 6.0 渲染器里不再引用 → 不放。
#
# 契约（以 batch1-kotlin 为准，GaugeDial / TrackerRegistry.applyGaugeNow）：
#   create_<g>_root ─┬ create_<g>_spin  → 轴（沿局部 Y）
#                    ├ create_<g>_dial  → 两侧表头（静态，局部 ±Z 面）
#                    ├ needle_pos       → 局部 +Z 面指针
#                    └ needle_neg       → 局部 -Z 面指针
#   指针骨骼名必须以 "needle" 开头且不带前缀（Kotlin 按 name.startsWith("needle") 选骨骼）。
# clip：
#   spin_x：root (0,0,90)，轴 → 世界 X，局部 ±Z 面 = 世界 ±Z（水平侧面）
#   spin_z：root = Ry(90)·Rz(90)，即 spin_x 再绕世界 Y 转 90°，轴 → 世界 Z，表头 → 世界 ±X。
#           BetterModel 用 Quaternionf.rotateZYX(z,y,x)（R = Rz·Ry·Rx），该矩阵的欧拉角为 (90,0,90)。
#   spin：root (0,0,0)，仅兼容旧口径（表头会躺在竖直姿态，表不会用它）
#   needle_0..needle_18：只给两根指针骨骼各一个关键帧（t=0.25s），绕各自面法线 -5.625°×k。
#     需同时满足「从各自表面看过去方向一致」：needle_pos 绕 +Z 转 -5.625k，needle_neg 绕 -Z 转
#     -5.625k，即在局部坐标写成 z=+5.625k（两面互为绕 Y 180° 的镜像）。
GAUGES = {"speedometer": "create:block/gauge/speedometer/head",
          "stressometer": "create:block/gauge/stressometer/head"}
GAUGE_LEVELS = 19                 # 与 GaugeDial.LEVELS 一致
GAUGE_DEG_PER_LEVEL = -5.625      # 与 GaugeDial.angleOf 一致：-90° × 0.0625
# east(+X) 面 partial → 局部 ±Z 面。root 的 spin_x 是 Rz(90)，会把局部 +Y 转到世界 -X，
# 所以先乘 Rz(-90) 抵消，表头在 spin_x / spin_z 下才是正立的。
#   POS = Ry(-90)·Rz(-90)：+X→+Z，+Y→+X（经 root Rz90 后 → 世界 +Y）
#   NEG = Ry(+90)·Rz(-90)：+X→-Z，+Y→+X
FACE_POS = ((0, 1, 0), (0, 0, 1), (1, 0, 0))
FACE_NEG = ((0, 1, 0), (0, 0, -1), (-1, 0, 0))
DIAL_PIVOT_J = (16.0, 5.75, 5.75)  # gauge/dial 的 rotation.origin（Java 坐标）
GAUGE_CLIPS = {"spin": (0.0, 0.0, 0.0), "spin_x": (0.0, 0.0, 90.0), "spin_z": (90.0, 0.0, 90.0)}


def _pivot(m):
    q = mv(m, [DIAL_PIVOT_J[i] - 8.0 for i in range(3)])
    return [float(v) for v in q]


def build_gauge(cid: str, z: zipfile.ZipFile, missing: list[str]) -> dict:
    name = f"create_{cid}"
    head = GAUGES[cid]
    sources = [("create:block/shaft", IDENT),
               (head, FACE_POS), (head, FACE_NEG),
               ("create:block/gauge/dial", FACE_POS), ("create:block/gauge/dial", FACE_NEG)]
    els, texs, res = build_cubes(name, z, sources, missing)
    by_src: dict[int, list[str]] = {}
    for e in els:
        by_src.setdefault(e.pop("_src"), []).append(e["uuid"])
        e.pop("_static", None)

    names = {"root": f"{name}_root", "spin": f"{name}_spin", "dial": f"{name}_dial",
             "needle_pos": "needle_pos", "needle_neg": "needle_neg"}
    u = {k: det_uuid(name, k) for k in names}
    kids = {"spin": by_src[0], "dial": by_src[1] + by_src[2],
            "needle_pos": by_src[3], "needle_neg": by_src[4]}
    origins = {"root": [0.0] * 3, "spin": [0.0] * 3, "dial": [0.0] * 3,
               "needle_pos": _pivot(FACE_POS), "needle_neg": _pivot(FACE_NEG)}

    def bone(key, children):
        return {"name": names[key], "uuid": u[key], "origin": origins[key], "rotation": [0, 0, 0],
                "color": 0, "children": children, "isOpen": True, "locked": False,
                "visibility": True, "export": True, "autouv": 0}

    subs = ("spin", "dial", "needle_pos", "needle_neg")
    groups = [bone("root", [u[k] for k in subs])] + [bone(k, kids[k]) for k in subs]
    outliner = [{"uuid": u["root"], "isOpen": True,
                 "children": [{"uuid": u[k], "isOpen": True, "children": kids[k]} for k in subs]}]

    def kf(clip, key, tag, t, rot):
        return {"channel": "rotation", "uuid": det_uuid(name, "clip", clip, key, tag), "time": t,
                "color": -1, "interpolation": "linear",
                "data_points": [{"x": str(rot[0]), "y": str(rot[1]), "z": str(rot[2])}]}

    def animator(key, frames):
        return {"name": names[key], "type": "bone", "rotation_global": False,
                "quaternion_interpolation": False, "keyframes": frames}

    def anim(clip, loop, length, animators):
        return {"name": clip, "uuid": det_uuid(name, "clip", clip), "group_name": name,
                "loop": loop, "length": length, "snapping": 24, "override": False,
                "anim_time_update": "", "blend_weight": "", "start_delay": "", "loop_delay": "",
                "animators": animators}

    anims = []
    for clip, rr in GAUGE_CLIPS.items():  # 朝向 + 轴自转，不碰指针
        anims.append(anim(clip, "loop", 2.0, {
            u["root"]: animator("root", [kf(clip, "root", "0", 0.0, rr), kf(clip, "root", "1", 2.0, rr)]),
            u["spin"]: animator("spin", [kf(clip, "spin", "0", 0.0, ("0", "0.0", "0")),
                                         kf(clip, "spin", "1", 2.0, ("0", "360.0", "0"))]),
        }))
    for k in range(GAUGE_LEVELS):         # 指针档位：只含两根指针骨骼，各一个关键帧
        clip = f"needle_{k}"
        a = GAUGE_DEG_PER_LEVEL * k
        anims.append(anim(clip, "hold", 0.25, {
            u["needle_pos"]: animator("needle_pos", [kf(clip, "needle_pos", "0", 0.25, (0.0, 0.0, a))]),
            u["needle_neg"]: animator("needle_neg", [kf(clip, "needle_neg", "0", 0.25, (0.0, 0.0, -a))]),
        }))

    return {
        "meta": {"format_version": "5.0", "model_format": "free", "box_uv": False},
        "name": name, "model_identifier": name, "visible_box": [1, 1, 0],
        "variable_placeholders": "", "variable_placeholder_buttons": [], "timeline_setups": [],
        "unhandled_root_fields": {}, "resolution": res, "elements": els,
        "groups": groups, "outliner": outliner, "textures": texs, "animations": anims,
    }


# ------------------------------------------------------------------ 齿轮箱 / encased 系（外壳归 CE，BM 只放转动件）
#
# 旧模型由 merge_gear_axes.py 从上游方块模型转来，spin 下挂的是外壳板 —— 外壳现在由 CE 静态显示，
# 这里改成只含转动件：
#   encased_cogwheel       = shaft + cogwheel_shaftless           （EncasedCogRenderer）
#   encased_large_cogwheel = shaft + large_cogwheel_shaftless
#   encased_shaft          = shaft
# 上游三者的 axis=y 变体都是轴沿 Y（blockstates 里 axis=y 无旋转），与 CLIPS_BI 口径一致。
# 外壳元素一律不再进 BM（源里只取转动件 partial，外壳 block.json 不读）。
ENCASED = {
    "andesite_encased_cogwheel": [("create:block/shaft", IDENT), ("create:block/cogwheel_shaftless", IDENT)],
    "brass_encased_cogwheel": [("create:block/shaft", IDENT), ("create:block/cogwheel_shaftless", IDENT)],
    "andesite_encased_large_cogwheel": [("create:block/shaft", IDENT), ("create:block/large_cogwheel_shaftless", IDENT)],
    "brass_encased_large_cogwheel": [("create:block/shaft", IDENT), ("create:block/large_cogwheel_shaftless", IDENT)],
    "andesite_encased_shaft": [("create:block/shaft", IDENT)],
    "brass_encased_shaft": [("create:block/shaft", IDENT)],
}

# 齿轮箱（GearboxRenderer）：对 6 个方向中**轴不等于方块 axis** 的 4 个方向各画一根 shaft_half，
# 每根绕自己的方向轴转。axis=y 时四根在 ±X / ±Z（水平），竖直方向没有轴。
# 四根半轴转向不全相同（直通的两根互为反向、垂直的两根取决于输入方向），一根 spin 骨骼表达不了，
# 所以每根半轴单独一对骨骼：
#   create_gearbox_orient_<d>（每个 clip 都给常量关键帧：把局部 +Y 转到朝外方向 d）
#   └ create_gearbox_spin_<d>  → shaft_half（局部沿 +Y，接轴端在 y=+8，即朝外）
# d ∈ east(+X) / west(-X) / south(+Z) / north(-Z)。插件按「绕朝外方向的角度」给每根 spin_<d> 挂修饰器，
# 上游口径（源在 ±X）：绕各自朝外方向，E/W 取 +a、S/N 取 -a；源在 ±Z 时两对互换。
# orient 用 BM/bbmodel 的欧拉角（R = Rz·Ry·Rx，右手系）：
GEARBOX_ORIENT = {"east": (0.0, 0.0, -90.0), "west": (0.0, 0.0, 90.0),
                  "south": (90.0, 0.0, 0.0), "north": (-90.0, 0.0, 0.0)}

PARTS.update({cid: ("bi", src) for cid, src in ENCASED.items()})


def build_gearbox(z: zipfile.ZipFile, missing: list[str]) -> dict:
    name = "create_gearbox"
    dirs = list(GEARBOX_ORIENT)
    # 每个方向一根 shaft_half，先摆成「局部沿 +Y、接轴端在 +Y」（STAND_UP），朝向交给 orient 骨骼
    els, texs, res = build_cubes(name, z, [("create:block/shaft_half", STAND_UP)] * len(dirs), missing)
    by_src: dict[int, list[str]] = {}
    for e in els:
        by_src.setdefault(e.pop("_src"), []).append(e["uuid"])
        e.pop("_static", None)
    u = {"root": det_uuid(name, "root")}
    for d in dirs:
        u[f"orient_{d}"] = det_uuid(name, "orient", d)
        u[f"spin_{d}"] = det_uuid(name, "spin", d)

    def bone(key, children):
        return {"name": f"{name}_{key}", "uuid": u[key], "origin": [0, 0, 0], "rotation": [0, 0, 0],
                "color": 0, "children": children, "isOpen": True, "locked": False,
                "visibility": True, "export": True, "autouv": 0}
    groups = [bone("root", [u[f"orient_{d}"] for d in dirs])]
    for i, d in enumerate(dirs):
        groups += [bone(f"orient_{d}", [u[f"spin_{d}"]]), bone(f"spin_{d}", by_src[i])]
    outliner = [{"uuid": u["root"], "isOpen": True, "children": [
        {"uuid": u[f"orient_{d}"], "isOpen": True,
         "children": [{"uuid": u[f"spin_{d}"], "isOpen": True, "children": by_src[i]}]}
        for i, d in enumerate(dirs)]}]

    def kf(clip, key, tag, t, rot):
        return {"channel": "rotation", "uuid": det_uuid(name, "clip", clip, key, tag), "time": t,
                "color": -1, "interpolation": "linear",
                "data_points": [{"x": str(rot[0]), "y": str(rot[1]), "z": str(rot[2])}]}

    def animator(key, frames):
        return {"name": f"{name}_{key}", "type": "bone", "rotation_global": False,
                "quaternion_interpolation": False, "keyframes": frames}
    anims = []
    for clip, rr in CLIPS_BI.items():
        an = {u["root"]: animator("root", [kf(clip, "root", "0", 0.0, rr), kf(clip, "root", "1", 2.0, rr)])}
        for d in dirs:
            o = GEARBOX_ORIENT[d]
            an[u[f"orient_{d}"]] = animator(f"orient_{d}", [kf(clip, f"orient_{d}", "0", 0.0, o),
                                                            kf(clip, f"orient_{d}", "1", 2.0, o)])
            # 旧 clip 回退路径。上游 GearboxRenderer 逐面推（源在 ±X 时）：绕各自朝外方向，
            # E/W 一对 +a、S/N 一对 -a（锥齿轮垂直咬合反向）；与插件修饰器口径一致（batch1-kotlin 核对）。
            # 源在 ±Z 时两对符号互换，clip 表达不了，只有修饰器模式能区分。
            end = "360.0" if d in ("east", "west") else "-360.0"
            an[u[f"spin_{d}"]] = animator(f"spin_{d}", [kf(clip, f"spin_{d}", "0", 0.0, ("0", "0.0", "0")),
                                                        kf(clip, f"spin_{d}", "1", 2.0, ("0", end, "0"))])
        anims.append({"name": clip, "uuid": det_uuid(name, "clip", clip), "group_name": name,
                      "loop": "loop", "length": 2.0, "snapping": 24, "override": False,
                      "anim_time_update": "", "blend_weight": "", "start_delay": "", "loop_delay": "",
                      "animators": an})
    return {
        "meta": {"format_version": "5.0", "model_format": "free", "box_uv": False},
        "name": name, "model_identifier": name, "visible_box": [1, 1, 0],
        "variable_placeholders": "", "variable_placeholder_buttons": [], "timeline_setups": [],
        "unhandled_root_fields": {}, "resolution": res, "elements": els,
        "groups": groups, "outliner": outliner, "textures": texs, "animations": anims,
    }


# ------------------------------------------------------------------ drive clip（插件用修饰器驱动转角）
#
# 插件在 spin 骨骼上挂 addLocalRotModifier，按全局 tick 算角度。BetterModel 3.6.0（反编译 build/ref/bm）
# 只在骨骼「推进到新关键帧」时重算修饰器（BoneStateHandler.tick → updateAfter → after() → modifiedLocalRot），
# 其余 BM tick 用缓存。现有 spin clip 加载后帧距约 0.15s（insertLerpFrame，lerp-frame-time=3），
# 即每 ~3 MC tick 才重算一次 → 需要每 0.05s 一帧的 drive clip：
#   * 帧距 0.05s → delay = 2 BM tick = 每 MC tick 推进一次；插值时长 round(frame/2) = 1 MC tick，客户端平滑。
#     0.025s 理论上能每 BM tick 重算，但插值时长会取整为 0/1，收益不大，帧数翻倍，不取。
#   * spin 骨骼角度恒 0（角度全由修饰器给），root 姿态与同后缀 spin clip 相同；
#   * 只给 spin 骨骼放密帧：AnimationGenerator 的帧时间集合跨骨骼共享，root 两帧即可，文件更小。
#   * 指针骨骼（needle_*）不进 drive clip，needle_k 照旧并行。
# 名字：spin→drive、spin_x→drive_x、spin_up→drive_up …（把前缀 spin 换成 drive）。
# drive clip 的**唯一实现**在 tools/add_drive_clips.py（帧窗 / uuid / 骨骼口径都在那里，
# 并由 DriveClipContractTest 钉住）。本脚本原先自己复制了一份，参数停留在旧的
# "length 1.0 / step 0.05" 口径 —— 只要跑一次本脚本就会把全部 core 模型的 drive clip
# 从 0.035s 窗口改回 0.1s 级，`DriveClipContractTest` 直接变红（实测踩过）。
# 所以这里不再自己造，直接复用那个模块，从根上消掉两份实现漂移的可能。
sys.path.insert(0, str(Path(__file__).resolve().parent))
import add_drive_clips as _drive  # noqa: E402

GRADLE = ROOT / "plugin" / "build.gradle.kts"


def core_model_names() -> list[str]:
    """从 build.gradle.kts 的 bmCoreModels 读模型名（与打包范围同源，避免两处名单漂移）。"""
    import re
    text = GRADLE.read_text(encoding="utf-8")
    block = text[text.index("val bmCoreModels"):]
    block = block[:block.index("\n}\n")]
    return [f"create_{n}" for n in re.findall(r'"([a-z0-9_]+)"', block)]


def patch_drive(names: list[str], dry_run: bool) -> int:
    """给 [names] 里的模型补/重建 drive clip（实现在 `tools/add_drive_clips.py`）。

    `add_drive_clips.process()` 是**按文件**工作的（读盘 → 改 → 写盘），所以这里先把内存里的
    doc 落到盘再调用它，而不是在内存里改 —— 两份实现各改一半是这次踩过的坑。
    """
    bad = 0
    for name in names:
        p = MODELS / f"{name}.bbmodel"
        if not p.is_file():
            print(f"  [缺文件] {name}")
            bad += 1
            continue
        if dry_run:
            print(f"  {name:40s}（dry-run，跳过）")
            continue
        made = _drive.process(p)
        print(f"  {name:40s} drive={made}")
    return bad


def mesh_check(elements: list[dict]) -> str:
    """OBJ 网格：确认自转轴沿 Y 且穿过原点（x/z 包围盒对称）。"""
    xs, ys, zs = [], [], []
    for e in elements:
        for v in (e.get("vertices") or {}).values():
            xs.append(v[0]); ys.append(v[1]); zs.append(v[2])
    sym = abs(min(xs) + max(xs)) < 0.05 and abs(min(zs) + max(zs)) < 0.05
    thin_y = (max(ys) - min(ys)) < min(max(xs) - min(xs), max(zs) - min(zs))
    tag = "OK" if sym and thin_y else "需人工核对"
    return (f"{tag} x[{min(xs):.2f},{max(xs):.2f}] y[{min(ys):.2f},{max(ys):.2f}] "
            f"z[{min(zs):.2f},{max(zs):.2f}]")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--only", default="")
    ap.add_argument("--drive-only", action="store_true",
                    help="不重建几何，只给 bmCoreModels 全部模型补/重建 drive clip")
    args = ap.parse_args()
    only = {s.strip() for s in args.only.split(",") if s.strip()}
    if args.drive_only:
        print("drive clip（bmCoreModels 全部）:")
        return 1 if patch_drive(core_model_names(), args.dry_run) else 0

    z = zipfile.ZipFile(JAR)
    missing_all: dict[str, list[str]] = {}
    for cid, (kind, sources) in PARTS.items():
        if only and cid not in only:
            continue
        name = f"create_{cid}"
        missing: list[str] = []
        els, texs, res = build_cubes(name, z, sources, missing)
        doc = wrap(name, els, texs, res, CLIPS_BI if kind == "bi" else CLIPS_UNI)
        # 第 4 批：滑轮收放 / 活塞伸缩（骨骼 + 几何 + 档位 clip），见 ACTUATORS
        if cid in ACTUATORS:
            build_actuator(name, doc, ACTUATORS[cid], missing)
        if missing:
            missing_all[cid] = missing
        print(f"{name:40s} {kind:3s} 元素={len(els):2d} 贴图={len(texs)} clip={list(doc['animations'][i]['name'] for i in range(len(doc['animations'])))}")
        for e in els:
            print(f"    {e['name']:14s} {[round(v, 2) for v in e['from']]} -> {[round(v, 2) for v in e['to']]} rot={e.get('rotation')} o={e['origin']}")
        if not args.dry_run:
            out = MODELS / f"{name}.bbmodel"
            if out.is_file() and not (BACKUP / out.name).is_file():
                BACKUP.mkdir(parents=True, exist_ok=True)
                shutil.copy2(out, BACKUP / out.name)
            out.write_text(json.dumps(doc, ensure_ascii=False), encoding="utf-8")

    if not only or "gearbox" in only:
        missing = []
        doc = build_gearbox(z, missing)
        if missing:
            missing_all["gearbox"] = missing
        print(f"{'create_gearbox':40s} gearbox 元素={len(doc['elements']):2d} 贴图={len(doc['textures'])} "
              f"骨骼={[g['name'].removeprefix('create_gearbox_') for g in doc['groups']]}")
        if not args.dry_run:
            out = MODELS / "create_gearbox.bbmodel"
            if out.is_file() and not (BACKUP / out.name).is_file():
                BACKUP.mkdir(parents=True, exist_ok=True)
                shutil.copy2(out, BACKUP / out.name)
            out.write_text(json.dumps(doc, ensure_ascii=False), encoding="utf-8")

    for cid in GAUGES:
        if only and cid not in only:
            continue
        name = f"create_{cid}"
        missing = []
        doc = build_gauge(cid, z, missing)
        if missing:
            missing_all[cid] = missing
        print(f"{name:40s} gauge 元素={len(doc['elements']):2d} 贴图={len(doc['textures'])} "
              f"骨骼={[g['name'].removeprefix(name + '_') for g in doc['groups']]} clip={len(doc['animations'])}")
        if not args.dry_run:
            out = MODELS / f"{name}.bbmodel"
            if out.is_file() and not (BACKUP / out.name).is_file():
                BACKUP.mkdir(parents=True, exist_ok=True)
                shutil.copy2(out, BACKUP / out.name)
            out.write_text(json.dumps(doc, ensure_ascii=False), encoding="utf-8")

    for cid in MESH_PARTS:
        if only and cid not in only:
            continue
        name = f"create_{cid}"
        src = MODELS / f"{name}.bbmodel"
        # 幂等：已套过骨骼的话从备份取原始静态模型
        bak = BACKUP / src.name
        old = json.loads((bak if bak.is_file() else src).read_text(encoding="utf-8"))
        els = old["elements"]
        print(f"{name:40s} bi  元素={len(els):2d} 贴图={len(old['textures'])} 网格 {mesh_check(els)}")
        doc = wrap(name, els, old["textures"], old.get("resolution") or {"width": 16, "height": 16}, CLIPS_BI)
        if not args.dry_run:
            if not bak.is_file():
                BACKUP.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, bak)
            src.write_text(json.dumps(doc, ensure_ascii=False), encoding="utf-8")

    # 生成完一律给全部 core 模型补 drive clip（幂等）：本脚本重写的文件会丢掉旧的 drive clip
    print("\ndrive clip（bmCoreModels 全部）:")
    if patch_drive(core_model_names(), args.dry_run):
        print("  有 core 模型缺文件，见上")

    if missing_all:
        print("\n缺贴图（已用洋红棋盘占位）:")
        for cid, ms in missing_all.items():
            print(f"  {cid}: {', '.join(ms)}")
    if not args.dry_run and BACKUP.is_dir():
        print(f"\n覆盖前的旧文件已备份到 {BACKUP.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
