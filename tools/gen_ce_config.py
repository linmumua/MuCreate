#!/usr/bin/env python3
# ⚠ 警告（已废弃）：items/blocks/furniture/categories 的 generated.yml 现已逐个手工精修。
# ⚠ 直接运行会覆盖手工成果，因此默认拒绝写盘；确需重新生成请显式加 --force-overwrite。
#
# ============================================================================
# 第 18 轮 P3（CE 目录收口）之后，本生成器的输出**已与人工配置脱节**，
# 直接重跑会把这批改动全部改回去。以下改动**只存在于手工配置**，本脚本未同步实现：
#
#   1. 16 色风帆 create:<color>_sail 由 furniture 改为**真实方块**
#      （blocks/carriers.yml：六态 normal、transparent: true、真实活板门薄板碰撞），
#      items/decoration.yml 改用 block_item，furniture/generated.yml 的 16 条已移除。
#      本脚本仍会把 sail 归到「is_full_cube == false → furniture」，与现状相反。
#   2. blocks/carriers.yml 中的 create:belt_cell（传送带整格碰撞载体）不是生成物。
#   3. create:vertical_gearbox 物品 + 3 条配方（原版直接配方 + 双向 1:1 转换），
#      属手写件（items/components.yml / recipes/crafting.yml），不在生成范围。
#   4. categories.yml 已改为三层：根 → 已接入/未接入 → 传动/物流/加工/建材·家具；
#      categories_generated.yml 重划为 generated_decoration / generated_material_blocks /
#      generated_materials 三组。本脚本的 CATEGORY_RULES 仍是旧的六分组口径。
#
# 结论：**不要为了「同步」而运行本脚本**。若将来确实要恢复生成式流程，
# 应先按上述 4 条改 ROUTE_*/CATEGORY_RULES 并用 --force-overwrite 在**干净副本**上验证，
# 不能直接对仓库内已精修的配置执行。
# ============================================================================
"""从 build/create_manifest.json 批量生成 CraftEngine 配置 YAML。

分类路由（用户口径，硬性，按顺序执行）：

  第 1 步 完全不生成（items / blocks / furniture / lang 四份产物里彻底不出现）：
    1. 后缀 `_slab` / `_stairs` / `_wall`
    2. 后缀 `_pane`（各类窗户板 / 边框玻璃板 / 十字玻璃板 / 铁窗户板）
    3. 列车与轨道集合（train_door / track / bogey / cart_assembler ...，见 DROPPED_IDS）
    注：`framed_glass_door` 不以 `_pane` 结尾，属门 → 保留（归 D 类 furniture）。

  第 2 步 分类路由（id 子串匹配，A→B→C→D 先命中者胜）：
    A 传动机械 → furniture     B 物流存储 → furniture
    C 加工生产 → furniture     D 装饰陈设 → furniture
    其余（石柱 pillar / 风帆 sail / 红石测量 ...）→ 保持旧判据：
        is_full_cube == true  → blocks + note_block
        is_full_cube == false → furniture

  第 3 步 items 侧绑定：
    furniture → behavior: {type: furniture_item, furniture: create:<id>, rules.ground}
    blocks    → behavior: {type: block_item, block: create:<id>}

  第 4 步 blocks 的 carrier（`state.auto_state`）：
    现在恒为 note_block —— D 类改走 furniture 后，装饰件不再占用方块载体，
    `non_tintable_leaves` / `note_block` 都不再承载装饰类（生成结果为 0 条 leaves）。
    **CE-1**：note_block 是完整立方体状态组，模型非完整立方体时挂上去会错位，
    且 tools/check_ce_config.py 的 [B] 与 CE-1 同口径会直接判失败。
    因此「其余」类里 is_full_cube 但模型非完整立方的条目一律降级 furniture。

不覆盖人工精调的文件：输出一律写到新文件
  items/generated.yml  blocks/generated.yml  furniture/generated.yml
  lang_generated.yml   categories_generated.yml

多状态方块（is_full_cube 且 variant_count > 1）：
  从 jar 的 assets/create/blockstates/<id>.json 逐变体还原，生成 CE 的
  states.properties / appearances / variants 三段，而不是只取 models[0]。
  属性类型只用 CE 真实注册过的名字（见 CE jar 的 block/property/Properties）：
  boolean / int / string / axis / horizontal_direction / 4-direction / direction /
  6-direction / single_block_half / double_block_half / hinge / stairs_shape /
  slab_type / sofa_shape / anchor_type / bed_part。
  * 只有 true/false 两值            → boolean
  * 名为 axis，取值 ⊆ {x,y,z}       → axis（缺省值集时用 values 列全，CE 无 3-axis/2-axis）
  * 名为 facing，取值 = 四水平方向   → 4-direction
  * 其它属性无法映射                 → 整件退化 furniture（不占原版状态）
  appearances 按「除 model 外的 x/y/z/uvlock 也一并带入」逐变体生成，默认值取
  上游第一个未旋转变体的取值。

物品模型取值：
  1. 上游 models/item/<id>.json 的 parent 是 create:block/* 且该模型已在包内 → 用它（不规则物品复用方块模型）
  2. 否则 create:block/<id>
  3. 否则 manifest 的 models[0]
  4. 都没有 → 跳过该 id（避免生成引用不存在模型的配置）
  绝不写 generation 字段（会覆盖美术产出）。

用法：
  python tools/gen_ce_config.py            # 写入 *_generated.yml
  python tools/gen_ce_config.py --dry-run  # 只打印统计
"""
from __future__ import annotations

import argparse
import json
import re
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MANIFEST = ROOT / "build" / "create_manifest.json"
CFG = ROOT / "craftengine" / "create" / "configuration"
MODELS = ROOT / "craftengine" / "create" / "resourcepack" / "assets" / "create" / "models"
JAR = ROOT / "upstream" / "create-1.21.1-6.0.10.jar"

# 已人工精调、禁止被生成物覆盖的 id（需求显式列出）
HANDWRITTEN = {
    "cogwheel",
    "large_cogwheel",
    "shaft",
    "gearbox",
    "andesite_casing",
    # cuckoo_clock / mysterious_cuckoo_clock 移至自动生成（无特殊需求）
}
HANDWRITTEN_FILES = [
    "items/components.yml",
    "items/furniture.yml",
    "items/casing.yml",
    "furniture/components.yml",
    "furniture/furniture.yml",
    "furniture/hand_crank.yml",
    "blocks/casing.yml",
]

# --- 第 1 步：完全不生成 ---------------------------------------------------
# 1) 楼梯 / 台阶 / 墙类建材：纯原版几何复用，本阶段不落地（约 200 个）
DROPPED_SUFFIXES = ("_slab", "_stairs", "_wall")
# 2) 玻璃板 / 窗户板：各类木材窗户板、边框玻璃板、水平/竖直边框玻璃板、
#    十字玻璃板、工业铁 / 华丽铁 / 锈蚀工业铁窗户板（共 18 个）
DROPPED_PANE_SUFFIX = "_pane"
# 3) 列车与轨道系统：本阶段不落地
DROPPED_IDS = {
    "train_door",
    "train_trapdoor",
    "track_station",
    "track_signal",
    "track",
    "fake_track",
    "controller_rail",
    "minecart_anchor",
    "cart_assembler",
    "small_bogey",
    "large_bogey",
    "track_observer",
    "portable_fluid_interface",
    "portable_storage_interface",
}

# --- 第 2 步：分类路由（A→B→C→D，命中即止）--------------------------------
ROUTE_A = [  # 传动机械 → furniture
    "cogwheel", "shaft", "bearing", "gearbox", "gear", "piston", "water_wheel",
    "wheel", "clutch", "gearshift", "hand_crank", "flywheel", "motor",
    "rotation_speed", "turntable", "encased_chain", "chain_drive", "crank", "pulley",
]
ROUTE_B = [  # 物流存储 → furniture
    "funnel", "pipe", "tank", "chute", "tunnel", "belt", "conveyor", "packager",
    "repackager", "frogport", "stock", "vault", "crate", "depot", "ejector",
    "spout", "drain", "hatch", "basin", "backtank", "item_",
]
ROUTE_C = [  # 加工生产 → furniture
    "press", "mixer", "millstone", "saw", "drill", "harvester", "plough", "arm",
    "deployer", "crafter", "fan", "burner", "nozzle", "compactor", "sticker",
    "spreader", "sifter",
]
ROUTE_D = [  # 装饰陈设 → furniture（展示实体，不再占方块载体）
    "table_cloth", "seat", "postbox", "toolbox", "pane", "door", "bars", "ladder",
    "scaffolding", "placard", "nixie_tube", "bell", "rose_quartz_block", "window",
    "glass", "frame", "chocolate", "honey", "copycat",
]
ROUTE_ORDER: list[tuple[str, list[str]]] = [
    ("A", ROUTE_A),
    ("B", ROUTE_B),
    ("C", ROUTE_C),
    ("D", ROUTE_D),
]

# --- 第 4 步：carrier ------------------------------------------------------
# D 类改走 furniture 后，blocks 只承载「其余」类的完整立方体，carrier 恒为 note_block。
# CARRIER_TRANSPARENT 用于传动件透明方块（见 KINETIC_BLOCKS）。
CARRIER_OPAQUE = "note_block"
CARRIER_TRANSPARENT = "non_tintable_leaves"

# 包内无可用模型：继续跳过（需求指定，人工后续补美术）
# copycat_panel / copycat_step 的 blockstate 只指向 minecraft:block/air，
# item 侧只有 copycat_base 占位模型；另 3 个连 item 模型都没有。
SKIP_NO_MODEL = {
    # copycat_panel / copycat_step 原先在此列，是因 manifest 里它们的 tail_parents
    # 不含可用父模型而被误判。实测资源包里
    # assets/create/models/block/copycat_base/{panel,step}.json 都存在，
    # 属可用的装饰件，已移出跳过清单恢复生成。
    "crushing_wheel_controller",
    "lectern_controller",
    "water_wheel_structure",
}

