#!/usr/bin/env python3
"""生成 8 件"运动层"物品模型（旋转层之外的平移层 / 数值旋转层 / 多轴旋转层）。

背景
----
`tools/extract_spin_model.py` 只处理「恰好 1 根 `_spin`、所有元素挂在它下面」的纯自转件。
下列 8 件各有额外的非自转运动，无法进 spin 层，需要独立几何：

| ceId | 运动 | 模型 | 消费方 |
|---|---|---|---|
| gearbox | 4 根半轴各自绕自身轴转 | `gearbox_motion_shaft.json` | MotionLayers 多轴层（4 份） |
| mechanical_piston / sticky_mechanical_piston | 活塞杆 + 头沿 Y 平移 | `*_motion_rod.json` | MotionLayers 平移层 |
| rope_pulley | 绳沿 Y 平移（下垂） | `rope_pulley_motion_rope.json` | MotionLayers 平移层 |
| hose_pulley | 软管沿 Y 平移 | `hose_pulley_motion_hose.json` | MotionLayers 平移层 |
| elevator_pulley | 两条带沿 Y 平移 | `elevator_pulley_motion_belt.json` | MotionLayers 平移层 |
| speedometer / stressometer | 指针绕 Z 数值旋转 | `*_motion_needle.json` | MotionLayers 数值旋转层 |

几何来源
--------
- gearbox 直接取上游 `create-1.21.1-6.0.10.jar` 的 `assets/create/models/block/shaft_half.json`
  （单根半轴 `[6,6,8]→[10,10,16]`，+Z 朝向；4 份由运行时基座旋转摆到 ±X/±Z）。
- 其余件取本地 `models/create_<id>.bbmodel` 里对应骨骼的元素坐标（已按 +8 换算进 0..16 方块空间），
  复用 `extract_spin_model` 的 `_convert_elements` / `_texture_table` / `legalize_element`，
  保证 UV / 贴图 / 合法性口径与旋转层完全一致。
- 仪表指针先按骨骼 pivot 平移到模型中心，使运行时绕 pivot 旋转即可（pivot 见下方常量）。

约定
----
- 输出到 `craftengine/create/resourcepack/assets/create/models/block/`；
- 坐标为 Minecraft 方块模型 0..16 像素空间（bbmodel +8）；
- 所有元素必须是 cube（与旋转层同口径）；UV 走 `legalize_element` 合法化。

用法
----
    python tools/extract_motion_models.py            # 生成全部模型
    python tools/extract_motion_models.py --check     # 只校验已有模型是否最新（CI 用）
"""
from __future__ import annotations

import copy
import json
import sys
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import extract_spin_model as spin  # noqa: E402  —— 复用旋转层的全部转换/贴图/合法化逻辑

ROOT = Path(__file__).resolve().parent.parent
MODEL_DIR = ROOT / "models"
BLOCK_MODEL_DIR = ROOT / "craftengine/create/resourcepack/assets/create/models/block"
TEXTURE_ROOT = ROOT / "craftengine/create/resourcepack/assets/create/textures"
UPSTREAM_JAR = ROOT / "create-1.21.1-6.0.10.jar"

# 仪表指针骨骼 pivot（bbmodel 坐标，块中心为 0），来自 create_speedometer.bbmodel 的 needle_pos 组 origin。
GAUGE_NEEDLE_PIVOT = [-2.25, -2.25, 8.0]

# 每件：源 bbmodel、要提取的元素名（可多个）、输出模型文件名、pivot 平移（None=不平移）。
# elements 顺序即输出顺序。
SPECS: list[dict] = [
    # gearbox 单独处理（取上游 shaft_half），这里留空占位说明
    {"ceId": "mechanical_piston", "elements": ["Rod", "PistonHead"],
     "output": "mechanical_piston_motion_rod.json", "pivot": None},
    {"ceId": "sticky_mechanical_piston", "elements": ["Rod", "PistonHead"],
     "output": "sticky_mechanical_piston_motion_rod.json", "pivot": None},
    {"ceId": "rope_pulley", "elements": ["Rope"],
     "output": "rope_pulley_motion_rope.json", "pivot": None},
    {"ceId": "hose_pulley", "elements": ["Hose"],
     "output": "hose_pulley_motion_hose.json", "pivot": None},
    {"ceId": "elevator_pulley", "elements": ["BeltL", "BeltR"],
     "output": "elevator_pulley_motion_belt.json", "pivot": None},
    # 仪表：只取靠 +Z 正面那根指针（needle_pos），按 pivot 平移到模型中心
    {"ceId": "speedometer", "elements": ["GaugeDial"], "pick": "front_needle",
     "output": "speedometer_motion_needle.json", "pivot": GAUGE_NEEDLE_PIVOT},
    {"ceId": "stressometer", "elements": ["GaugeDial"], "pick": "front_needle",
     "output": "stressometer_motion_needle.json", "pivot": GAUGE_NEEDLE_PIVOT},
]


def _load_bbmodel(ce_id: str) -> dict:
    path = MODEL_DIR / f"create_{ce_id}.bbmodel"
    if not path.is_file():
        raise FileNotFoundError(f"缺少 bbmodel: {path}")
    return json.loads(path.read_text(encoding="utf-8"))


