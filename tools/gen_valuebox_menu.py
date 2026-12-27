# -*- coding: utf-8 -*-
# Faithful reproduction of Create ValueSettingsScreen (kinetic scroll: creative motor / speed controller)
# Extracted from ValueSettingsScreen.init()/renderWindow()/renderBrassFrame()/getCoordinateOfValue()
import os, math
import yaml
from PIL import Image, ImageDraw, ImageFont

# ---- board constants (from KineticScrollValueBehaviour.createBoard: maxValue=256, milestoneInterval=32; rows=[CW,CCW]) ----
MAXV = 256
INTERVAL = 32
CELLW = 1 if MAXV > 128 else 2        # cellWidth
MSIZE = 4                              # milestoneSize (iconMode=false)
MCOUNT = MAXV // INTERVAL + 1          # 9
BARW = (MAXV + 1) * CELLW + 1 + MCOUNT * MSIZE   # 294
ROWS = 2
LABELW = 12                             # maxLabelWidth (bold arrow glyphs)
WINW = LABELW + 14 + BARW + 10         # 327
WINH = ROWS * 11                       # 22

# ---- design placement (Create GUI px, top-left origin) ----
OX, OY = 36.0, 52.0                     # content window top-left
CANVAS_W, CANVAS_H = 400.0, 160.0
SCALE = 0.65

TEX = r'E:\我的世界插件\项目地址\机械动力\craftengine\create\resourcepack\assets\create\textures\font\valuebox'
OUT_YML = r'E:\我的世界插件\create\plugins\ArcMenu\menus\valuebox-prototype.yml'
OUT_MOCK = r'C:\Users\Admin\AppData\Local\Temp\txprev\valuebox_create_menu.png'

def cx(l, w): return round((l + w / 2 - CANVAS_W / 2) * SCALE, 3)
def cy(t, h): return round((CANVAS_H / 2 - (t + h / 2)) * SCALE, 3)

class Menu:
    def __init__(self): self.f = {}; self.b = {}
    def rect(self, id, l, t, w, h, color, z, opacity=None):
        hs = h / 0.9
        bottom = CANVAS_H / 2 - (t + h)
        d = dict(type='rectangle', width=round(w*SCALE,3), height=round(hs*SCALE,3), color=color,
                 offset=dict(x=cx(l,w), y=round((bottom+hs/2)*SCALE,3), z=z))
        if opacity is not None: d['opacity'] = opacity
        self.f[id] = d
    def image(self, id, source, l, t, w, h, z):
        self.f[id] = dict(type='image', source=source, width=round(w*SCALE,3), height=round(h*SCALE,3),
                          offset=dict(x=cx(l,w), y=cy(t,h), z=z))
    def text(self, id, content, d_cx, d_cy, size, z, color_hex=''):
        s = (color_hex + content) if color_hex else content
        k = 0.5125 if any(ord(c) > 0x2E80 for c in content) else 0.59
        self.f[id] = dict(type='text', content=s, size=round(size*SCALE,3), alignment='center',
                          **{'line-width': 400},
                          offset=dict(x=round((d_cx - CANVAS_W/2)*SCALE,3), y=round((CANVAS_H/2 - (d_cy + k*size))*SCALE,3), z=z))
    def region(self, id, l, t, w, h, tooltip=None):
        d = dict(x=cx(l,w), y=cy(t,h), width=round(w*SCALE,3), height=round(h*SCALE,3))
        if tooltip: d['tooltip'] = tooltip
        self.b[id] = d
    def doc(self, mid, perm=''):
        return {'schema-version':1,'id':mid,'permission':perm,'main-menu':False,
                'canvas':{'width':CANVAS_W,'height':CANVAS_H,'pixels-per-block':42.7,'distance':3.0,'depth-mode':'layered'},
                'frontend':dict(sorted(self.f.items(), key=lambda kv:(kv[1]['offset']['z'],kv[0]))),
                'backend':self.b}

def frame9(m, key, x, y, w, h, z):
    m.image(key+'-tl','/valuebox/frame_tl.png', x, y, 4, 4, z)
    m.image(key+'-tr','/valuebox/frame_tr.png', x+w-4, y, 4, 4, z)
    m.image(key+'-bl','/valuebox/frame_bl.png', x, y+h-4, 4, 4, z)
    m.image(key+'-br','/valuebox/frame_br.png', x+w-4, y+h-4, 4, 4, z)
    if h > 8:
        m.image(key+'-l','/valuebox/frame_left.png', x, y+4, 3, h-8, z)
        m.image(key+'-r','/valuebox/frame_right.png', x+w-3, y+4, 3, h-8, z)
    if w > 8:
        m.image(key+'-t','/valuebox/frame_top.png', x+4, y, w-8, 3, z)
        m.image(key+'-b','/valuebox/frame_bottom.png', x+4, y+h-3, w-8, 3, z)

