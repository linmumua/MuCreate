#!/usr/bin/env python3
"""程序化生成水车 / 大水车 / 飞轮 / 粉碎轮的旋转层方块模型（全部轴对齐长方体）。

## 为什么不用 `create_<id>.json`（obj_to_cubes_json 体素化产物）

那批 cube 模型是把 Create 的 OBJ 三角网格**表面体素化**再贪心合并的结果，用作方块模型有三处硬伤：
1. 表面体素只覆盖三角面穿过的格子，薄木板被切成互不相连的小块（水车 236 块分成 13 个连通块，
   最大块只占 15%；大水车 444 块分成 29 块，最大块 8%）——这就是"散开的碎片"；
2. 每个面只取 1×1 / 2×2 像素的 UV；水车 95% 的面落在 `waterwheel_metal` 上，
   而这张图 68% 是透明像素，于是画面发灰、发空；
3. OBJ 的木头材质（`waterwheel_plank` / `waterwheel_log`，共 1040 个面）在磁盘上的产物里整段缺失。

所以这里放弃体素化，按 OBJ 的径向/轴向轮廓**手工建模**：少量长方体，沿圆周用合法的
Y 轴旋转（0 / ±22.5 / 45°，旋转原点放在轮心）排成 16 边形或 8 根辐条。

约定（与其它 `_spin.json` 同口径）：
- 0..16 像素 = 1 格，轮心在像素 (8, *, 8)，自转轴 = 模型局部 +Y；
- 所有坐标在 x/z ∈ [-16, 32]、y ∈ [0, 16]；
- 大水车真实外径约 75 像素，装不进 48 像素的可信范围，所以 XZ 方向按 [LARGE_WHEEL_XZ_SCALE]
  压缩建模（Y 不缩），由 `SpinLayerDisplay` 以 (1/0.64, 1, 1/0.64) 的展示缩放还原。
"""
from __future__ import annotations

import math

C = 8.0  # 轮心像素
TAN_HALF_16 = math.tan(math.radians(11.25))

#: 大水车 XZ 建模压缩比；插件侧展示缩放取它的倒数（1.5625），两处必须同步。
LARGE_WHEEL_XZ_SCALE = 0.64

# 贴图槽 → 贴图（原版木头贴图在客户端自带，资源包不需要内嵌）。
TEX_WATER = {
    "planks": "minecraft:block/oak_planks",
    "log": "minecraft:block/oak_log",
    "stripped": "minecraft:block/stripped_oak_log",
    "metal": "create:block/waterwheel_metal",
    "axis": "create:block/axis",
    "axis_top": "create:block/axis_top",
    "particle": "minecraft:block/oak_planks",
}
TEX_FLYWHEEL = {
    "flywheel": "create:block/flywheel",
    "axis": "create:block/axis",
    "axis_top": "create:block/axis_top",
    "particle": "create:block/flywheel",
}
#: 槽位对照 OBJ 材质（crushing_wheel.mtl / textures.json）：
#: - 轮毂是 m_spruce_log_top（OBJ 里 x/z 4..12、y 1..15 的方块），不是安山岩；
#: - 轮面石材用 andesite_cut：crushing_wheel_insert 是"安山岩 2×2 平铺 + 中心一圈木框"的
#:   32px 平面投影贴图，只能整盘按位置投影（见 OBJ 的 u=0.42x+4.6）。拆成 16 段旋转长方体后
#:   每段都从 (0,0) 起取一块，木框（UV u5.5..10.5 / v2..12）会在每段重复，形成一圈深褐色条。
TEX_CRUSHING = {
    "plates": "create:block/crushing_wheel_plates",
    "stone": "create:block/palettes/stone_types/cut/andesite_cut",
    "log_top": "minecraft:block/spruce_log_top",
    "axis": "create:block/axis",
    "axis_top": "create:block/axis_top",
    "particle": "create:block/palettes/stone_types/cut/andesite_cut",
}

#: 只取贴图里**不透明**的区域（0..16 UV 体系）。
#: waterwheel_metal 只有右上 6×8 与左侧 2~3 列不透明；axis 只有中间 4 列；axis_top 只有中心 4×4；
#: crushing_wheel_plates 中间 7..15 列是透明孔；板片外表面按 OBJ 取 u0..7 / v2..14。
UV_FIXED = {
    "metal": (10.0, 0.0, 16.0, 8.0),
    "flywheel_rim": (0.0, 0.0, 16.0, 3.0),
    "flywheel_hub": (0.0, 14.0, 16.0, 16.0),
    "plates": (0.0, 2.0, 7.0, 14.0),
}


