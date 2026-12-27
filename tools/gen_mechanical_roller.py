#!/usr/bin/env python3
"""生成动力压路机（`create:mechanical_roller`）的 BetterModel 模型。

## 为什么单独一个脚本（不进 gen_kinetic_parts.py）

gen_kinetic_parts 的做法是「从上游 partial 里挑出转动件，套一体积变换摆到 Y 轴上」。
压路机没有可用的上游 partial：

* `create:models/block/mechanical_roller/wheel.obj` 的转动件是 **2×2 格的方形轮鼓**，
  轴线沿局部 X、中心在方块外一格半处；它的四个 `Bounding*` 网格还夹着
  「把整块轮鼓切成一圈壳」的几何，直接搬进来会得到一台与方块错位两格的机器；
* `frame.json` / `item.json` 是静态外壳与手持图标，本来就不该进 BetterModel。

而本插件的口径是「**上传动件模型只放转动件，静态外壳交给 CE 家具的 item_display**」
（见 gen_kinetic_parts.py 头注释与 gen_ce_config.py 的 CASINGS 表）。
所以这里按压路机的机械结构**重新建一套几何**，而不是硬搬上游：

```
create_mechanical_roller_root  （朝向层，clip 里固定 rotation；**不放几何**）
└── create_mechanical_roller_spin（自转层，绕自身 Y 轴 2 秒 0→360）
    └── 8 块棱柱板拼成的滚筒（roller_wheel 贴图）
```

## 静态外壳在哪

**不在这个模型里**：本项目的口径是「上传动件模型只放转动件，静态外壳由 CE 家具的
item_display（`create:<id>_casing`）显示」（见 gen_kinetic_parts.py 头注释）。
压路机照此办理 —— 外壳是 `create:block/mechanical_roller/block`（整格 casing 立方体），
由 `create:mechanical_roller_casing` 物品承载，插件再按锚点把它摆到格心。
root 骨骼因此**空着**（与 create_shaft / create_cogwheel 同构），只承担朝向层的作用。

## 几何口径（为什么是这样摆的）

* **滚筒必须绕自身轴线对称，且轴线穿过骨骼原点**。理由：四种朝向共用这一个模型，
  朝向只由 clip 里 root 骨骼的 ±90° 旋转表达；任何偏离轴线的几何都会在朝向切换时
  被转到另一个位置（表现为「换个方向放，轮子跑到机器外面」）。
* 骨骼 `origin` 一律 `[0,0,0]`（方块中心），与既有 30 个传动件模型一致。
* 滚筒做成 **八棱柱**（8 块板，每块绕 Y 转 45°）：Minecraft 的立方体拼不出真圆柱，
  八棱柱的轮廓在 16×16 的方块尺度上已经足够圆，且端面平整、不会出现面片穿插。
* 滚筒的径向尺寸（内切 10、外接约 10.8）**大于外壳的半格 8**，这是刻意的：
  外壳（CE 侧的整格立方体）会盖住格内的一切，滚筒若完全缩在格内就一丝都看不见
  （那正是「方块不动」的观感来源）。凸出约 0.17 格，看上去就是
  「外壳里装了一只比壳略粗的滚筒」。
* 不做端盖：八棱柱的内圈（半径 6）落在外壳内部，端面在 y = ±7.9，比外壳表面内缩，
  两处都被外壳挡住，加端盖只会多出一圈方形的「翻边」，反而更脏。

## 贴图

`roller_wheel`（滚筒花纹）与 `roller_casing`（外壳）都是资源包里现成的 32×32 png，
按 `java_model_to_bbmodel` 的口径内嵌成 data URI —— BetterModel 只认内嵌贴图。

用法（**两步都要跑**：本脚本只写 spin 系列，drive 系列由后者补）：

    python tools/gen_mechanical_roller.py            # 写 models/create_mechanical_roller.bbmodel
    python tools/add_drive_clips.py models           # 补 drive_z / drive_x / drive_neg_z / drive_neg_x
    python tools/gen_mechanical_roller.py --dry-run  # 只打印骨骼/clip 清单
"""

from __future__ import annotations

import argparse
import json
import math
import sys
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(Path(__file__).resolve().parent))

from java_model_to_bbmodel import data_uri, png_size  # noqa: E402

TEX_DIR = ROOT / "craftengine" / "create" / "resourcepack" / "assets" / "create" / "textures" / "block"
OUT = ROOT / "models" / "create_mechanical_roller.bbmodel"

