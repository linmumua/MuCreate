#!/usr/bin/env python3
"""生成 Create 工具箱（Toolbox）的 ArcMenu 菜单 —— 从原 Mod GUI 迁移，不重新设计。

迁移口径
--------
原 Mod 的 `ToolboxScreen` 是标准 176 宽箱子式界面：
  * 面板主体 0,0 - 179,141（3×3 存储格 + 玩家快捷条）
  * 下方 0,141 - 179,170 是玩家背包区（本阶段不复刻，只保留主体）
贴图取自 `assets/create/textures/gui/toolbox.png`，经 `tools/crop_toolbox_panels.py`
裁成 `panel_toolbox.png`（182×144）。ArcMenu 的 `image` 不能裁切图集，所以必须先裁。

拖拽（关键帧近似）
------------------
ArcMenu 没有运行期读取鼠标坐标的能力，元素只有静态 `offset` 与 `animations.yml` 关键帧。
所以拖拽用 `trigger: api` 的轨道实现「按下 → 沿预设轨迹移动 → 放下归位」：
  * `drag-pick`   把槽位图标移到工具栏外并放大（视觉上"拿起"）
  * `drag-return` 把它移回原位
后端命中区**不跟随动画**（规范明确），所以每个槽位额外维护一个"放下"区域，
放在动画终点位置，避免"看得到但点不到"。

用法
----
    python tools/crop_toolbox_panels.py       # 先裁图
    python tools/gen_toolbox_menu.py          # 生成菜单 + animations.yml 片段
"""
from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path("C:/Users/Admin/.agents/skills/arcmenu-designing/scripts")))
from arcmenu_layout import G, H, S, W, Z, Menu, ink_width  # noqa: E402

OUT_MENU = Path("arcmenu/menus/create_toolbox.yml")
OUT_ANIM = Path("arcmenu/animations-toolbox.yml")

MENU_ID = "create_toolbox"

# ---- 配色（取自 Create 的深灰石质 UI 基调，仅用于面板缺失时的兜底底色与文字） ----
C_PANEL = "#C6C6C6"
C_SLOT = "#8B8B8B"
C_TITLE = "#404040"
C_HINT = "#5A5A5A"

# ---- 原 Mod 布局换算 ----
# 原始 GUI 像素 -> 设计坐标（800x450）。面板主体 180x142 居中，再整体放大
PANEL_W_SRC, PANEL_H_SRC = 180.0, 142.0
SCALE = 3.1                      # 原始 GUI 像素 -> 设计单位
PANEL_W = PANEL_W_SRC * SCALE
PANEL_H = PANEL_H_SRC * SCALE
PANEL_L = (W - PANEL_W) / 2
PANEL_T = (H - PANEL_H) / 2

# 3×3 存储格：Create 的槽位从原始 (8,18) 起，18px 间距
SLOT0_SRC_X, SLOT0_SRC_Y = 8.0, 18.0
SLOT_STEP_SRC = 18.0
SLOT_SIZE_SRC = 16.0


def sx(v: float) -> float:
    """原始 GUI x -> 设计 x。"""
    return PANEL_L + v * SCALE


def sy(v: float) -> float:
    """原始 GUI y -> 设计 y。"""
    return PANEL_T + v * SCALE


