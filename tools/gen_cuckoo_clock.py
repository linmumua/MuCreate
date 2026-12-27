#!/usr/bin/env python3
"""生成布谷鸟钟（CE 家具 `create:cuckoo_clock`）的状态动画模型。

## 为什么只需要画"会动的几件"

上游 `create:block/cuckoo_clock/block.json` 的 10 个元素只有底座 / 箱体 / 屋顶 / 钟面 / 钟面中心，
**没有指针、没有摆、没有布谷鸟** —— 那三样在 Create 里是 BlockEntity 另渲的。
CE 家具的 item_display 用的是同一个 block.json，所以本模型只要画这三件，
与外壳**不会重复**（这是这里能做成样板件的前提：其余机器件的静态模型本身就把动件画进去了，
必须先在资源包里补一份"去掉动件的外壳模型"，那属于 `resourcepack/**`，不在本次改动范围）。

```
create_cuckoo_clock_root      （不动的骨骼层，本模型不放几何）
├── create_cuckoo_clock_hour   （时针，pivot = 钟面中心）
├── create_cuckoo_clock_minute （分针，pivot = 钟面中心）
├── create_cuckoo_clock_pendulum（钟摆，pivot = 摆轴）
└── create_cuckoo_clock_bird   （布谷鸟，pivot = 巢口上沿）
```

## clip（名字必须与 StateClips.CUCKOO_CLOCK 完全一致）

| clip | 时长 | 播放方式 | 内容 |
| --- | --- | --- | --- |
| `tick` | 60 s | LOOP | 分针 0→360°、时针 0→30°（1 分钟一圈，秒针跳动由 1 秒一格的关键帧给出） |
| `swing` | 2 s | LOOP | 摆锤 ±15° 往复 |
| `chime` | 3 s | HOLD_ON_LAST | 布谷鸟摆出 → 停留 → 收回 |

`tick` / `swing` 是**常驻**片段，挂上 tracker 就一直循环，不需要任何每秒事件；
`chime` 是**一次性**片段，由 `StateAnimator.trigger` 点火（整点 / 右键）。

## 坐标口径

bbmodel 原点在方块中心（上游 Java 原点在方块角，统一减 8）。
钟面在上游是 z = 1.75 的一片平面（朝北），换算到 bbmodel 是 z = -6.25；
指针必须画在**钟面之前**（z 更小，即 -6.9 附近），否则会被钟面挡住看不见。

用法：
    python tools/gen_cuckoo_clock.py            # 写 models/create_cuckoo_clock.bbmodel
    python tools/gen_cuckoo_clock.py --dry-run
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
OUT = ROOT / "models" / "create_cuckoo_clock.bbmodel"

MODEL = "create_cuckoo_clock"
NS = uuid.UUID("6f9c1e2a-4d3b-5a71-9c8e-2b1f0a7d4c33")

# 骨骼 pivot（bbmodel 坐标）：钟面中心 / 摆轴 / 巢口
DIAL = [0.0, -2.0, -6.25]
PENDULUM_PIVOT = [0.0, -3.0, -7.4]
# 巢口：布谷鸟平时**缩在箱体内部**（被外壳挡住），报时绕 X 正转 70° 摆出前脸。
# 为什么藏在箱内而不是挂在外面：静态外壳（block.json）本身没有鸟，鸟如果一直露在外面
# 就成了"永久多出来一个部件"；藏在箱内则只有报时才出现，而且不需要 position 关键帧。
BIRD_PIVOT = [0.0, 2.4, -4.6]

FACES = ("north", "south", "east", "west", "up", "down")


def det_uuid(*parts: str) -> str:
    return str(uuid.uuid5(NS, "/".join(parts)))


def cube(name: str, frm, to, tex: int, uv, rotation=None) -> dict:
    el = {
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
    if rotation is not None:
        el["rotation"] = list(rotation)
    return el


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
        "name": f"{MODEL}_{name}",
        "uuid": det_uuid(MODEL, "bone", name),
        "origin": list(origin),
        "parent": None,
        "children": children,
    }


def build() -> dict:
    # 贴图槽：0 = cuckoo_clock（木质钟面，用作指针/箱体细节），1 = brass_block（布谷鸟的黄铜色）
    uv_clock = [0.0, 0.0, 32.0, 32.0]
    uv_brass = [0.0, 0.0, 16.0, 16.0]

    elements = [
        # 时针：从钟面中心向上伸 2.2
        cube("HourHand", [-0.4, DIAL[1], -7.0], [0.4, DIAL[1] + 2.2, -6.6], 0, uv_clock),
        # 分针：更长，画在时针**前面**（z 更小），避免共面
        cube("MinuteHand", [-0.3, DIAL[1], -7.2], [0.3, DIAL[1] + 3.4, -7.0], 0, uv_clock),
        # 摆锤：从摆轴向下挂
        cube("Pendulum", [-0.5, PENDULUM_PIVOT[1] - 4.6, -7.6],
             [0.5, PENDULUM_PIVOT[1], -7.2], 0, uv_clock),
        # 摆锤配重（末端加宽，摆动才看得出来）
        cube("PendulumBob", [-1.1, PENDULUM_PIVOT[1] - 5.4, -7.9],
             [1.1, PENDULUM_PIVOT[1] - 4.2, -6.9], 1, uv_brass),
        # 布谷鸟：一条小木鸟 + 尖嘴。整体落在箱体内部（Java z 2.1..3.3，箱体前脸在 z=2.0），
        # 与外壳**不共面**，静止时被外壳完全遮住。
        cube("Bird", [-0.7, BIRD_PIVOT[1] - 1.5, -5.9],
             [0.7, BIRD_PIVOT[1], -4.7], 1, uv_brass),
        cube("BirdBeak", [-0.25, BIRD_PIVOT[1] - 1.0, -5.4],
             [0.25, BIRD_PIVOT[1] - 0.4, -5.0], 0, uv_clock),
    ]

    groups = [
        bone("root", [0.0, 0.0, 0.0], [
            det_uuid(MODEL, "bone", "hour"),
            det_uuid(MODEL, "bone", "minute"),
            det_uuid(MODEL, "bone", "pendulum"),
            det_uuid(MODEL, "bone", "bird"),
        ]),
        bone("hour", DIAL, [det_uuid(MODEL, "element", "HourHand")]),
        bone("minute", DIAL, [det_uuid(MODEL, "element", "MinuteHand")]),
        bone("pendulum", PENDULUM_PIVOT, [
            det_uuid(MODEL, "element", "Pendulum"),
            det_uuid(MODEL, "element", "PendulumBob"),
        ]),
        bone("bird", BIRD_PIVOT, [
            det_uuid(MODEL, "element", "Bird"),
            det_uuid(MODEL, "element", "BirdBeak"),
        ]),
    ]

    def leaf(name: str, children: list[str]) -> dict:
        return {"uuid": det_uuid(MODEL, "bone", name), "isOpen": True, "children": children}

    outliner = [{
        "uuid": det_uuid(MODEL, "bone", "root"),
        "isOpen": True,
        "children": [
            leaf("hour", [det_uuid(MODEL, "element", "HourHand")]),
            leaf("minute", [det_uuid(MODEL, "element", "MinuteHand")]),
            leaf("pendulum", [det_uuid(MODEL, "element", "Pendulum"),
                              det_uuid(MODEL, "element", "PendulumBob")]),
            leaf("bird", [det_uuid(MODEL, "element", "Bird"),
                          det_uuid(MODEL, "element", "BirdBeak")]),
        ],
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
            texture("cuckoo_clock.png", "cuckoo_clock.png", True),
            texture("brass_block.png", "brass_block.png", False),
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
        "name": f"{MODEL}_{bone_name}",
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
    root_id = det_uuid(MODEL, "bone", "root")

    # ---- tick：60 秒一圈。分针每秒跳 6°，时针每秒 0.5°。
    # 秒跳用"同一角度写两帧"实现：线性插值下 (t, A) → (t+0.4, A) 会把位移压进最后 0.4 秒，
    # 肉眼是"跳"，不是"匀速扫"。
    minute_keys, hour_keys = [], []
    for s in range(61):
        t = float(s)
        minute_keys.append(kf("tick", "minute", f"a{s}", t, 0.0, 0.0, -6.0 * s))
        minute_keys.append(kf("tick", "minute", f"b{s}", min(t + 0.4, 60.0), 0.0, 0.0, -6.0 * s))
        hour_keys.append(kf("tick", "hour", f"a{s}", t, 0.0, 0.0, -0.5 * s))
    tick = clip("tick", 60.0, "loop", {
        root_id: animator("root", [kf("tick", "root", "0", 0.0, 0.0, 0.0, 0.0),
                                   kf("tick", "root", "1", 60.0, 0.0, 0.0, 0.0)]),
        det_uuid(MODEL, "bone", "minute"): animator("minute", minute_keys),
        det_uuid(MODEL, "bone", "hour"): animator("hour", hour_keys),
    })

    # ---- swing：2 秒往复，摆锤绕 Z ±15°
    swing = clip("swing", 2.0, "loop", {
        root_id: animator("root", [kf("swing", "root", "0", 0.0, 0.0, 0.0, 0.0),
                                   kf("swing", "root", "1", 2.0, 0.0, 0.0, 0.0)]),
        det_uuid(MODEL, "bone", "pendulum"): animator("pendulum", [
            kf("swing", "pendulum", "0", 0.0, 0.0, 0.0, 15.0),
            kf("swing", "pendulum", "1", 1.0, 0.0, 0.0, -15.0),
            kf("swing", "pendulum", "2", 2.0, 0.0, 0.0, 15.0),
        ]),
    })

    # ---- chime：3 秒，布谷鸟绕 X 摆出 → 停留 → 收回
    chime = clip("chime", 3.0, "hold", {
        root_id: animator("root", [kf("chime", "root", "0", 0.0, 0.0, 0.0, 0.0),
                                   kf("chime", "root", "1", 3.0, 0.0, 0.0, 0.0)]),
        # 绕 X 正转 70 度：布谷鸟的质心在 pivot 的 -y/-z 侧，R_x(+70) 把它送到
        # (y'=+0.73, z'=-1.06)，即"向上、向前"钻出巢口（推导见文件头）。
        det_uuid(MODEL, "bone", "bird"): animator("bird", [
            kf("chime", "bird", "0", 0.0, 0.0, 0.0, 0.0),
            kf("chime", "bird", "1", 0.5, 70.0, 0.0, 0.0),
            kf("chime", "bird", "2", 1.2, 55.0, 0.0, 0.0),
            kf("chime", "bird", "3", 1.9, 70.0, 0.0, 0.0),
            kf("chime", "bird", "4", 2.5, 0.0, 0.0, 0.0),
            kf("chime", "bird", "5", 3.0, 0.0, 0.0, 0.0),
        ]),
    })
    return [tick, swing, chime]


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    model = build()
    if args.dry_run:
        print(f"模型 {MODEL}：{len(model['elements'])} 个元素")
        print("骨骼：", [g["name"] for g in model["groups"]])
        print("clip：", [(a["name"], a["length"], a["loop"]) for a in model["animations"]])
        return

    OUT.write_text(json.dumps(model, ensure_ascii=False), encoding="utf-8")
    print(f"已写出 {OUT.relative_to(ROOT)}：{len(model['elements'])} 个元素、"
          f"{len(model['groups'])} 根骨骼、{len(model['animations'])} 个 clip")


if __name__ == "__main__":
    main()
