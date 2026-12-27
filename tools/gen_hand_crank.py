#!/usr/bin/env python3
"""生成手摇曲柄（hand_crank）的 BetterModel 模型。

## 几何来源

Create 上游把曲柄拆成两个模型：
* `assets/create/models/block/hand_crank/block.json` —— 半截轴（`Axis`，6..10 × 0..5 × 6..10）
* `assets/create/models/block/hand_crank/handle.json` —— 手柄（4 个元素：两个 Connector、Arm、Grip）

本脚本把两者合并成一个 bbmodel，并套上与其他齿轮一致的骨骼结构：

```
create_hand_crank_root   （朝向层，固定 rotation）
└── create_hand_crank_spin（自转层，绕自身 Y 轴 0→360）
    └── Axis + Connector + Arm + Connector2 + Grip
```

这样曲柄转动时手柄会绕着轴扫过 —— 与 Create 的手摇视觉一致。

## 三个 clip

与齿轮完全同构（见 `GearType.clipFor`）：
* `spin`   → 自转轴 = 世界 Y
* `spin_x` → 父骨骼绕 Z 转 90°，自转轴 = 世界 X
* `spin_z` → 父骨骼绕 X 转 90°，自转轴 = 世界 Z

## 坐标换算

Java 模型原点在方块角（0..16），bbmodel 原点在方块中心，故三轴统一减 8。

用法：
    python tools/gen_hand_crank.py --dry-run
    python tools/gen_hand_crank.py
"""

from __future__ import annotations

import argparse
import base64
import io
import json
import uuid
import zipfile
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
JAR = ROOT / "upstream" / "create-1.21.1-6.0.10.jar"
TEX_DIR = ROOT / "craftengine" / "create" / "resourcepack" / "assets" / "create" / "textures" / "block"
OUT = ROOT / "models" / "create_hand_crank.bbmodel"

NAME = "create_hand_crank"
NS = uuid.UUID("6f9c1e2a-4d3b-5a71-9c8e-2b1f0a7d4c33")

FACES = ("north", "south", "east", "west", "up", "down")

# 父骨骼（朝向层）的固定旋转 → 对应 clip。
#
# 曲柄只有一端有轴（对接面），所以每个轴向要区分两个方向，共 6 个 clip。
# 模型本体的对接面朝 -Y（站立姿态，见 stand_up）；root 旋转把 -Y 转到对接方向：
#   spin       对接 -Y（放在地上 / 宿主在下方）
#   spin_up    对接 +Y（挂在顶上 / 宿主在上方）      X 180
#   spin_x     对接 +X（宿主在东）                   Z 90
#   spin_neg_x 对接 -X（宿主在西）                   Z -90
#   spin_z     对接 -Z（宿主在北）                   X 90
#   spin_neg_z 对接 +Z（宿主在南）                   X -90
# 名称后缀保持 _x / _z，TrackerRegistry.axisOfClip 才能按后缀还原轴向。
CLIPS = {
    "spin": (0.0, 0.0, 0.0),
    "spin_up": (180.0, 0.0, 0.0),
    "spin_x": (0.0, 0.0, 90.0),
    "spin_neg_x": (0.0, 0.0, -90.0),
    "spin_z": (90.0, 0.0, 0.0),
    "spin_neg_z": (-90.0, 0.0, 0.0),
}

# 站立变换的面映射：(x, y, z) -> (x, 16 - z, y)，即把 +Z 转到 -Y。
# 南(+Z)→下、北(-Z)→上、上(+Y)→南、下(-Y)→北；东西面法线不变，贴图随之转 90°。
STAND_UP_FACES = {
    "south": "down", "north": "up", "up": "south", "down": "north",
    "east": "east", "west": "west",
}


