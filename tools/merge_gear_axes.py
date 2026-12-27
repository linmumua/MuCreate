#!/usr/bin/env python3
"""把齿轮的三个轴向变体合并成**一个骨骼驱动模型**（3 个 clip 覆盖 3 个朝向）。

## 为什么这么做

原来每种齿轮有 3 个模型文件（`create_cogwheel` / `_x` / `_z`），几何是同一套，
只是坐标被烘焙成了不同朝向 —— 等于把同一份几何存了三遍。10 种齿轮就是 30 个文件。

改成骨骼驱动后，**一份几何 + 两层骨骼 + 三个 clip**：

```
root（朝向层）—— 固定 rotation，把 Y 轴几何摆成目标轴向
└── spin（自转层）—— 绕自身 Y 轴 0°→360° 循环
    └── 所有元素
```

子骨骼的自转轴会跟着父骨骼一起转，所以：
- `spin`   ：root (0,0,0)      → 自转轴 = 世界 Y
- `spin_x` ：root (0,0,90)     → 自转轴 = 世界 X
- `spin_z` ：root (90,0,0)     → 自转轴 = 世界 Z

这样 30 个文件降到 10 个，且轴向切换只改 clip 名，不用再挑模型文件。

## 口径确认

- `Tracker` 只暴露整体 `rotation()` / `scaler()`，**不能运行时改单个骨骼**，
  所以轴向只能靠预烘焙 clip 表达（这也是本脚本必须生成 3 个 clip 的原因）。
- `ModelGroup` 原生支持 `origin` 与 `rotation`，骨骼固定旋转是合法的。

用法：
    python tools/merge_gear_axes.py --dry-run
    python tools/merge_gear_axes.py
"""

from __future__ import annotations

import argparse
import copy
import json
import shutil
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MODELS = ROOT / "models"

# 命名空间固定，保证每次生成 uuid 一致（避免反复构建产生 diff）
NS = uuid.UUID("6f9c1e2a-4d3b-5a71-9c8e-2b1f0a7d4c33")

# 需要合并的齿轮基名（每个基名原本有 3 个变体）
BASES = [
    "cogwheel", "large_cogwheel", "shaft", "gearbox",
    "andesite_encased_cogwheel", "andesite_encased_large_cogwheel", "andesite_encased_shaft",
    "brass_encased_cogwheel", "brass_encased_large_cogwheel", "brass_encased_shaft",
]

# 三个 clip → 父骨骼（朝向层）的固定旋转
# 轴向推导依据：基础几何的自转轴沿 Y（元素坐标 -8..8 落在 Y 上）。
# 绕 Z 转 90° 把 Y 轴转到 X；绕 X 转 90° 把 Y 轴转到 Z。
CLIPS = {
    "spin": (0.0, 0.0, 0.0),
    "spin_x": (0.0, 0.0, 90.0),
    "spin_z": (90.0, 0.0, 0.0),
}


def det_uuid(*parts: str) -> str:
    return str(uuid.uuid5(NS, "/".join(parts)))


