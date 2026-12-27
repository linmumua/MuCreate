#!/usr/bin/env python3
"""从 bbmodel 提取 `_spin` 骨骼下的几何，生成 Minecraft 方块模型 JSON（支持多模型）。

## 背景

BetterModel 的 `.bbmodel` 用「骨骼（group）+ 元素（element）」组织模型；传动件的
旋转部分统一挂在名字以 `_spin` 结尾的骨骼下。要把这层几何交给插件自己用
ItemDisplay 驱动（`SpinLayerDisplay` + `SpinLayerTicker`），需要把它转回
Minecraft 的方块模型 JSON。

## 可整体旋转的判定规则

一个模型只有同时满足下面几条，才能把整层几何作为一个刚体旋转：

1. **恰好 1 根 `_spin` 骨骼**（`_spin_<east|west|south|north>` 视为齿轮箱的多骨骼形式，
   出现多根一律不支持）；
2. **所有元素都在这根 `_spin` 骨骼（含其子骨骼）下**；
3. **没有 `_root` / `_orient_*` 之外的非 spin 动件骨骼**（例如滑轮 `_rope`、活塞 `_rod`、
   仪表的 `needle_pos` / `needle_neg` 都不是旋转件）。

`_root` 是朝向层（动态 clip 会转它），提取时不属于几何；`_orient_*` 是**静态朝向骨骼**，
它的固定旋转必须烘焙到导出几何里，否则旋转轴方向会错。

## 坐标换算（已用原模型交叉验证，也是 ItemDisplay 的唯一正确口径）

bbmodel 由 `tools/java_model_to_bbmodel.py` 从 Java 方块模型转换而来：
- Java 方块模型：原点在方块**最小角**，坐标范围 0..16；
- bbmodel：原点在方块**中心**，所有顶点统一 **-8**。

因此反向输出就是 **MC = bbmodel + 8**，三轴一致。`rotation.origin` 同样 +8。

这不是可选项，而是由客户端渲染路径决定的：
- `ItemDisplayTransform.NONE` 在客户端走 `ItemTransform.NO_TRANSFORM.apply(...)`，
  渲染前执行 `PoseStack.translate(-0.5, -0.5, -0.5)`（26.3 客户端字节码）；
- 所以方块模型的 0..16 像素会映射到**实体位置 ±0.5 格**（模型像素 8 = 实体位置），
  实体必须放在方块中心 `(x+0.5, y+0.5, z+0.5)`；
- 若输出成 -8..8（把模型再减 8），它只会覆盖实体下方半格；若实体改放方块最小角，
  又会整体偏 -0.5 格。两者都会出现「小齿轮/偏半格」的错觉。

`Transformation.scale` 的额外缩放不能替代这里的 /16：客户端烘焙方块模型时已经按
1 格 = 16 像素处理，`SpinLayerDisplay.RENDER_SCALE = 1.0` 才是正确的 1:1。

## `_orient_*` 固定旋转的烘焙方式

Minecraft 方块模型没有骨骼层级，`display` 又只在特定 item 上下文生效（ItemDisplay 用的
`NONE` 上下文不会读取 `display.none`），所以正确做法是把 `_orient_*` 的固定旋转
**烘焙进元素几何**：

- 元素没有自身旋转时，直接把 8 个顶点按父骨骼旋转矩阵变换，输出变换后的 `from` / `to`；
- 元素自身带旋转时，先把元素旋转后的 8 个角点再叠加父骨骼旋转，只有结果仍是轴对齐长方体
  （90° 倍数旋转）才可无损输出，否则报错而不是静默生成一个"差不多"的模型。

本项目当前要提取的 31 个 A 类模型都没有非零的 `_orient_*` 旋转（只有齿轮箱有 `_orient_*`
但它是 4 根 spin，不参与整体旋转），这条分支是为后续模型准备的。

## 输出约定

- `parent` = `block/block`（与任务要求一致；不继承 Create 的 `large_wheels`）；
- `textures` 保留原模型的贴图引用：按 bbmodel 的 texture 索引映射到
  `craftengine/create/resourcepack/assets/create/textures/block/` 下实际存在的 PNG；
- 每个 element 保留 `from` / `to` / `faces` / `uv` / `rotation`。

用法：
    python tools/extract_spin_model.py
    python tools/extract_spin_model.py --model cogwheel --model hand_crank
    python tools/extract_spin_model.py --input models/create_cogwheel.bbmodel \
        --output craftengine/create/resourcepack/assets/create/models/block/cogwheel_spin.json
"""

from __future__ import annotations

import argparse
import copy
import json
import math
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_MODEL_DIR = ROOT / "models"
DEFAULT_BLOCK_MODEL_DIR = ROOT / "craftengine/create/resourcepack/assets/create/models/block"
DEFAULT_INPUT = DEFAULT_MODEL_DIR / "create_cogwheel.bbmodel"
DEFAULT_OUTPUT = DEFAULT_BLOCK_MODEL_DIR / "cogwheel_spin.json"
DEFAULT_REFERENCE = DEFAULT_BLOCK_MODEL_DIR / "cogwheel.json"
DEFAULT_TEXTURE_ROOT = ROOT / "craftengine/create/resourcepack/assets/create/textures"

#: 允许整体旋转的模型 id（必须与插件 `SpinLayerTicker.SUPPORTED_CE_IDS` 保持一致）。
#:
#: 收录标准（A 类，见任务分类表）：
#: - 恰好 1 根 `_spin` 骨骼（允许 `_root` / `_orient_*` 静态朝向骨骼）；
#: - 所有 elements 都在这根 `_spin` 骨骼（含其子骨骼）下；
#: - 所有 elements 都是 `cube`（`mesh` 元素无法用 Minecraft 方块模型表达）。
#:
#: 不收录的四件网格模型（flywheel / crushing_wheel / water_wheel / large_water_wheel）
#: 虽然骨骼结构也满足「单根 _spin、全部元素在其下」，但几何是 Blockbench `mesh`
#: （OBJ 导入的任意多边形），Minecraft 方块模型只能表达轴对齐长方体，无法无损导出。
DEFAULT_MODELS: tuple[str, ...] = (
    # 原有 10 个（cogwheel 灰度验证通过后全量铺开）
    "cogwheel",
    "large_cogwheel",
    "shaft",
    "hand_crank",
    "andesite_encased_cogwheel",
    "brass_encased_cogwheel",
    "andesite_encased_large_cogwheel",
    "brass_encased_large_cogwheel",
    "andesite_encased_shaft",
    "brass_encased_shaft",
    # 第 2 批：单根 _spin 的 cube 几何传动件
    "encased_chain_drive",
    "adjustable_chain_gearshift",
    "clutch",
    "gearshift",
    "mechanical_press",
    "creative_motor",
    "encased_fan",
    "mechanical_drill",
    "mechanical_saw",
    "mechanical_mixer",
    "millstone",
    "sequenced_gearshift",
    "rotation_speed_controller",
    "gantry_shaft",
    "metal_girder_encased_shaft",
    "mechanical_pump",
    "turntable",
    "deployer",
    "mechanical_crafter",
    "weighted_ejector",
    "mechanical_roller",
    # 第 3 批：水车 / 飞轮 / 粉碎轮。这 4 件的 bbmodel 是 Blockbench `mesh`（OBJ 任意多边形），
    # 无法从 bbmodel 提取 cube；改为从同源 OBJ 的长方体近似 `models/block/create_<id>.json`
    # （`tools/obj_to_cubes_json.py` 产物，已是 0..16 方块体系）生成，见 [CUBE_SOURCE_MODELS]。
    "water_wheel",
    "large_water_wheel",
    "flywheel",
    "crushing_wheel",
    # 第 4 批：轴承双层。`_spin`（Axis）→ `<id>_spin.json`，`_root` 直属的静态顶板 `Top`
    # → `<id>_static.json`（见 [STATIC_LAYER_MODELS]）。CLI 默认运行会去重处理，不会重复生成。
    "mechanical_bearing",
    "clockwork_bearing",
    "windmill_bearing",
)

#: 「旋转层 + 静态层」双层件：`_spin` 下的转动部分 → `<id>_spin.json`，
#: `_root` 直属、不在 `_spin` 下的静态部分（轴承顶板 `Top`）→ `<id>_static.json`。
#: `Top` 只受 `_root` 的固定朝向旋转（每个 clip 恒定，如 spin_up = X180°），从不自转，
#: 所以插件可用与旋转层相同的 clip baseRotation 生成一个永不更新的静态 ItemDisplay。
#:
#: 这三件也已并入 [DEFAULT_MODELS]；本元组仍保留，因为 `process_model` 用
#: `model_id in STATIC_LAYER_MODELS` 判定「是否双层 / 是否允许 `_root` 直属静态元素」，
#: 与是否在 DEFAULT_MODELS 无关。CLI 默认处理 `DEFAULT_MODELS ∪ STATIC_LAYER_MODELS`（去重），
#: 两处都列出也不会重复处理或报错。
STATIC_LAYER_MODELS: tuple[str, ...] = (
    "mechanical_bearing",
    "clockwork_bearing",
    "windmill_bearing",
)

#: 允许「同轴连续堆叠合并」（第 3 步 A）的白名单 id：轴向厚 1 格、单轴、沿轴堆叠不穿插。
#: 必须与插件 `SpinMergePlanner.MERGE_AXIAL_THICKNESS` 完全一致（单测钉住）。
#: 生成每件的 `_spin_x2/_x4/_x8`（沿轴向复制 N 份并压缩 1/N 塞进可信坐标范围，实体侧再放大 N 倍）。
MERGE_MODELS: tuple[str, ...] = (
    "large_water_wheel",
    "water_wheel",
    "shaft",
)

#: 合并模型支持的段长（与插件 8/4/2/1 贪心切段的块大小一致）。
MERGE_SCALES: tuple[int, ...] = (2, 4, 8)

#: 上游 jar（用于读取 partial 子模型，无需预先解包）。
UPSTREAM_JAR: Path = next(
    (p for p in (ROOT / "upstream" / "create-1.21.1-6.0.10.jar", ROOT / "create-1.21.1-6.0.10.jar") if p.is_file()),
    ROOT / "upstream" / "create-1.21.1-6.0.10.jar",
)