# CE-1：auto_state 用的原版状态组是完整立方体组，模型必须继承这些 parent 或自身填满
CUBE_PARENTS = {
    "block/cube_all",
    "block/cube",
    "block/cube_column",
    "block/orientable",
    "block/cube_bottom_top",
}

# --- 动力部件：CE 只显示静态外壳，转动件交给 BetterModel -----------------------
#
# 为什么：家具的 item_display 原先指向 `<id>/item.json`（手持图标模型），里面带着
# Axis / Shaft / Fan / Bit / Pole / Gear 这些转动件；BM 动画再叠一份转动件上去，
# 就成了"外壳里一根不转的轴 + 一根转的轴"的重影。
# 上游 blockstate 实际用的方块模型（下表第 1 列）就是去掉转动件的外壳（逐个核对过元素），
# 所以家具改为通过 `create:<id>_casing` 承载物品引用它；玩家手里的 `create:<id>` 仍是完整模型。
# mechanical_saw 例外：它的 item.json = horizontal.json + 锯片平面（锯片是动画贴图，
# 本来就该留在外壳里），且不含轴，所以直接用自身物品，不另造 _casing。
#
# 原生轴（第 2 列）= 外壳模型在不旋转时，转动件的转轴方向（取自上游 blockstate：
# axis=y / facing=up 用的是无旋转变体 → 原生 Y；facing=south 无旋转 → 原生 Z）。
# 姿态要让外壳的轴 == GearAxis.of(点击面)：ground/ceiling → Y，wall → 垂直墙面（局部 Z）。
#   原生 Y：ground 不转；wall rotation 90,0,0（Y→Z，与 cogwheel 同口径）；ceiling 180,0,0（正面朝下）
#   原生 Z：ground rotation -90,0,0（Z→+Y，正面朝上）；wall 不转（局部 Z 就是墙面法线）；ceiling 90,0,0
#   "h"：轴水平且整机只能正放（mechanical_press），ground 不转。
# 第 3 列 False = 只有 ground：mixer / millstone / press 在 Create 里只能正放，不加 wall/ceiling。
CASINGS: dict[str, tuple[str, str, bool]] = {
    "encased_chain_drive": ("create:block/encased_chain_drive/single", "z", True),
    "adjustable_chain_gearshift": ("create:block/adjustable_chain_gearshift_single", "z", True),
    "clutch": ("create:block/clutch/block", "y", True),
    "gearshift": ("create:block/gearshift/block", "y", True),
    "creative_motor": ("create:block/creative_motor/block", "z", True),
    "encased_fan": ("create:block/encased_fan/block", "y", True),
    "mechanical_drill": ("create:block/mechanical_drill/block", "y", True),
    "mechanical_saw": ("create:block/mechanical_saw/item", "z", True),
    "mechanical_mixer": ("create:block/mechanical_mixer/block", "y", False),
    # press 的轴是水平的（Create 只有 4 向 facing、整机正放），立起来会让压头朝侧面，
    # 所以不按 GearAxis.of(UP)=Y 立起，保持正放、轴随 yaw 水平（见 CASING_ROTATION["h"]）
    "mechanical_press": ("create:block/mechanical_press/block", "h", False),
    "millstone": ("create:block/millstone/block", "y", False),
    # ---- 第 2 批 ---------------------------------------------------------------
    # 外壳取上游 blockstate 实际用的静态方块模型（转动件是 BlockEntity 另渲的 partial：
    # shaft / shaft_half / cog / 轴承顶板），逐个核对过元素不含转动件。
    "sequenced_gearshift": ("create:block/sequenced_gearshift/idle", "z", True),
    "mechanical_pump": ("create:block/mechanical_pump/block", "y", True),  # 中间的 cog 是 partial
    "mechanical_bearing": ("create:block/mechanical_bearing", "y", True),  # 顶板（bearing_top）是 partial
    "clockwork_bearing": ("create:block/clockwork_bearing", "y", True),
    "windmill_bearing": ("create:block/windmill_bearing", "y", True),
    # deployer：上游轴其实垂直于 facing（axis_along_first），本批按契约做成"背面接轴"，正面 = 原生 +Z
    "deployer": ("create:block/deployer/horizontal", "z", True),
    # 以下在 Create 里只能正放、轴水平：按玩家朝向转（GearType.horizontalByFacing）
    "rotation_speed_controller": ("create:block/rotation_speed_controller/block", "h", False),
    "metal_girder_encased_shaft": ("create:block/metal_girder_encased_shaft/block", "h", False),
    "rope_pulley": ("create:block/rope_pulley/block", "h", False),
    "hose_pulley": ("create:block/hose_pulley/block", "hx", False),
    "elevator_pulley": ("create:block/elevator_pulley/block", "hx", False),
    # 活塞：外壳头朝 +Y 时上游轴恒水平（axis 垂直于 facing），地面正放立不起竖轴
    "mechanical_piston": ("create:block/mechanical_piston/normal/block", "h", False),
    "sticky_mechanical_piston": ("create:block/mechanical_piston/sticky/block", "h", False),
    # 仪表：地面 base 的轴水平（无竖轴变体）；指针是第 3 批，本批外壳不含表盘
    "speedometer": ("create:block/gauge/base", "h", False),
    "stressometer": ("create:block/gauge/base", "h", False),
    # 机械合成器：上游只有 4 个水平 facing；正面（原生 -Z）朝玩家，背面接轴 = 玩家 facing
    "mechanical_crafter": ("create:block/mechanical_crafter/block", "hf", False),
    # 弹射器：轴固定从底部接入（-Y），发射板（top）是 partial
    "weighted_ejector": ("create:block/weighted_ejector/block", "y", False),
    # ---- 第 1 阶段的 encased 变体（重影修复）-------------------------------------
    # 原先 item_display 用的是 encased_*/item.json（外壳 + 齿轮/轴），BM 再转一份 → 重影。
    # 上游 blockstate 用的方块模型只有外壳（齿轮/轴由 BlockEntity 另渲），axis=y 无旋转 → 原生 Y；
    # Create 里它们三轴都能放，所以给 ground/wall/ceiling 三向。
    "andesite_encased_cogwheel": ("create:block/andesite_encased_cogwheel", "y", True),
    "brass_encased_cogwheel": ("create:block/brass_encased_cogwheel", "y", True),
    "andesite_encased_large_cogwheel": ("create:block/andesite_encased_large_cogwheel", "y", True),
    "brass_encased_large_cogwheel": ("create:block/brass_encased_large_cogwheel", "y", True),
    "andesite_encased_shaft": ("create:block/encased_shaft/block_andesite", "y", True),
    "brass_encased_shaft": ("create:block/encased_shaft/block_brass", "y", True),
}
# 外壳模型就是物品自身模型、无需另造承载物品的 id
# metal_girder_encased_shaft：物品模型 = 方块模型 = 钢梁外壳（轴是 partial），不另造 _casing
CASING_SELF = {"mechanical_saw", "metal_girder_encased_shaft"}
# h 系的 ground 旋转：家具 yaw = 玩家 yaw + 180（FurnitureItemBehavior 字节码），
# 局部 Z 恒对准玩家朝向轴 → 原生 Z 不转；原生 X 补 0,90,0；
# hf 让原生 -Z 正面朝玩家（局部 +Z 指向玩家）→ 转 180°，背面（原生 +Z）指向玩家 facing。
CASING_ROTATION = {
    "y": {"ground": None, "wall": "90,0,0", "ceiling": "180,0,0"},
    "z": {"ground": "-90,0,0", "wall": None, "ceiling": "90,0,0"},
    "h": {"ground": None},
    "hx": {"ground": "0,90,0"},
    "hf": {"ground": "0,180,0"},
}

# 整个方块模型都在转、但模型本身是 JSON 可直接当图标的部件：只留碰撞箱，不放 item_display。
#   turntable：轴 + 盘面整体由 KineticBlockEntityRenderer 转，背面固定 -Y，只能正放；
#   gantry_shaft：轴 + 两个轴环整体转，贯通，三向。
PLAIN_ROTORS: dict[str, list[str]] = {
    "turntable": ["ground"],
    "gantry_shaft": ["ground", "wall", "ceiling"],
}