def build(doc: dict, base: str) -> dict:
    """把单个轴向模型改造成「root + spin 两层骨骼 + 3 clip」的结构。"""
    name = doc.get("name") or base
    root_uuid = det_uuid(base, "root")
    spin_uuid = det_uuid(base, "spin")

    # 1) 两层骨骼：root 无父，spin 挂在 root 下
    root = {
        "name": f"{name}_root",
        "uuid": root_uuid,
        "origin": [0, 0, 0],
        "rotation": [0, 0, 0],
        "color": 0,
        "children": [spin_uuid],
        "isOpen": True,
        "locked": False,
        "visibility": True,
        "export": True,
        "autouv": 0,
    }
    spin = {
        "name": f"{name}_spin",
        "uuid": spin_uuid,
        "origin": [0, 0, 0],
        "rotation": [0, 0, 0],
        "color": 0,
        "children": [e.get("uuid") for e in (doc.get("elements") or [])],
        "isOpen": True,
        "locked": False,
        "visibility": True,
        "export": True,
        "autouv": 0,
    }
    doc["groups"] = [root, spin]
    # outliner 必须把**骨骼**写成嵌套对象 `{uuid, isOpen, children}`，
    # 只有**元素**才写 uuid 字符串。
    #
    # 踩过的坑：把子骨骼写成纯 uuid 字符串时，BetterModel 会当成元素引用去找
    # （ModelOutliner$Reference），找不到就 Objects.requireNonNull 抛 NPE，
    # 整个模型加载失败（日志表现为 "Reason: null" + ModelOutliner$Reference.toBlueprint）。
    doc["outliner"] = [{
        "uuid": root_uuid,
        "isOpen": True,
        "children": [{
            "uuid": spin_uuid,
            "isOpen": True,
            "children": [e.get("uuid") for e in (doc.get("elements") or [])],
        }],
    }]

    # 2) 三个 clip：root 固定朝向，spin 自转
    template = (doc.get("animations") or [{}])[0]
    anims = []
    for clip_name, root_rot in CLIPS.items():
        anim = {
            "name": clip_name,
            "uuid": det_uuid(base, "clip", clip_name),
            "group_name": name,
            "loop": "loop",
            "length": 2.0,
            "snapping": 24,
            "override": False,
            "anim_time_update": "",
            "blend_weight": "",
            "start_delay": "",
            "loop_delay": "",
            "animators": {
                # 朝向层：整段保持固定角度（两端同值 = 不旋转，只做朝向）
                root_uuid: {
                    "name": f"{name}_root",
                    "type": "bone",
                    "rotation_global": False,
                    "quaternion_interpolation": False,
                    "keyframes": [{
                        "channel": "rotation",
                        "uuid": det_uuid(base, "clip", clip_name, "root"),
                        "time": 0.0,
                        "color": -1,
                        "interpolation": "linear",
                        "data_points": [{"x": str(root_rot[0]),
                                         "y": str(root_rot[1]),
                                         "z": str(root_rot[2])}],
                    }, {
                        "channel": "rotation",
                        "uuid": det_uuid(base, "clip", clip_name, "root2"),
                        "time": 2.0,
                        "color": -1,
                        "interpolation": "linear",
                        "data_points": [{"x": str(root_rot[0]),
                                         "y": str(root_rot[1]),
                                         "z": str(root_rot[2])}],
                    }],
                },
                # 自转层：绕自身 Y 轴 0 → 360
                spin_uuid: {
                    "name": f"{name}_spin",
                    "type": "bone",
                    "rotation_global": False,
                    "quaternion_interpolation": False,
                    "keyframes": [{
                        "channel": "rotation",
                        "uuid": det_uuid(base, "clip", clip_name, "spin"),
                        "time": 0.0,
                        "color": -1,
                        "interpolation": "linear",
                        "data_points": [{"x": "0", "y": "0.0", "z": "0"}],
                    }, {
                        "channel": "rotation",
                        "uuid": det_uuid(base, "clip", clip_name, "spin2"),
                        "time": 2.0,
                        "color": -1,
                        "interpolation": "linear",
                        "data_points": [{"x": "0", "y": "360.0", "z": "0"}],
                    }],
                },
            },
        }
        anims.append(anim)
    doc["animations"] = anims

    # 元素不设 origin 旋转，全部挂在 spin 下（element 本身的 origin 保持 0）
    for el in (doc.get("elements") or []):
        el["origin"] = el.get("origin") or [0, 0, 0]

    return doc


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    backup = ROOT / "build" / "models-axis-variants-backup"
    ok = 0
    missing = []
    for base in BASES:
        src = MODELS / f"create_{base}.bbmodel"
        if not src.is_file():
            missing.append(base)
            continue
        doc = json.loads(src.read_text(encoding="utf-8"))
        merged = build(copy.deepcopy(doc), f"create_{base}")
        n_clips = len(merged["animations"])
        n_els = len(merged.get("elements") or [])
        print(f"{'[dry] ' if args.dry_run else ''}create_{base:38s} elements={n_els} clips={n_clips}")
        if args.dry_run:
            ok += 1
            continue
        # 备份三个变体后写回合并版
        backup.mkdir(parents=True, exist_ok=True)
        for suffix in ("", "_x", "_z"):
            p = MODELS / f"create_{base}{suffix}.bbmodel"
            if p.is_file():
                shutil.copy2(p, backup / p.name)
                if suffix:  # _x / _z 不再需要
                    p.unlink()
        src.write_text(json.dumps(merged, ensure_ascii=False), encoding="utf-8")
        ok += 1

    print(f"\n合并完成 {ok} 个（3 变体 → 1 模型 3 clip）")
    if missing:
        print("缺少基名:", ", ".join(missing))
    if not args.dry_run:
        print(f"原变体已备份到 {backup.relative_to(ROOT)}")
        print(f"models/ 现有 bbmodel: {len(list(MODELS.glob('*.bbmodel')))} 个")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