def _read_partial_json(relpath: str) -> dict:
    """从上游 jar 直接读取 `assets/create/models/block/<relpath>`（不解包）。"""
    import zipfile

    if not UPSTREAM_JAR.is_file():
        raise FileNotFoundError(f"找不到上游 jar：{UPSTREAM_JAR}（读取 partial 子模型需要它）")
    member = f"assets/create/models/block/{relpath}"
    with zipfile.ZipFile(UPSTREAM_JAR) as jar:
        try:
            data = jar.read(member)
        except KeyError as error:
            raise FileNotFoundError(f"上游 jar 内没有 {member}") from error
    return json.loads(data.decode("utf-8"))


#: 部分机器的"动件"在 Create 里是**独立的 partial 方块模型**（由 BER 渲染），并不在 bbmodel
#: 的 `_spin` 骨骼里。此表把这些 partial 模型并入我们的输出层：
#: - `spin`   → 并入 `<id>_spin.json`（随轴自转的动件，如锯片盘）；
#: - `static` → 单独生成 `<id>_static.json`（静止姿态显示的动件 / 结构，如压头、手、支架）。
#:
#: ## 坐标口径（为什么大多数 offset = 0）
#: 上游 partial 模型的绝大多数是**原生 Minecraft 方块模型坐标（0..16）**，与外壳模型同空间，
#: 直接并入即可（offset=0）。少数以方块中心为原点（如 roller frame，minY≈-8），需 +8 归位——
#: 这些件本文档注明原因后**不并入**（见报告），避免自动平移出新的沉地 / 错位。
#:
#: 每条 entry：`{"file": 相对 block/ 的路径, "offset": [dx,dy,dz]（像素，默认 0）}`。
#: 该表 static 侧的键与插件 `SpinLayerTicker.STATIC_LAYER_CE_IDS`（机器部分）一一对应（单测钉住）。
PARTIAL_MERGES: dict[str, dict[str, list[dict]]] = {
    # deployer：机身是前开口罩壳；hand_punching（手，取静态 punching 姿态）+ pole（杆）补进罩壳。
    # 二者均为 0..16 原生坐标（手沿 +Z 伸出、杆向 -Z 收进），直接并入。
    "deployer": {
        "static": [
            {"file": "deployer/hand_punching.json"},
            {"file": "deployer/pole.json"},
        ],
    },
    # mechanical_press：压头组件 head（含 Pole1/Pole2/Head）。0..16 原生坐标，头部在下、杆向上。
    "mechanical_press": {
        "static": [{"file": "mechanical_press/head.json"}],
    },
    # weighted_ejector：投射臂 top。0..16 原生坐标（顶面 y2..15）。
    "weighted_ejector": {
        "static": [{"file": "weighted_ejector/top.json"}],
    },
    # rotation_speed_controller：四角支架 bracket。原生坐标但最底两片到 y=-2（探出格底 2px），
    # 上抬 2px 归到 [0,16] 内，避免静态层沉入地面。
    "rotation_speed_controller": {
        "static": [{"file": "rotation_speed_controller/bracket.json", "offset": [0.0, 2.0, 0.0]}],
    },
    # mechanical_saw：锯片盘 blade_horizontal_active（薄盘 x1..15 z11..18 y≈8）。随轴自转，并入 _spin。
    "mechanical_saw": {
        "spin": [{"file": "mechanical_saw/blade_horizontal_active.json"}],
    },
    # mechanical_mixer（clip 恒为 spin_up = X180，旋转层坐标 y' = 16 - y_原生）：
    # - spin：Create MixerRenderer 用 SHAFTLESS_COGWHEEL 随轴转（y6.5..9.5，关于 y=8 对称，翻转后原位）；
    # - static：MECHANICAL_MIXER_POLE 只平移不转。Create 静止时 getRenderedHeadOffset = 0.4375 格
    #   = 7px，渲染 translate(0,-offset,0) → 杆从原生 y7..32 下移到 y0..25。静态层由插件以
    #   原生姿态（单位旋转，见 SpinLayerTicker.NATIVE_POSE_STATIC_CE_IDS）显示，所以直接写原生坐标。
    # 头（bbmodel _spin）同样下移 7px，见 [SPIN_ELEMENT_OFFSETS]。
    "mechanical_mixer": {
        "spin": [{"file": "cogwheel_shaftless.json"}],
        "static": [{"file": "mechanical_mixer/pole.json", "offset": [0.0, -7.0, 0.0]}],
    },
    # creative_motor：bbmodel 的半轴在 y0..8，地面外壳（X-90）出轴口朝上，半轴整根被机身挡住
    # → 实机"里面没有轴"。改用上游整根 shaft.json（y0..16）：无论外壳出轴口朝哪一端都可见，
    # 背面一端被 Back 板遮住。bbmodel 半轴丢弃，见 [SPIN_REPLACE_WITH_PARTIALS]。
    "creative_motor": {
        "spin": [{"file": "shaft.json"}],
    },
}

#: bbmodel `_spin` 元素的整体平移（旋转层坐标，像素）。mixer 头：bbmodel 头在旋转层 y8..20
#: （X180 后原生 y-4..8，即 Create 未加 headOffset 的位置）；Create 静止 headOffset = 7px 向下，
#: 原生 y-11..1 ⇔ 旋转层 y15..27，故 +7。
SPIN_ELEMENT_OFFSETS: dict[str, list[float]] = {
    "mechanical_mixer": [0.0, 7.0, 0.0],
}

#: 旋转层丢弃 bbmodel `_spin` 元素、只用 PARTIAL_MERGES[spin] 的件（bbmodel 几何位置错误时）。
SPIN_REPLACE_WITH_PARTIALS: frozenset[str] = frozenset({"creative_motor"})

#: 静态层贴图修正：clockwork_bearing 的 bbmodel 把侧面贴图错嵌成了 `mechanical_bearing_side`，
#: 而 Create 原物品模型（`bearing/item_clockwork_bearing.json`）与外壳都用 `clockwork_bearing_side`。
#: 顶板侧面是玩家最先看到的颜色差异，按原物品模型修正；旋转层（只用 axis 贴图）不受影响。
STATIC_LAYER_TEXTURE_OVERRIDES: dict[str, dict[str, str]] = {
    "clockwork_bearing": {"mechanical_bearing_side": "clockwork_bearing_side"},
}

# Blockbench 的六面名与 Minecraft 方块模型一致；保留这个顺序便于肉眼对照。
FACE_ORDER = ("north", "south", "east", "west", "up", "down")

#: 方块模型 1 格 = 16 像素；bbmodel 以方块中心为 0，因此 MC = bb + 8。
MODEL_PIXELS_PER_BLOCK: float = 16.0
MODEL_CENTER_PIXEL: float = 8.0

# `_spin` 或齿轮箱形式的 `_spin_east` / `_spin_west` / `_spin_south` / `_spin_north`。
SPIN_NAME = re.compile(r"_spin(?:$|_(?:east|west|south|north)$)")

# 已知的后期视觉贴图：`tools/apply_axis_stripes.py` 把轴侧面换成了内嵌的斜纹 PNG，
# 但资源包里没有独立文件。输出模型只能用资源包已有的贴图，所以回退到原版轴贴图。
TEXTURE_FALLBACKS = {
    "axis_stripes": "create:block/cogwheel_axis",
    # 部分模型直接引用原版方块贴图（这些 PNG 在客户端原版资源里，不需要资源包自带）。
    # 只登记实际用到的；其余缺失仍然报错，避免把拼错的贴图名静默吞掉。
    "oak_log": "minecraft:block/oak_log",
    "oak_planks": "minecraft:block/oak_planks",
    "anvil": "minecraft:block/anvil",
    "stripped_spruce_log": "minecraft:block/stripped_spruce_log",
    # 上游 partial 子模型（deployer/ejector/saw…）引用的原版贴图：
    "stripped_spruce_log_top": "minecraft:block/stripped_spruce_log_top",
    "stonecutter_saw": "minecraft:block/stonecutter_saw",
}


# ---------------------------------------------------------------- cube 源（mesh bbmodel 的替身）
#
# `flywheel` / `crushing_wheel` / `water_wheel` / `large_water_wheel` 四件的 bbmodel 是
# Blockbench `mesh`（由 `tools/obj_to_bbmodel.py` 从 Create 的 Neoforge OBJ 原样解析），
# 任意三角网格无法用 Minecraft 方块模型表达，所以不能像其它 31 件那样从 bbmodel 的
# `_spin` 骨骼提取 cube 几何。
#
# 但资源包里已有**同一批 OBJ 的长方体近似**：`tools/obj_to_cubes_json.py` 把每个 OBJ 体素化成
# `models/block/create_<id>.json`（`elements` 全是轴对齐 cube，坐标已是 0..16 方块体系、
# 原点在模型中心 8px）。这些模型与对应 `create_<id>.bbmodel` 同源同轴：
# - 自转轴都是**模型局部 +Y**（XZ 为轮盘平面、Y 为轮厚 / 轴向），与其它 `_spin.json` 同口径；
# - 轮盘上的斜置元素都绕 Y 旋转（±22.5° / ±45°），整体仍是一个绕 +Y 自转的刚体。
#
# 因此这 4 件直接以「同源 cube 模型」为几何源生成 `<id>_spin.json`，不再从 mesh 提取。
# 选用哪一个 cube 文件（对齐 BetterModel 实际渲染的那份 bbmodel / OBJ）：
# - flywheel：bbmodel 与 OBJ 用的是**带轴**的 `flywheel.obj`（项目 bm-bundle 里只打包了
#   `create_flywheel.bbmodel`），故用 `create_flywheel.json`（含中轴），而非 shaftless；
# - large_water_wheel：用主轮 `waterwheel_large.obj` 的 `create_large_water_wheel.json`，
#   不含 extension（extension 是多节并排时的补片，不是单块本体）；
# - water_wheel / crushing_wheel：用各自 OBJ 的 `create_<id>.json`。
CUBE_SOURCE_MODELS: dict[str, str] = {
    "water_wheel": "create_water_wheel",
    "large_water_wheel": "create_large_water_wheel",
    "flywheel": "create_flywheel",
    "crushing_wheel": "create_crushing_wheel",
}