MODEL = "create_mechanical_roller"
NS = uuid.UUID("6f9c1e2a-4d3b-5a71-9c8e-2b1f0a7d4c33")

# 与 GearType.directionalClipFor 的请求名逐一对应（单向件 6 向 clip 的子集，
# 压路机只做 4 向：它只会被水平朝向放置）。旋转值与 gen_kinetic_parts.CLIPS_UNI 一致。
CLIPS = {
    "spin_z": (90.0, 0.0, 0.0),      # 接轴端朝北（-Z）
    "spin_x": (0.0, 0.0, 90.0),      # 朝东（+X）
    "spin_neg_z": (-90.0, 0.0, 0.0),  # 朝南（+Z）
    "spin_neg_x": (0.0, 0.0, -90.0),  # 朝西（-X）
}

# ---------------------------------------------------------------- 尺寸（单位：像素，1 格 = 16）
DRUM_Y = 7.9         # 滚筒端面（比整格内缩，端面藏进 CE 外壳里，不与外壳表面共面）
DRUM_APOTHEM = 10.0  # 滚筒八棱柱的内切半径（外接半径 = apothem / cos(22.5°) ≈ 10.82）
DRUM_INNER = 6.0     # 板厚：内切半径 - 板厚 = 6，内圈整个落在外壳里（看不见孔洞）
SEGMENTS = 8
PHASE = 22.5         # 八棱柱的相位：顶点对准 ±X / ±Z（见 build_elements 注释）


def det_uuid(*parts: str) -> str:
    return str(uuid.uuid5(NS, "/".join(parts)))


def face(tex: int, uv: list[float]) -> dict:
    return {"uv": uv, "texture": tex, "rotation": 0.0}


def cube(name: str, frm: list[float], to: list[float], tex: int, uv: list[float],
         rotation: list[float] | None = None) -> dict:
    """一个立方体元素；六面共用同一块 uv（贴图是均质花纹，逐面细分没有收益）。"""
    el = {
        "name": name,
        "box_uv": False,
        "render_order": "default",
        "locked": False,
        "allow_mirror_modeling": True,
        "from": frm,
        "to": to,
        "autouv": 0,
        "color": 0,
        "origin": [0.0, 0.0, 0.0],
        "faces": {f: face(tex, uv) for f in ("north", "south", "east", "west", "up", "down")},
        "type": "cube",
        "uuid": det_uuid(MODEL, "element", name),
    }
    if rotation is not None:
        el["rotation"] = rotation
    return el


def texture(name: str, png: str, default: bool) -> dict:
    path = TEX_DIR / png
    size = png_size(path)
    if size is None:
        raise SystemExit(f"贴图缺失：{path}")
    w, h = size
    return {
        "name": name,
        "path": "",
        "folder": "",
        "namespace": "",
        "id": "",
        "group": "",
        "width": w,
        "height": h,
        "uv_width": w,
        "uv_height": h,
        "particle": default,
        "use_as_default": default,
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
        "uuid": det_uuid(MODEL, "texture", name),
        "source": data_uri(path),
    }


def build_elements() -> tuple[list[dict], list[dict], list[dict], list[str]]:
    """返回 (elements, groups, outliner, 归属 spin 骨骼的元素名)。"""
    tex_wheel = 0
    uv_wheel = [0.0, 0.0, 32.0, 32.0]

    elements: list[dict] = []
    spin_names: list[str] = []

    # ---- root 层：空（静态外壳由 CE 家具的 item_display 负责，见文件头说明）

    # ---- spin 层：八棱柱滚筒
    # 相位偏 22.5°：让八棱柱的**顶点**正对 ±X / ±Z（而不是面），
    # 凸出外壳最多的方向落在四个正方向，转起来扫过的范围最明显。
    apothem = DRUM_APOTHEM
    half_face = apothem * math.tan(math.pi / SEGMENTS)  # 每块板的切向半宽
    for i in range(SEGMENTS):
        angle = PHASE + i * (360.0 / SEGMENTS)
        # 板在「未旋转」姿态下放在 +Z 方向（法线 +Z），再绕 Y 转 angle → 贴到八棱柱的第 i 个面。
        # 未旋转时板的切向沿 X、径向沿 Z：x ∈ [-half_face, half_face]，z ∈ [DRUM_INNER, apothem]。
        name = f"Drum{i}"
        elements.append(cube(
            name,
            [-round(half_face, 3), -DRUM_Y, DRUM_INNER],
            [round(half_face, 3), DRUM_Y, round(apothem, 3)],
            tex_wheel,
            uv_wheel,
            rotation=[0.0, round(angle, 3), 0.0],
        ))
        spin_names.append(name)

    root_uuid = det_uuid(MODEL, "bone", "root")
    spin_uuid = det_uuid(MODEL, "bone", "spin")

    groups = [
        {
            "name": f"{MODEL}_root",
            "uuid": root_uuid,
            "origin": [0.0, 0.0, 0.0],
            "parent": None,
            "children": [spin_uuid],
        },
        {
            "name": f"{MODEL}_spin",
            "uuid": spin_uuid,
            "origin": [0.0, 0.0, 0.0],
            "parent": None,
            "children": [det_uuid(MODEL, "element", n) for n in spin_names],
        },
    ]
    outliner = [{
        "uuid": root_uuid,
        "isOpen": True,
        "children": [
            {"uuid": spin_uuid, "isOpen": True,
             "children": [det_uuid(MODEL, "element", n) for n in spin_names]},
        ],
    }]
    return elements, groups, outliner, spin_names


