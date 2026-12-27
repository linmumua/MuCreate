# -*- coding: utf-8 -*-
"""机械臂「分配方法」面板：图片素材 + ArcMenu 原型菜单生成器。

原版来源（create-1.21.1-6.0.10.jar）：
- `assets/create/textures/gui/icons.png` 里 `AllIcons.I_ARM_ROUND_ROBIN / I_ARM_FORCED_ROUND_ROBIN /
  I_ARM_PREFER_FIRST` 三格字形，坐标由 `AllIcons.next()/newRow()`（`new AllIcons(++x, y)`，格子 16×16）
  按声明顺序累加得到：(4,4) / (5,4) / (6,4)。
- 面板配色取自用户截图（金盘边框 #E8B75A、盘内深色 #2A1A10、暗盘 #4A3728）。

产物：
1. `arcmenu/images/armmode/mode_round_robin.png` 等三张字形（16×16，白字透明底，供 ArcMenu 索引成
   `arcmenu:images` 字形）；
2. `arcmenu/images/armmode/plate_lit.png` / `plate_dim.png`（金盘 / 暗盘，**盘面纯色，无棋盘格**）；
3. `arcmenu/images/armmode/glow.png`（面板下沿柔光带，对应原版 `VALUE_BOX_HOVER_6PX` 外发光）；
4. `arcmenu/menus/armmode.yml`（进服看外观用的原型菜单，布局公式与 Kotlin 侧 ArmModeMath 同口径）。

## 2026-11-06 按用户截图的三处修改

- **盘内图案不要了**：原来 `_checker()` 给盘面铺了双色棋盘格，用户要求只保留盘体与模式字形，
  现在盘面是一块纯色（`plate_lit` 用金、`plate_dim` 用深色）；
- **底部提示行整行删掉**：`hint` 节点与 `HINT_*` 常量一并移除，交互反馈改走动作栏；
- **补下方发光**：原版 `ValueBox.render` 会先画 `AllIcons.VALUE_BOX_HOVER_6PX`（icons.png (2,8) 格）
  再画内容，截图里面板下方那道光就是它。这里不直接贴 16×16 的描边图（拉伸后四边会糊），
  而是烘一条「上亮下渐隐」的柔光带 `glow.png`，色相取主题 `MuCreateTheme.TITLE`（黄铜金）。

用法：python tools/gen_armmode_menu.py
"""
import os
import zipfile

import yaml
from PIL import Image, ImageDraw

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAR = os.path.join(ROOT, 'create-1.21.1-6.0.10.jar')
IMG_DIR = os.path.join(ROOT, 'arcmenu', 'images', 'armmode')
OUT_MENU = os.path.join(ROOT, 'arcmenu', 'menus', 'armmode.yml')
# 取放点边框的 CE 物品贴图落点（`create:armmode_point_input/output` 的模型引用它）
CE_TEX_DIR = os.path.join(
    ROOT, 'craftengine', 'create', 'resourcepack', 'assets', 'create', 'textures', 'block')

# 原版 Create 模式色（与 MuCreateTheme.TAKE / DEPOSIT 同值）
POINT_INPUT_RGB = (0x7F, 0xCD, 0xE0)   # TAKE   / 输入点
POINT_OUTPUT_RGB = (0xDD, 0xD9, 0xA6)  # DEPOSIT / 输出点

# AllIcons 里三格字形坐标（见文件头注释）
GLYPHS = {
    'mode_round_robin': (4, 4),
    'mode_forced_round_robin': (5, 4),
    'mode_prefer_first': (6, 4),
}

# 与 Kotlin ArmModeMath 的布局常量保持一致（设计 px，400×160 画布）
CANVAS_W, CANVAS_H = 400.0, 160.0
SCALE = 0.65 * 0.8          # 与调值面板同一缩放
TITLE_Y = 10.0
PLATE = 24.0
LEFT_X = 173.5
GAP = 5.0
RIGHT_X = LEFT_X + PLATE + GAP
PLATE_Y = 24.0
VALUE_Y = 57.0
GLOW_Y = 66.0
GLOW_H = 14.0
GLOW_PAD = 6.0
TITLE_SIZE = 9.0
VALUE_SIZE = 9.0
PIXELS_PER_BLOCK = 42.7
DISTANCE = 3.0

