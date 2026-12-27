#!/usr/bin/env python3
"""生成工厂仪表（CE 家具 `create:factory_gauge`）的指针模型。

## 为什么这个模型只有一根指针

CE 家具 `create:factory_gauge` 的 item_display 渲染的是 `create:block/factory_gauge/item`
（见 `craftengine/create/configuration/furniture/generated.yml`），而那份 JSON 里已经画好了
**表盘底板**：

```
[5, 0,   5] → [11, 2, 11]     6×2×6 的底座
[5, 2,   5] → [11, 1.5, 11]   6×6×0.5 的面板，uv 上表面取 factory_panel.png 的 [9,1,15,7]（表盘刻度）
[4, 0.05,4] → [12, 0.05,12]   8×8 的安装法兰
[4.5,1.25,10.5] → [5.5,2.25,11.5] 及两块 ±45° 斜板  南侧的旋钮与托架
```

也就是说**刻度盘在外壳里，指针不在**（上游 `assets/create/models/block/factory_gauge/block.json`
是**没有任何元素**的空壳 —— 整个方块由 BlockEntityRenderer 画，这也是 CE 那边改用 `item` 变体的原因）。
按与 `create_cuckoo_clock` 相同的口径（`tools/gen_cuckoo_clock.py` 的文件头），
本模型只画"外壳里没有的那一件"：**指针**。指针与刻度盘不重叠，不会出现重影。

## 骨骼与 clip

```
create_factory_gauge_root       （不动的骨骼层，本模型不放几何）
└── needle_pos                  （指针，pivot = 表盘圆心，绕 Y 轴转）
```

| clip | 时长 | 播放方式 | 内容 |
| --- | --- | --- | --- |
| `needle_0` … `needle_18` | 0.25 s | hold | 指针绕 Y 轴转 `-5.625° × k` |

clip 名与档位口径**完全复用** `GaugeDial`（`plugin/.../gear/GaugeDial.kt`）：

* `GaugeDial.LEVELS = 19`、`STEP = 0.0625`、`angleOf(k) = -90° × k × STEP = -5.625° × k`；
* `GaugeDial.clipOf(k) = "needle_<k>"`（不补零）。

所以后续接驱动时不需要改本脚本，也不需要改 `GaugeDial` —— 直接把
`GaugeDial.clipOf(level)` 当 clip 名播出去即可（与 `TrackerRegistry.applyGaugeNow`
对速度表/应力表的做法一致：priority 10 + override + HOLD_ON_LAST）。

## 为什么只有一个 needle_pos（没有 needle_neg）

速度表/应力表是**竖直**的，两面都露在外面，所以有 `needle_pos` / `needle_neg` 两根指针
（见 `tools/gen_kinetic_parts.py` 的 GAUGES 段）。工厂仪表是**平放**的一块 6×6 面板，
只有朝上的一面有刻度，因此只需要一根指针，也不需要 `spin`（它自己不是传动件，
没有穿过它的轴）。

指针骨骼名仍按族内约定用 `needle_` 前缀（Kotlin 侧按 `name.startsWith("needle")` 选骨骼），
但**不要**给这台机器加 `needle_neg`：多一根没有几何的空骨骼只会让"档位 clip 有没有生效"
更难判断。

## 坐标口径（这一件最容易错）

bbmodel 坐标 = 上游 JSON 坐标 − 8 + 16 × CE 的 `item_display.translation`，逐轴。

推导：CE 在 `display_transform: none` 下把模型以**实体原点（方块中心）**为基准
按"模型像素 8 对齐实体位置"渲染，即
`世界偏移 = (模型像素 − 8) / 16 + translation`（口径见 `tools/gen_ce_config.py`
的 `display_translation`）；BetterModel 把模型像素直接按 `q / 16` 相对承载实体摆放，
而承载实体就生成在方块中心（`StateAnimator.attach` 里的 `x+0.5, y+0.5, z+0.5`）。
两者相等解出 `q = p − 8 + 16 × translation`。

* `create:factory_gauge` 的 `translation` 是 `0.0,0.5,0.0`（不是 0！），
  于是 `q_x = p_x − 8`、`q_z = p_z − 8`，**`q_y = p_y`**；
* 与布谷鸟钟（`translation` 缺省为 0，`q = p − 8`）不同，Y 轴这里不能减 8 ——
  减了指针会掉到方块底部以下（比外壳低半个方块），而且不会有任何报错。

据此：刻度盘上表面在 `p_y = 2` → **`q_y = 2`**，圆心 `p = (8, 8)` → **`q = (0, 0)`**。
指针画在 `q_y = 2.15 … 2.65`（离刻度面留 0.15 像素，避免共面闪烁），
刃身沿 `−Z` 伸出 2.5 像素（刻度盘半径 3，留出边距），另带一个 1.2×1.2 的轴心帽。

朝零位 = 指向 `−Z`；绕 +Y 转负角把 `−Z` 扫向 `+X`，即**俯视顺时针**，与仪表一致。

用法：
    python tools/gen_factory_gauge.py            # 写 models/create_factory_gauge.bbmodel
    python tools/gen_factory_gauge.py --dry-run
"""