def _select_elements(doc: dict, spec: dict) -> list[dict]:
    """按元素名挑出要导出的元素；仪表特殊：只挑 +Z 正面那根 GaugeDial。"""
    by_name = [e for e in doc.get("elements", [])]
    wanted = spec["elements"]
    picked: list[dict] = []
    for name in wanted:
        candidates = [e for e in by_name if e.get("name") == name]
        if not candidates:
            raise ValueError(f"[{spec['ceId']}] 找不到元素 {name!r}")
        if spec.get("pick") == "front_needle":
            # 两根 GaugeDial：取 z 更靠近 +8（正面）的那根
            candidates.sort(key=lambda e: max(float(v) for v in e["to"]))
            picked.append(candidates[-1])
        else:
            picked.extend(candidates)
    return picked


def _shift_element(element: dict, offset: list[float]) -> dict:
    """复制元素并把 from/to/origin 各轴加上 offset（用于把几何挪到指定 pivot 处）。"""
    out = copy.deepcopy(element)
    for key in ("from", "to"):
        if isinstance(out.get(key), list):
            out[key] = [round(float(out[key][i]) + offset[i], 6) for i in range(3)]
    # 元素自身若带 origin 一并平移（本批元素无旋转，保险起见）
    if isinstance(out.get("origin"), list):
        out["origin"] = [round(float(out["origin"][i]) + offset[i], 6) for i in range(3)]
    return out


def build_part_model(spec: dict) -> dict:
    doc = _load_bbmodel(spec["ceId"])
    selected = _select_elements(doc, spec)
    pivot = spec.get("pivot")
    if pivot:
        # 目标：pivot 落到模型中心。convert_vec 会 +8，因此先把 pivot 从坐标里减掉。
        selected = [_shift_element(e, [-float(v) for v in pivot]) for e in selected]

    elements_out = spin._convert_elements(selected, [])
    uv_scale = spin._texture_uv_width(doc, _all_faces(selected)) or 1.0
    elements_out = [spin.legalize_element(e, uv_scale) for e in elements_out]

    model = {
        "credit": "Made with Blockbench",
        "parent": "block/block",
        "textures": spin._texture_table(doc, TEXTURE_ROOT, f"create_{spec['ceId']}"),
        "elements": elements_out,
    }
    _validate(model, spec["output"])
    return model


def _all_faces(elements: list[dict]) -> dict:
    faces: dict = {}
    for e in elements:
        for k, v in (e.get("faces") or {}).items():
            faces[k] = v
    return faces


def _validate(model: dict, label: str) -> None:
    elements = model.get("elements") or []
    if not elements:
        raise ValueError(f"[{label}] 没有元素")
    for e in elements:
        if not (isinstance(e.get("from"), list) and isinstance(e.get("to"), list)):
            raise ValueError(f"[{label}] 元素 {e.get('name')!r} 缺 from/to")
        for a, b in zip(e["from"], e["to"]):
            import math
            if not (math.isfinite(a) and math.isfinite(b)) or a > b + 1e-6:
                raise ValueError(f"[{label}] 元素 {e.get('name')!r} 坐标非法 {e['from']}..{e['to']}")
        if not e.get("faces"):
            raise ValueError(f"[{label}] 元素 {e.get('name')!r} 没有面")


def build_gearbox_shaft() -> dict:
    """取上游 jar 的 shaft_half.json 作半轴几何（已是 0..16 合法方块模型）。"""
    if not UPSTREAM_JAR.is_file():
        raise FileNotFoundError(f"缺少上游 jar: {UPSTREAM_JAR}（gearbox 半轴几何来源）")
    with zipfile.ZipFile(UPSTREAM_JAR) as zf:
        raw = zf.read("assets/create/models/block/shaft_half.json")
    model = json.loads(raw.decode("utf-8"))
    model.setdefault("credit", "Made with Blockbench")
    model.setdefault("parent", "block/block")
    if not model.get("elements"):
        raise ValueError("shaft_half.json 没有元素")
    return model


def _write_or_check(path: Path, model: dict, check: bool) -> bool:
    text = json.dumps(model, ensure_ascii=False, indent=2) + "\n"
    if check:
        if not path.is_file():
            print(f"缺少模型: {path.name}")
            return False
        if path.read_text(encoding="utf-8") != text:
            print(f"模型过期: {path.name}（请重跑 extract_motion_models.py）")
            return False
        return True
    path.write_text(text, encoding="utf-8")
    print(f"已生成 {path.name}（{len(model['elements'])} 元素）")
    return True


def main() -> int:
    check = "--check" in sys.argv[1:]
    ok = True
    shaft = build_gearbox_shaft()
    ok &= _write_or_check(BLOCK_MODEL_DIR / "gearbox_motion_shaft.json", shaft, check)
    for spec in SPECS:
        model = build_part_model(spec)
        ok &= _write_or_check(BLOCK_MODEL_DIR / spec["output"], model, check)
    if check:
        print("全部模型最新" if ok else "存在过期模型")
        return 0 if ok else 1
    print("运动层模型生成完成")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