#: 可信渲染范围（与 `tools/validate_pack.py` 的 [M] 检查同一口径：x/z∈[-16,32]、y∈[0,32]）。
#: 立方体模型若超出就**等比缩放 + 最小平移**收进范围（见 [fit_cube_elements]）。
#: 旋转变换的原点随之一起缩放 / 平移，保证斜置元素与几何不脱节。
TRUSTED_LIMITS: tuple[tuple[float, float], tuple[float, float], tuple[float, float]] = (
    (-16.0, 32.0),
    (0.0, 32.0),
    (-16.0, 32.0),
)


# ---------------------------------------------------------------- 骨骼分析



def _groups(doc: dict) -> list[dict]:
    return [g for g in (doc.get("groups") or []) if isinstance(g, dict)]


def _elements(doc: dict) -> list[dict]:
    return [e for e in (doc.get("elements") or []) if isinstance(e, dict)]


def _parent_map(doc: dict) -> dict[str, dict]:
    """子节点 uuid → 父骨骼 group。"""
    parents: dict[str, dict] = {}
    for group in _groups(doc):
        for child in group.get("children") or []:
            parents[str(child)] = group
    return parents


def _is_orient_name(name: str) -> bool:
    return "_orient_" in name or name.endswith("_orient")


def analyze_model(doc: dict) -> dict:
    """统计一个 bbmodel 的骨骼结构，供判定表 / CLI 输出使用。

    返回字段：
    - `group_count` / `element_count`：总骨骼数 / 总元素数；
    - `spin_names`：所有 `_spin`（含齿轮箱 `_spin_<方向>`）骨骼名；
    - `spin_element_counts`：每根 spin 骨骼递归包含的元素数；
    - `non_spin_moving`：除 `_root` / `_orient_*` / spin 骨骼外的其余骨骼名
      （真正阻止整体旋转的是这些"非 spin 的动件骨骼"）。
    """
    groups = _groups(doc)
    elements = _elements(doc)
    by_uuid = {g.get("uuid"): g for g in groups}
    element_by_uuid = {e.get("uuid"): e for e in elements}
    spin_groups = [g for g in groups if SPIN_NAME.search(str(g.get("name") or ""))]

    def collect(group: dict) -> list[dict]:
        found: list[dict] = []
        seen: set[str] = set()

        def walk(node_uuid: str) -> None:
            if node_uuid in seen:
                return
            seen.add(node_uuid)
            child_group = by_uuid.get(node_uuid)
            if child_group is not None:
                for child in child_group.get("children") or []:
                    walk(str(child))
                return
            element = element_by_uuid.get(node_uuid)
            if element is not None:
                found.append(element)

        walk(str(group["uuid"]))
        return found

    spin_names = [str(g.get("name")) for g in spin_groups]
    spin_element_counts = {str(g.get("name")): len(collect(g)) for g in spin_groups}
    spin_element_uuids = {str(element.get("uuid")) for group in spin_groups for element in collect(group)}
    outside_spin = [
        str(element.get("name"))
        for element in elements
        if str(element.get("uuid")) not in spin_element_uuids
    ]

    # 非 spin 的"活骨骼"：_root 是朝向层、_orient_* 是静态朝向层，都不算。
    spin_uuids = {g.get("uuid") for g in spin_groups}
    non_spin_moving: list[str] = []
    for group in groups:
        name = str(group.get("name") or "")
        if group.get("uuid") in spin_uuids:
            continue
        if name.endswith("_root") or _is_orient_name(name):
            continue
        # spin 骨骼的子骨骼（理论上不允许再套动件）不重复列
        parent = _parent_map(doc).get(str(group.get("uuid")))
        ancestor = parent
        inside_spin = False
        while ancestor is not None:
            if ancestor.get("uuid") in spin_uuids:
                inside_spin = True
                break
            ancestor = _parent_map(doc).get(str(ancestor.get("uuid")))
        if not inside_spin:
            non_spin_moving.append(name)

    return {
        "group_count": len(groups),
        "element_count": len(elements),
        "spin_names": spin_names,
        "spin_element_counts": spin_element_counts,
        "outside_spin": outside_spin,
        "non_spin_moving": non_spin_moving,
    }


def collect_spin_elements(doc: dict) -> tuple[list[dict], list[str]]:
    """收集**唯一**一根 `_spin` 骨骼（含其子骨骼）下的元素。

    bbmodel 的 `groups[].children` 里既可能是子骨骼 UUID，也可能是元素 UUID；
    `outliner` 只是同样的树形展示。这里按 UUID 递归，返回按原 `elements` 顺序
    排列的元素与命中的骨骼名。

    为什么不在遍历时直接 append：`groups[].children` 的顺序不一定等于
    `elements[]` 的原始顺序，按原顺序输出更容易和原模型逐项对照。
    """
    groups = _groups(doc)
    elements = _elements(doc)
    by_uuid = {g.get("uuid"): g for g in groups}
    element_by_uuid = {e.get("uuid"): e for e in elements}
    spin_roots = [g for g in groups if SPIN_NAME.search(str(g.get("name") or ""))]
    if not spin_roots:
        raise ValueError("没有找到名字以 _spin 结尾的骨骼")
    if len(spin_roots) > 1:
        names = ", ".join(str(g.get("name")) for g in spin_roots)
        raise ValueError(f"发现 {len(spin_roots)} 根 _spin 骨骼（{names}），多骨骼模型不支持整体旋转")

    selected: set[str] = set()
    visited: set[str] = set()

    def walk(node_uuid: str) -> None:
        if node_uuid in visited:
            return
        visited.add(node_uuid)
        group = by_uuid.get(node_uuid)
        if group is not None:
            for child in group.get("children") or []:
                walk(str(child))
            return
        if node_uuid in element_by_uuid:
            selected.add(node_uuid)

    walk(str(spin_roots[0]["uuid"]))
    ordered = [e for e in elements if e.get("uuid") in selected]
    names = [str(g.get("name")) for g in spin_roots]
    return ordered, names


def orient_groups_for(doc: dict, spin_names: list[str]) -> list[dict]:
    """返回 spin 骨骼祖先链上的 `_orient_*` 骨骼（从内到外）。"""
    groups = _groups(doc)
    by_uuid = {g.get("uuid"): g for g in groups}
    parents = _parent_map(doc)
    spin = next((g for g in groups if str(g.get("name")) == spin_names[0]), None)
    if spin is None:
        return []
    chain: list[dict] = []
    current = parents.get(str(spin.get("uuid")))
    while current is not None:
        if _is_orient_name(str(current.get("name"))):
            chain.append(current)
        current = parents.get(str(current.get("uuid")))
    # 收集顺序是从 spin 往外（内→外）；应用几何变换时也要内→外。
    return chain


# ---------------------------------------------------------------- 坐标 / 旋转


def convert_vec(value, *, label: str) -> list[float]:
    """bbmodel（方块中心 0）→ Minecraft 方块模型（0..16）：三轴 +8。

    ItemDisplay 在 `display_transform: none` 下会把 0..16 像素模型再平移 -0.5 格，
    使其围绕实体位置居中；实体放在方块中心时恰好覆盖整格。详见模块 docstring。
    """
    if not isinstance(value, list) or len(value) != 3:
        raise ValueError(f"{label} 不是三元数组: {value!r}")
    return [round(float(v) + MODEL_CENTER_PIXEL, 6) for v in value]


def convert_rotation(element: dict) -> dict | None:
    """bbmodel 的 [rx, ry, rz] → Minecraft 的单轴 rotation 对象。

    Minecraft 方块模型只支持单轴旋转（angle + axis + origin），bbmodel 允许三轴
    Euler。当前模型只有单轴值（Gear2 / Gear3 的 ±45° 绕 Y、曲柄 Grip 的 -45° 绕 Y）；
    遇到多轴非零时直接报错而不是静默丢掉一个轴，避免生成「看起来差不多但方向不对」的模型。
    """
    rotation = element.get("rotation")
    if not isinstance(rotation, list) or len(rotation) != 3:
        return None
    nonzero = [(axis, float(angle)) for axis, angle in zip("xyz", rotation) if abs(float(angle)) > 1e-9]
    if not nonzero:
        return None
    if len(nonzero) > 1:
        raise ValueError(
            f"元素 {element.get('name')!r} 有多个非零旋转轴 {rotation!r}，"
            "Minecraft 方块模型不支持（无法无损转换）",
        )
    axis, angle = nonzero[0]
    origin = convert_vec(element.get("origin", [0, 0, 0]), label=f"{element.get('name')}.origin")
    return {"angle": round(angle, 6), "axis": axis, "origin": origin}


def _euler_matrix(rotation) -> list[list[float]]:
    """Blockbench XYZ Euler（度）→ 3×3 旋转矩阵。"""
    rx, ry, rz = (math.radians(float(v)) for v in rotation)
    cx, sx = math.cos(rx), math.sin(rx)
    cy, sy = math.cos(ry), math.sin(ry)
    cz, sz = math.cos(rz), math.sin(rz)
    # R = Rz · Ry · Rx（Blockbench / three.js 的 XYZ 顺序，先绕 X、再绕 Y、最后绕 Z）。
    return [
        [cz * cy, cz * sy * sx - sz * cx, cz * sy * cx + sz * sx],
        [sz * cy, sz * sy * sx + cz * cx, sz * sy * cx - cz * sx],
        [-sy, cy * sx, cy * cx],
    ]


def _mat_vec(matrix: list[list[float]], vector: list[float]) -> list[float]:
    return [sum(matrix[row][col] * vector[col] for col in range(3)) for row in range(3)]


def _mat_mul(a: list[list[float]], b: list[list[float]]) -> list[list[float]]:
    return [[sum(a[row][k] * b[k][col] for k in range(3)) for col in range(3)] for row in range(3)]


def _all_zero(rotation) -> bool:
    return not isinstance(rotation, list) or all(abs(float(v)) <= 1e-9 for v in rotation)