from __future__ import annotations

import argparse
import json
import sys
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(Path(__file__).resolve().parent))

from java_model_to_bbmodel import data_uri, png_size  # noqa: E402

TEX_DIR = ROOT / "craftengine" / "create" / "resourcepack" / "assets" / "create" / "textures" / "block"
OUT = ROOT / "models" / "create_factory_gauge.bbmodel"

MODEL = "create_factory_gauge"
NS = uuid.UUID("3d7a5c18-62b4-5e9f-8a41-9c0d1b6e5f27")

# 与 GaugeDial 保持一致的档位口径（改动前先改 GaugeDial.kt 与它的测试）
GAUGE_LEVELS = 19
GAUGE_DEG_PER_LEVEL = -5.625      # = -90° × 0.0625，见 GaugeDial.angleOf

# 指针 pivot（bbmodel 坐标）：刻度盘圆心正上方
NEEDLE_PIVOT = [0.0, 2.4, 0.0]

FACES = ("north", "south", "east", "west", "up", "down")


def det_uuid(*parts: str) -> str:
    return str(uuid.uuid5(NS, "/".join(parts)))


def cube(name: str, frm, to, tex: int, uv) -> dict:
    return {
        "name": name,
        "box_uv": False,
        "render_order": "default",
        "locked": False,
        "allow_mirror_modeling": True,
        "from": list(frm),
        "to": list(to),
        "autouv": 0,
        "color": 0,
        "origin": [0.0, 0.0, 0.0],
        "faces": {f: {"uv": uv, "texture": tex, "rotation": 0.0} for f in FACES},
        "type": "cube",
        "uuid": det_uuid(MODEL, "element", name),
    }


def texture(name: str, png: str, default: bool) -> dict:
    path = TEX_DIR / png
    size = png_size(path)
    if size is None:
        raise SystemExit(f"贴图缺失：{path}")
    w, h = size
    return {
        "name": name, "path": "", "folder": "", "namespace": "", "id": "", "group": "",
        "width": w, "height": h, "uv_width": w, "uv_height": h,
        "particle": default, "use_as_default": default, "layers_enabled": False,
        "sync_to_project": "", "render_mode": "default", "render_sides": "auto",
        "pbr_channel": "color", "frame_time": 1, "frame_order_type": "loop",
        "frame_order": "", "frame_interpolate": False, "visible": True, "internal": True,
        "saved": False, "uuid": det_uuid(MODEL, "texture", name), "source": data_uri(path),
    }


def bone(name: str, origin, children: list[str]) -> dict:
    return {
        "name": name if name.startswith("needle") else f"{MODEL}_{name}",
        "uuid": det_uuid(MODEL, "bone", name),
        "origin": list(origin),
        "parent": None,
        "children": children,
    }


