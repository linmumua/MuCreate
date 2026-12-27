# -*- coding: utf-8 -*-
"""机械臂分部件模型：把原版 5 个 partial 模型转成本服 ItemDisplay 能直接用的方块模型。

## 为什么要拆

CE 家具 `create:mechanical_arm` 原来只放**一个** `item_display`（整只手臂的静态模型），
手臂不会动。要按原版 `ArmRenderer` 做「底座转 / 下臂转 / 上臂转 / 末端转 / 底座齿轮自转」，
就必须让每个关节各自是一个 ItemDisplay —— 客户端只能对**整个实体**做变换，
拆不开一个模型里的骨骼。

## 坐标换算（唯一正确口径，与 tools/extract_spin_model.py 同源）

原版 partial 模型分两种坐标系，**不能一视同仁**：

| partial | 渲染前是否 `msr.center()` | 坐标系 | 本脚本处理 |
|---|---|---|---|
| `base` / `lower_body` / `upper_body` / `claw_base` | 是（`ArmRenderer.renderSafe` 里 `msr.center()` 之后才逐级变换） | 以**方块中心**为原点，坐标可为负 | 统一 **+8** 换到 0..16 方块空间 |
| `cog` | 否（`getRotatedModel` 由 `KineticBlockEntityRenderer` 按方块空间旋转） | 已经是 0..16 方块空间 | **原样照抄** |

`ItemDisplayTransform.NONE` 在客户端渲染前会 `translate(-0.5,-0.5,-0.5)`，所以方块模型的
0..16 像素正好映射到实体位置 ±0.5 格、模型像素 8 = 实体位置。于是：
- `base` 的 `from [-5,-2,-5]` → `[3,6,3]`，即「实体中心往下 2 像素」= 底座厚度，与原版一致；
- `cog` 本来就是 0..16，再 +8 会把齿轮抬高/缩小半格，所以绝不能加。

`rotation.origin` 同样 +8（它和 from/to 在同一坐标系里）。

## 产物

`craftengine/create/resourcepack/assets/create/models/block/mechanical_arm/`
- `base_part.json` / `lower_body_part.json` / `upper_body_part.json` /
  `claw_base_part.json` / `cog_part.json`

对应的 CE 物品（`create:mechanical_arm_*_layer`）写在
`craftengine/create/configuration/items/components.yml`，与 `*_spin_layer` 同一套写法。

用法：python tools/gen_arm_parts.py
"""
import json
import os
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAR = os.path.join(ROOT, 'create-1.21.1-6.0.10.jar')
OUT_DIR = os.path.join(ROOT, 'craftengine', 'create', 'resourcepack', 'assets', 'create', 'models', 'block', 'mechanical_arm')

# partial 名 → (输出文件名, 是否以方块中心为原点需要 +8)
PARTS = {
    'base': ('base_part.json', True),
    'lower_body': ('lower_body_part.json', True),
    'upper_body': ('upper_body_part.json', True),
    'claw_base': ('claw_base_part.json', True),
    'cog': ('cog_part.json', False),
}

SHIFT = 8


def shift_box(box):
    return [v + SHIFT for v in box]


def convert(doc, centered):
    out = {
        'credit': 'extracted from create-1.21.1-6.0.10 by tools/gen_arm_parts.py',
        'parent': 'block/block',
        'textures': doc.get('textures', {}),
        'elements': [],
    }
    for el in doc.get('elements', []):
        e = dict(el)
        if centered:
            e['from'] = shift_box(el['from'])
            e['to'] = shift_box(el['to'])
        rot = el.get('rotation')
        if rot:
            # angle 为 0 的 rotation 对几何没有任何影响，但它的 origin 平移后可能跑到
            # 0..16 之外（base 的 origin 是 [8,2,5] → [16,10,13]）。方块模型对 origin
            # 没有范围限制，可留着只会让读者以为这里有旋转；角度为 0 一律删掉。
            if not rot.get('angle'):
                e.pop('rotation', None)
            elif centered and rot.get('origin'):
                e['rotation'] = dict(rot, origin=shift_box(rot['origin']))
        out['elements'].append(e)
    return out


def main():
    os.makedirs(OUT_DIR, exist_ok=True)
    with zipfile.ZipFile(JAR) as z:
        for name, (out_name, centered) in PARTS.items():
            raw = z.read('assets/create/models/block/mechanical_arm/%s.json' % name)
            doc = json.loads(raw.decode('utf-8'))
            converted = convert(doc, centered)
            path = os.path.join(OUT_DIR, out_name)
            with open(path, 'w', encoding='utf-8') as fh:
                json.dump(converted, fh, ensure_ascii=False, indent=1)
                fh.write('\n')
            print('%-22s -> %s (%d elements, %s)' % (
                name, os.path.basename(path), len(converted['elements']),
                '+8 中心坐标系' if centered else '0..16 方块空间原样'))


if __name__ == '__main__':
    main()