def _element_corners(element: dict) -> list[list[float]]:
    """元素自身旋转后的 8 个角点（bbmodel 坐标）。"""
    fr = [float(v) for v in element.get("from", [0, 0, 0])]
    to = [float(v) for v in element.get("to", [0, 0, 0])]
    corners = [
        [fr[0] if i & 1 == 0 else to[0], fr[1] if i & 2 == 0 else to[1], fr[2] if i & 4 == 0 else to[2]]
        for i in range(8)
    ]
    rotation = element.get("rotation")
    if _all_zero(rotation):
        return corners
    if sum(1 for v in rotation if abs(float(v)) > 1e-9) > 1:
        raise ValueError(f"元素 {element.get('name')!r} 有多轴旋转，无法烘焙 _orient_*")
    axis = next(i for i, v in enumerate(rotation) if abs(float(v)) > 1e-9)
    angle = math.radians(float(rotation[axis]))
    origin = [float(v) for v in element.get("origin", [0, 0, 0])]
    c, s = math.cos(angle), math.sin(angle)
    out: list[list[float]] = []
    for p in corners:
        q = [p[0] - origin[0], p[1] - origin[1], p[2] - origin[2]]
        if axis == 0:
            q = [q[0], q[1] * c - q[2] * s, q[1] * s + q[2] * c]
        elif axis == 1:
            q = [q[0] * c + q[2] * s, q[1], -q[0] * s + q[2] * c]
        else:
            q = [q[0] * c - q[1] * s, q[0] * s + q[1] * c, q[2]]
        out.append([q[0] + origin[0], q[1] + origin[1], q[2] + origin[2]])
    return out


def _axis_aligned_box(corners: list[list[float]]) -> tuple[list[float], list[float]] | None:
    """8 个角点能否收敛成轴对齐长方体；可以则返回 (from, to)。"""
    lo: list[float] = []
    hi: list[float] = []
    for axis in range(3):
        values = sorted(round(point[axis], 6) for point in corners)
        distinct = []
        for value in values:
            if not distinct or abs(value - distinct[-1]) > 1e-5:
                distinct.append(value)
        if len(distinct) > 2:
            return None
        lo.append(distinct[0])
        hi.append(distinct[-1])
    return lo, hi


def _combined_orient_rotation(groups: list[dict]) -> tuple[str, float, list[float]] | None:
    """把 `_orient_*` 的固定旋转合并成单轴旋转（同轴、同原点时才可合并）。"""
    axis: str | None = None
    angle = 0.0
    origin: list[float] | None = None
    for group in groups:
        rotation = group.get("rotation")
        if _all_zero(rotation):
            continue
        nonzero = [(name, float(value)) for name, value in zip("xyz", rotation) if abs(float(value)) > 1e-9]
        if len(nonzero) != 1:
            return None
        current_axis, current_angle = nonzero[0]
        current_origin = [float(v) for v in group.get("origin", [0, 0, 0])]
        if axis is None:
            axis, angle, origin = current_axis, current_angle, current_origin
        elif axis != current_axis or origin != current_origin:
            return None
        else:
            angle += current_angle
    return None if axis is None or origin is None else (axis, angle, origin)


def _rotation_list(axis: str, angle: float) -> list[float]:
    values = [0.0, 0.0, 0.0]
    values["xyz".index(axis)] = round(angle, 6)
    return values


def bake_orient(element: dict, orient_groups: list[dict], *, label: str) -> dict:
    """把 `_orient_*` 骨骼的固定旋转烘焙进元素。

    优先写成元素的 `rotation`（Minecraft 方块模型原生支持单轴 rotation + origin）：
    当元素自身没有旋转、且所有 `_orient_*` 旋转同轴同原点时，直接合成一条 rotation，
    这与原骨骼层级完全等价，且保留方块模型的可读性。

    其余情况（元素自身旋转轴不同、多个 `_orient_*` 原点不同等）才退化为「8 角点变换」：
    只有结果是轴对齐长方体（90° 倍数旋转）才能无损输出，否则明确报错。
    """
    out = dict(element)
    if not orient_groups:
        return out
    combined = _combined_orient_rotation(orient_groups)
    own = element.get("rotation")
    own_nonzero = [
        (name, float(value)) for name, value in zip("xyz", own or [0, 0, 0]) if abs(float(value)) > 1e-9
    ]
    if combined is not None:
        axis, angle, origin = combined
        if not own_nonzero:
            out["rotation"] = _rotation_list(axis, angle)
            out["origin"] = origin
            return out
        if len(own_nonzero) == 1 and own_nonzero[0][0] == axis and \
                [float(v) for v in element.get("origin", [0, 0, 0])] == origin:
            out["rotation"] = _rotation_list(axis, own_nonzero[0][1] + angle)
            out["origin"] = origin
            return out

    # 退化路径：把元素自身旋转（如果有）与祖先 `_orient_*` 都作用到 8 个角点上。
    corners = _element_corners(element)
    for group in orient_groups:
        rotation = group.get("rotation")
        if _all_zero(rotation):
            continue
        matrix = _euler_matrix(rotation)
        origin_values = [float(v) for v in group.get("origin", [0, 0, 0])]
        corners = [
            [p[0] + origin_values[0], p[1] + origin_values[1], p[2] + origin_values[2]] for p in corners
        ]
        corners = [
            [v[0] - origin_values[0], v[1] - origin_values[1], v[2] - origin_values[2]]
            for v in (_mat_vec(matrix, p) for p in corners)
        ]
        corners = [
            [p[0] + origin_values[0], p[1] + origin_values[1], p[2] + origin_values[2]] for p in corners
        ]
    box = _axis_aligned_box(corners)
    if box is None:
        raise ValueError(
            f"元素 {label!r} 叠加 _orient_* 固定旋转后不是轴对齐长方体，"
            "Minecraft 方块模型无法无损表达（_orient_* 只支持 90° 倍数旋转）",
        )
    out["from"], out["to"] = box
    out.pop("rotation", None)
    out.pop("origin", None)
    return out


# ---------------------------------------------------------------- 贴图 / 模型


def texture_path(name: str, texture_root: Path | None) -> str:
    """把 bbmodel 贴图文件名映射到资源包里的 `create:` 路径。

    bbmodel 只保存最终文件名（子目录在转换时被压平），所以按文件名在 textures
    目录下递归查找。找不到时只接受 [TEXTURE_FALLBACKS] 里明确登记过的视觉替代。
    """
    stem = Path(name).stem
    if texture_root is not None and texture_root.is_dir():
        matches = sorted(texture_root.rglob(stem + ".png"))
        if matches:
            rel = matches[0].relative_to(texture_root).with_suffix("").as_posix()
            return "create:" + rel
    if stem in TEXTURE_FALLBACKS:
        return TEXTURE_FALLBACKS[stem]
    raise FileNotFoundError(
        f"资源包 textures 下找不到贴图 {stem}.png，且没有登记替代路径（检查 {texture_root}）",
    )


def collect_root_static_elements(doc: dict) -> list[dict]:
    """收集 `_spin` 之外、直接或间接挂在 `_root` 下的静态元素（按原 `elements` 顺序）。

    轴承的 `Top` 就是这种元素：它只跟 `_root` 的**固定朝向**旋转（每个 clip 一个常量），
    不跟 `_spin` 转，所以可以作为一个只生成一次的静态 ItemDisplay 显示。
    除 `_root` / `_orient_*` 外若还有别的骨骼（非 spin 动件），这里明确拒绝。
    """
    analysis = analyze_model(doc)
    if analysis["non_spin_moving"]:
        raise ValueError(f"存在非 spin 动件骨骼 {analysis['non_spin_moving']}，不能拆成静态层")
    spin_uuids = {str(e.get("uuid")) for e in collect_spin_elements(doc)[0]}
    parents = _parent_map(doc)
    result: list[dict] = []
    for element in _elements(doc):
        uuid = str(element.get("uuid"))
        if uuid in spin_uuids:
            continue
        parent = parents.get(uuid)
        if parent is None or not str(parent.get("name") or "").endswith("_root"):
            raise ValueError(f"元素 {element.get('name')!r} 不在 `_root` 直属下，无法判定为静态层")
        result.append(element)
    return result


# ---------------------------------------------------------------- 原版合法化
#
# 旋转层是 CE 物品模型（客户端方块模型加载器解析），bbmodel 允许的写法原版未必接受：
# - 元素 rotation.angle 在 25w16a 之前只允许 0/±22.5/±45，超出整模加载失败 → 放下后透明；
#   这里把角度拆成「90° 整数倍（精确烘焙进 from/to 与面朝向）+ [-45,45] 余角」，新旧客户端都合法；
# - Blockbench 的 uv 以贴图像素计（uv_width），原版固定 0..16；32px 贴图写 0..32 会采到图集邻居。
#   只在 uv 超出 16 时按 16/uv_width 缩放（shaft 等 uv 已按 16 写的模型不受影响）。

_FACE_NORMALS = {
    "north": (0, 0, -1), "south": (0, 0, 1), "east": (1, 0, 0),
    "west": (-1, 0, 0), "up": (0, 1, 0), "down": (0, -1, 0),
}


def _rot90(vec, axis: str, k: int):
    x, y, z = vec
    for _ in range(k % 4):
        if axis == "x":
            y, z = -z, y
        elif axis == "y":
            x, z = z, -x
        else:
            x, y = -y, x
    return [x, y, z]


def legalize_element(out: dict, uv_scale: float = 1.0) -> dict:
    """把输出元素改成原版合法：角度落在 [-45,45]、uv 落在 0..16。几何外观不变。"""
    if uv_scale != 1.0:
        for face in out.get("faces", {}).values():
            if max(abs(v) for v in face["uv"]) > MODEL_PIXELS_PER_BLOCK + 1e-6:
                face["uv"] = [round(v * uv_scale, 6) for v in face["uv"]]
    rot = out.get("rotation")
    if not rot:
        return out
    angle = float(rot["angle"])
    k = round(angle / 90.0)
    residual = round(angle - k * 90.0, 6)
    if k % 4 == 0 and abs(residual - angle) < 1e-9:
        return out
    axis, origin = rot["axis"], [float(v) for v in rot["origin"]]
    corners = []
    for fr, to in [(out["from"], out["to"])]:
        for i in range(8):
            c = [fr[j] if (i >> j) & 1 == 0 else to[j] for j in range(3)]
            r = _rot90([c[j] - origin[j] for j in range(3)], axis, k)
            corners.append([round(r[j] + origin[j], 6) for j in range(3)])
    out["from"] = [min(c[j] for c in corners) for j in range(3)]
    out["to"] = [max(c[j] for c in corners) for j in range(3)]
    by_normal = {v: n for n, v in _FACE_NORMALS.items()}
    out["faces"] = {
        by_normal[tuple(int(round(v)) for v in _rot90(_FACE_NORMALS[n], axis, k))]: f
        for n, f in out["faces"].items()
    }
    if abs(residual) < 1e-9:
        out.pop("rotation")
    else:
        out["rotation"] = {"angle": residual, "axis": axis, "origin": rot["origin"]}
    return out