# 整体都在转的部件：CE 家具不放 item_display（否则又是一份不转的轮子），只留碰撞箱。
# 上游物品模型是 NeoForge OBJ（原版客户端渲染不了），图标改用 tools/obj_to_cubes_json.py
# 体素化出的 JSON（第 1 列），外包一层 display（第 2 列取自上游 item 模型 / large_wheels）。
# 体素模型超出原版 -16..32 坐标限制的（large_water_wheel、flywheel）按 0.5 缩到格心，
# display.scale 同比 ×2 补回，客户端才肯加载。
# 第 3 列 = 碰撞格半径：0 → 1×1；1 → 垂直于转轴的 3×3 圆盘（中心格 + 四周各 1 格）。
WHOLE_ROTORS: dict[str, tuple[str, dict, int]] = {
    "water_wheel": ("create:block/create_water_wheel_item", {
        "gui": {"rotation": [30, 225, 0], "translation": [0, 0, 0], "scale": [0.5, 0.5, 0.5]},
        "fixed": {"rotation": [90, 0, 0], "translation": [0, 0, 0], "scale": [0.5, 0.5, 0.5]},
    }, 0),
    "large_water_wheel": ("create:block/create_large_water_wheel", {
        "gui": {"rotation": [30, 225, 0], "translation": [0, 0, 0], "scale": [0.25, 0.25, 0.25]},
        "fixed": {"rotation": [90, 0, 0], "translation": [0, 0, 0], "scale": [0.2, 0.2, 0.2]},
    }, 1),
    "flywheel": ("create:block/create_flywheel", {
        "gui": {"rotation": [30, 225, 0], "translation": [0, 0, 0], "scale": [0.4, 0.4, 0.4]},
        "fixed": {"rotation": [90, 0, 0], "translation": [0, 0, -1], "scale": [0.375, 0.375, 0.375]},
    }, 0),
    "crushing_wheel": ("create:block/create_crushing_wheel", {
        "gui": {"rotation": [30, 225, 0], "translation": [0, 0, 0], "scale": [0.45, 0.45, 0.45]},
        "fixed": {"rotation": [90, 0, 0], "translation": [0, 0, 0], "scale": [0.45, 0.45, 0.45]},
    }, 0),
}
# 改成 CE 透明方块的传动件（生成器负责的部分；cogwheel / large_cogwheel / shaft /
# gearbox / hand_crank 在手写文件里）。auto_state 用 non_tintable_leaves 组、
# id: transparent 共用一个原版树叶状态，transparent: true 让客户端模型为空，
# 碰撞是完整一格；遮挡开关全 false，邻面不剔除。方块 id 仍是 create:<id>。
# 注意：large_water_wheel 的 3×3 碰撞在方块形态下只剩中心 1 格。
KINETIC_BLOCKS = set(CASINGS) | set(WHOLE_ROTORS) | set(PLAIN_ROTORS)
TRANSPARENT_STATE_ID = "transparent"

# 原版 block/block 的 display（体素模型无 parent，不补就没有手持/掉落姿态）
VANILLA_BLOCK_DISPLAY = {
    "gui": {"rotation": [30, 225, 0], "translation": [0, 0, 0], "scale": [0.625, 0.625, 0.625]},
    "ground": {"rotation": [0, 0, 0], "translation": [0, 3, 0], "scale": [0.25, 0.25, 0.25]},
    "fixed": {"rotation": [0, 0, 0], "translation": [0, 0, 0], "scale": [0.5, 0.5, 0.5]},
    "thirdperson_righthand": {"rotation": [75, 45, 0], "translation": [0, 2.5, 0], "scale": [0.375, 0.375, 0.375]},
    "firstperson_righthand": {"rotation": [0, 45, 0], "translation": [0, 0, 0], "scale": [0.4, 0.4, 0.4]},
    "firstperson_lefthand": {"rotation": [0, 225, 0], "translation": [0, 0, 0], "scale": [0.4, 0.4, 0.4]},
}
# 分类覆盖：crushing_wheel 会被 processing 的 "crush" 先命中，需求要求进传动部件
CATEGORY_OVERRIDE = {i: "components" for i in WHOLE_ROTORS}


def rotor_icon_path(iid: str) -> str:
    return f"create:block/{iid}/icon"


def build_rotor_icon(iid: str) -> dict:
    """整体转动部件的图标模型：体素 JSON + display；越界时整体缩 0.5（见 WHOLE_ROTORS 注释）。"""
    # 已手工修成「parent=<id>_spin + 精调 display」的图标原样保留：
    # 旋转层模型已收进渲染范围，比从 OBJ 体素模型重建更准；重跑不得覆盖回旧版。
    existing = model_file(rotor_icon_path(iid))
    if existing.is_file():
        doc = json.loads(existing.read_text(encoding="utf-8"))
        if doc.get("parent") == f"create:block/{iid}_spin":
            return doc
    src, disp, _r = WHOLE_ROTORS[iid]
    base = json.loads(model_file(src).read_text(encoding="utf-8"))
    els = base.get("elements") or []
    peak = max((abs(c - 8) for e in els for k in ("from", "to") for c in e[k]), default=0)
    display = {k: json.loads(json.dumps(v)) for k, v in VANILLA_BLOCK_DISPLAY.items()}
    display.update(json.loads(json.dumps(disp)))
    if peak <= 24:  # 已在 -16..32 内：只套 display
        return {"parent": src, "display": display}
    s = 0.5

    def sc(v):
        return [round(8 + (c - 8) * s, 4) for c in v]

    new_els = []
    for e in els:
        e2 = dict(e)
        e2["from"], e2["to"] = sc(e["from"]), sc(e["to"])
        if isinstance(e.get("rotation"), dict):
            r = dict(e["rotation"])
            r["origin"] = sc(r.get("origin") or [8, 8, 8])
            e2["rotation"] = r
        new_els.append(e2)
    for v in display.values():
        v["scale"] = [round(c / s, 4) for c in v["scale"]]
    out = {k: v for k, v in base.items() if k not in ("elements", "display", "parent")}
    out["elements"] = new_els
    out["display"] = display
    return out


PICKAXES = [
    "minecraft:wooden_pickaxe",
    "minecraft:stone_pickaxe",
    "minecraft:iron_pickaxe",
    "minecraft:golden_pickaxe",
    "minecraft:diamond_pickaxe",
    "minecraft:netherite_pickaxe",
]

# 功能粗分：按顺序匹配，先命中者胜（物流/加工优先于传动，避免 belt、encased_fan 被判错）
CATEGORY_RULES: list[tuple[str, str, str, list[str]]] = [
    (
        "logistics",
        "物流与运输",
        "#9ad0ff",
        ["funnel", "chute", "depot", "conveyor", "belt", "package", "postbox",
         "stock_", "track", "train", "cart", "contraption", "schematicannon",
         "toolbox", "crafting", "table_cloth", "seat", "portable_", "redstone_",
         "threshold_switch", "pulse_", "latch", "observer", "signal"],
    ),
    (
        "processing",
        "加工与动力",
        "#ffb454",
        ["millstone", "crush", "press", "mixer", "saw", "deployer", "fan", "spout",
         "basin", "blaze", "heater", "boiler", "steam", "engine", "pump", "tank",
         "hose", "faucet", "drain", "item_hatch", "fluid", "generator", "motor",
         "whistle", "clutch", "gearshift", "sequenced_", "rotation_speed",
         "speedometer", "stressometer", "gauge", "display_board", "nixie"],
    ),
    (
        "components",
        "传动部件",
        "#e8b464",
        ["cogwheel", "shaft", "gearbox", "bearing", "pulley", "coupling", "gantry",
         "chassis", "piston", "spring", "crank", "valve_handle", "chain", "drill",
         "roller", "pinion", "axle", "turntable", "windmill", "water_wheel", "wheel",
         "magnet", "sticker", "glue", "sail_frame", "scaffold", "ladder", "rope"],
    ),
    (
        "decoration",
        "装饰与陈设",
        "#c58cff",
        ["window", "pane", "bars", "door", "trapdoor", "glass", "lamp", "sail",
         "flag", "frame", "pillar", "nixie_tube", "mysterious"],
    ),
    (
        "materials",
        "材料与建材",
        "#c9c9c9",
        ["casing", "block", "ore", "raw_", "zinc", "copper", "brass", "andesite",
         "asurine", "calcite", "crimsite", "diorite", "dripstone", "granite",
         "limestone", "ochrum", "scorchia", "scoria", "tuff", "veridium",
         "deepslate", "brick", "tile", "shingle", "cut_", "polished_", "small_",
         "waxed_", "oxidized", "weathered", "exposed", "rose_quartz", "cardboard",
         "slab", "stairs", "wall", "froglight", "stone"],
    ),
]
OTHER = ("misc", "其他", "#c9c9c9")


def model_file(ns_path: str) -> Path:
    return MODELS / (ns_path.split(":", 1)[1] + ".json")


def has_model(ns_path: str) -> bool:
    return ns_path.startswith("create:") and model_file(ns_path).is_file()


class ItemParents:
    """从上游 jar 读 models/item/<id>.json 的 parent（物品模型不入包，只用来取路径）。"""

    def __init__(self, jar: Path) -> None:
        self.zip = zipfile.ZipFile(jar) if jar.is_file() else None
        self.names = set(self.zip.namelist()) if self.zip else set()
        self.cache: dict[str, str | None] = {}

    def get(self, iid: str) -> str | None:
        if iid in self.cache:
            return self.cache[iid]
        par = None
        src = f"assets/create/models/item/{iid}.json"
        if src in self.names:
            try:
                par = json.loads(self.zip.read(src).decode("utf-8")).get("parent")
            except (json.JSONDecodeError, UnicodeDecodeError):
                par = None
        self.cache[iid] = par
        return par


class Blockstates:
    """从上游 jar 读 assets/create/blockstates/<id>.json，用于还原多状态映射。"""

    def __init__(self, jar: Path) -> None:
        self.zip = zipfile.ZipFile(jar) if jar.is_file() else None
        self.names = set(self.zip.namelist()) if self.zip else set()
        self.cache: dict[str, dict | None] = {}

    def get(self, iid: str) -> dict | None:
        if iid in self.cache:
            return self.cache[iid]
        data = None
        src = f"assets/create/blockstates/{iid}.json"
        if self.zip and src in self.names:
            try:
                data = json.loads(self.zip.read(src).decode("utf-8"))
            except (json.JSONDecodeError, UnicodeDecodeError):
                data = None
        self.cache[iid] = data
        return data


def split_variant(key: str) -> list[tuple[str, str]]:
    """'axis=x,large=false' → [('axis','x'), ('large','false')]（保留上游书写顺序）。"""
    out: list[tuple[str, str]] = []
    for part in key.split(","):
        part = part.strip()
        if not part or "=" not in part:
            continue
        name, value = part.split("=", 1)
        out.append((name.strip(), value.strip()))
    return out


def _variant_sig(v: dict) -> tuple:
    """变体的外观签名：model + 旋转（x/y/z 与 uvlock 必须一并带入 CE 的 model 段）。"""
    return (
        v.get("model"),
        int(v.get("x") or 0),
        int(v.get("y") or 0),
        int(v.get("z") or 0),
        bool(v.get("uvlock") or False),
    )