def _face_uv(face: str, size: tuple[float, float, float], style: str) -> list[float]:
    if style in UV_FIXED:
        return list(UV_FIXED[style])
    sx, sy, sz = size
    if style == "log_top":  # OBJ：侧面 u4..12 / v1..15，顶底 u4..12 / v4..12
        return [4.0, 4.0, 12.0, 12.0] if face in ("up", "down") else [4.0, 1.0, 12.0, 15.0]
    if style == "axis":
        if face in ("up", "down"):
            return [6.0, 6.0, 10.0, 10.0]
        return [6.0, 0.0, 10.0, 16.0]
    # 平铺类贴图（木板 / 原木 / 嵌片）：UV 尺寸跟面尺寸走，保持像素密度，最大一整张。
    w, h = {"north": (sx, sy), "south": (sx, sy), "east": (sz, sy), "west": (sz, sy),
            "up": (sx, sz), "down": (sx, sz)}[face]
    return [0.0, 0.0, round(min(w, 16.0), 4), round(min(h, 16.0), 4)]


def _box(lo, hi, tex: str, style: str, *, top_tex: str | None = None, angle: float = 0.0) -> dict:
    lo = [round(v, 4) for v in lo]
    hi = [round(v, 4) for v in hi]
    size = (hi[0] - lo[0], hi[1] - lo[1], hi[2] - lo[2])
    faces = {}
    for face in ("north", "east", "south", "west", "up", "down"):
        t = top_tex if (top_tex and face in ("up", "down")) else tex
        faces[face] = {"uv": _face_uv(face, size, style), "texture": "#" + t}
    el = {"from": lo, "to": hi, "faces": faces}
    if angle:
        # 旋转原点放在轮心：元素先按 0/90/180/270° 摆好，再绕轮心转一个合法角度落到目标方位。
        el["rotation"] = {"angle": angle, "axis": "y", "origin": [C, round((lo[1] + hi[1]) / 2, 4), C]}
    return el


def _radial(r0: float, r1: float, half_w: float, y0: float, y1: float, theta: float,
            tex: str, style: str, **kw) -> dict:
    """一块沿径向 [r0, r1]、切向宽 2*half_w 的盒子，放在方位角 theta（22.5° 的整数倍）。"""
    k = int(round(theta / 22.5)) % 16
    # 拆成 90° 基准方位 + 合法偏转 delta ∈ {-22.5, 0, 22.5, 45}
    base_q, rem = divmod(k, 4)
    delta = (0.0, 22.5, 45.0, -22.5)[rem]
    if rem == 3:
        base_q = (base_q + 1) % 4
    # 基准方位 0 = +X；90/180/270 通过轴交换得到（精确，无浮点旋转）。
    if base_q == 0:
        lo, hi = (C + r0, y0, C - half_w), (C + r1, y1, C + half_w)
    elif base_q == 1:
        lo, hi = (C - half_w, y0, C + r0), (C + half_w, y1, C + r1)
    elif base_q == 2:
        lo, hi = (C - r1, y0, C - half_w), (C - r0, y1, C + half_w)
    else:
        lo, hi = (C - half_w, y0, C - r1), (C + half_w, y1, C - r0)
    return _box(lo, hi, tex, style, angle=delta, **kw)


def _ring(r0: float, r1: float, y0: float, y1: float, tex: str, style: str, **kw) -> list[dict]:
    """16 边形圆环：每段切向长度取外圆 16 边形边长，相邻段在内侧重叠、外侧无缝。

    奇数段整体内缩 0.01 像素，避免两段重叠处的共面 z-fighting。
    """
    half = r1 * TAN_HALF_16 + 0.05
    out = []
    for k in range(16):
        e = 0.01 if k % 2 else 0.0
        out.append(_radial(r0 + e, r1 - e, half, y0 + e, y1 - e, k * 22.5, tex, style, **kw))
    return out


def _axis(half: float = 2.0) -> dict:
    return _box((C - half, 0.0, C - half), (C + half, 16.0, C + half), "axis", "axis", top_tex="axis_top")