def _texture_uv_width(doc: dict, faces: dict) -> float | None:
    """元素所用贴图的 uv_width（只认第一张；多张不一致时不缩放）。"""
    textures = doc.get("textures") or []
    widths = set()
    for face in faces.values():
        index = int(str(face["texture"]).lstrip("#"))
        if 0 <= index < len(textures):
            widths.add(float(textures[index].get("uv_width") or MODEL_PIXELS_PER_BLOCK))
    return widths.pop() if len(widths) == 1 else None


def _convert_elements(selected: list[dict], orient_groups: list[dict]) -> list[dict]:
    """bbmodel 元素 → Minecraft 方块模型元素（+8 换算、烘焙 `_orient_*`、拷贝面）。"""
    output_elements: list[dict] = []
    for element in selected:
        element_type = element.get("type", "cube")
        if element_type != "cube":
            raise ValueError(f"元素 {element.get('name')!r} 类型为 {element_type!r}，只支持 cube")
        baked = bake_orient(element, orient_groups, label=str(element.get("name")))
        out: dict = {
            "name": baked.get("name", ""),
            "from": convert_vec(baked.get("from"), label=f"{baked.get('name')}.from"),
            "to": convert_vec(baked.get("to"), label=f"{baked.get('name')}.to"),
        }
        faces: dict[str, dict] = {}
        for face_name in FACE_ORDER:
            face = (baked.get("faces") or {}).get(face_name)
            if not isinstance(face, dict):
                continue
            uv = face.get("uv")
            if not isinstance(uv, list) or len(uv) != 4:
                raise ValueError(f"元素 {baked.get('name')!r} 的 {face_name} 面缺少合法 uv: {uv!r}")
            # Blockbench 用 `texture: null` 表示该面被禁用；直接跳过，不能当成贴图 0。
            texture_index = face.get("texture")
            if texture_index is None:
                continue
            face_out: dict = {
                "uv": [round(float(v), 6) for v in uv],
                "texture": f"#{int(texture_index)}",
            }
            rotation = face.get("rotation", 0)
            if float(rotation) != 0.0:
                face_out["rotation"] = round(float(rotation), 6)
            faces[face_name] = face_out
        if not faces:
            raise ValueError(f"元素 {baked.get('name')!r} 没有任何面")
        out["faces"] = faces
        rotation = convert_rotation(baked)
        if rotation is not None:
            out["rotation"] = rotation
        output_elements.append(out)
    return output_elements


def _texture_table(doc: dict, texture_root: Path | None, model_id: str | None = None) -> dict[str, str]:
    textures = doc.get("textures") or []
    overrides = STATIC_LAYER_TEXTURE_OVERRIDES.get(model_id or "", {})
    table: dict[str, str] = {}
    for index, texture in enumerate(textures):
        name = str(texture.get("name") or "")
        if not name:
            raise ValueError(f"贴图 {index} 没有 name，无法解析资源路径")
        stem = Path(name).stem
        table[str(index)] = texture_path(overrides.get(stem, stem) + ".png", texture_root)
    return table


def _resolve_partial_texture(value, sub_tex: dict, depth: int = 0):
    """解析 partial 文档内的贴图槽引用（`#alias` 链）到最终值（`create:block/...`）。"""
    v = value
    while isinstance(v, str) and v.startswith("#") and depth < 16:
        v = sub_tex.get(v[1:])
        depth += 1
    return v


def _canonical_partial_texture(ref: str, texture_root: Path | None) -> str:
    """上游 partial 的贴图引用 → 本资源包可解析的 `create:` 路径（按 stem 在资源包里查找）。"""
    if not isinstance(ref, str):
        raise ValueError(f"partial 贴图引用非法: {ref!r}")
    if ref.startswith("minecraft:"):
        return ref
    ns, rest = ref.split(":", 1) if ":" in ref else ("create", ref)
    stem = Path(rest).stem
    return texture_path(stem + ".png", texture_root)


def merge_partial_models(
    model: dict,
    model_id: str,
    layer: str,
    texture_root: Path | None,
) -> int:
    """把 [PARTIAL_MERGES] 里该件该层声明的上游 partial 子模型元素并入 [model]（就地）。

    - 贴图槽按来源加 `p<idx>_` 前缀重映射，避免与既有槽位（"0"/"1"…）撞名；
    - 每个元素 `from`/`to`、`rotation.origin` 按 entry 的 offset（像素）平移；
    - 面贴图 `#slot` 重指向新槽位；`texture: null`（禁用面）跳过。

    @return 并入的元素数（0 表示该件该层没有 partial 配置，调用方据此判断要不要写文件）。
    """
    entries = (PARTIAL_MERGES.get(model_id) or {}).get(layer) or []
    if not entries:
        return 0
    model.setdefault("textures", {})
    model.setdefault("elements", [])
    merged_count = 0
    # 上游 partial（如 deployer 的 hand_punching/pole、press 的 head）普遍带
    # `"ambientocclusion": false`——动件塞在机身开口里，开启平滑 AO 会让动件贴壁处发暗。
    # 合成模型原本会丢掉这个顶层标记（默认 true），这里按来源如实带回，保证与原版逐位一致。
    ambient_false = False
    for idx, entry in enumerate(entries):
        sub = _read_partial_json(entry["file"])
        if sub.get("ambientocclusion") is False:
            ambient_false = True
        sub_tex = sub.get("textures") or {}
        offset = entry.get("offset") or [0.0, 0.0, 0.0]
        prefix = f"p{idx}_"
        slot_map: dict[str, str] = {}
        for slot in sub_tex:
            resolved = _resolve_partial_texture("#" + str(slot), sub_tex)
            newkey = prefix + str(slot)
            model["textures"][newkey] = _canonical_partial_texture(resolved, texture_root)
            slot_map[str(slot)] = newkey
        for element in sub.get("elements") or []:
            new_element = copy.deepcopy(element)
            for key in ("from", "to"):
                if isinstance(new_element.get(key), list):
                    new_element[key] = [
                        round(float(new_element[key][a]) + float(offset[a]), 6) for a in range(3)
                    ]
            rot = new_element.get("rotation")
            if isinstance(rot, dict) and isinstance(rot.get("origin"), list):
                rot["origin"] = [round(float(rot["origin"][a]) + float(offset[a]), 6) for a in range(3)]
            faces_out: dict[str, dict] = {}
            for face_name, face in (new_element.get("faces") or {}).items():
                if not isinstance(face, dict):
                    continue
                texture_index = face.get("texture")
                if texture_index is None:
                    continue
                if isinstance(texture_index, str) and texture_index.startswith("#"):
                    slot_name = texture_index[1:]
                    if slot_name in slot_map:
                        face["texture"] = "#" + slot_map[slot_name]
                faces_out[face_name] = face
            if not faces_out:
                continue
            new_element["faces"] = faces_out
            new_element["name"] = f"{model_id}_{layer}_{idx}_{element.get('name') or 'el'}"
            model["elements"].append(new_element)
            merged_count += 1
    if ambient_false and "ambientocclusion" not in model:
        model["ambientocclusion"] = False
    return merged_count


def build_static_model(doc: dict, texture_root: Path | None, model_id: str | None = None) -> tuple[dict, list[dict]]:
    """生成静态层方块模型：只含 `_root` 下、`_spin` 外的元素（例如轴承顶板 `Top`）。

    静态层与旋转层共用同一套 +8 坐标与同一个 clip 固定朝向（`_root` 的旋转），
    只是不叠加自转，所以插件侧用同一 baseRotation、永不更新即可。
    """
    selected = collect_root_static_elements(doc)
    if not selected:
        raise ValueError("`_root` 下没有 `_spin` 之外的静态元素")
    model = {
        "credit": "Made with Blockbench",
        "parent": "block/block",
        "textures": _texture_table(doc, texture_root, model_id),
        "elements": _convert_elements(selected, []),
    }
    return model, selected


def validate_static_geometry(model: dict, model_id: str) -> None:
    """静态层只做硬错误检查：元素非空、坐标有限、from<=to、落在 0..16 方块内。"""
    elements = model.get("elements") or []
    if not elements:
        raise ValueError(f"[{model_id}] 静态层没有任何元素")
    for element in elements:
        for a, b in zip(element["from"], element["to"]):
            if not (math.isfinite(a) and math.isfinite(b)) or a > b + 1e-6:
                raise ValueError(f"[{model_id}] 静态元素 {element.get('name')} 坐标非法")
            if a < -1e-6 or b > MODEL_PIXELS_PER_BLOCK + 1e-6:
                raise ValueError(f"[{model_id}] 静态元素 {element.get('name')} 超出 0..16（{a}..{b}）")