def multistate_spec(iid: str, bs: Blockstates) -> tuple[dict | None, str | None]:
    """把上游 blockstate 还原成 CE 的 states 三段配置。失败返回 (None, 原因)。"""
    data = bs.get(iid)
    if not data:
        return None, "上游无 blockstate"
    raw = data.get("variants")
    if not isinstance(raw, dict) or len(raw) < 2:
        return None, "上游 blockstate 变体不足"

    parsed: list[tuple[list[tuple[str, str]], dict]] = []
    for key, val in raw.items():
        first = val[0] if isinstance(val, list) and val else val
        if not isinstance(first, dict):
            return None, f"变体 {key} 结构异常"
        kv = split_variant(key)
        if not kv:
            return None, f"变体 {key} 无可解析属性"
        parsed.append((kv, first))

    prop_order: list[str] = []
    prop_values: dict[str, list[str]] = {}
    for kv, _v in parsed:
        for name, value in kv:
            if name not in prop_values:
                prop_values[name] = []
                prop_order.append(name)
            if value not in prop_values[name]:
                prop_values[name].append(value)

    # 哪些属性真正影响外观（旋转/模型不变就是纯逻辑属性，仍要声明但不出现在 appearance 键里）
    affecting: list[str] = []
    for p in prop_order:
        others = [q for q in prop_order if q != p]
        groups: dict[tuple, set] = {}
        for kv, v in parsed:
            d = dict(kv)
            groups.setdefault(tuple(d.get(q) for q in others), set()).add(_variant_sig(v))
        if any(len(sigs) > 1 for sigs in groups.values()):
            affecting.append(p)
    if not affecting:
        return None, "无属性影响外观"

    is_bool = {p: set(prop_values[p]) == {"true", "false"} for p in prop_order}

    def norm(p: str, value: str) -> str:
        return {"true": "on", "false": "off"}[value] if is_bool[p] else value

    # 属性 → CE 真实支持的类型
    props: list[tuple[str, str, list[str] | None]] = []
    for p in prop_order:
        values = prop_values[p]
        if is_bool[p]:
            props.append((p, "boolean", None))
        elif p == "axis" and set(values) <= {"x", "y", "z"}:
            # CE 的 axis 类型走 Direction.Axis 枚举；值集不全时用 values 收窄（没有 3-axis/2-axis）
            props.append((p, "axis", None if set(values) == {"x", "y", "z"} else values))
        elif p == "facing" and set(values) == {"north", "east", "south", "west"}:
            props.append((p, "4-direction", None))
        else:
            return None, f"属性 {p}={values} 无对应 CE 类型"

    # appearance 键（只由影响外观的属性决定）；同键不同签名说明无法无损表达
    app_sig: dict[str, tuple] = {}
    variants_out: list[tuple[str, str]] = []
    for kv, v in parsed:
        d = dict(kv)
        sig = _variant_sig(v)
        key = "_".join(norm(p, d[p]) for p in affecting)
        if key in app_sig and app_sig[key] != sig:
            return None, f"appearance 键 {key} 冲突"
        app_sig[key] = sig
        variants_out.append((",".join(f"{n}={val}" for n, val in kv), key))

    # 默认值取上游第一个「未旋转」变体（与 Java 默认状态一致）
    defaults: dict[str, str] = {}
    for kv, v in parsed:
        sig = _variant_sig(v)
        if sig[1] == 0 and sig[2] == 0 and sig[3] == 0:
            d = dict(kv)
            defaults = {p: d[p] for p in prop_order}
            break
    if not defaults:
        defaults = {p: prop_values[p][0] for p in prop_order}

    appearances: list[tuple[str, str, int, int, int, bool]] = []
    for key, sig in app_sig.items():
        model = sig[0]
        if not model or not has_model(model):
            return None, f"模型不存在 {model}"
        if not ce1_full_cube(model):
            return None, f"模型 {model} 非完整立方体"
        appearances.append((key, model, sig[1], sig[2], sig[3], sig[4]))

    return {
        "properties": props,
        "appearances": appearances,
        "variants": variants_out,
        "defaults": defaults,
    }, None


# 上游物品模型的 parent 都是 create:block/bearing/item，但该父模型只是模板，
# 真正的侧面/背面贴图由 item/<id>.json 自己提供。包内已把这三种轴承拆成独立模型，
# 这里显式覆盖，避免三个物品共用同一张侧面贴图。
ITEM_MODEL_PATH_OVERRIDE = {
    "mechanical_bearing": "create:block/bearing/item_mechanical_bearing",
    "windmill_bearing": "create:block/bearing/item_windmill_bearing",
    "clockwork_bearing": "create:block/bearing/item_clockwork_bearing",
}


def item_model_path(iid: str, rec: dict, parents: ItemParents | None) -> str | None:
    override = ITEM_MODEL_PATH_OVERRIDE.get(iid)
    if override and has_model(override):
        return override
    par = parents.get(iid) if parents else None
    if par and par.startswith("create:block/") and has_model(par):
        return par
    direct = f"create:block/{iid}"
    if has_model(direct):
        return direct
    for m in rec.get("models") or []:
        if has_model(m):
            return m
    return None


def block_model_path(rec: dict) -> str | None:
    for m in rec.get("models") or []:
        if has_model(m):
            return m
    return None


def ce1_full_cube(ns_path: str) -> bool:
    """与 tools/check_ce_config.py 的 [B] 判据保持一致。"""
    f = model_file(ns_path)
    if not f.is_file():
        return False
    data = json.loads(f.read_text(encoding="utf-8"))
    par = (data.get("parent") or "").split(":", 1)[-1]
    if par in CUBE_PARENTS:
        return True
    els = data.get("elements") or []
    if els and len(els) == 1:
        e = els[0]
        fr, to = e.get("from"), e.get("to")
        if fr and to:
            return all(fr[i] <= 0.01 and to[i] >= 15.99 for i in range(3))
    return False


def classify(iid: str) -> tuple[str, str, str]:
    forced = CATEGORY_OVERRIDE.get(iid)
    for cid, zh, color, keys in CATEGORY_RULES:
        if forced:
            if cid == forced:
                return cid, zh, color
            continue
        for k in keys:
            if k in iid:
                return cid, zh, color
    return OTHER


def q(text: str) -> str:
    return "'" + text.replace("'", "''") + "'"


# YAML 1.1 会把 on/off/yes/no/true/false/null 之类裸词解析成布尔/空值，
# appearance 键与引用一旦沾上就必须加引号，否则 CE 读到 bool 而键是串 → undefined_appearance
_YAML_AMBIGUOUS = {
    "on", "off", "yes", "no", "true", "false", "null", "y", "n", "~",
}


def yaml_token(text: str) -> str:
    """裸词有歧义（布尔/空值）时加单引号，其余保持原样，便于阅读。"""
    if text.lower() in _YAML_AMBIGUOUS:
        return q(text)
    return text


def clean_ids_from_existing() -> set[str]:
    """收集所有非 generated 配置里已声明的 id，避免重复定义（后加载者会覆盖手工精调）。"""
    import yaml

    ids: set[str] = set()
    for rel in HANDWRITTEN_FILES:
        p = CFG / rel
        if not p.is_file():
            continue
        doc = yaml.safe_load(p.read_text(encoding="utf-8")) or {}
        for sec in ("items", "blocks", "furniture"):
            for k in (doc.get(sec) or {}):
                ids.add(k.split(":", 1)[-1])
    return ids


def zh_names(manifest: dict) -> dict[str, str]:
    """全量中文名：上游 zh_cn 逐字取，再用手写 lang.yml 的取值覆盖（人工改名优先，例如神秘布谷鸟闹钟）。"""
    zh = (manifest.get("lang") or {}).get("zh_cn") or {}
    out: dict[str, str] = {}
    for iid in manifest["blocks"]:
        name = zh.get(f"block.create.{iid}") or zh.get(f"item.create.{iid}")
        if name:
            out[f"item.create.{iid}"] = name

    # 手写 lang.yml 的值优先，且它独有的键也一并收进来（保证 generated 是超集）
    import yaml

    p = CFG / "lang.yml"
    if p.is_file():
        existing = ((yaml.safe_load(p.read_text(encoding="utf-8")) or {}).get("lang") or {}).get("zh_cn") or {}
        out.update({k: v for k, v in existing.items() if isinstance(v, str)})
    return out


def route_kind(iid: str) -> str | None:
    """A/B/C/D 分类路由：id 子串匹配，A→B→C→D 先命中者胜；全部未命中返回 None（走旧判据）。"""
    for kind, keys in ROUTE_ORDER:
        for k in keys:
            if k in iid:
                return kind
    return None