def cursor_x(value):
    v = abs(value)
    x = LABELW + 18 + 1 + v*CELLW + ((max(v,1)-1)//INTERVAL)*MSIZE + 1.5
    if v % INTERVAL == 0: x += MSIZE/2
    if v > 0: x += MSIZE
    return OX + x

def build():
    m = Menu()
    # subtle dark backdrop behind the whole board
    m.rect('backdrop', OX-13, OY-22, WINW+18, WINH+48, '#0E0B08', -3, opacity=210)
    # left brass frame (label column) + right brass frame (value bars)
    m.image('label-box','/valuebox/label_box.png', OX-7, OY-3+7.0, LABELW+14, WINH+5, -1)  # baked 9-slice, no seams
    # >256px images get split by ArcMenu and misalign -> two 151px halves
    # right brass frame drawn with native rectangles (large images render misaligned)
    FX, FY, FW, FH = OX+LABELW+14, OY-3, BARW+8, WINH+5
    for i, col in enumerate(['#704630', '#F4C86A', '#CB9E59']):
        z = -0.8 + i*0.05
        m.rect('bf-t%d'%i, FX+i, FY+i, FW-2*i, 1, col, z)
        m.rect('bf-b%d'%i, FX+i, FY+FH-1-i, FW-2*i, 1, col, z)
        m.rect('bf-l%d'%i, FX+i, FY+i, 1, FH-2*i, col, z)
        m.rect('bf-r%d'%i, FX+FW-1-i, FY+i, 1, FH-2*i, col, z)
    # bar background (BAR_BG 1x1 stretched) behind bars
    m.rect('bar-bg', OX+LABELW+17, OY, BARW+2, WINH-1, '#0E0000', -1.5)
    # rows
    for r in range(ROWS):
        rowY = OY + r*11
        m.image('bar-%d'%r, '/valuebox/slider_track.png', OX+LABELW+18, rowY+1, BARW, 8, -1)
        for k in range(MCOUNT):
            mx = OX+LABELW+18 + k*(MSIZE + INTERVAL*CELLW)
            m.image('tick-%d-%d'%(r,k), '/valuebox/tick.png', mx, rowY+1, 7, 8, -0.5)
        arrow = '\u27F3' if r == 0 else '\u27F2'  # ⟳ / ⟲
        m.text('label-%d'%r, arrow, OX+LABELW/2, rowY+7.0+5.0-(3.0 if r == 0 else 1.6), 14, 2, '&#442000')  # measured per-glyph
    # title + hint
    m.text('title','Speed', (OX-7 + OX+LABELW+14+BARW+8)/2, OY-14, 10, 2, '&#E7D9B0')
    m.text('hint','松开使用键确认', (OX-7 + OX+LABELW+14+BARW+8)/2, OY+WINH+9, 6, 2, '&#7A6A50')
    # value bubble on row 0 at value +96 (milestone) : ⟳ direction
    value = 96
    bx = cursor_x(value); ky = OY + 5.5; top = ky-7; bw = 24
    m.image('cursor-left','/valuebox/knob_left.png', bx-bw/2, top, 3, 14, 1)
    m.image('cursor-mid','/valuebox/knob_mid.png', bx-bw/2+3, top, bw-6, 14, 1)
    m.image('cursor-right','/valuebox/knob_right.png', bx+bw/2-3, top, 3, 14, 1)
    m.text('cursor-text', str(value), bx + 1.2, ky - 4.0, 8, 1.5, '&#1A1208')  # measured: text sat 4u low, 1.2u left
    # backend hit regions for each row bar (whole window)
    for r in range(ROWS):
        rowY = OY + r*11
        m.region('row-%d'%r, OX+LABELW+18, rowY+1, BARW, 8,
                 tooltip=['&6Speed %s%d'%('+' if r==0 else '-', value), '&7（原版 ValueSettingsScreen 布局原型）'])
    return m

def write_yml():
    m = build()
    with open(OUT_YML,'w',encoding='utf-8') as fh:
        yaml.safe_dump(m.doc('valuebox-prototype'), fh, allow_unicode=True, sort_keys=False, default_flow_style=False)
    print('wrote', OUT_YML, 'elements', len(m.f), 'regions', len(m.b))

# 插件运行期在 ValueBoxMenuMath/ValueBoxPanel 里按 0.65*0.8=0.52 同口径生成菜单（不进盘，内存注册）。
# 这里额外产出同一份 0.52 菜单到项目内 arcmenu/menus/，纯为离线预览 / 手动 /arcmenu open 对照，
# 视觉与插件运行时逐像素一致（布局公式完全相同，仅整体缩放不同）。
PLUGIN_SCALE = 0.65 * 0.8
PROJ_YML = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                        'arcmenu', 'menus', 'valuebox-plugin.yml')

