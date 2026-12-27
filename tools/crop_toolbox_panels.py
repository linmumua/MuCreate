#!/usr/bin/env python3
"""从 Create 的 toolbox.png 图集里裁出 ArcMenu 可直接引用的独立面板图。

为什么必须裁：ArcMenu 的 `image` 元素**不能指定源矩形**（不裁切图集），
整张 256×256 图集铺开会把元素矩形顶出画布。所以先裁成 alpha 包围盒的小图。

Create 的 ToolboxScreen 用标准 176 宽箱子式布局：
  0,0    - 179,141  工具栏主体（3×3 存储格 + 玩家快捷条）
  0,141  - 179,170  玩家背包区（本阶段不需要，单独裁出备用）

产出（幂等，可重跑）：
  arcmenu/images/panel_toolbox.png    主体面板
  arcmenu/images/panel_inventory.png  玩家背包区
"""
from __future__ import annotations

from pathlib import Path

from PIL import Image

SRC = Path("arcmenu/images/toolbox.png")
OUT = Path("arcmenu/images")

# (输出名, 左, 上, 右, 下) —— 右下为开区间
CROPS = [
    ("panel_toolbox", 0, 0, 180, 142),
    ("panel_inventory", 0, 141, 180, 171),
]


def main() -> int:
    if not SRC.is_file():
        print(f"缺少源图集：{SRC}")
        return 1
    atlas = Image.open(SRC).convert("RGBA")

    for name, l, t, r, b in CROPS:
        sub = atlas.crop((l, t, r, b))
        # 收紧到 alpha 包围盒，再留 1px 透明边，避免采样到贴图边缘
        box = sub.getbbox()
        if box:
            sub = sub.crop(box)
        canvas = Image.new("RGBA", (sub.width + 2, sub.height + 2), (0, 0, 0, 0))
        canvas.paste(sub, (1, 1))
        dst = OUT / f"{name}.png"
        canvas.save(dst)
        print(f"{dst}  {canvas.width}x{canvas.height}")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