def build() -> Menu:
    m = Menu()

    # 层 0：整屏底衬（保证任何分辨率下不是黑洞）
    m.rect("backdrop", 0, 0, W, H, "#101010", 0, opacity=170)

    # 层 1：原 Mod 面板贴图本体
    # 规范要求 source 以 `/` 开头并指向 plugins/ArcMenu/images/ 下的 PNG
    m.f["panel"] = {
        "type": "image",
        "source": "/panel_toolbox.png",
        "offset": {
            "x": round(G * 0 / S(1), 3),
            "y": round(G * 0 / S(1), 3),
            "z": Z(1),
        },
        "width": round(G * PANEL_W / S(1), 3),
        "height": round(G * PANEL_H / S(1), 3),
    }

    # 层 2：槽位底（原版槽位凹陷感，贴图缺槽位时的兜底）
    for row in range(3):
        for col in range(3):
            l = sx(SLOT0_SRC_X + col * SLOT_STEP_SRC)
            t = sy(SLOT0_SRC_Y + row * SLOT_STEP_SRC)
            m.rect(
                f"slot-bg-{row}-{col}", l, t,
                SLOT_SIZE_SRC * SCALE, SLOT_SIZE_SRC * SCALE,
                C_SLOT, 2, opacity=200,
            )

    # 层 4：3×3 槽位里的物品图标（原 Mod 是真实容器，这里用占位物演示拖拽）
    # 槽位里的展示物品。
    # 注意命名空间：Create 的物品由 CraftEngine 注册在 `create:` 下，
    # 写成 `minecraft:cogwheel` 会被 ArcMenu 判为
    # "does not exist in vanilla Minecraft, CraftEngine, Nexo or ItemsAdder"（实测报错）。
    # 只有真正的原版物品（铁锭/金锭）才用 `minecraft:`。
    demo_items = [
        ("create:cogwheel", 0, 0), ("create:shaft", 0, 1), ("create:gearbox", 0, 2),
        ("create:andesite_casing", 1, 0), ("create:large_cogwheel", 1, 1),
        ("create:brass_casing", 1, 2), ("create:copper_casing", 2, 0),
        ("minecraft:iron_ingot", 2, 1), ("minecraft:gold_ingot", 2, 2),
    ]
    for mat, row, col in demo_items:
        cx = sx(SLOT0_SRC_X + col * SLOT_STEP_SRC) + SLOT_SIZE_SRC * SCALE / 2
        cy = sy(SLOT0_SRC_Y + row * SLOT_STEP_SRC) + SLOT_SIZE_SRC * SCALE / 2
        m.item(f"item-{row}-{col}", mat, cx, cy, SLOT_SIZE_SRC * SCALE * 1.05, 4)

    # 层 5：标题
    m.text("title", "&#404040工具箱", PANEL_L + 8 * SCALE, sy(6), 9 * SCALE / 3.1, 5, align="left")
    m.text(
        "hint", "&#5A5A5A右键槽位拖拽", PANEL_L + PANEL_W / 2, PANEL_T - 14, 8, 5, align="center",
    )

    # 后端：每个槽位一个命中区 + 一个"拖拽后落点"命中区
    for row in range(3):
        for col in range(3):
            l = sx(SLOT0_SRC_X + col * SLOT_STEP_SRC)
            t = sy(SLOT0_SRC_Y + row * SLOT_STEP_SRC)
            w = SLOT_SIZE_SRC * SCALE
            h = SLOT_SIZE_SRC * SCALE
            m.region(
                f"slot-{row}-{col}", l, t, w, h,
                tooltip=[f"&#404040槽位 [{row},{col}]", "&#5A5A5A右键：拿起 / 放下"],
                actions={
                    "right": [f"play-animation: drag-pick-{row}-{col}"],
                    "shift-right": [f"play-animation: drag-return-{row}-{col}"],
                },
            )
            # 拖拽终点命中区：动画把图标移到这里，点它 = 放下
            drop_l = PANEL_L + PANEL_W + 30 + row * (w + 8)
            m.region(
                f"drop-{row}-{col}", drop_l, PANEL_T + col * (h + 8), w, h,
                tooltip=["&#404040拖到这里放下", "&#5A5A5A右键：归位"],
                actions={"right": [f"play-animation: drag-return-{row}-{col}"]},
            )

    return m


def build_animations() -> dict:
    """拖拽轨道：offset 关键帧。trigger=api，由后端动作显式播放。"""
    tracks = {}
    for row in range(3):
        for col in range(3):
            # 拿起：原槽位 -> 右侧拖拽区，同时略微放大
            tracks[f"drag-pick-{row}-{col}"] = {
                "target": f"item-{row}-{col}",
                "property": "offset",
                "duration": 6,
                "easing": "ease-out",
                "loop": "once",
                "trigger": "api",
                "keyframes": [
                    {"at": 0, "value": {"x": 0, "y": 0, "z": Z(4)}},
                    {"at": 1, "value": {"x": round((PANEL_W / 2 + 44 + row * 44) * G, 2),
                                        "y": round((-col * 44) * G, 2), "z": Z(6)}},
                ],
            }
            # 归位：回到 0
            tracks[f"drag-return-{row}-{col}"] = {
                "target": f"item-{row}-{col}",
                "property": "offset",
                "duration": 5,
                "easing": "ease-in",
                "loop": "once",
                "trigger": "api",
                "keyframes": [
                    {"at": 0, "value": {"x": round((PANEL_W / 2 + 44 + row * 44) * G, 2),
                                        "y": round((-col * 44) * G, 2), "z": Z(6)}},
                    {"at": 1, "value": {"x": 0, "y": 0, "z": Z(4)}},
                ],
            }
    return {
        "schema-version": 1,
        "transitions": {},
        "tracks": tracks,
        "menus": {
            MENU_ID: {
                "tracks": [k for pair in
                           ((f"drag-pick-{r}-{c}", f"drag-return-{r}-{c}")
                            for r in range(3) for c in range(3))
                           for k in pair],
            },
        },
    }


def main() -> int:
    OUT_MENU.parent.mkdir(parents=True, exist_ok=True)
    menu = build()
    # 不能直接用 Menu.dump：它内部 json.dump 未指定 encoding，
    # Windows 下会按 GBK 写盘，ArcMenu 读 UTF-8 时中文会乱码/解析失败。
    import json

    doc = {
        "schema-version": 1,
        "id": MENU_ID,
        "permission": "create.use",
        "main-menu": False,
        "canvas": {"width": float(W), "height": float(H),
                   "pixels-per-block": 42.7, "distance": 2.0},
        "frontend": menu.f,
        "backend": menu.b,
    }
    OUT_MENU.write_text(json.dumps(doc, ensure_ascii=False, indent=1), encoding="utf-8")

    OUT_ANIM.write_text(
        json.dumps(build_animations(), ensure_ascii=False, indent=1), encoding="utf-8",
    )
    print(f"菜单  -> {OUT_MENU}  (frontend {len(menu.f)} / backend {len(menu.b)})")
    print(f"动画  -> {OUT_ANIM}  (tracks 18)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