def write_plugin_yml():
    global SCALE
    old = SCALE
    try:
        SCALE = PLUGIN_SCALE
        m = build()
        os.makedirs(os.path.dirname(PROJ_YML), exist_ok=True)
        with open(PROJ_YML, 'w', encoding='utf-8') as fh:
            yaml.safe_dump(m.doc('valuebox-plugin'), fh, allow_unicode=True, sort_keys=False, default_flow_style=False)
        print('wrote', PROJ_YML, 'elements', len(m.f), 'regions', len(m.b), 'scale', SCALE)
    finally:
        SCALE = old

# ---------------- PIL mock (same geometry, direct top-left design px) ----------------
def render_mock():
    S = 4
    img = Image.new('RGBA', (int(CANVAS_W*S), int(CANVAS_H*S)), (0,0,0,0))
    dr = ImageDraw.Draw(img)
    def load(n): return Image.open(os.path.join(TEX,n+'.png')).convert('RGBA')
    def paste(n,l,t,w,h):
        im = load(n).resize((max(1,int(w*S)),max(1,int(h*S))), Image.NEAREST)
        img.alpha_composite(im,(int(l*S),int(t*S)))
    def rect(l,t,w,h,hexc,op=255):
        c=hexc.lstrip('#'); r,g,b=int(c[0:2],16),int(c[2:4],16),int(c[4:6],16)
        lay=Image.new('RGBA',img.size,(0,0,0,0)); ImageDraw.Draw(lay).rectangle([l*S,t*S,(l+w)*S,(t+h)*S],fill=(r,g,b,op)); img.alpha_composite(lay)
    fcache={}
    def font(sz):
        if sz not in fcache:
            for p in [r'C:\Windows\Fonts\msyh.ttc',r'C:\Windows\Fonts\simhei.ttf',r'C:\Windows\Fonts\arial.ttf']:
                try: fcache[sz]=ImageFont.truetype(p,int(sz*S)); break
                except: pass
            else: fcache[sz]=ImageFont.load_default()
        return fcache[sz]
    def text(cx_,cy_,s,sz,hexc):
        f=font(sz); c=hexc.lstrip('#'); r,g,b=int(c[0:2],16),int(c[2:4],16),int(c[4:6],16)
        bb=dr.textbbox((0,0),s,font=f); dr.text((cx_*S-(bb[2]-bb[0])/2, cy_*S-(bb[3]-bb[1])/2-bb[1]),s,font=f,fill=(r,g,b,255))
    def frame9m(x,y,w,h):
        paste('frame_tl',x,y,4,4); paste('frame_tr',x+w-4,y,4,4); paste('frame_bl',x,y+h-4,4,4); paste('frame_br',x+w-4,y+h-4,4,4)
        paste('frame_left',x,y+4,3,h-8); paste('frame_right',x+w-3,y+4,3,h-8); paste('frame_top',x+4,y,w-8,3); paste('frame_bottom',x+4,y+h-3,w-8,3)
    rect(OX-13,OY-22,WINW+18,WINH+48,'#0E0B08',210)
    frame9m(OX-7,OY-3,LABELW+14,WINH+5); frame9m(OX+LABELW+14,OY-3,BARW+8,WINH+5)
    paste('slider_track_bg',OX+LABELW+17,OY,BARW+2,WINH-1)
    for r in range(ROWS):
        rowY=OY+r*11
        paste('label_bg',OX-4,rowY,LABELW+8,11)
        paste('slider_track',OX+LABELW+18,rowY+1,BARW,8)
        for k in range(MCOUNT):
            paste('tick',OX+LABELW+18+k*(MSIZE+INTERVAL*CELLW),rowY+1,7,8)
        text(OX+LABELW/2,rowY+5.5,'⟳' if r==0 else '⟲',7,'#3A2A18')
    text((OX-7+OX+LABELW+14+BARW+8)/2, OY-14,'Speed',10,'#E7D9B0')
    text((OX-7+OX+LABELW+14+BARW+8)/2, OY+WINH+9,'松开使用键确认',6,'#7A6A50')
    value=96; bx=cursor_x(value); ky=OY+5.5; top=ky-7; bw=24
    paste('knob_left',bx-bw/2,top,3,14); paste('knob_mid',bx-bw/2+3,top,bw-6,14); paste('knob_right',bx+bw/2-3,top,3,14)
    text(bx,ky,str(value),8,'#1A1208')
    img.save(OUT_MOCK); print('saved mock', OUT_MOCK, img.size)

if __name__ == '__main__':
    import sys
    if '--plugin-only' in sys.argv:
        write_plugin_yml()
    else:
        write_yml(); render_mock()