def build_model(
    doc: dict,
    texture_root: Path | None,
    *,
    allow_root_static: bool = False,
) -> tuple[dict, list[dict], list[str]]:
    """生成 Minecraft 方块模型 dict（只包含 `_spin` 骨骼下的几何）。

    `allow_root_static=True`（仅 [STATIC_LAYER_MODELS]）时，允许 `_root` 直属的静态元素
    留在旋转层之外 —— 它们由 [build_static_model] 另出 `<id>_static.json`。
    """
    selected, spin_group_names = collect_spin_elements(doc)
    if not selected:
        raise ValueError("`_spin` 骨骼下没有元素")
    # 整体旋转层的硬条件：**所有**元素都必须在这根 `_spin` 下。
    # 否则说明模型还有静态附加件（例如轴承的 `Top` 挂在 `_root` 下）或非旋转动件，
    # 单靠一个旋转 ItemDisplay 无法完整还原，必须显式拒绝而不是静默丢件。
    selected_uuids = {str(element.get("uuid")) for element in selected}
    if allow_root_static:
        selected_uuids |= {str(e.get("uuid")) for e in collect_root_static_elements(doc)}
    missing = [
        str(element.get("name"))
        for element in _elements(doc)
        if str(element.get("uuid")) not in selected_uuids
    ]
    if missing:
        raise ValueError(
            f"模型还有 {len(missing)} 个元素不在 `_spin` 下（{', '.join(missing)}），"
            "不能作为整体旋转层导出",
        )

    orient_groups = orient_groups_for(doc, spin_group_names)

    # `textures` 字段保留原模型的贴图引用：bbmodel 里声明的贴图全部保留，
    # 不只保留本次元素实际用到的槽位（这样输出仍是一份完整、可追溯的贴图表）。
    textures = doc.get("textures") or []
    texture_map: dict[str, str] = {}
    for index, texture in enumerate(textures):
        name = str(texture.get("name") or "")
        if not name:
            raise ValueError(f"贴图 {index} 没有 name，无法解析资源路径")
        texture_map[str(index)] = texture_path(name, texture_root)

    output_elements: list[dict] = []
    for element in selected:
        element_type = element.get("type", "cube")
        if element_type != "cube":
            raise ValueError(f"元素 {element.get('name')!r} 类型为 {element_type!r}，只支持 cube")
        baked = bake_orient(element, orient_groups, label=str(element.get("name")))
        out: dict = {
            "name": baked.get("name", ""),
            "from": convert_vec(baked.get("from"), label=f"{baked.get('name')}.from"),
            "to": convert_vec(baked.get("to"), label=f"{baked.get('name')}.to"),
        }
        faces: dict[str, dict] = {}
        for face_name in FACE_ORDER:
            face = (baked.get("faces") or {}).get(face_name)
            if not isinstance(face, dict):
                continue
            uv = face.get("uv")
            if not isinstance(uv, list) or len(uv) != 4:
                raise ValueError(f"元素 {baked.get('name')!r} 的 {face_name} 面缺少合法 uv: {uv!r}")
            # Blockbench 用 `texture: null` 表示该面被禁用；直接跳过，不能当成贴图 0。
            texture_index = face.get("texture")
            if texture_index is None:
                continue
            face_out: dict = {
                "uv": [round(float(v), 6) for v in uv],
                "texture": f"#{int(texture_index)}",
            }
            rotation = face.get("rotation", 0)
            if float(rotation) != 0.0:
                face_out["rotation"] = round(float(rotation), 6)
            faces[face_name] = face_out
        if not faces:
            raise ValueError(f"元素 {baked.get('name')!r} 没有任何面")
        out["faces"] = faces
        rotation = convert_rotation(baked)
        if rotation is not None:
            out["rotation"] = rotation
        uv_width = _texture_uv_width(doc, faces)
        legalize_element(out, MODEL_PIXELS_PER_BLOCK / uv_width if uv_width else 1.0)
        output_elements.append(out)

    model = {
        "credit": "Made with Blockbench",
        "parent": "block/block",
        "textures": {str(i): texture_map[str(i)] for i in range(len(textures))},
        "elements": output_elements,
    }
    return model, selected, spin_group_names


# ---------------------------------------------------------------- cube 源构建
#
# 这 4 个轮件的证据链与判定：
# - 轴向：cube 模型与 bbmodel mesh 的包围盒都是「XZ 平面 ≈ 轮盘直径、Y 为轮厚」，即自转轴
#   本来就是模型局部 +Y；轮盘上的斜置元素全部绕 Y 旋转 —— 与其它 `_spin.json` 同口径，
#   不需要任何 baseRotation 修正（BM `_spin` 骨骼 rotation=[0,0,0]、origin=[0,0,0]）。
# - 原点：cube 模型坐标已是 0..16 方块体系、几何中心在 8px(方块中心)，与 `_spin` 提取同源。
# - 尺寸：water_wheel / flywheel / crushing_wheel 的轮盘直径约 1.8~2.75 格（1 格碰撞、视觉外溢，
#   符合 Create 手感）；large_water_wheel 原生轮盘直径约 4.9 格，X/Z 跨度 73~75px 会突破
#   方块模型 [-16,32] 的可信范围，故等比缩到 48px（≈3 格，正好对上它 3×3 的落地碰撞盒）。
#   若要恢复原生视觉尺寸，需在 SpinLayerDisplay 侧对该 id 追加 display 放大（见汇报）。


def _elements_bbox(elements: list[dict]) -> tuple[list[float], list[float]]:
    lo = [math.inf, math.inf, math.inf]
    hi = [-math.inf, -math.inf, -math.inf]
    for element in elements:
        src = element["from"]
        dst = element["to"]
        for axis in range(3):
            lo[axis] = min(lo[axis], float(src[axis]), float(dst[axis]))
            hi[axis] = max(hi[axis], float(src[axis]), float(dst[axis]))
    return lo, hi


def _transform_point(point, pivot, scale, shift) -> list[float]:
    return [round(pivot[i] + (float(point[i]) - pivot[i]) * scale + shift[i], 6) for i in range(3)]


def fit_cube_elements(elements: list[dict]) -> tuple[float, list[float]]:
    """把 cube 几何等比缩放 + 最小平移收进 [TRUSTED_LIMITS]（就地修改，返回 scale 与 shift）。

    规则：
    1. 仅当某轴跨度超过允许跨度时按 `min(允许/跨度)` 等比缩小（从不放大）；
    2. 缩放绕几何包围盒中心（无旋转 AABB 中心）进行，`rotation.origin` 同步缩放；
    3. 再按轴做**最小**平移：低于下限抬到下限、高于上限压到上限（不擅自居中，保持贴近原位）。
    """
    lo, hi = _elements_bbox(elements)
    span = [hi[i] - lo[i] for i in range(3)]
    allowed = [TRUSTED_LIMITS[i][1] - TRUSTED_LIMITS[i][0] for i in range(3)]

    scale = 1.0
    for i in range(3):
        if span[i] > allowed[i] + 1e-9:
            scale = min(scale, allowed[i] / span[i])

    pivot = [(lo[i] + hi[i]) / 2.0 for i in range(3)]
    shift = [0.0, 0.0, 0.0]
    if scale < 1.0 - 1e-12:
        for element in elements:
            element["from"] = _transform_point(element["from"], pivot, scale, [0, 0, 0])
            element["to"] = _transform_point(element["to"], pivot, scale, [0, 0, 0])
            rotation = element.get("rotation")
            if isinstance(rotation, dict) and isinstance(rotation.get("origin"), list):
                rotation["origin"] = _transform_point(rotation["origin"], pivot, scale, [0, 0, 0])

    lo2, hi2 = _elements_bbox(elements)
    for i in range(3):
        limit_lo, limit_hi = TRUSTED_LIMITS[i]
        if lo2[i] < limit_lo - 1e-9:
            shift[i] = limit_lo - lo2[i]
        elif hi2[i] > limit_hi + 1e-9:
            shift[i] = limit_hi - hi2[i]

    if any(abs(value) > 1e-12 for value in shift):
        for element in elements:
            element["from"] = _transform_point(element["from"], pivot, 1.0, shift)
            element["to"] = _transform_point(element["to"], pivot, 1.0, shift)
            rotation = element.get("rotation")
            if isinstance(rotation, dict) and isinstance(rotation.get("origin"), list):
                rotation["origin"] = _transform_point(rotation["origin"], pivot, 1.0, shift)
    return round(scale, 6), [round(value, 6) for value in shift]


def build_model_from_cube(
    model_id: str,
    texture_root: Path | None,
) -> tuple[dict, int, float, list[float]]:
    """从同源 cube 模型 `models/block/create_<id>.json` 生成 `<id>_spin.json`。

    返回 (模型 dict, 源元素数, 缩放比例, 平移量)。贴图槽原样沿用 cube 模型（`t0/t1/...`），
    faces 的 `#tN` 引用因此保持不变；coordinates 已是 MC 0..16 体系，不做 +8。
    """
    cube_name = CUBE_SOURCE_MODELS[model_id]
    source_path = DEFAULT_BLOCK_MODEL_DIR / f"{cube_name}.json"
    if not source_path.is_file():
        raise FileNotFoundError(f"找不到 cube 源模型: {source_path}")
    doc = json.loads(source_path.read_text(encoding="utf-8"))
    source_elements = _elements(doc)
    if not source_elements:
        raise ValueError(f"[{model_id}] cube 源模型没有 elements: {source_path}")

    textures = dict(doc.get("textures") or {})
    for slot, value in textures.items():
        if isinstance(value, str) and value.startswith("create:"):
            rel = value.split(":", 1)[1]
            if texture_root is not None and not (texture_root / (rel + ".png")).is_file():
                raise FileNotFoundError(
                    f"[{model_id}] 贴图 {value} 在资源包 textures 下不存在（检查 {texture_root}）",
                )

    elements: list[dict] = []
    for element in source_elements:
        element_type = element.get("type", "cube")
        if element_type != "cube":
            raise ValueError(f"[{model_id}] 源元素类型 {element_type!r} 非 cube，无法用于方块模型")
        src = element.get("from")
        dst = element.get("to")
        if not (isinstance(src, list) and isinstance(dst, list) and len(src) == 3 and len(dst) == 3):
            raise ValueError(f"[{model_id}] 源元素缺少合法 from/to: {element!r}")
        out: dict = {
            "from": [round(float(v), 6) for v in src],
            "to": [round(float(v), 6) for v in dst],
            "faces": copy.deepcopy(element.get("faces") or {}),
        }
        rotation = element.get("rotation")
        if isinstance(rotation, dict):
            out["rotation"] = copy.deepcopy(rotation)
        elements.append(out)

    scale, shift = fit_cube_elements(elements)
    model = {
        "credit": "Made with Blockbench",
        "parent": "block/block",
        "textures": textures,
        "elements": elements,
    }
    return model, len(source_elements), scale, shift