def build(manifest: dict, parents: ItemParents, bs: Blockstates) -> tuple[dict, list[str]]:
    """返回 (分类结果, 跳过原因列表)。分类结果含 blocks / furniture / items / lang / cats。"""
    skip_existing = HANDWRITTEN | clean_ids_from_existing()
    names = zh_names(manifest)

    # id, 单 state 模型, 多状态规格, carrier
    blocks: list[tuple[str, str | None, dict | None, str]] = []
    # id, 物品模型, 路由类别（A/B/C/D，未命中为 ""）
    furniture: list[tuple[str, str, str]] = []
    items: list[tuple[str, str, str, bool]] = []  # id, model, category_zh, is_block
    cats: dict[str, list[str]] = {}
    skipped: list[str] = []
    dropped_suffix: list[str] = []
    dropped_pane: list[str] = []
    dropped_train: list[str] = []
    route_count: dict[str, int] = {"A": 0, "B": 0, "C": 0, "D": 0, "other": 0}

    for iid in sorted(manifest["blocks"]):
        if iid in skip_existing:
            continue

        # 第 1 步：完全不生成（items 也不生成）
        if iid.endswith(DROPPED_SUFFIXES):
            dropped_suffix.append(iid)
            continue
        if iid.endswith(DROPPED_PANE_SUFFIX):
            dropped_pane.append(iid)
            continue
        if iid in DROPPED_IDS:
            dropped_train.append(iid)
            continue
        if iid in SKIP_NO_MODEL:
            skipped.append(f"{iid}: 包内无可用模型（需求指定跳过）")
            continue

        rec = manifest["blocks"][iid]
        # 整体转动部件：上游物品模型是 OBJ，改用体素图标（main() 先于 build 写出）
        imodel = rotor_icon_path(iid) if iid in WHOLE_ROTORS else item_model_path(iid, rec, parents)
        if not imodel:
            skipped.append(f"{iid}: 包内无可用模型")
            continue

        cat_id, cat_zh, _ = classify(iid)
        kind = route_kind(iid)
        route_count[kind or "other"] += 1

        if iid in KINETIC_BLOCKS:
            # 传动件：CE 透明方块（完整碰撞、客户端空模型），画面全交给 BetterModel。
            # 家具定义保留（deprecated），只为让已放下的旧家具锚点还能加载。
            blocks.append((iid, None, None, CARRIER_TRANSPARENT))
            furniture.append((iid, imodel, kind or ""))
            is_block = True
        elif kind in ("A", "B", "C", "D"):
            # 传动 / 物流 / 加工 / 装饰：展示实体承载，不注册方块、不占原版状态
            furniture.append((iid, imodel, kind))
            is_block = False
        else:
            is_block = bool(rec.get("is_full_cube"))

            if is_block and (rec.get("variant_count") or 0) > 1:
                # 多状态完整立方体：逐朝向生成 states + appearances，否则放置后所有朝向都是同一面
                spec, why = multistate_spec(iid, bs)
                if spec:
                    blocks.append((iid, None, spec, CARRIER_OPAQUE))
                elif why and "非完整立方体" in why:
                    skipped.append(f"{iid}: 多状态但{why}，降级 furniture")
                    is_block = False
                    furniture.append((iid, imodel, ""))
                else:
                    # 属性无法映射到 CE 类型时退化为 furniture，避免朝向错乱
                    skipped.append(f"{iid}: 多状态无法映射（{why}），降级 furniture 以免朝向错乱")
                    is_block = False
                    furniture.append((iid, imodel, ""))
            elif is_block:
                bmodel = block_model_path(rec)
                if not bmodel:
                    skipped.append(f"{iid}: 无方块模型")
                    continue
                if not ce1_full_cube(bmodel):
                    # CE-1：模型非完整立方体，挂 note_block 状态组会错位，改由 furniture 承载
                    skipped.append(f"{iid}: is_full_cube 但模型非完整立方体，降级 furniture")
                    is_block = False
                    furniture.append((iid, imodel, ""))
                else:
                    blocks.append((iid, bmodel, None, CARRIER_OPAQUE))
            else:
                furniture.append((iid, imodel, ""))

        items.append((iid, imodel, cat_zh, is_block))
        cats.setdefault(cat_id, []).append(iid)

    # 几何不可用于 item_display 的家具必须剔除：
    #   * obj   —— 几何在 .obj 里（valve_handle 系），JSON 无 elements，展示实体渲染不出
    #   * empty —— elements 是空数组（belt/particle 等），渲染出来是空的
    # 保留 vanilla_cube（原版 0..16，translation 0.5 正确）与 json（可精确算偏移）。
    unrenderable = []
    kept_furniture = []
    for entry in furniture:
        iid_f, imodel_f = entry[0], entry[1]
        kind = model_geometry_kind(imodel_f)
        if kind in ("obj", "empty"):
            unrenderable.append((iid_f, kind))
        else:
            kept_furniture.append(entry)
    if unrenderable:
        furniture = kept_furniture
        drop_ids = {i for i, _ in unrenderable}
        items = [it for it in items if it[0] not in drop_ids]
        for lst in cats.values():
            lst[:] = [x for x in lst if x not in drop_ids]

    # lang 只保留真正生成的 id（+ 手写文件已声明的 id），被剔除的 id 不再留键
    keep = skip_existing | {i for i, *_ in items}
    lang = {k: v for k, v in names.items() if k.rsplit(".", 1)[-1] in keep}

    return {
        "blocks": blocks,
        "furniture": furniture,
        "items": items,
        "lang": lang,
        "cats": cats,
        "names": names,
        "unrenderable": unrenderable,
        "dropped_suffix": dropped_suffix,
        "dropped_pane": dropped_pane,
        "dropped_train": dropped_train,
        "route_count": route_count,
    }, skipped


def emit_items(data: dict) -> str:
    out = [
        "# 自动生成：tools/gen_ce_config.py（勿手工编辑，改生成器后重跑）",
        "#",
        "# 判据：is_full_cube → block_item（挂真实方块）；否则 furniture_item（展示实体，不占原版状态）。",
        "# model.path 复用方块模型，**不写 generation**（写了会覆盖美术产出）。",
        "",
        "items:",
    ]
    for iid, model, cat_zh, is_block in data["items"]:
        color = "#c9c9c9" if is_block else "#e8b464"
        key = f"create:{iid}"
        out.append(f"  {key}:")
        out.append("    material: paper")
        out.append("    data:")
        out.append(f"      item_name: {q(f'<!i><{color}><lang:item.create.{iid}></{color}>')}")
        out.append("      lore:")
        out.append(f"        - {q(f'<gray>{cat_zh}</gray>')}")
        out.append("    model:")
        out.append("      type: minecraft:model")
        out.append(f"      path: {model}")
        out.append("    behavior:")
        if is_block:
            out.append("      type: block_item")
            out.append(f"      block: {key}")
        else:
            out.append("      type: furniture_item")
            out.append(f"      furniture: {key}")
            out.append("      rules:")
            for anchor in placement_anchors(iid):
                out.append(f"        {anchor}:")
                out.append("          rotation: four")
                out.append("          alignment: center")
        out.append("")
        if iid in CASINGS and iid not in CASING_SELF:
            # 家具专用外壳承载物品：不放置、不进分类，只给 item_display 引用
            out.append(f"  create:{iid}_casing:")
            out.append("    material: paper")
            out.append("    data:")
            out.append(f"      item_name: {q(f'<!i><{color}><lang:item.create.{iid}></{color}>')}")
            out.append("      lore:")
            out.append(f"        - {q(f'<gray>{cat_zh}</gray>')}")
            out.append(f"        - {q('<dark_gray>家具外壳（转动件由动画显示）</dark_gray>')}")
            out.append("    model:")
            out.append("      type: minecraft:model")
            out.append(f"      path: {CASINGS[iid][0]}")
            out.append("")
    return "\n".join(out)


def placement_anchors(iid: str) -> list[str]:
    """家具允许的放置面（变体名与 CE AnchorType.variantName() 一致）。"""
    if iid in PLAIN_ROTORS:
        return PLAIN_ROTORS[iid]
    if iid in WHOLE_ROTORS or (iid in CASINGS and CASINGS[iid][2]):
        return ["ground", "wall", "ceiling"]
    return ["ground"]


def emit_multistate_states(spec: dict) -> list[str]:
    """生成 states（properties / appearances / variants）三段，结构照抄 CE 自带 drawer_block.yml。"""
    out = ["    states:", "      properties:"]
    for name, ptype, values in spec["properties"]:
        out.append(f"        {name}:")
        out.append(f"          type: {ptype}")
        if values:
            out.append("          values:")
            out += [f"            - {v}" for v in values]
        out.append(f"          default: {spec['defaults'][name]}")
    out.append("      appearances:")
    for akey, model, rx, ry, rz, uvlock in spec["appearances"]:
        out.append(f"        {yaml_token(akey)}:")
        out.append("          auto_state: note_block")
        out.append("          model:")
        out.append(f"            path: {model}")
        for axis, deg in (("x", rx), ("y", ry), ("z", rz)):
            if deg:
                out.append(f"            {axis}: {deg}")
        if uvlock:
            out.append("            uvlock: true")
    out.append("      variants:")
    for state_key, akey in spec["variants"]:
        out.append(f"        {q(state_key)}:")
        out.append(f"          appearance: {yaml_token(akey)}")
    return out


def emit_block_settings(iid: str, carrier: str) -> list[str]:
    """blocks 的 settings 段：两种 carrier 字段集完全一致。

    note_block（不透明完整立方体组）→ 三个遮挡开关 true；
    non_tintable_leaves（树叶非遮挡组）→ 三个遮挡开关 false，透光不窒息。
    """
    key = f"create:{iid}"
    flag = "true" if carrier == CARRIER_OPAQUE else "false"
    out = [
        "    settings:",
        "      hardness: 2.0",
        "      resistance: 6.0",
        "      push_reaction: PUSH_PULL",
        f"      is_suffocating: {flag}",
        f"      is_view_blocking: {flag}",
        f"      can_occlude: {flag}",
        f"      item: {key}",
        "      instrument: bass",
        "      sounds:",
        "        break: minecraft:block.stone.break",
        "        step: minecraft:block.stone.step",
        "        place: minecraft:block.stone.place",
        "        hit: minecraft:block.stone.hit",
        "        fall: minecraft:block.stone.fall",
        "      tags:",
        "        - 'minecraft:mineable/pickaxe'",
        "      correct_tools:",
    ]
    out += [f"        - '{p}'" for p in PICKAXES]
    out += [
        "    loot:",
        "      template: default:loot_table/self",
        "",
    ]
    return out