# 主题色（与 Kotlin 侧 MuCreateTheme 同源）：title = 黄铜金、value = 青绿。
# ArcMenu 文本色是 '&#' + RRGGBB，所以这里写成 '&#' 前缀。
THEME_TITLE = '#E8B464'
THEME_VALUE = '#8FE3D2'
COLOR_TITLE = '&' + THEME_TITLE
COLOR_VALUE = '&' + THEME_VALUE

# 截图采样出来的配色：亮盘 = 金色盘面 + 亮金外框 + 深棕刻印；
# 暗盘 = 同样的金框，盘面是深色 + 极暗刻印（原版「下一项」就是压暗显示）。
PLATE_GOLD_HI = (251, 232, 138)
PLATE_GOLD = (244, 200, 106)
PLATE_GOLD_LO = (203, 158, 89)
PLATE_FACE_LIT = (196, 146, 87)     # 亮盘盘面（原棋盘格两色的中间值，去掉花纹后取它）
GLYPH_INK = (60, 28, 0)
DIM_FRAME = (203, 158, 89)
DIM_INNER = (14, 0, 0)
DIM_INK = (74, 36, 18)


def extract_glyphs():
    os.makedirs(IMG_DIR, exist_ok=True)
    with zipfile.ZipFile(JAR) as z:
        data = z.read('assets/create/textures/gui/icons.png')
    src_path = os.path.join(IMG_DIR, '_icons.png')
    with open(src_path, 'wb') as fh:
        fh.write(data)
    icons = Image.open(src_path).convert('RGBA')
    for name, (cx_, cy_) in GLYPHS.items():
        cell = icons.crop((cx_ * 16, cy_ * 16, cx_ * 16 + 16, cy_ * 16 + 16))
        # 原版字形是纯白不透明像素；转成「深色刻印」——亮盘上刻的是深棕色字形
        out = Image.new('RGBA', cell.size, (0, 0, 0, 0))
        px = cell.load()
        op = out.load()
        for y in range(16):
            for x in range(16):
                r, g, b, a = px[x, y]
                if a > 16 and (r + g + b) > 96:
                    op[x, y] = GLYPH_INK + (255,)
        out.save(os.path.join(IMG_DIR, name + '.png'))
    os.remove(src_path)
    print('glyphs ->', IMG_DIR)


def bake_plate(name, frame, face):
    """金盘 / 暗盘：亮金外框 + **纯色**盘面（用户要求盘里不要图案，只留模式字形）。

    @param face 盘面纯色（亮盘 = 金、暗盘 = 深色）
    """
    size = 64  # 4x 超采样，ArcMenu 侧按设计尺寸缩放
    img = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    dr = ImageDraw.Draw(img)
    # 外框：顶部亮、底部暗，模仿原版黄铜斜角
    dr.rectangle([0, 0, size - 1, size - 1], fill=frame + (255,))
    dr.line([1, 1, size - 2, 1], fill=PLATE_GOLD_HI + (255,), width=2)
    dr.line([1, size - 2, size - 2, size - 2], fill=PLATE_GOLD_LO + (255,), width=2)
    # 内盘：纯色（原先的 _checker 棋盘格已按用户要求去掉）
    pad = 5
    dr.rectangle([pad, pad, size - 1 - pad, size - 1 - pad], fill=face + (255,))
    img.save(os.path.join(IMG_DIR, name + '.png'))
    print('plate ->', name)


def bake_glow(name, tint):
    """面板下沿柔光带：上沿最亮、向下渐隐，两端也渐隐（等价原版 VALUE_BOX_HOVER_6PX 的外发光）。

    只烘一条横向光带（宽 = 两块盘 + 左右各 GLOW_PAD，高 = GLOW_H），
    贴到面板下沿后就是截图里那块从框底下透出来的光。

    @param tint 光色（主题 title 的黄铜金）
    """
    w, h = 256, 32
    img = Image.new('RGBA', (w, h), (0, 0, 0, 0))
    px = img.load()
    for y in range(h):
        # 竖直方向：上沿最亮，向下按平方衰减
        vy = (1.0 - y / (h - 1)) ** 2
        for x in range(w):
            # 水平方向：两端 12% 渐隐，避免硬边
            edge = min(x, w - 1 - x) / (w * 0.12)
            vx = min(1.0, edge)
            a = int(255 * 0.85 * vy * vx)
            if a <= 0:
                continue
            px[x, y] = tint + (a,)
    img.save(os.path.join(IMG_DIR, name + '.png'))
    print('glow ->', name)