def build() -> dict:
    # 贴图槽：0 = gauge.png（指针刃身，与速度表同一块材质），1 = industrial_iron_block.png（轴心帽）
    uv_blade = [13.5, 4.0, 16.0, 4.5]
    uv_hub = [0.0, 0.0, 4.0, 4.0]

    py = NEEDLE_PIVOT[1]
    elements = [
        # 刃身：沿 -Z 伸出 2.5，宽 0.8，厚 0.5；贴刻度面但留 0.15 间隙（共面会闪）
        cube("Needle", [-0.4, py - 0.25, -2.5], [0.4, py + 0.25, 0.0], 0, uv_blade),
        # 轴心帽：盖住旋转中心，让"指针在转"看得出来（绕自身中心转，形状不晃）
        cube("NeedleHub", [-0.6, py - 0.25, -0.6], [0.6, py + 0.25, 0.6], 1, uv_hub),
    ]

    groups = [
        bone("root", [0.0, 0.0, 0.0], [det_uuid(MODEL, "bone", "needle_pos")]),
        bone("needle_pos", NEEDLE_PIVOT, [
            det_uuid(MODEL, "element", "Needle"),
            det_uuid(MODEL, "element", "NeedleHub"),
        ]),
    ]

    outliner = [{
        "uuid": det_uuid(MODEL, "bone", "root"),
        "isOpen": True,
        "children": [{
            "uuid": det_uuid(MODEL, "bone", "needle_pos"),
            "isOpen": True,
            "children": [
                det_uuid(MODEL, "element", "Needle"),
                det_uuid(MODEL, "element", "NeedleHub"),
            ],
        }],
    }]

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
            texture("gauge.png", "gauge.png", True),
            texture("industrial_iron_block.png", "industrial_iron_block.png", False),
        ],
        "animations": build_animations(),
    }


def kf(clip: str, bone_name: str, tag: str, t: float, x: float, y: float, z: float) -> dict:
    return {
        "channel": "rotation",
        "uuid": det_uuid(MODEL, "key", f"{clip}/{bone_name}/{tag}"),
        "time": round(t, 3),
        "color": -1,
        "interpolation": "linear",
        "data_points": [{"x": str(x), "y": str(y), "z": str(z)}],
    }


def animator(bone_name: str, keys: list[dict]) -> dict:
    return {
        "name": f"{MODEL}_{bone_name}" if not bone_name.startswith("needle") else bone_name,
        "type": "bone",
        "rotation_global": False,
        "quaternion_interpolation": False,
        "keyframes": keys,
    }


def clip(name: str, length: float, loop: str, animators: dict) -> dict:
    return {
        "name": name,
        "uuid": det_uuid(MODEL, "clip", name),
        "group_name": MODEL,
        "loop": loop,
        "length": length,
        "snapping": 24,
        "override": False,
        "anim_time_update": "",
        "blend_weight": "",
        "start_delay": "",
        "loop_delay": "",
        "animators": animators,
    }


def build_animations() -> list[dict]:
    needle_id = det_uuid(MODEL, "bone", "needle_pos")
    anims = []
    # 每个档位一条 clip：唯一关键帧在 0.25s，与速度表/应力表的 needle_<k> 完全同构
    # （`TrackerRegistry.applyGaugeNow` 用 HOLD_ON_LAST 播，播完停在末帧 = 停在那一档）。
    for k in range(GAUGE_LEVELS):
        name = f"needle_{k}"
        angle = GAUGE_DEG_PER_LEVEL * k
        anims.append(clip(name, 0.25, "hold", {
            needle_id: animator("needle_pos", [kf(name, "needle_pos", "0", 0.25, 0.0, angle, 0.0)]),
        }))
    return anims


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    model = build()
    if args.dry_run:
        print(f"模型 {MODEL}：{len(model['elements'])} 个元素")
        print("骨骼：", [g["name"] for g in model["groups"]])
        print("clip：", [(a["name"], a["length"], a["loop"]) for a in model["animations"]][:3],
              f"… 共 {len(model['animations'])} 条")
        return

    OUT.write_text(json.dumps(model, ensure_ascii=False), encoding="utf-8")
    print(f"已写出 {OUT.relative_to(ROOT)}：{len(model['elements'])} 个元素、"
          f"{len(model['groups'])} 根骨骼、{len(model['animations'])} 个 clip")


if __name__ == "__main__":
    main()