def emit_blocks(data: dict) -> str:
    out = [
        "# 自动生成：tools/gen_ce_config.py（勿手工编辑，改生成器后重跑）",
        "#",
        "# carrier（state.auto_state）两种：",
        "#   note_block            —— 不透明完整立方体组（遮挡 = true）",
        "#   non_tintable_leaves   —— 树叶非遮挡组（不窒息 / 不挡视 / 不遮挡，透光件用）",
        "# 装饰类（D）走 furniture；传动件（KINETIC_BLOCKS）用 non_tintable_leaves[id=transparent]",
        "# + transparent: true：完整碰撞、客户端空模型，画面全由 BetterModel 显示。",
        "# 单状态字段集照抄手工精调版 blocks/casing.yml，两种 carrier 字段集一致；",
        "# 多状态（仅 is_full_cube 且 variant_count > 1 的旧判据条目）额外生成",
        "# states.properties / appearances / variants，逐变体从上游 blockstate 还原。",
        "",
        "blocks:",
    ]
    for iid, model, spec, carrier in data["blocks"]:
        out.append(f"  create:{iid}:")
        if spec:
            out += emit_multistate_states(spec)
        elif carrier == CARRIER_TRANSPARENT:
            out += [
                "    state:",
                "      auto_state:",
                f"        type: {carrier}",
                f"        id: {TRANSPARENT_STATE_ID}",
                "      transparent: true",
            ]
        else:
            out += [
                "    state:",
                f"      auto_state: {carrier}",
                "      model:",
                f"        path: {model}",
            ]
        out += emit_block_settings(iid, carrier)
    return "\n".join(out)


def _rotate_bbox(lo, hi, origin, axis: str, angle: float):
    """元素绕 origin 单轴旋转后 8 个角点的 AABB（长方体旋转后的**精确**包围盒）。

    为什么必须算：JSON 模型格式的 ``rotation`` 可以把握手/轮子/犁刀转到方块
    底面以下（例如 mechanical_plough 的 Attachment 绕 x 轴 -22.5°、原点
    y=10，最低点从 y=4 掉到 y=-0.135）。只取 from/to 会漏掉这部分，算出的
    minY 偏大 → translation.y 偏小 → 模型"卡在地下"。
    """
    import math
    a = math.radians(angle)
    ca, sa = math.cos(a), math.sin(a)
    k = "xyz".index(axis)
    i, j = [n for n in range(3) if n != k]
    xs, ys, zs = [], [], []
    for x in (lo[0], hi[0]):
        for y in (lo[1], hi[1]):
            for z in (lo[2], hi[2]):
                v = [x - origin[0], y - origin[1], z - origin[2]]
                r = list(v)
                r[i] = v[i] * ca - v[j] * sa
                r[j] = v[i] * sa + v[j] * ca
                xs.append(r[0] + origin[0])
                ys.append(r[1] + origin[1])
                zs.append(r[2] + origin[2])
    return (min(xs), min(ys), min(zs), max(xs), max(ys), max(zs))


def _element_bbox_pair(e):
    """单个 element 的两种包围盒：(原始 from/to 包围盒, 旋转感知包围盒)。

    为什么要两种：Y 必须用旋转后的（决定模型最低点到哪），X/Z 要留原始值——
    炮塔/引擎那种绕轴 45° 的悬臂会把包围盒往一侧甩出 0.2 格，拿它居中会把
    底座整体推离方块中心（schematicannon 的 x、steam_engine 的 z 就是这样）。
    """
    fr, to = e.get("from"), e.get("to")
    if not fr or not to:
        return None, None
    lo = [min(fr[i], to[i]) for i in range(3)]
    hi = [max(fr[i], to[i]) for i in range(3)]
    plain = (lo[0], lo[1], lo[2], hi[0], hi[1], hi[2])
    rot = e.get("rotation")
    if isinstance(rot, dict) and rot.get("angle"):
        axis = rot.get("axis")
        if axis in ("x", "y", "z"):
            return plain, _rotate_bbox(lo, hi, rot.get("origin") or [8, 8, 8], axis, rot["angle"])
    return plain, plain


def _elements_bbox_pair(els):
    """一组 elements 的 (原始, 旋转感知) 包围盒；无几何返回 (None, None)。"""
    plain = rot = None
    for e in els or []:
        p, r = _element_bbox_pair(e)
        plain = _merge_bbox(plain, p)
        rot = _merge_bbox(rot, r)
    return plain, rot


def _merge_bbox(acc, bb):
    if bb is None:
        return acc
    if acc is None:
        return bb
    return (
        min(acc[0], bb[0]), min(acc[1], bb[1]), min(acc[2], bb[2]),
        max(acc[3], bb[3]), max(acc[4], bb[4]), max(acc[5], bb[5]),
    )


def _model_json(model_path: str):
    """读模型 JSON：优先**实际发布的资源包**（运行时真值），再退回上游 jar。

    两边几何已验证一致（260 件家具逐个比对 from/to/rotation 全等，jar vs 资源包
    只有 5 个模型在贴图/其他字段上不同、几何相同），优先资源包是为了让
    tools/check_ce_config.py 与生成器看同一份文件、校验的就是真正发出去的东西。
    """
    import json
    import zipfile
    global _ZIP, _NAMES
    ns, rest = model_path.split(":", 1) if ":" in model_path else ("minecraft", model_path)
    if ns == "create":
        p = MODELS / (rest + ".json")
        if p.is_file():
            return json.loads(p.read_text(encoding="utf-8"))
    if "_ZIP" not in globals():
        _ZIP = zipfile.ZipFile(JAR)
        _NAMES = set(_ZIP.namelist())
    f = f"assets/{ns}/models/{rest}.json"
    if f in _NAMES:
        return json.loads(_ZIP.read(f))
    return None


def model_bbox_pair(model_path: str, depth: int = 0, seen=None, why: list | None = None):
    """解析模型几何，返回 (原始包围盒, 旋转感知包围盒)，单位=模型像素。

    三类几何都要覆盖（这是之前 42 个家具算不出 bbox 的原因）：
      1. 本层 `elements`（旋转感知那份含各自的 `rotation`，见 `_rotate_bbox`）；
      2. `parent` 链继承来的 elements；
      3. **`children` 分层的子模型**：Create 的复杂方块把几何拆进 children 里
         （例如 `nixie_tube/block` 只有 `children: {connectors, tubes}`，
         本层 elements 为 0），只找 elements 会误判成"没有几何"。

    解析不出来时把原因追加进 `why`（调用方要显式报告，不许静默回退）。

    返回 ((minx,miny,minz,maxx,maxy,maxz), 同结构) 或 (None, None)。
    """
    if why is None:
        why = []
    if depth > 12 or not model_path:
        why.append(f"parent 链过深或路径为空: {model_path!r}")
        return None, None
    if seen is None:
        seen = set()
    if model_path in seen:
        why.append(f"parent 链循环: {model_path}")
        return None, None
    seen = seen | {model_path}

    ns, rest = model_path.split(":", 1) if ":" in model_path else ("minecraft", model_path)
    d = _model_json(model_path)
    if d is None:
        if rest in VANILLA_FULL_CUBE:
            # 原版完整立方体（block/block、block/cube* 系）：0..16 填满，底面 0
            full = (0.0, 0.0, 0.0, 16.0, 16.0, 16.0)
            return full, full
        why.append(f"模型文件不存在: {model_path}")
        return None, None

    plain, rot = _elements_bbox_pair(d.get("elements"))

    # children：值可能是子模型 dict（含 elements），也可能是模型路径字符串
    children = d.get("children")
    if isinstance(children, dict):
        for child in children.values():
            if isinstance(child, dict):
                cp, cr = _elements_bbox_pair(child.get("elements"))
                plain = _merge_bbox(plain, cp)
                rot = _merge_bbox(rot, cr)
            elif isinstance(child, str):
                cp, cr = model_bbox_pair(child, depth + 1, seen, why)
                plain = _merge_bbox(plain, cp)
                rot = _merge_bbox(rot, cr)

    if plain is not None or rot is not None:
        return plain, rot
    par = d.get("parent")
    if not par:
        why.append(f"无 elements、无 children、无 parent（渲染不出几何）: {model_path}")
        return None, None
    return model_bbox_pair(par, depth + 1, seen, why)


def model_bbox(model_path: str, depth: int = 0, seen=None, why: list | None = None):
    """旋转感知包围盒（竖向贴地要用它：元素旋转会把几何转到地面以下）。"""
    return model_bbox_pair(model_path, depth, seen, why)[1]


VANILLA_FULL_CUBE = {
    "block/cube", "block/cube_all", "block/cube_column", "block/cube_bottom_top",
    "block/cube_directional", "block/cube_mirrored", "block/cube_top", "block/orientable",
    "block/orientable_with_bottom", "block/block",
}


def model_geometry_kind(model_path: str, depth: int = 0) -> str:
    """判断模型几何来源，决定它能不能用 item_display 正常渲染。

    返回：
      * ``json``            —— 有 JSON elements（可直接算 bbox）
      * ``obj``             —— 几何在 .obj 里（valve_handle 系），JSON 无 elements
      * ``empty``           —— elements 是空数组（如 belt/particle），渲染不出东西
      * ``vanilla_cube``    —— 继承原版完整立方体（0..16，底面在 0，translation 0.5 正确）
      * ``unknown``         —— 其他解析不出
    """
    if depth > 12 or not model_path:
        return "unknown"
    ns, rest = model_path.split(":", 1) if ":" in model_path else ("minecraft", model_path)
    d = _model_json(model_path)
    if d is None:
        return "vanilla_cube" if rest in VANILLA_FULL_CUBE else "unknown"

    els = d.get("elements")
    if els:
        return "json"
    # 本层没有 elements，但可能用 model 字段指向 OBJ
    if isinstance(d.get("model"), str) and d["model"].endswith(".obj"):
        return "obj"
    if isinstance(els, list) and len(els) == 0:
        return "empty"
    children = d.get("children")
    if isinstance(children, dict):
        for child in children.values():
            if isinstance(child, dict) and child.get("elements"):
                return "json"
            if isinstance(child, str):
                k = model_geometry_kind(child, depth + 1)
                if k in ("json", "obj", "empty"):
                    return k
    par = d.get("parent")
    if not par:
        return "unknown"
    return model_geometry_kind(par, depth + 1)