def bake_point_frame(name, tint):
    """取放点边框：**64×64 RGBA**，只有最外 1px 环不透明（252 像素），其余 alpha=0。

    用户 2026-11-08 的硬要求（第十九轮）：
      * 尺寸严格 64×64，不 16×16；
      * **只有外 1px 一圈**非透明 = 2*64 + 2*62 = 252 像素，其余全部 alpha=0；
      * 不加内圈、不加 2px 描边、不做发光厚度；
      * 颜色取原版 Create 模式色：输入 `TAKE` 0x7FCDE0、输出 `DEPOSIT` 0xDDD9A6
        （见 `MuCreateTheme.TAKE` / `DEPOSIT`）。

    为什么是「一整张 64×64、外圈 1px」而不是画 12 根细棒：
    模型侧（`models/block/armmode/point_input.json`）是**一个 0..16 的满立方体**，
    展示侧按目标真实 bounds 用 `Transformation.scale` 拉伸。整张图铺满每个面时，
    外圈 1px 在每个面上都落在棱边上，缩放后边框等宽、四角不破；
    若改成细棒元素，缩放会把棒加粗并在转角露缝。

    同时写两处（此前 CE 侧那张是手工放的、和生成器脱钩）：
      1. `arcmenu/images/armmode/point_*.png`（ArcMenu 索引成字形）；
      2. `craftengine/create/resourcepack/assets/create/textures/block/armmode_point_*.png`
         （CE 物品 `create:armmode_point_input/output` 的模型贴图）。
    """
    size = 64
    img = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    px = img.load()
    for y in range(size):
        for x in range(size):
            edge = min(x, y, size - 1 - x, size - 1 - y)
            if edge == 0:
                px[x, y] = tuple(tint) + (255,)
            # edge >= 1 一律 alpha=0：不留内圈、不留 2px
    targets = [
        os.path.join(IMG_DIR, name + '.png'),
        os.path.join(CE_TEX_DIR, 'armmode_' + name + '.png'),
    ]
    for path in targets:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        img.save(path)
    print('point ->', name, '64x64 ring1px', '->'.join(targets))


def cx(design_cx):
    return round((design_cx - CANVAS_W / 2) * SCALE, 3)


def cy_top(design_y, h):
    """设计左上 y + 高 → 画布中心 y。"""
    return round((CANVAS_H / 2 - (design_y + h / 2)) * SCALE, 3)


def text_y(design_cy, size, cjk=True):
    k = 0.5125 if cjk else 0.59
    return round((CANVAS_H / 2 - (design_cy + k * size)) * SCALE, 3)


def image_node(source, x, y, w, h, z):
    return {
        'type': 'image', 'source': source,
        'width': round(w * SCALE, 3), 'height': round(h * SCALE, 3),
        'offset': {'x': cx(x + w / 2), 'y': cy_top(y, h), 'z': z},
    }


def text_node(content, x, y, size, z, font=None):
    node = {
        'type': 'text', 'content': content, 'size': round(size * SCALE, 3),
        'alignment': 'center', 'line-width': 400,
        'offset': {'x': cx(x), 'y': text_y(y, size), 'z': z},
    }
    if font:
        node['font'] = font
    return node