def validate_item_display_geometry(model: dict, model_id: str, *, partial: bool = False) -> None:
    """检查输出是否能被 ItemDisplay 按「0..16 像素 = 1 格」正确渲染。

    这里不做美术判断（模型可以像大齿轮一样超出 16³），只守住会直接导致
    「小一圈 / 偏半格 / 看不见」的硬错误：
    - 元素必须非空，`from <= to`；
    - 坐标必须是有限数且落在合理范围（防止误把 -8..8 或 /16 后的坐标写进来）；
    - 整模型必须在 Y 方向与方块格有交集，且不能整体沉到格底以下：
      - 上/下偏半格的错误通常表现为整份几何落在 `-8..0`（忘加 8）；
      - 但传动件里有一部分件本来就只占上半格或下半格（例如 turntable 只贴地面、
        mechanical_mixer 的搅拌杆从 `spin_up` 翻转后落在下半格），所以不能用
        「必须有单元素跨过 Y=8」一刀切。

    因此判据改为：**任一元素跨过 Y=8，或整模型的最低点贴住格底 `y<=0`**；
    同时整模型的最低点不得低于 `-4`（正常件最多因旋转略微探出格底）。
    """
    elements = model.get("elements") or []
    if not elements:
        raise ValueError(f"[{model_id}] 生成的模型没有任何元素")
    lower = -32.0
    upper = 48.0
    crosses_y_middle = False
    min_y = float("inf")
    max_y = float("-inf")
    for element in elements:
        name = element.get("name") or "<unnamed>"
        src = element.get("from")
        dst = element.get("to")
        if not (isinstance(src, list) and isinstance(dst, list) and len(src) == 3 and len(dst) == 3):
            raise ValueError(f"[{model_id}] 元素 {name} 的 from/to 不是三元数组")
        for axis, (a, b) in enumerate(zip(src, dst)):
            if not (math.isfinite(float(a)) and math.isfinite(float(b))):
                raise ValueError(f"[{model_id}] 元素 {name} 的 {axis} 轴坐标不是有限数")
            if float(a) > float(b) + 1e-6:
                raise ValueError(f"[{model_id}] 元素 {name} 的 {axis} 轴 from > to")
            if float(a) < lower or float(b) > upper:
                raise ValueError(
                    f"[{model_id}] 元素 {name} 的 {axis} 轴坐标 {a}..{b} 超出合理范围 "
                    f"[{lower},{upper}]（是否误用了 bbmodel 中心坐标或 /16？）",
                )
        min_y = min(min_y, float(src[1]), float(dst[1]))
        max_y = max(max_y, float(src[1]), float(dst[1]))
        if float(src[1]) <= MODEL_CENTER_PIXEL <= float(dst[1]):
            crosses_y_middle = True
    if min_y < -4.0:
        raise ValueError(f"[{model_id}] 模型最低点 Y={min_y} 低于方块底 4 像素以上（整体偏下半格）")
    # partial 合并件（上游机器动件，如 pres head 含向上伸出的杆到 y≈27）本就比单格高，
    # 放宽上限到可信渲染范围 32（check_placed_visuals.geometry_problems 的 [-16,32] 同一口径）。
    max_y_limit = 32.0 if partial else 24.0
    if max_y > max_y_limit:
        raise ValueError(f"[{model_id}] 模型最高点 Y={max_y} 超过允许上限 {max_y_limit}（整体偏上）")
    if not crosses_y_middle and min_y > 0.01:
        raise ValueError(f"[{model_id}] 模型既不跨过 Y=8，也没有贴住格底 Y=0（会整体悬空）")


def validate_against_reference(model: dict, reference_path: Path) -> tuple[int, int]:
    """用原方块模型核对坐标换算：按元素名逐项比较 from/to。

    `cogwheel.json` 是 `create_cogwheel.bbmodel` 的转换来源；它是 Java 0..16 体系，
    正好用来验证 `+8` 是正确逆变换。返回 (匹配数, 可比对数)。
    """
    if not reference_path.is_file():
        return 0, 0
    reference = json.loads(reference_path.read_text(encoding="utf-8"))
    # 同名元素可能重复（大齿轮的 GearCaseOuter 有 5 个），不能简单按名字建字典；
    # 用"未被消费的同名参考元素"逐个匹配，保证每个生成元素只对上一次。
    unused = list(reference.get("elements") or [])
    matched = 0
    comparable = 0
    for element in model.get("elements") or []:
        candidates = [ref for ref in unused if str(ref.get("name")) == str(element.get("name"))]
        if not candidates:
            continue
        ref = next(
            (
                candidate
                for candidate in candidates
                if [round(float(v), 6) for v in candidate.get("from", [])] == element["from"]
                and [round(float(v), 6) for v in candidate.get("to", [])] == element["to"]
            ),
            None,
        )
        expected = candidates[0]
        unused.remove(expected if ref is None else ref)
        comparable += 1
        if ref is not None:
            matched += 1
        else:
            print(
                f"  [校验失败] {element.get('name')}: 生成 {element['from']}..{element['to']}，"
                f"参考 {expected.get('from')}..{expected.get('to')}",
                file=sys.stderr,
            )
    return matched, comparable


# ---------------------------------------------------------------- 同轴连续堆叠合并模型（_spin_xN）


def build_merged_model(base_model: dict, n: int) -> dict:
    """把单件 `<id>_spin` 模型沿轴向（模型局部 +Y）复制 [n] 份并整体压缩 `1/n`，得到 `_spin_xN`。

    坐标范围约束：方块模型元素坐标必须落在可信范围（x/z ∈ [-16,32]、y ∈ [0,32]），8 连 = 128 像素远超。
    因此模型按 `1/n` 压缩（复制 n 份后 Y 跨度 n×16 → 除以 n 回到 16），**实体侧**再用轴向放大 n 倍的
    Transformation 还原成 n 格。绕自身轴（Y）的旋转与沿该轴的缩放可交换，不会变形；只有
    绕 X/Z 的旋转会被非等比缩放破坏，故这里只允许「无旋转 / 绕 Y 旋转」的元素（白名单三件均满足）。

    具体：第 i 份（i=0..n-1）把元素沿 Y 平移 `i×16` 像素，得到 Y∈[0, n×16] 的拼贴，再整体除以 n，
    回到 Y∈[0,16]（居中于模型像素 8）。element 的 `rotation.origin.y` 同步平移与缩放（绕 Y 旋转时其
    Y 分量不影响结果，但保持自洽）。faces / textures / 面朝向全部原样复制。

    @return 新的方块模型 dict（parent=block/block，textures 与 base 一致，elements 为 base 的 n 倍）。
    """
    if n < 1:
        raise ValueError(f"合并倍数 n 必须 >= 1：{n}")
    elements = base_model.get("elements") or []
    if not elements:
        raise ValueError("基础 spin 模型没有 elements，无法生成合并模型")
    for element in elements:
        rotation = element.get("rotation")
        if isinstance(rotation, dict) and str(rotation.get("axis")) != "y":
            raise ValueError(
                f"元素 {element.get('name')!r} 旋转轴为 {rotation.get('axis')!r}，"
                "沿 Y 非等比压缩会破坏几何，不能生成合并模型",
            )

    merged: list[dict] = []
    for copy_index in range(n):
        offset = copy_index * MODEL_PIXELS_PER_BLOCK
        for element in elements:
            src_from = element["from"]
            src_to = element["to"]
            new_element: dict = {
                "from": [round(float(src_from[0]), 6), round((float(src_from[1]) + offset) / n, 6), round(float(src_from[2]), 6)],
                "to": [round(float(src_to[0]), 6), round((float(src_to[1]) + offset) / n, 6), round(float(src_to[2]), 6)],
                "faces": copy.deepcopy(element.get("faces") or {}),
            }
            if "name" in element:
                new_element["name"] = f"{element.get('name')}_{copy_index}"
            rotation = element.get("rotation")
            if isinstance(rotation, dict):
                new_rotation = copy.deepcopy(rotation)
                origin = new_rotation.get("origin")
                if isinstance(origin, list):
                    new_rotation["origin"] = [
                        round(float(origin[0]), 6),
                        round((float(origin[1]) + offset) / n, 6),
                        round(float(origin[2]), 6),
                    ]
                new_element["rotation"] = new_rotation
            merged.append(new_element)

    return {
        "credit": base_model.get("credit", "Made with Blockbench"),
        "parent": base_model.get("parent", "block/block"),
        "textures": copy.deepcopy(base_model.get("textures") or {}),
        "elements": merged,
    }


