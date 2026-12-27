# -*- coding: utf-8 -*-
"""机械臂「分配方法」面板：把 ArcMenu 那套贴图烘成 CraftEngine 位图字体字形。

## 为什么要这一步

面板从 ArcMenu（世界内画布，可以任意叠 image 节点）换成 **Paper Dialog** 之后，
Dialog 的 body 只有「纯文本」与「物品」两种，**没有图片节点**，也没法把盘面和字形叠在一起。
所以贴图只能走位图字体（bitmap font）字形这条路：一张 PNG = 一个字符，用 MiniMessage 插进文案里。

CE 的 `configuration/images/*.yml` 正是干这个的（范例见 `images/valuebox.yml`）：
每条声明 `file` / `font` / `char` / `height` / `ascent`，CE 会把它编译进 `assets/create/font/<font>.json`。

## 产物（全部来自 `arcmenu/images/armmode/`，**贴图本身不重新设计**）

1. `badge_current_<mode>.png`：`plate_lit` + 模式字形（64×64）→ 亮盘 = 当前模式；
2. `badge_idle_<mode>.png`：`plate_dim` + 模式字形（64×64）→ 暗盘 = 其余模式；
3. `icon_<mode>.png`：模式字形原图（16×16）→ 标题 / 按钮里的模式图标；
4. `glow.png`：原柔光带（256×32）→ Dialog 里那条外发光。

ArcMenu 那边盘内字形是**文本节点**（渲染成白色），盘面是**图片节点**，两层各自独立；
这里没有叠加能力，只能在烘焙时合成到一张图里。合成时唯一的调整是：

* 亮盘面是浅金（`#C49257`），字形本来就是深褐色墨迹 → 直接合成，与现有观感一致；
* 暗盘面近乎纯黑（`#0E0000`），深褐墨迹会**看不见** → 用同一张字形的 alpha 蒙版染成
  `IDLE_INK`（暖灰金），这是为了让「其余模式」的盘还能认出是哪个图标，不是重新设计图案。

码位 / height / ascent 与 Kotlin 侧 `ArmModeDialogMath` 的常量**必须**一致（插件直接发这些字符）。

用法：python tools/bake_armmode_font.py
"""
import os

from PIL import Image

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, 'arcmenu', 'images', 'armmode')
OUT = os.path.join(ROOT, 'craftengine', 'create', 'resourcepack', 'assets', 'create', 'textures', 'font', 'armmode')

# 与 Kotlin ArmMode 枚举同序（ROUND_ROBIN / FORCED_ROUND_ROBIN / PREFER_FIRST）
MODES = ('round_robin', 'forced_round_robin', 'prefer_first')

# 盘内字形占盘面的比例：沿用 ArcMenu 面板的 PLATE * 0.62（见 ArmModeMath.buildFrontend）
ICON_RATIO = 0.62

# 暗盘上的字形渲染色（暖灰金）。理由见文件头注释。
IDLE_INK = (0xA9, 0x8A, 0x64)


def tint(img, rgb):
    """保留 alpha，把不透明像素统一染成 `rgb`（像素画的「换墨色」）。"""
    out = Image.new('RGBA', img.size, rgb + (0,))
    out.putalpha(img.getchannel('A'))
    return out


def badge(plate_name, icon, tag):
    plate = Image.open(os.path.join(SRC, plate_name + '.png')).convert('RGBA')
    side = plate.width
    icon_side = int(round(side * ICON_RATIO))
    scaled = icon.resize((icon_side, icon_side), Image.NEAREST)
    img = plate.copy()
    img.alpha_composite(scaled, ((side - icon_side) // 2, (side - icon_side) // 2))
    path = os.path.join(OUT, tag + '.png')
    img.save(path)
    print('wrote', path, img.size)


def copy(name, out_name):
    img = Image.open(os.path.join(SRC, name + '.png')).convert('RGBA')
    path = os.path.join(OUT, out_name + '.png')
    img.save(path)
    print('wrote', path, img.size)


def main():
    os.makedirs(OUT, exist_ok=True)
    for mode in MODES:
        icon = Image.open(os.path.join(SRC, 'mode_' + mode + '.png')).convert('RGBA')
        badge('plate_lit', icon, 'badge_current_' + mode)
        badge('plate_dim', tint(icon, IDLE_INK), 'badge_idle_' + mode)
        copy('mode_' + mode, 'icon_' + mode)
    copy('glow', 'glow')


if __name__ == '__main__':
    main()