def _centered(half: float, y0: float, y1: float, tex: str, style: str, **kw) -> dict:
    return _box((C - half, y0, C - half), (C + half, y1, C + half), tex, style, **kw)


# ------------------------------------------------------------------ 各件几何（像素；参考 OBJ 径向统计）

def water_wheel() -> list[dict]:
    """OBJ：plank r 4..16 / y 2..14；metal r 10..14；log r≈9.7；轴 4×4。"""
    els = [_axis(), _centered(3.0, 4.0, 12.0, "log", "tile")]
    for y0, y1 in ((2.0, 4.0), (12.0, 14.0)):  # 两侧框架：8 辐条 + 圆环
        for k in range(8):
            els.append(_radial(2.5, 10.5, 1.0, y0, y1, k * 45.0, "planks", "tile"))
        els += _ring(10.0, 13.0, y0, y1, "planks", "tile")
    for k in range(16):  # 叶片：贯穿两侧框架
        els.append(_radial(11.0, 16.0, 0.5, 2.0, 14.0, k * 22.5, "planks", "tile"))
    for k in range(8):  # 金属卡箍
        els.append(_radial(12.5, 14.0, 1.0, 1.5, 14.5, k * 45.0 + 22.5, "metal", "metal"))
    return els


def large_water_wheel() -> list[dict]:
    """OBJ：plank r 6..39 / y -1.5..17.5；metal r 8.5..37；log 辐条 r 10..26；stripped log 轮毂 r≈10。

    XZ 按 LARGE_WHEEL_XZ_SCALE 压缩（真实外径 ~76 → 模型 ~48），Y 不缩并收进 0..16。
    """
    s = LARGE_WHEEL_XZ_SCALE
    els = [_axis(2.0 * s), _centered(7.0 * s, 1.0, 15.0, "stripped", "tile")]
    for y0, y1 in ((1.0, 4.0), (12.0, 15.0)):
        for k in range(8):
            els.append(_radial(6.0 * s, 27.0 * s, 1.5 * s, y0, y1, k * 45.0, "log", "tile"))
        els += _ring(26.0 * s, 30.0 * s, y0 - 1.0, y1 + 1.0, "planks", "tile")
    for k in range(16):
        els.append(_radial(28.0 * s, 37.5 * s, 0.75 * s, 0.0, 16.0, k * 22.5, "planks", "tile"))
    for k in range(16):
        els.append(_radial(30.0 * s, 33.0 * s, 1.25 * s, 0.5, 15.5, k * 22.5 + 11.25 * 0, "metal", "metal"))
    return els


def flywheel() -> list[dict]:
    """OBJ：m_0（flywheel 贴图）r 0..23.8 / y 3..13；轴 4×4。"""
    els = [_axis(), _centered(4.5, 3.0, 13.0, "flywheel", "flywheel_hub")]
    els += _ring(17.5, 23.5, 3.0, 13.0, "flywheel", "flywheel_rim")
    for k in range(8):
        els.append(_radial(4.0, 18.0, 1.5, 6.0, 10.0, k * 45.0, "flywheel", "flywheel_hub"))
    return els


def crushing_wheel() -> list[dict]:
    """OBJ：insert r 0..16 / y 1.9..14.1；plates r 14.8..17.1；spruce_log_top 轮毂 x/z 4..12 / y 1..15。"""
    els = [_axis(), _centered(4.0, 1.0, 15.0, "log_top", "log_top")]
    els += _ring(4.0, 15.0, 2.0, 14.0, "stone", "tile")
    for k in range(16):
        els.append(_radial(14.5, 17.0, 2.0, 2.0, 14.0, k * 22.5 + 11.25 * 0, "plates", "plates"))
    return els


BUILDERS = {
    "water_wheel": (water_wheel, TEX_WATER),
    "large_water_wheel": (large_water_wheel, TEX_WATER),
    "flywheel": (flywheel, TEX_FLYWHEEL),
    "crushing_wheel": (crushing_wheel, TEX_CRUSHING),
}


def build_wheel_model(model_id: str) -> dict:
    fn, textures = BUILDERS[model_id]
    elements = fn()
    used = {f["texture"][1:] for e in elements for f in e["faces"].values()} | {"particle"}
    return {
        "credit": "tools/wheel_spin_geometry.py（程序化轴对齐模型）",
        "parent": "block/block",
        "textures": {k: v for k, v in textures.items() if k in used},
        "elements": elements,
    }