def process_merged_variants(model_id: str, base_model_path: Path) -> list[Path]:
    """读取 `<id>_spin.json`，为 `MERGE_SCALES` 里的每个 n 生成 `<id>_spin_xN.json` 并写盘。

    返回写出的路径列表。每个产物都会过 [validate_item_display_geometry]（可信坐标范围、Y 交格等）。
    """
    if model_id not in MERGE_MODELS:
        return []
    if not base_model_path.is_file():
        raise FileNotFoundError(f"[{model_id}] 找不到基础 spin 模型：{base_model_path}")
    base_model = json.loads(base_model_path.read_text(encoding="utf-8"))
    written: list[Path] = []
    for n in MERGE_SCALES:
        model = build_merged_model(base_model, n)
        validate_item_display_geometry(model, f"{model_id}_x{n}")
        out = base_model_path.with_name(f"{model_id}_spin_x{n}.json")
        out.write_text(json.dumps(model, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        json.loads(out.read_text(encoding="utf-8"))
        written.append(out)
        print(
            f"  合并模型 x{n}: {out}（{len(model['elements'])} elements = 单件 {len(base_model['elements'])} × {n}）"
        )
    return written


# ---------------------------------------------------------------- CLI


def paths_for(model_id: str) -> tuple[Path, Path, Path]:
    """模型 id → (输入 bbmodel, 输出 spin 模型 JSON, 坐标参考模型)。"""
    return (
        DEFAULT_MODEL_DIR / f"create_{model_id}.bbmodel",
        DEFAULT_BLOCK_MODEL_DIR / f"{model_id}_spin.json",
        DEFAULT_BLOCK_MODEL_DIR / f"{model_id}.json",
    )


def process_model(
    model_id: str,
    input_path: Path,
    output_path: Path,
    reference_path: Path,
    texture_root: Path,
) -> tuple[int, int]:
    """处理单个模型并写盘，返回 (提取元素数, 原模型元素总数)。"""
    doc = json.loads(input_path.read_text(encoding="utf-8"))
    analysis = analyze_model(doc)
    two_layer = model_id in STATIC_LAYER_MODELS
    model, selected, spin_groups = build_model(doc, texture_root, allow_root_static=two_layer)
    total = analysis["element_count"]
    if model_id in SPIN_REPLACE_WITH_PARTIALS:
        model["elements"] = []
    shift = SPIN_ELEMENT_OFFSETS.get(model_id)
    if shift:
        for element in model["elements"]:
            for key in ("from", "to"):
                element[key] = [round(float(element[key][a]) + float(shift[a]), 6) for a in range(3)]
            rot = element.get("rotation")
            if isinstance(rot, dict) and isinstance(rot.get("origin"), list):
                rot["origin"] = [round(float(rot["origin"][a]) + float(shift[a]), 6) for a in range(3)]
    # 把上游 partial 子模型并入旋转层（如锯片盘），使 `_spin` 不再只有一根空轴。
    spin_partials = merge_partial_models(model, model_id, "spin", texture_root)
    validate_item_display_geometry(model, model_id, partial=spin_partials > 0)
    matched, comparable = validate_against_reference(model, reference_path)
    static_model: dict | None = None
    static_selected: list[dict] = []
    if two_layer:
        static_model, static_selected = build_static_model(doc, texture_root, model_id)
        validate_static_geometry(static_model, model_id)
    else:
        # 非轴承件若配置了 static partial（如 deployer 手、press 压头…），单独生成静态层：
        # 静态层不参与自转，只以静止姿态显示，杜绝"只看到框架、内部透明"。
        static_model = {"credit": "Made with Blockbench", "parent": "block/block", "textures": {}, "elements": []}
        static_partials = merge_partial_models(static_model, model_id, "static", texture_root)
        if static_partials == 0:
            static_model = None
        else:
            validate_item_display_geometry(static_model, f"{model_id}_static", partial=True)
            static_selected = static_model["elements"]

    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(json.dumps(model, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    # 输出后立刻重新 json.load，确保产物合法。
    json.loads(output_path.read_text(encoding="utf-8"))
    static_path = output_path.with_name(f"{model_id}_static.json")
    if static_model is not None:
        static_path.write_text(json.dumps(static_model, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        json.loads(static_path.read_text(encoding="utf-8"))

    print(f"[{model_id}]")
    print(f"  输入: {input_path}")
    print(
        f"  骨骼: {analysis['group_count']} 根；_spin: {', '.join(analysis['spin_names']) or '-'}；"
        f"非 spin 动件: {', '.join(analysis['non_spin_moving']) or '无'}；"
        f"_spin 外元素: {', '.join(analysis['outside_spin']) or '无'}",
    )
    print(f"  提取元素: {len(selected)} / 原模型元素总数 {total}")
    if comparable:
        print(f"  坐标交叉验证: {matched}/{comparable} 个同名元素与 {reference_path.name} 完全一致")
    print(f"  输出: {output_path}（{len(model['elements'])} elements，{len(model['textures'])} 个贴图槽）")
    if static_model is not None:
        print(f"  静态层: {static_path}（{len(static_model['elements'])} elements：{', '.join(str(e.get('name')) for e in static_selected)}）")
    return len(selected) + len(static_selected), total


def process_cube_model(model_id: str, output_path: Path, texture_root: Path) -> tuple[int, int]:
    """处理一个 cube 源轮件并写盘，返回 (生成元素数, 源元素数)。"""
    # 体素化 cube 源（create_<id>.json）表面碎裂、木头材质缺失，改用程序化轴对齐轮模型；
    # 见 tools/wheel_spin_geometry.py 的模块说明。build_model_from_cube 仅保留作对照。
    import wheel_spin_geometry  # noqa: PLC0415 - 同目录工具模块

    model = wheel_spin_geometry.build_wheel_model(model_id)
    source_total, scale, shift = len(model["elements"]), 1.0, [0.0, 0.0, 0.0]
    for value in model["textures"].values():
        if isinstance(value, str) and value.startswith("create:") and texture_root is not None:
            if not (texture_root / (value.split(":", 1)[1] + ".png")).is_file():
                raise FileNotFoundError(f"[{model_id}] 贴图 {value} 在资源包 textures 下不存在")
    validate_item_display_geometry(model, model_id)

    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(json.dumps(model, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    json.loads(output_path.read_text(encoding="utf-8"))

    cube_name = CUBE_SOURCE_MODELS[model_id]
    source_path = DEFAULT_BLOCK_MODEL_DIR / f"{cube_name}.json"
    lo, hi = _elements_bbox(model["elements"])
    scale_note = "等比缩放至" + f" {scale}" if scale < 1.0 - 1e-9 else "保持原尺寸"
    print(f"[{model_id}]（程序化轮模型：tools/wheel_spin_geometry.py；体素源 block/{cube_name}.json 已弃用）")
    print(f"  输入: {source_path}")
    print(f"  尺寸处理: {scale_note}；平移 shift={shift}")
    print(
        f"  生成包围盒: x[{lo[0]:.2f},{hi[0]:.2f}] y[{lo[1]:.2f},{hi[1]:.2f}] z[{lo[2]:.2f},{hi[2]:.2f}]"
        f"（约 {(hi[0]-lo[0])/16:.2f}×{(hi[1]-lo[1])/16:.2f}×{(hi[2]-lo[2])/16:.2f} 格）",
    )
    print(f"  输出: {output_path}（{len(model['elements'])} elements，{len(model['textures'])} 个贴图槽）")
    return len(model["elements"]), source_total


def main() -> int:
    parser = argparse.ArgumentParser(description="从 bbmodel 提取 _spin 骨骼并生成 Minecraft 方块模型 JSON")
    parser.add_argument("--input", type=Path, help="输入 .bbmodel；指定时只处理这一个模型")
    parser.add_argument("--output", type=Path, help="输出模型 JSON；未指定时按模型 id 自动命名")
    parser.add_argument("--reference", type=Path, help="用于坐标校验的原方块模型")
    parser.add_argument("--texture-root", type=Path, default=DEFAULT_TEXTURE_ROOT, help="资源包 textures 根目录")
    parser.add_argument("--model", action="append", metavar="ID", help=f"只处理指定模型 id，可重复；默认全部 {len(DEFAULT_MODELS)} 个")
    args = parser.parse_args()

    if args.input is not None:
        if not args.input.is_file():
            print(f"输入不存在: {args.input}", file=sys.stderr)
            return 1
        model_id = args.input.stem.removeprefix("create_").removesuffix("_spin")
        output = args.output or (DEFAULT_BLOCK_MODEL_DIR / f"{model_id}_spin.json")
        reference = args.reference or (DEFAULT_BLOCK_MODEL_DIR / f"{model_id}.json")
        try:
            if model_id in CUBE_SOURCE_MODELS:
                # cube 源轮件：忽略传入的 mesh bbmodel，改从同源 cube 模型生成。
                process_cube_model(model_id, output, args.texture_root)
            else:
                process_model(model_id, args.input, output, reference, args.texture_root)
        except Exception as error:  # noqa: BLE001 - CLI 需要把所有失败都报成一行
            print(f"[{model_id}] 失败: {error}", file=sys.stderr)
            return 1
        return 0

    all_models = list(DEFAULT_MODELS) + [m for m in STATIC_LAYER_MODELS if m not in DEFAULT_MODELS]
    selected_ids = args.model or all_models
    unknown = [model_id for model_id in selected_ids if model_id not in all_models]
    if unknown:
        print(f"未知模型 id: {', '.join(unknown)}（可选: {', '.join(DEFAULT_MODELS)}）", file=sys.stderr)
        return 1

    extracted_total = 0
    element_total = 0
    failed: list[str] = []
    processed_outputs: dict[str, Path] = {}
    for model_id in selected_ids:
        input_path, output_path, reference_path = paths_for(model_id)
        # 只处理一个模型时允许 --output / --reference 覆盖默认路径（单模型调试用）。
        if len(selected_ids) == 1:
            output_path = args.output or output_path
            reference_path = args.reference or reference_path
        # cube 源轮件：bbmodel 是 mesh，改从同源 cube 模型生成（不再依赖 bbmodel）。
        if model_id in CUBE_SOURCE_MODELS:
            try:
                extracted, total = process_cube_model(model_id, output_path, args.texture_root)
                extracted_total += extracted
                element_total += total
                processed_outputs[model_id] = output_path
            except Exception as error:  # noqa: BLE001 - CLI 需要把所有失败都报成一行
                print(f"[{model_id}] 失败: {error}", file=sys.stderr)
                failed.append(model_id)
            continue
        if not input_path.is_file():
            print(f"[{model_id}] 失败: 输入不存在 {input_path}", file=sys.stderr)
            failed.append(model_id)
            continue
        try:
            extracted, total = process_model(model_id, input_path, output_path, reference_path, args.texture_root)
            extracted_total += extracted
            element_total += total
            processed_outputs[model_id] = output_path
        except Exception as error:  # noqa: BLE001 - CLI 需要把所有失败都报成一行
            print(f"[{model_id}] 失败: {error}", file=sys.stderr)
            failed.append(model_id)

    # 同轴连续堆叠合并模型：为白名单 id 生成 _spin_x2/_x4/_x8（仅当该件本轮成功产出基础模型）。
    for merge_id in MERGE_MODELS:
        base_path = processed_outputs.get(merge_id)
        if base_path is None:
            continue
        try:
            process_merged_variants(merge_id, base_path)
        except Exception as error:  # noqa: BLE001
            print(f"[{merge_id}] 合并模型生成失败: {error}", file=sys.stderr)
            failed.append(f"{merge_id}(merged)")

    print("=" * 72)
    print(
        f"汇总: {len(selected_ids) - len(failed)}/{len(selected_ids)} 个模型生成成功；"
        f"提取元素合计 {extracted_total} / 原模型元素合计 {element_total}",
    )
    if failed:
        print(f"失败模型: {', '.join(failed)}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