def stand_up(el: dict) -> dict:
    """
    把上游 handle.json 的元素立起来。

    上游手柄的轴沿 +Z（对接端在 z=16），Create 运行时由渲染器按 facing 旋转；
    合并成一个静态模型后没人再转它，手柄就横挂在半截轴（沿 Y）的侧面 —— 这就是
    「曲柄不在中心」。这里把 +Z 映射到 -Y，让手柄的转轴与半截轴重合。
    """
    fr = el.get("from") or [0, 0, 0]
    to = el.get("to") or [16, 16, 16]

    def m(p):
        return [float(p[0]), 16.0 - float(p[2]), float(p[1])]

    a, b = m(fr), m(to)
    out = dict(el)
    out["from"] = [min(a[i], b[i]) for i in range(3)]
    out["to"] = [max(a[i], b[i]) for i in range(3)]
    faces = {}
    for name, face in (el.get("faces") or {}).items():
        target = STAND_UP_FACES.get(name, name)
        f = dict(face)
        if name in ("east", "west"):
            f["rotation"] = (float(face.get("rotation", 0)) + 90.0) % 360.0
        faces[target] = f
    out["faces"] = faces
    # 旧注释说「上游 rotation 都是 0°」不对：Grip 有 45°（绕 z，origin 1,8,9）。
    # 现改由 gen_kinetic_parts.transform_element 做同一刚体变换，元素旋转随之变换（见 main）。
    out.pop("rotation", None)
    return out


def det_uuid(*parts: str) -> str:
    return str(uuid.uuid5(NS, "/".join(parts)))


def png_size(p: Path) -> tuple[int, int]:
    h = p.read_bytes()[:24]
    if h[:8] != b"\x89PNG\r\n\x1a\n":
        return 16, 16
    return int.from_bytes(h[16:20], "big"), int.from_bytes(h[20:24], "big")


def data_uri(p: Path) -> str | None:
    if not p.is_file():
        return None
    return "data:image/png;base64," + base64.b64encode(p.read_bytes()).decode("ascii")


def load_model(z: zipfile.ZipFile, names: set[str], ref: str) -> dict:
    """按 `create:block/xxx` 读模型 JSON。"""
    ns, rest = ref.split(":", 1)
    entry = f"assets/{ns}/models/{rest}.json"
    if entry not in names:
        raise FileNotFoundError(ref)
    return json.loads(z.read(entry))


def collect(z: zipfile.ZipFile, names: set[str], refs: list[str]):
    """合并多个 Java 模型的 elements 与 textures。"""
    elements: list[dict] = []
    textures: dict[str, str] = {}
    for ref in refs:
        d = load_model(z, names, ref)
        elements += list(d.get("elements") or [])
        if isinstance(d.get("textures"), dict):
            textures.update(d["textures"])
    return elements, textures


