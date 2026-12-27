# -*- coding: utf-8 -*-
"""把 Create ValueSettingsScreen（创造马达 / 调速器）的静态部分烘成整图。

布局常量来自反编译 ValueSettingsScreen.init()/renderWindow()/renderBrassFrame()，
board 参数来自 KineticScrollValueBehaviour.createBoard（maxValue=256, milestoneInterval=32, 两行 ⟳/⟲）。
输出：
  board.png  两个黄铜框 + 槽底 + 两条值条 + 刻度（原生像素，335x27）
  knob.png   数值钮（CURSOR_LEFT + CURSOR 拉伸 + CURSOR_RIGHT，24x14）
同时写到 CE 资源包与测试服 ArcMenu images/valuebox/。
"""
import os
from PIL import Image

SRC = r'E:\我的世界插件\项目地址\机械动力\craftengine\create\resourcepack\assets\create\textures\font\valuebox'
OUTS = [SRC, r'E:\我的世界插件\create\plugins\ArcMenu\images\valuebox']

MAXV, INTERVAL, MSIZE = 256, 32, 4
CELLW = 1 if MAXV > 128 else 2
MCOUNT = MAXV // INTERVAL + 1
BARW = (MAXV + 1) * CELLW + 1 + MCOUNT * MSIZE      # 294
LABELW, ROWS = 12, 2
WINH = ROWS * 11
# 以左框左上角为原点
LF_X, LF_W = 0, LABELW + 14
RF_X, RF_W = LABELW + 21, BARW + 8
H = WINH + 5
W = RF_X + RF_W
KNOB_W = 24


def load(n):
    return Image.open(os.path.join(SRC, n + '.png')).convert('RGBA')


def stretch(img, w, h):
    return img.resize((max(1, w), max(1, h)), Image.NEAREST)


def frame9(dst, x, y, w, h):
    dst.alpha_composite(load('frame_tl'), (x, y))
    dst.alpha_composite(load('frame_tr'), (x + w - 4, y))
    dst.alpha_composite(load('frame_bl'), (x, y + h - 4))
    dst.alpha_composite(load('frame_br'), (x + w - 4, y + h - 4))
    dst.alpha_composite(stretch(load('frame_left'), 3, h - 8), (x, y + 4))
    dst.alpha_composite(stretch(load('frame_right'), 3, h - 8), (x + w - 3, y + 4))
    dst.alpha_composite(stretch(load('frame_top'), w - 8, 3), (x + 4, y))
    dst.alpha_composite(stretch(load('frame_bottom'), w - 8, 3), (x + 4, y + h - 3))


def bake_board():
    img = Image.new('RGBA', (W, H), (0, 0, 0, 0))
    # 左框：LABEL_BG 两行
    for r in range(ROWS):
        img.alpha_composite(stretch(load('label_bg'), LF_W - 6, 11), (LF_X + 3, 3 + r * 11))
    frame9(img, LF_X, 0, LF_W, H)
    # 右框：BAR_BG 槽底 + 两条 BAR + 刻度
    bg = Image.new('RGBA', (RF_W - 6, H - 6), (14, 0, 0, 255))
    img.alpha_composite(bg, (RF_X + 3, 3))
    track = load('slider_track')
    tick = load('tick')
    for r in range(ROWS):
        y = 3 + r * 11 + 1
        x0 = RF_X + 4
        # VALUE_SETTINGS_BAR 宽 249，原版按 248 分块平铺
        x = 0
        while x < BARW:
            seg = min(track.width - 1, BARW - x)
            img.alpha_composite(track.crop((0, 0, seg, 8)), (x0 + x, y))
            x += seg
        for k in range(MCOUNT):
            img.alpha_composite(tick, (x0 + k * (MSIZE + INTERVAL * CELLW), y))
    frame9(img, RF_X, 0, RF_W, H)
    return img


def bake_knob():
    img = Image.new('RGBA', (KNOB_W, 14), (0, 0, 0, 0))
    img.alpha_composite(load('knob_left'), (0, 0))
    img.alpha_composite(stretch(load('knob_mid'), KNOB_W - 6, 14), (3, 0))
    img.alpha_composite(load('knob_right'), (KNOB_W - 3, 0))
    return img


if __name__ == '__main__':
    board, knob = bake_board(), bake_knob()
    for d in OUTS:
        os.makedirs(d, exist_ok=True)
        board.save(os.path.join(d, 'board.png'))
        knob.save(os.path.join(d, 'knob.png'))
    print('board', board.size, 'knob', knob.size)