def build_menu():
    front = {
        # 柔光带垫最底层：只从面板下沿透出来
        'glow': image_node('/armmode/glow.png', LEFT_X - GLOW_PAD, GLOW_Y,
                           RIGHT_X + PLATE + GLOW_PAD - (LEFT_X - GLOW_PAD), GLOW_H, -2.0),
        'plate-current': image_node('/armmode/plate_lit.png', LEFT_X, PLATE_Y, PLATE, PLATE, -1.0),
        'plate-next': image_node('/armmode/plate_dim.png', RIGHT_X, PLATE_Y, PLATE, PLATE, -1.0),
        # 原型里写死成「轮询调度」，运行期由插件按会话 META 刷新
        'icon-current': image_node('/armmode/mode_round_robin.png', LEFT_X + PLATE * 0.19, PLATE_Y + PLATE * 0.19,
                                   PLATE * 0.62, PLATE * 0.62, 1.0),
        'icon-next': image_node('/armmode/mode_forced_round_robin.png', RIGHT_X + PLATE * 0.19, PLATE_Y + PLATE * 0.19,
                                PLATE * 0.62, PLATE * 0.62, 1.0),
        'title': text_node(COLOR_TITLE + '分配方法', CANVAS_W / 2, TITLE_Y, TITLE_SIZE, 2.0),
        'value': text_node(COLOR_VALUE + '轮询调度', CANVAS_W / 2, VALUE_Y, VALUE_SIZE, 2.0),
    }
    l = LEFT_X - 20.0
    t = TITLE_Y - 12.0
    w = RIGHT_X + PLATE + 20.0 - l
    h = GLOW_Y - t
    back = {'panel': {
        'x': cx(l + w / 2), 'y': round((CANVAS_H / 2 - (t + h / 2)) * SCALE, 3),
        'width': round(w * SCALE, 3), 'height': round(h * SCALE, 3),
    }}
    doc = {
        'schema-version': 1,
        'id': 'armmode-prototype',
        'permission': '',
        'main-menu': False,
        'canvas': {
            'width': CANVAS_W, 'height': CANVAS_H,
            'pixels-per-block': PIXELS_PER_BLOCK, 'distance': DISTANCE,
            'depth-mode': 'layered',
        },
        'frontend': front,
        'backend': back,
    }
    trans = {'duration': 1, 'easing': 'linear', 'offset': {'x': 0.0, 'y': 0.0, 'z': 0.0},
             'scale': {'x': 1.0, 'y': 1.0}}
    anim = {
        'schema-version': 1,
        'transitions': {'am': {'enter': trans, 'exit': dict(trans)}},
        'tracks': {},
        'menus': {'armmode-prototype': {'tracks': [], 'transition': 'am'}},
    }
    return doc, anim


def main():
    extract_glyphs()
    bake_plate('plate_lit', PLATE_GOLD, PLATE_FACE_LIT)
    bake_plate('plate_dim', DIM_FRAME, DIM_INNER)
    bake_glow('glow', (0xE8, 0xB4, 0x64))
    # 取放点边框：原版模式色 TAKE(0x7FCDE0) / DEPOSIT(0xDDD9A6)
    bake_point_frame('point_input', POINT_INPUT_RGB)
    bake_point_frame('point_output', POINT_OUTPUT_RGB)
    doc, anim = build_menu()
    os.makedirs(os.path.dirname(OUT_MENU), exist_ok=True)
    with open(OUT_MENU, 'w', encoding='utf-8') as fh:
        yaml.safe_dump(doc, fh, allow_unicode=True, sort_keys=False, default_flow_style=False)
    print('wrote', OUT_MENU, 'elements', len(doc['frontend']), 'regions', len(doc['backend']))
    anim_path = OUT_MENU.replace('.yml', '-animations.yml')
    with open(anim_path, 'w', encoding='utf-8') as fh:
        yaml.safe_dump(anim, fh, allow_unicode=True, sort_keys=False, default_flow_style=False)
    print('wrote', anim_path)


def main_point_frames_only():
    """只重烘两张取放点边框 PNG，**不碰** ArcMenu 菜单 / 动画 / 字形 / 盘面。

    为什么要有这个入口：整菜单重生成会顺带改写 `armmode.yml` 等无关资源；
    改边框贴图时不该牵动它们（用户要求「纹理脚本可独立纯运行仅指定文件」）。
    """
    bake_point_frame('point_input', POINT_INPUT_RGB)
    bake_point_frame('point_output', POINT_OUTPUT_RGB)


if __name__ == '__main__':
    import sys

    if '--point-frames-only' in sys.argv:
        main_point_frames_only()
    else:
        main()