def build(elements: list[dict], textures: dict[str, str]) -> dict:
    # 1) 内嵌贴图：只保留能落地的（create: 命名空间且文件存在）
    slot_to_index: dict[str, int] = {}
    tex_list: list[dict] = []
    # 同一张 png 只内嵌一次（上游 block.json 与 handle.json 都引用 create:block/axis，
    # 直接合并会出现两条同名贴图条目，白白撑大模型且让 uv 索引更难核对）
    png_to_index: dict[str, int] = {}
    for slot, val in textures.items():
        if not isinstance(val, str) or val.startswith("#") or ":" not in val:
            continue
        ns, rest = val.split(":", 1)
        if ns != "create":
            continue
        # 纹理引用形如 `create:block/axis`，去掉命名空间后是 `block/axis`；
        # TEX_DIR 已经指到 `.../textures/block`，所以要剥掉 `block/` 前缀，
        # 否则会拼成 `textures/block/block/axis.png`（实测踩过，导致全部槽位解析失败）。
        rel = rest.removeprefix("block/")
        png = TEX_DIR / f"{rel}.png"
        uri = data_uri(png)
        if uri is None:
            continue
        w, h = png_size(png)
        key = str(png)
        if key in png_to_index:
            slot_to_index[slot] = png_to_index[key]
            continue
        png_to_index[key] = len(tex_list)
        slot_to_index[slot] = len(tex_list)
        tex_list.append({
            "name": png.name,
            "path": "",
            "folder": "",
            "namespace": "",
            "id": str(len(tex_list)),
            "group": "",
            "width": w,
            "height": h,
            "uv_width": w,
            "uv_height": h,
            "particle": len(tex_list) == 0,
            "use_as_default": len(tex_list) == 0,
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
            "uuid": det_uuid(NAME, "tex", str(len(tex_list))),
            "source": uri,
        })

    # 2) 元素：Java 0..16 → bbmodel -8..8；补全六面（BetterModel 不接受缺面）
    out_els: list[dict] = []
    for idx, el in enumerate(elements):
        fr = el.get("from") or [0, 0, 0]
        to = el.get("to") or [16, 16, 16]
        lo = [min(float(fr[i]), float(to[i])) - 8.0 for i in range(3)]
        hi = [max(float(fr[i]), float(to[i])) - 8.0 for i in range(3)]

        faces: dict[str, dict] = {}
        for fname in FACES:
            f = (el.get("faces") or {}).get(fname)
            if not isinstance(f, dict):
                continue
            tex = f.get("texture")
            if not isinstance(tex, str) or not tex.startswith("#"):
                continue
            slot = tex[1:]
            if slot not in slot_to_index:
                continue
            uv = f.get("uv")
            if not isinstance(uv, list) or len(uv) != 4:
                uv = [0.0, 0.0, 16.0, 16.0]
            faces[fname] = {
                "uv": [float(x) for x in uv],
                "texture": slot_to_index[slot],
                "rotation": float(f.get("rotation", 0)),
            }
        if not faces:
            continue
        # 退化面补齐：面积为零 → 不可见，但让解析器拿到合法的 uv/texture
        if len(faces) < 6:
            any_face = next(iter(faces.values()))
            # 退化面：uv 收成一个点 → 面积为零 → 渲染不可见。
            # 语义上等价于 Java 的"不写这个面"，同时让 BetterModel 拿到合法的 uv/texture。
            u0, v0 = any_face["uv"][0], any_face["uv"][1]
            pad = {
                "uv": [u0, v0, u0, v0],
                "texture": any_face["texture"],
                "rotation": 0.0,
            }
            for fname in FACES:
                faces.setdefault(fname, dict(pad))

        cube_rot = None
        r = el.get("rotation")
        if isinstance(r, dict) and float(r.get("angle", 0)) != 0.0:
            cube_rot = (
                [float(r["origin"][i]) - 8.0 for i in range(3)],
                [float(r["angle"]) if r["axis"] == ax else 0.0 for ax in "xyz"],
            )
        out_els.append({
            "name": el.get("name") or f"part_{idx}",
            "box_uv": False,
            "render_order": "default",
            "locked": False,
            "allow_mirror_modeling": True,
            "from": lo,
            "to": hi,
            "origin": cube_rot[0] if cube_rot else [0, 0, 0],
            **({"rotation": cube_rot[1]} if cube_rot else {}),
            "faces": faces,
            "type": "cube",
            "uuid": det_uuid(NAME, "elem", str(idx)),
            "visibility": True,
            "export": True,
        })

    if not out_els:
        raise RuntimeError("没有任何元素可导出（贴图槽位全部解析失败？）")

    # 3) 两层骨骼：root（朝向）+ spin（自转）
    root_uuid = det_uuid(NAME, "root")
    spin_uuid = det_uuid(NAME, "spin")
    root = {
        "name": f"{NAME}_root", "uuid": root_uuid, "origin": [0, 0, 0], "rotation": [0, 0, 0],
        "color": 0, "children": [spin_uuid], "isOpen": True, "locked": False,
        "visibility": True, "export": True, "autouv": 0,
    }
    spin = {
        "name": f"{NAME}_spin", "uuid": spin_uuid, "origin": [0, 0, 0], "rotation": [0, 0, 0],
        "color": 0, "children": [e["uuid"] for e in out_els], "isOpen": True, "locked": False,
        "visibility": True, "export": True, "autouv": 0,
    }

    # 4) 三个 clip。outliner 里**骨骼必须是嵌套对象**，只有元素才是 uuid 字符串
    anims = []
    for clip, root_rot in CLIPS.items():
        def kf(channel: str, t: float, dp: dict, tag: str) -> dict:
            return {
                "channel": channel,
                "uuid": det_uuid(NAME, "clip", clip, tag),
                "time": t,
                "color": -1,
                "interpolation": "linear",
                "data_points": [dp],
            }
        anims.append({
            "name": clip,
            "uuid": det_uuid(NAME, "clip", clip),
            "group_name": NAME,
            "loop": "loop",
            "length": 2.0,
            "snapping": 24,
            "override": False,
            "anim_time_update": "",
            "blend_weight": "",
            "start_delay": "",
            "loop_delay": "",
            "animators": {
                root_uuid: {
                    "name": f"{NAME}_root", "type": "bone",
                    "rotation_global": False, "quaternion_interpolation": False,
                    "keyframes": [
                        kf("rotation", 0.0, {"x": str(root_rot[0]), "y": str(root_rot[1]), "z": str(root_rot[2])}, "r0"),
                        kf("rotation", 2.0, {"x": str(root_rot[0]), "y": str(root_rot[1]), "z": str(root_rot[2])}, "r1"),
                    ],
                },
                spin_uuid: {
                    "name": f"{NAME}_spin", "type": "bone",
                    "rotation_global": False, "quaternion_interpolation": False,
                    "keyframes": [
                        kf("rotation", 0.0, {"x": "0", "y": "0.0", "z": "0"}, "s0"),
                        kf("rotation", 2.0, {"x": "0", "y": "360.0", "z": "0"}, "s1"),
                    ],
                },
            },
        })

    return {
        "meta": {"format_version": "5.0", "model_format": "free", "box_uv": False},
        "name": NAME,
        "model_identifier": NAME,
        "visible_box": [1, 1, 0],
        "variable_placeholders": "",
        "variable_placeholder_buttons": [],
        "timeline_setups": [],
        "unhandled_root_fields": {},
        "resolution": {"width": 16, "height": 16},
        "elements": out_els,
        "groups": [root, spin],
        "outliner": [{
            "uuid": root_uuid,
            "isOpen": True,
            "children": [{
                "uuid": spin_uuid,
                "isOpen": True,
                "children": [e["uuid"] for e in out_els],
            }],
        }],
        "textures": tex_list,
        "animations": anims,
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    z = zipfile.ZipFile(JAR)
    names = set(z.namelist())
    # 上游把曲柄拆成「半截轴」与「手柄」两个模型，合并成一个
    axis_els, textures = collect(z, names, ["create:block/hand_crank/block"])
    handle_els, handle_tex = collect(z, names, ["create:block/hand_crank/handle"])
    textures.update(handle_tex)
    # 半截轴本来就沿 Y；只有手柄要立起来
    # 立起来用 gen_kinetic_parts 的 STAND 刚体变换（+Z→-Y，与 stand_up 同一矩阵），它会同步变换
    # 元素级 rotation（Grip 的 45°）与面贴图旋转；stand_up 只保留作对照，不再使用。
    import sys
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from gen_kinetic_parts import STAND, transform_element
    elements = axis_els + [transform_element(e, STAND) for e in handle_els]
    doc = build(elements, textures)
    print(f"元素 {len(doc['elements'])} 个，贴图 {len(doc['textures'])} 张，clip {len(doc['animations'])} 个")
    for e in doc["elements"]:
        print(f"   {e['name']:12s} {e['from']} -> {e['to']}")
    if args.dry_run:
        return 0
    OUT.write_text(json.dumps(doc, ensure_ascii=False), encoding="utf-8")
    print(f"已写入 {OUT.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