def keyframe(tag: str, t: float, x: float, y: float, z: float) -> dict:
    return {
        "channel": "rotation",
        "uuid": det_uuid(MODEL, "key", tag),
        "time": t,
        "color": -1,
        "interpolation": "linear",
        "data_points": [{"x": str(x), "y": str(y), "z": str(z)}],
    }


def build_clip(name: str, root_rot: tuple[float, float, float], root_uuid: str, spin_uuid: str) -> dict:
    """一个 2 秒一圈的 loop clip：root 固定朝向，spin 绕自身 Y 转 360°。

    2 秒一圈是本项目的基准：倍率 1.0 = 32 RPM = 2 秒一圈
    （见 RotationDrive.DEGREES_PER_TICK_AT_1X 与 GearKinematics.SPIN_CLIP_RPM）。
    """
    return {
        "name": name,
        "uuid": det_uuid(MODEL, "clip", name),
        "group_name": MODEL,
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
                "name": f"{MODEL}_root",
                "type": "bone",
                "rotation_global": False,
                "quaternion_interpolation": False,
                "keyframes": [
                    keyframe(f"{name}/root0", 0.0, *root_rot),
                    keyframe(f"{name}/root1", 2.0, *root_rot),
                ],
            },
            spin_uuid: {
                "name": f"{MODEL}_spin",
                "type": "bone",
                "rotation_global": False,
                "quaternion_interpolation": False,
                "keyframes": [
                    keyframe(f"{name}/spin0", 0.0, 0.0, 0.0, 0.0),
                    keyframe(f"{name}/spin1", 2.0, 0.0, 360.0, 0.0),
                ],
            },
        },
    }


def build_model() -> dict:
    elements, groups, outliner, _ = build_elements()
    root_uuid = det_uuid(MODEL, "bone", "root")
    spin_uuid = det_uuid(MODEL, "bone", "spin")
    animations = [build_clip(name, rot, root_uuid, spin_uuid) for name, rot in CLIPS.items()]
    return {
        "meta": {"format_version": "5.0", "model_format": "free", "box_uv": False},
        "name": MODEL,
        "model_identifier": MODEL,
        "visible_box": [1, 1, 0],
        "variable_placeholders": "",
        "variable_placeholder_buttons": [],
        "timeline_setups": [],
        "unhandled_root_fields": {},
        "resolution": {"width": 16, "height": 16},
        "elements": elements,
        "groups": groups,
        "outliner": outliner,
        "textures": [
            texture("roller_wheel.png", "roller_wheel.png", True),
        ],
        "animations": animations,
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    model = build_model()
    if args.dry_run:
        print(f"模型 {MODEL}：{len(model['elements'])} 个元素")
        print("骨骼：", [g["name"] for g in model["groups"]])
        print("clip：", [a["name"] for a in model["animations"]])
        return

    OUT.write_text(json.dumps(model, ensure_ascii=False), encoding="utf-8")
    print(f"已写出 {OUT.relative_to(ROOT)}：{len(model['elements'])} 个元素、"
          f"{len(model['groups'])} 根骨骼、{len(model['animations'])} 个 clip")


if __name__ == "__main__":
    main()