def display_translation(model_path: str, why: list | None = None) -> tuple[float, float, float]:
    """算 item_display 的 translation，使模型**底面贴地面、水平居中**。

    坐标系（item_display + `display_transform: none`）：
        模型以**实体原点为中心**按 1:1 渲染在 16³ 盒里，模型像素 8 对齐实体位置，
        即  世界偏移 = (模型像素 - 8) / 16 + translation
    所以：
        底面贴地（世界 y = 0）:  ty = (8 - minY) / 16
        水平居中（方块中心）   :  tx = (8 - cx) / 16,  tz = (8 - cz) / 16

    取证实机基线（CE 自带 default_assets，非本仓自造口径）：
      * `furniture/bench.yml`        —— 模型 `item/custom/bench` 底面 0，元素写
        `display_transform: none` + `translation: 0,0.5,0`；
      * `furniture/wooden_chair.yml` —— 同上 `translation: 0,0.5,0`；
      * `furniture/flower_basket.yml` ground 元素 `translation: 0,0.5,0`，
        wall/ceiling 元素 `translation: 0,0,0` 配 `position` 调整。
    三者模型都按底面 0 建模且都给 0.5，验证了上式（也说明
    `display_transform: none` 时模型自带的 `display` 段不生效，否则 0.5 会翻倍）。
    注意 docs/02-CE托管映射.md §3.3 的旧口径「方块模型不加 translation」已被这条
    基线推翻，本函数以 CE 默认资源为准。

    所以"一律 0,0.5,0"只在 minY == 0 时成立：Create 里不少家具用
    `models/block/<x>/item` 这类物品变体，原点不在底面（table_cloth 底面 -10
    → 1.125、sail 底面 5 → 0.1875、mechanical_arm 底面 -16 → 1.5，
    mechanical_plough 因为**元素带旋转**底面 -0.135 → 0.508）。

    解析不出几何时按"底面 0"保守回退并把原因写进 `why`，由调用方打印。
    """
    if why is None:
        why = []
    plain, rot = model_bbox_pair(model_path, why=why)
    if rot is None:
        return (0.0, 0.5, 0.0)
    # Y 取旋转感知包围盒（贴在最低点），X/Z 取原始包围盒（避免悬臂把底座甩偏）
    cx = (plain[0] + plain[3]) / 2.0
    cz = (plain[2] + plain[5]) / 2.0
    cy = rot[1]
    return (
        round((8.0 - cx) / 16.0, 4),
        round((8.0 - cy) / 16.0, 4),
        round((8.0 - cz) / 16.0, 4),
    )


def hitbox_for(iid: str) -> list[str]:
    """按类别给出碰撞箱 YAML 行。

    口径来自知识库「17-无人机插件」+ ce-resource-smith 家具小节：
      * `interaction` **不产生实体碰撞**（玩家/生物/抛射物直接穿过），只负责"点得到"；
      * `shulker` 才是真实碰撞体，但它是**立方体**，宽度 = 1.0 × scale，
        **宽高同比缩放、不能各调**；高度公式：
            高度 = (getPhysicalPeek(peek) + 1) × scale
            getPhysicalPeek(p) = 0.5 - sin((0.5 + p) × pi) × 0.5
            peek=0 -> 高度 = scale；peek=100 -> 高度 = 2 × scale
        因此**薄片做不出矮碰撞**，薄件只能用 interaction。

    分类原则：
      * 该挡人的（坐具、门、工作台、机器主体、储罐等）-> shulker，给真实碰撞；
      * 该能穿过的（桌布、地毯、栏杆、贴片、辉光管贴墙件等薄片）-> interaction。
    """
    thin = (
        "_table_cloth", "_bars", "_sail", "_pane", "_window", "placard",
        "nixie_tube", "copycat", "scaffolding", "_ladder", "display_board",
        "_link", "redstone_", "pulse_", "latch", "lever", "_contact",
    )
    # 薄片/贴附件：保留 interaction（可穿过，但可点击）
    if any(k in iid for k in thin):
        return [
            "        hitboxes:",
            "          - type: interaction",
            "            position: 0,0,0",
            "            width: 1.0",
            "            height: 1.0",
            "            blocks_building: false",
            "            interactive: true",
            "            interaction_entity: true",
            "            can_use_item_on: true",
            "            can_be_hit_by_projectile: false",
        ]

    # 坐具：碰撞只到坐面高度，别用满格箱把人挡在外面
    if "_seat" in iid:
        return [
            "        hitboxes:",
            "          - type: shulker",
            "            position: 0,0,0",
            "            direction: up",
            "            scale: 0.98",
            "            peek: 0",
            "            invisible: true",
            "            blocks_building: false",
            "            interactive: true",
            "            interaction_entity: true",
            "            can_use_item_on: false",
            "            can_be_hit_by_projectile: false",
        ]

    # 其余实心件：满格 shulker（scale 1.0 / peek 0 => 1×1×1）
    return [
        "        hitboxes:",
        "          - type: shulker",
        "            position: 0,0,0",
        "            direction: up",
        "            scale: 1.0",
        "            peek: 0",
        "            invisible: true",
        "            blocks_building: true",
        "            interactive: true",
        "            interaction_entity: true",
        "            can_use_item_on: true",
        "            can_be_hit_by_projectile: false",
    ]


def emit_furniture(data: dict, adjust: list | None = None) -> str:
    out = [
        "# 自动生成：tools/gen_ce_config.py（勿手工编辑，改生成器后重跑）",
        "#",
        "# 收 A/B/C/D 四类（传动 / 物流 / 加工 / 装饰）+ 旧判据里 is_full_cube == false 的 id：",
        "#   展示实体承载，**不注册方块、不占原版状态**。",
        "# 元素引用承载物品，渲染模型由 items.generated.yml 的 model.path 决定。",
        "# 碰撞按类别分两档（口径见知识库 17-无人机插件）：",
        "#   * 实心/该挡人的 -> shulker（真实碰撞，立方体 1x1x1）；",
        "#   * 薄片/该能穿过的 -> interaction（不产生实体碰撞，只保证点得到）。",
        "#",
        "# translation 由承载模型的**几何包围盒**逐件推导（口径见 display_translation()）：",
        "#   display_transform: none 时 item_display 以实体原点为中心 1:1 渲染 16³ 模型，",
        "#   模型像素 8 对齐实体位置，故",
        "#       world = (模型像素 - 8) / 16 + translation",
        "#   取 ty = (8 - minY)/16 让**模型底面正好落在地面**，tx/tz = (8 - cx|cz)/16 水平居中。",
        "#   包围盒会算进元素自身的 rotation（犁刀/轮子会转到地面以下），也沿 parent 链",
        "#   继承原版完整立方体。禁止再改回\"一律 0,0.5,0\"——那会让底面 <0 的模型卡在地下。",
        "#   hitboxes 与 translation 无关：translation 只移动渲染，不动碰撞箱，故无需同步调整。",
        "",
        "furniture:",
    ]
    if adjust is None:
        adjust = []
    for iid, model, _kind in data["furniture"]:
        key = f"create:{iid}"
        if iid in CASINGS or iid in WHOLE_ROTORS or iid in PLAIN_ROTORS:
            out += emit_kinetic_furniture(iid)
            continue
        why: list = []
        tx, ty, tz = display_translation(model, why)
        if why:
            adjust.append((iid, model, (tx, ty, tz), sorted(set(why))))
        out += [
            f"  {key}:",
            "    settings:",
            f"      item: {key}",
            "      hit_times: 1",
            "      sounds:",
            "        break: minecraft:block.wood.break",
            "        place: minecraft:block.wood.place",
            "        hit: minecraft:block.wood.hit",
            "    variants:",
            "      ground:",
            "        loot_spawn_offset: 0,0.5,0",
            "        elements:",
            "          - type: item_display",
            f"            item: {key}",
            "            display_transform: none",
            "            billboard: fixed",
            f"            translation: {tx},{ty},{tz}",
        ]
        out += hitbox_for(iid)
        out += [
            "    loot:",
            "      template: default:loot_table/furniture",
            "      arguments:",
            f"        item: {key}",
            "",
        ]
    return "\n".join(out)


# 各放置面的锚点口径（与 furniture/components.yml 的 cogwheel、hand_crank.yml 同源）：
#   anchor -> (元素 position, 元素 translation, 碰撞箱底面中心, loot_spawn_offset)
#   ground  origin 在目标格底面 → translation 抬半格；箱底 y=0
#   wall    origin 在墙面上、局部 +Z 指向格内 → position 推进半格；箱底 y=-0.5
#   ceiling origin 在目标格顶面 → position 压半格；箱底 y=-1（与 hand_crank 一致，箱体占满目标格）
ANCHOR_OFFSETS = {
    "ground": ("0,0,0", "0,0.5,0", (0.0, 0.0, 0.0), "0,0.5,0"),
    "wall": ("0,0,0.5", "0,0,0", (0.0, -0.5, 0.5), "0,0,0.5"),
    "ceiling": ("0,-0.5,0", "0,0,0", (0.0, -1.0, 0.0), "0,-0.5,0"),
}


def _fmt(v: float) -> str:
    return str(int(v)) if float(v).is_integer() else str(v)


