#!/usr/bin/env python3
"""把齿轮模型的「中轴」贴图换成斜纹，让轴转动时肉眼可见。

## 背景

用户反馈「齿轮转了但中轴不转」。查实结论：

* 中轴（`Axis` 元素，4×16×4 正方截面柱）**确实在转**——它挂在 `_spin` 骨骼下，
  与齿轮共用同一条自转动画；
* 但它的贴图 `cogwheel_axis.png` 是**竖向条纹**（条纹平行于旋转轴），
  且截面是正方形——转 90° 后与原形完全重合，**视觉上等于静止**。

已核实 Create 原版的 shaft 模型同样是 4×16×4 方柱 + 竖纹贴图（`create:block/axis`），
原版里轴转起来同样看不出来——玩家是从齿轮齿的旋转与传动声感知转动的。

但用户希望轴「看起来在转」，所以这里生成一张 **45° 斜纹贴图**替换轴侧面：
斜纹绕轴旋转时会产生明显的流动感，是目前最小改动的可见化方案。

## 改动口径

* 只替换 `Axis` 元素**四个侧面**（north/south/east/west）的贴图；
* **端面（up/down）保留 `axis_top.png`**——端面是轴头，不该有斜纹；
* 新贴图以 base64 内嵌进 bbmodel（与现有贴图同一存储方式）；
* 元素 uv 坐标保持不变（仍按 0..16 像素空间映射）。

用法：
    python tools/apply_axis_stripes.py --dry-run
    python tools/apply_axis_stripes.py
"""

from __future__ import annotations

import argparse
import base64
import copy
import io
import json
import shutil
import uuid
from pathlib import Path

from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parent.parent
MODELS = ROOT / "models"
BACKUP = ROOT / "build" / "models-before-axis-stripes"

BASES = [
    "cogwheel", "large_cogwheel", "shaft", "gearbox",
    "andesite_encased_cogwheel", "andesite_encased_large_cogwheel", "andesite_encased_shaft",
    "brass_encased_cogwheel", "brass_encased_large_cogwheel", "brass_encased_shaft",
]

SIDE_FACES = ("north", "south", "east", "west")


def make_stripe_texture(size: int = 32) -> str:
    """生成 45° 斜纹 PNG 的 data URL。

    **尺寸必须与模型里其他贴图一致（32×32）**：模型的 uv 坐标是按 32 像素空间写的
    （例如轴侧面 uv `[6,0,10,16]`），如果这里用 16×16，uv 0..16 只会覆盖贴图的一半，
    斜纹会被拉伸错位——实测踩过，表现为「齿轮材质看起来不对」。

    配色取自原版 `create:block/axis` 的实际色板（灰绿金属调，98..130 亮度区间），
    做成**低对比**斜纹：转动时纹理会流动、能看出在转，但不会像高亮装饰条那样
    与周围质感脱节——第一版用 78..150 的强对比灰，游戏里看着就是「材质不对」。
    """
    im = Image.new("RGB", (size, size), (0, 0, 0))
    # 原版色板（按出现频次）：暗/中/亮三档，色相偏灰绿
    dark = (90, 93, 90)
    mid = (105, 110, 105)
    light = (121, 126, 123)
    for y in range(size):
        for x in range(size):
            band = (x + y) % 8
            c = dark if band == 0 else light if band == 4 else mid
            im.putpixel((x, y), c)
    buf = io.BytesIO()
    im.save(buf, format="PNG")
    return "data:image/png;base64," + base64.b64encode(buf.getvalue()).decode("ascii")


def stable_uuid(*parts: str) -> str:
    return str(uuid.uuid5(uuid.UUID("6f9c1e2a-4d3b-5a71-9c8e-2b1f0a7d4c33"), "/".join(parts)))


def apply(doc: dict, name: str, stripe_url: str) -> list[str]:
    """把斜纹贴图接进模型并改写 Axis 侧面引用，返回改动摘要。"""
    textures = doc.get("textures") or []
    notes: list[str] = []

    # 1) 若已有斜纹贴图条目则复用，否则追加一张
    stripe_idx = next(
        (i for i, t in enumerate(textures) if (t.get("name") or "") == "axis_stripes.png"),
        None,
    )
    if stripe_idx is None:
        textures.append({
            "name": "axis_stripes.png",
            "path": "",
            "folder": "",
            "namespace": "",
            "id": str(len(textures)),
            "group": "",
            # 与同模型其他贴图保持 32×32，uv 空间才对得上
            "width": 32,
            "height": 32,
            "uv_width": 32,
            "uv_height": 32,
            "particle": False,
            "use_as_default": False,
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
            "uuid": stable_uuid(name, "stripes"),
            "source": stripe_url,
        })
        stripe_idx = len(textures) - 1
        notes.append("新增斜纹贴图 axis_stripes.png")

    # 2) Axis 元素：四个侧面换贴图，端面保留
    axis_count = 0
    for el in (doc.get("elements") or []):
        el_name = (el.get("name") or "")
        if "axis" not in el_name.lower():
            continue
        faces = el.get("faces") or {}
        side_hit = [f for f in SIDE_FACES if f in faces]
        if not side_hit:
            continue
        for f in side_hit:
            faces[f]["texture"] = stripe_idx
        # uv 保持不变：斜纹在 0..16 像素空间内自然平铺
        axis_count += 1
    if axis_count:
        notes.append(f"{axis_count} 个轴元素侧面已换斜纹（端面保留 axis_top）")
    doc["textures"] = textures
    return notes


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    stripe_url = make_stripe_texture()
    if not args.dry_run:
        BACKUP.mkdir(parents=True, exist_ok=True)

    ok = 0
    for base in BASES:
        p = MODELS / f"create_{base}.bbmodel"
        if not p.is_file():
            print(f"跳过 create_{base}: 文件不存在")
            continue
        doc = json.loads(p.read_text(encoding="utf-8"))
        notes = apply(doc, f"create_{base}", stripe_url)
        print(f"{'[dry] ' if args.dry_run else ''}create_{base:38s} {'；'.join(notes) if notes else '未找到轴元素'}")
        if args.dry_run:
            ok += 1
            continue
        if not (BACKUP / p.name).exists():
            shutil.copy2(p, BACKUP / p.name)
        p.write_text(json.dumps(doc, ensure_ascii=False), encoding="utf-8")
        ok += 1

    print(f"\n处理完成 {ok} 个")
    if not args.dry_run:
        print(f"原模型备份在 {BACKUP.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