def shulker_box(x: float, y: float, z: float) -> list[str]:
    return [
        "          - type: shulker",
        f"            position: {_fmt(x)},{_fmt(y)},{_fmt(z)}",
        "            direction: up",
        "            scale: 1.0",
        "            peek: 0",
        "            invisible: true",
        "            blocks_building: true",
        "            interactive: true",
        "            interaction_entity: true",
        "            can_use_item_on: true",
        "            can_be_hit_by_projectile: false",
    ]


def rotor_cells(anchor: str, radius: int) -> list[tuple[float, float, float]]:
    """整体转动部件的碰撞格：radius=1 时铺成垂直于转轴的 3×3 圆盘。

    ground/ceiling 的转轴是 Y → 圆盘在水平面（dx, dz）；
    wall 的转轴是墙面法线（局部 Z）→ 圆盘在局部 XY 平面（dx, dy），随家具 yaw 一起转。
    """
    bx, by, bz = ANCHOR_OFFSETS[anchor][2]
    rng = range(-radius, radius + 1)
    if anchor == "wall":
        return [(bx + dx, by + dy, bz) for dy in rng for dx in rng]
    return [(bx + dx, by, bz + dz) for dz in rng for dx in rng]


def emit_kinetic_furniture(iid: str) -> list[str]:
    """动力部件家具：外壳件只放静态外壳，整体转动件只留碰撞箱（转动部分全交给 BetterModel）。"""
    key = f"create:{iid}"
    out = [
        f"  {key}:",
        "    settings:",
        f"      item: {key}",
        "      hit_times: 1",
        "      sounds:",
        "        break: minecraft:block.wood.break",
        "        place: minecraft:block.wood.place",
        "        hit: minecraft:block.wood.hit",
        "    variants:",
    ]
    for anchor in placement_anchors(iid):
        pos, tr, box, loot = ANCHOR_OFFSETS[anchor]
        out += [f"      {anchor}:", f"        loot_spawn_offset: {loot}"]
        if iid in CASINGS:
            carrier = key if iid in CASING_SELF else f"create:{iid}_casing"
            rot = CASING_ROTATION[CASINGS[iid][1]].get(anchor)
            out += [
                "        elements:",
                "          - type: item_display",
                f"            item: {carrier}",
                "            display_transform: none",
                "            billboard: fixed",
            ]
            if pos != "0,0,0":
                out.append(f"            position: {pos}")
            if rot:
                out.append(f"            rotation: {rot}")
            if anchor == "ground" and CASINGS[iid][1] in ("y", "h", "hx", "hf"):
                # 不立起来的 ground：外壳底面若低于格底（elevator_pulley 的导绳口 y=-1），
                # 按包围盒抬到贴地（[G] 落地口径），其余仍是格心对齐的 0,0.5,0
                bb = model_bbox(CASINGS[iid][0])
                if bb and bb[1] < 0:
                    tr = f"0,{round((8.0 - bb[1]) / 16.0, 4)},0"
            out.append(f"            translation: {tr}")
            cells = [box]
        else:
            # 不写 elements：CE 解析缺省为空列表（ConfigSection.getList 对缺失键返回 List.of()）
            cells = rotor_cells(anchor, WHOLE_ROTORS[iid][2] if iid in WHOLE_ROTORS else 0)
        out.append("        hitboxes:")
        for c in cells:
            out += shulker_box(*c)
    out += [
        "    loot:",
        "      template: default:loot_table/furniture",
        "      arguments:",
        f"        item: {key}",
        "",
    ]
    return out


def emit_lang(data: dict) -> str:
    out = [
        "# 自动生成：tools/gen_ce_config.py（勿手工编辑，改生成器后重跑）",
        "#",
        "# 与手写 lang.yml 并存：本文件只补 generated 条目用的键，不覆盖 existing。",
        "# 中文名逐字取自上游 assets/create/lang/zh_cn.json 的 block.create.* / item.create.*。",
        "",
        "lang:",
        "  zh_cn:",
    ]
    for key in sorted(data["lang"]):
        out.append(f"    {q(key)}: {q(data['lang'][key])}")
    out.append("")
    return "\n".join(out)


def emit_categories(data: dict) -> str:
    order = [c[0] for c in CATEGORY_RULES] + [OTHER[0]]
    meta = {c[0]: (c[1], c[2]) for c in CATEGORY_RULES}
    meta[OTHER[0]] = (OTHER[1], OTHER[2])

    out = [
        "# 自动生成：tools/gen_ce_config.py（勿手工编辑，改生成器后重跑）",
        "#",
        "# ⚠ 本文件**不定义 create:root**（手写 categories.yml 已有），避免重复定义冲突。",
        "#   启用步骤：把下面各子分类手工挂到 categories.yml 的 create:root.source.list，例如：",
        "#     - '#create:generated_materials'",
        "#     - '#create:generated_components'",
        "#   子分类 id 前缀 generated_ 以免与手写分类（components/furniture/casing）撞名。",
        "",
        "categories:",
    ]
    prio = 100
    for cid in order:
        ids = data["cats"].get(cid)
        if not ids:
            continue
        zh, color = meta[cid]
        prio += 10
        out += [
            f"  create:generated_{cid}:",
            f"    name: {q(f'<!i><{color}>{zh}</{color}>')}",
            "    lore:",
            f"      - {q(f'<gray>自动生成 · {len(ids)} 项</gray>')}",
            f"    icon: create:{ids[0]}",
            f"    priority: {prio}",
            "    hidden: true",
            "    source:",
            "      type: list",
            "      list:",
        ]
        out += [f"        - create:{i}" for i in ids]
        out.append("")
    return "\n".join(out)


def write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--manifest", default=str(MANIFEST))
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--force-overwrite", action="store_true")
    args = ap.parse_args()
    if not args.dry_run and not args.force_overwrite:
        print("拒绝运行：generated.yml 已手工精修，覆盖会丢失成果。只读预览用 --dry-run，确需覆盖加 --force-overwrite。")
        return 2

    manifest = json.loads(Path(args.manifest).read_text(encoding="utf-8"))
    parents = ItemParents(JAR)
    bs = Blockstates(JAR)
    # 整体转动部件的图标模型：先于 build 落盘，几何判定（model_geometry_kind）才看得到它们
    icons = {model_file(rotor_icon_path(i)): build_rotor_icon(i) for i in WHOLE_ROTORS}
    if not args.dry_run:
        for path, doc in icons.items():
            write(path, json.dumps(doc, ensure_ascii=False, indent=1) + "\n")
            print(f"写入 {path.relative_to(ROOT)}")
    data, skipped = build(manifest, parents, bs)

    # 生成后自检：YAML 必须可解析，且不带 generation 字段
    adjust: list = []
    texts = {
        CFG / "items" / "generated.yml": emit_items(data),
        CFG / "blocks" / "generated.yml": emit_blocks(data),
        CFG / "furniture" / "generated.yml": emit_furniture(data, adjust),
        CFG / "lang_generated.yml": emit_lang(data),
        CFG / "categories_generated.yml": emit_categories(data),
    }
    import yaml

    for path, text in texts.items():
        doc = yaml.safe_load(text)
        if not doc:
            print(f"自检失败：{path.name} 解析为空")
            return 1
        if path.name == "generated.yml" and path.parent.name == "items":
            for k, v in doc["items"].items():
                if "generation" in (v.get("model") or {}):
                    print(f"自检失败：{k} 写了 generation")
                    return 1

    multi = [b for b in data["blocks"] if b[2]]
    n_opaque = len([b for b in data["blocks"] if b[3] == CARRIER_OPAQUE])
    n_leaf = len([b for b in data["blocks"] if b[3] == CARRIER_TRANSPARENT])
    rc = data["route_count"]
    print(f"blocks    : {len(data['blocks'])}（note_block {n_opaque} / non_tintable_leaves {n_leaf}，其中多状态 {len(multi)}）")
    for iid, _m, spec, _c in multi:
        ptypes = ",".join(f"{n}:{t}" for n, t, _v in spec["properties"])
        print(f"  {iid}: {ptypes} | appearances {len(spec['appearances'])} | variants {len(spec['variants'])}")
    print(f"furniture : {len(data['furniture'])}")
    fk: dict[str, int] = {"A": 0, "B": 0, "C": 0, "D": 0, "": 0}
    for _iid, _m, k in data["furniture"]:
        fk[k] += 1
    print(f"            A {fk['A']} / B {fk['B']} / C {fk['C']} / D {fk['D']} / 旧判据 {fk['']}")
    print(f"items     : {len(data['items'])}")
    print(f"routing   : A {rc['A']} / B {rc['B']} / C {rc['C']} / D {rc['D']} / 其余 {rc['other']}")
    print(f"dropped   : slab/stairs/wall {len(data['dropped_suffix'])} / 列车 {len(data['dropped_train'])}"
          f" / 玻璃板 {len(data['dropped_pane'])}"
          f" / 合计 {len(data['dropped_suffix']) + len(data['dropped_train']) + len(data['dropped_pane'])}")
    print(f"lang      : {len(data['lang'])}")
    print(f"categories: {len([c for c in data['cats'] if data['cats'][c]])}")
    # 落地校准诊断：哪些家具的 bbox 解析不出几何（只能保守回退 0,0.5,0）
    print(f"落地校准  : {len(data['furniture']) - len(adjust)} 件按包围盒算出，"
          f"{len(adjust)} 件无法判定（回退 0,0.5,0，列在下面）")
    for iid, model, tr, whys in adjust:
        print(f"  - {iid:32s} translation={tr[0]},{tr[1]},{tr[2]} | {model} | {'; '.join(whys)}")
    print(f"skipped   : {len(skipped)}")
    for s in skipped:
        print(f"  - {s}")

    if args.dry_run:
        return 0
    for path, text in texts.items():
        write(path, text)
        print(f"写入 {path.relative_to(ROOT)} ({len(text.splitlines())} 行)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
