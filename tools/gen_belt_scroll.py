#!/usr/bin/env python3
"""生成传送带的合并模型、滚动动画贴图与 CE 物品/家具配置。

为什么要生成：
* 原版 BeltRenderer 每帧画两遍（Iterate.trueAndFalse）：上层 start/middle/end + 下层 *_bottom，
  并对 belt_scroll 贴图做 UV 平移实现滚动。CE 物品模型是静态的，所以：
  - 上下两层合并成一个模型（底面才有材质）；
  - 滚动改用 .mcmeta 动画贴图，按「方向 × 滚动档」预生成，插件只在档位变化时切家具变体。
* 原版两端还会额外渲染 `AllPartialModels.BELT_PULLEY`（`BeltRenderer` 里 `be.hasPulley()` 分支）：
  一根深色橡木原木外套包住两端传动杆，长度 12px（比 16px 的传动杆短）、外接半径 4px、
  最高 12/16（低于带面 13/16）。
  **几何直接烘焙进 start/end 的分段模型**，不再作为独立 item_display 元素挂在家具上：
  曾经把它做成第三个元素，实机两端各出现两个重叠的包环（同一格两个 item_display 时，
  CE `Furniture.updateElements` 会走多元素匹配分支，按元素类别复用/新建，容易在同一位置
  叠出两份）。烘焙进模型后每格**恒定一个 item_display**，结构上不可能重复，也不会再踩
  多元素变体那条路径。

包环的朝向口径（本轮修正，详见 `bake_pulley`）：原木的轴必须**垂直于带走向**（带局部 +X），
不是顺着带。带模型自己的几何把它钉死了 —— 顶面 y 11..13、底面 y 3..5、两端半圆包边在
z≈0 / z≈16，也就是**带环在 YZ 平面内**、带宽沿 X 14px；环绕着的辊子轴必然垂直于该平面。
上一版把轴转到了 +Z（顺着带），原木变成一根顺着带躺的圆木、4 块板变成一道立在带中间的
门框，同时 16px 长的轴从 z=0/z=16 两头穿出并和带端包边穿插 —— 就是用户报的
「两头两个传动件重叠、错位」。另外 `Axis` 元素**不再烘焙**：带的两端格本来就有真实的
`create:shaft` 方块（见 `LogisticsListener.placeMiddleShaft` 注释「两端格本来就是轴格」），
再烘一根等于同一格放两根互相垂直的轴。

中段包环：原版 `BeltBlockEntity.hasPulley()` 是 `PART != MIDDLE`，即**原版中段没有包环**。
本项目的「中段传动杆」是 `placeMiddleShaft` 另外插的一根 `create:shaft` 方块（用户要的
「中间的传动轴也要套和两边一样的」就是它）。它需要独立的 `middle_shaft` 变体族，
因为带的中段格有没有轴只有插件知道 —— 见文件末尾 `MIDDLE_SHAFT` 的说明。

滚动档位（单一事实来源是插件里的 `BeltMath.SCROLL_RUNGS`，本脚本同一张表）：
* 状态名 = 方向 + 档位后缀。方向 `p` = 带面物品朝模型 +Z（start→end）移动、`n` 反向；
* 档位后缀 `S` = 每帧平移 S 像素、帧时长 1 tick（30 RPM 对应 1 px/tick）；
  后缀 `SxM` = 每帧平移 S 像素、帧时长 M tick（慢速档，1 px / 32 tick 约等于 0.94 RPM）；
* 为什么不再只有 1/2/4 三档：原版带面滚动位移每 tick 恒为 |rpm| / 30 像素，旧实现把
  「< 48 RPM」全按 1 px/tick 播，等于所有低转速都显示成 30 RPM 的观感（用户报的
  「转速降下来带速降不下去」）。阶梯相邻比值 ≤ 1.5 后低速档才真的慢得下来。

元素与 UV 原样取自 create-1.21.1-6.0.10.jar（UV 均在 0..16 内），只改 textures 映射。

用法：python tools/gen_belt_scroll.py
"""
from __future__ import annotations

import io
import json
import shutil
import zipfile
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
JAR = ROOT / "create-1.21.1-6.0.10.jar"
PACK = ROOT / "craftengine" / "create"
ASSETS = PACK / "resourcepack" / "assets" / "create"
CFG = PACK / "configuration"

PARTS = ("start", "middle", "end")

# 中段插了传动杆（`LogisticsListener.placeMiddleShaft` 放的真实 `create:shaft` 方块）的格子
# 需要和两端一样的原木包环，但**不能**把包环直接烘进 `middle` —— 那会让整条带每一格都长包环。
# 所以单独一个变体族 `middle_shaft*`：几何 = middle 的带面 + 两端同款包环。
#
# ⚠️ 原版依据：`BeltBlockEntity.hasPulley()` 是 `PART != MIDDLE`，即**原版中段没有包环**；
# 中段传动杆是本项目自己加的功能，不属于原版。用户要的是「中段轴也套包环」，所以这里
# 按「有轴的中段格」单独出变体，语义上等价于原版「每个有 pulley 的格子」。
#
# 生效链路：`BeltLine.partOf` 在有中段传动杆时返回 `middle_shaft`，插件据此
# `setVariant("middle_shaft_档位")`。变体名必须与 `variantOf(part, state)` = `part` /
# `part_状态` 的拼法一致。
#
# ⚠️ 曾经选不中的原因（本轮已修，记在这里免得再踩）：`placeMiddleShaft` 往该格写真实
# `create:shaft` 方块后，`Furniture.setVariant(name)`（非 force 版）会先做碰撞检测，
# 而 CE 的 `CollisionUtils.test` 里包含 `getBlockCollisions(...)` —— **该格只要有真实方块
# 就必然返回 false**，变体静默不切换。于是中段轴格永远停在无包环的 `middle`，两端格
# （那里本来就有驱动轴方块）也永远停在 `start`/`end` 的静止档。插件现在改用
# `setVariant(name, true)` 强制切换，本族的包环才真正上得了。
MIDDLE_SHAFT = "middle_shaft"

# 需要出模型/物品/家具变体的「部位」全集：start / middle / middle_shaft / end。
SEGMENTS = ("start", "middle", MIDDLE_SHAFT, "end")

# 与 BeltMath.SCROLL_RUNGS 同一张表：(每帧平移像素, 帧时长 tick)，顺序无关（下面会排序）
RUNGS: tuple[tuple[int, int], ...] = (
    (1, 48), (1, 32), (1, 24), (1, 16), (1, 12), (1, 8), (1, 6), (1, 4), (1, 3), (1, 2), (2, 3),
    (1, 1), (4, 3), (2, 1), (4, 1), (8, 1),
)

# 原木外套 item id（CraftEngine 物品，只作家具元素，不给玩家）
PULLEY_ITEM = "create:belt_pulley"
PULLEY_MODEL = "create:block/belt_pulley"

# 原版 `belt_pulley.json` 的轴向：传动轴沿 **+Y**（竖直），4 块板围成 XZ 平面的方环。
#
# 烘焙用的旋转是**绕 Z 轴 -90°**，把 +Y 转到 **+X**：
#     (x, y, z) -> (y, 16 - x, z)
# 为什么是绕 Z（而不是上一版绕 X 的 (x, 16-z, y)）：
# * 带模型 start/middle/end.json 里顶面 y 11..13、底面 y 3..5、两端半圆包边在 z≈0 与 z≈16，
#   两条带面都铺满 x 1..15 / z 0..16 —— 带环在 **YZ 平面**内，带宽沿 X 共 14px；
# * 带环绕着的辊子轴必然垂直于带环平面 => 水平且**垂直于带走向** => 带局部 +X；
# * 原木沿轴长 12px，正好比 14px 带宽每边窄 1px，两端端面（`dark_oak_log_top`）从带两侧露出
#   —— 贴图槽 2/3 只有在这个朝向下才落对位置（树皮在圆周、年轮在轴端）。
# 上一版绕 X 得到 +Y -> +Z（顺着带），原木顺带躺、板子像门框立在带中间，且 16px 轴从
# z=0/z=16 穿出与带端包边互相穿插，就是用户报的「两头两个传动件重叠错位」。
#
# 绕 Z -90° 的法线映射：up(+Y)->east(+X)、east(+X)->down(-Y)、down(-Y)->west(-X)、
# west(-X)->up(+Y)，north/south 不变。
PULLEY_FACE_MAP = {"up": "east", "east": "down", "down": "west", "west": "up"}


def suffix(step: int, ticks: int) -> str:
    return f"{step}" if ticks == 1 else f"{step}x{ticks}"


def states() -> list[tuple[str, int, int]]:
    """[(状态后缀, 每帧像素, 帧时长)]，按带面像素速度升序。"""
    return sorted(((suffix(s, t), s, t) for s, t in RUNGS), key=lambda r: r[1] / r[2])


def jar_json(z: zipfile.ZipFile, path: str) -> dict:
    return json.loads(z.read(path).decode("utf-8"))


def scroll_texture(base: Image.Image, direction: int, step: int) -> Image.Image:
    """竖向帧条：第 k 帧第 r 行 = 原图第 (r + direction*k*step) mod 16 行。

    上层 up 面 UV 带 rotation 180（v 增大朝模型 -Z），所以 direction=+1 让图案朝 +Z 走。
    """
    frames = 16 // step
    out = Image.new("RGBA", (16, 16 * frames))
    for k in range(frames):
        for r in range(16):
            src = (r + direction * k * step) % 16
            out.paste(base.crop((0, src, 16, src + 1)), (0, k * 16 + r))
    return out


def bake_pulley(pulley: dict) -> list[dict]:
    """把原木外套转到「轴垂直于带走向」，得到可直接拼进分段模型的元素。

    为什么在生成期烘焙而不是家具元素上写 rotation：家具元素上多挂一个 item_display 会让
    两端变体变成「一格两个 item_display」，CE `Furniture.updateElements` 对多元素变体走的是
    按元素类别两两匹配的分支，同位置的两个 item_display 很容易叠出两份包环（用户实测
    「两端各有两个重叠的原木包环」）。烘焙进模型后每格恒定一个 item_display，结构上不可能重复。

    `Axis` 元素**丢掉**：带两端格本来就有真实的 `create:shaft` 方块提供那根轴
    （`LogisticsListener.placeMiddleShaft`：「两端格本来就是轴格，那里已经有一根驱动轴」）。
    再烘一根就是同一格两根互相垂直的轴 —— 用户报的「两个传动件重叠、错位」。
    原木长 12px 只覆盖 x 2..14，真实传动轴长 16px 从两头露出，正是原版包环的样子。

    几何结果（带局部坐标，+Z = start→end）：
    * 原木：x 2..14（沿轴 12px，带宽 14px 内），截面 y 4..12 / z 4..12（外接半径 4）；
    * 不再有 Axis：轴由真实 `create:shaft` 方块画。
    """
    out = []
    for e in pulley["elements"]:
        if e.get("name") == "Axis":
            continue
        a, b = e["from"], e["to"]
        pts = [(x, y, z) for x in (a[0], b[0]) for y in (a[1], b[1]) for z in (a[2], b[2])]
        rot = [(y, 16.0 - x, z) for x, y, z in pts]
        lo = [min(p[i] for p in rot) for i in range(3)]
        hi = [max(p[i] for p in rot) for i in range(3)]
        faces = {}
        for name, face in e["faces"].items():
            faces[PULLEY_FACE_MAP.get(name, name)] = face
        out.append({"name": e.get("name", "Pulley"), "from": lo, "to": hi, "faces": faces})
    return out


def main() -> int:
    with zipfile.ZipFile(JAR) as z:
        base = Image.open(io.BytesIO(z.read("assets/create/textures/block/belt.png"))).convert("RGBA")
        models = {p: jar_json(z, f"assets/create/models/block/belt/{p}.json") for p in PARTS}
        bottoms = {p: jar_json(z, f"assets/create/models/block/belt/{p}_bottom.json") for p in PARTS}
        pulley = jar_json(z, "assets/create/models/block/belt_pulley.json")

    pulley_elements = bake_pulley(pulley)

    ladder = states()
    scroll_states = [name for name, _, _ in ladder]
    all_states = ["still"] + [f"{d}{n}" for d in ("p", "n") for n in scroll_states]

    # ---------------------------------------------------------------- 动画贴图
    tex_dir = ASSETS / "textures" / "block" / "belt_scroll"
    tex_dir.mkdir(parents=True, exist_ok=True)
    # 旧的三档贴图（1/2/4 只有存在但没有对应档位时不删也没人引用，直接按新表重建，避免残留误导）
    for old in tex_dir.glob("*.png*"):
        old.unlink()
    for d, sign in (("p", 1), ("n", -1)):
        for name, step, ticks in ladder:
            img = scroll_texture(base, sign, step)
            img.save(tex_dir / f"{d}{name}.png")
            (tex_dir / f"{d}{name}.png.mcmeta").write_text(
                json.dumps({"animation": {"frametime": ticks}}, indent=2) + "\n", encoding="utf-8")

    # ---------------------------------------------------------------- 分段模型
    model_dir = ASSETS / "models" / "block" / "belt" / "segment"
    model_dir.mkdir(parents=True, exist_ok=True)
    for st_old in model_dir.glob("*.json"):
        st_old.unlink()
    for p in SEGMENTS:
        base_part = "middle" if p == MIDDLE_SHAFT else p
        elements = models[base_part]["elements"] + bottoms[base_part]["elements"]
        # 有传动轴的位置把原木外套的几何直接拼进分段模型：每格仍只有一个 item_display，
        # 结构上不可能叠出第二个包环（见 bake_pulley 的说明）。
        if p != "middle":
            elements = elements + pulley_elements
        for st in all_states:
            if st == "still":
                tex = {"0": "create:block/belt", "1": "create:block/belt_offset", "particle": "create:block/belt"}
            else:
                t = f"create:block/belt_scroll/{st}"
                tex = {"0": t, "1": t, "particle": "create:block/belt"}
            if p != "middle":
                # 原木外套的贴图槽：沿用原版 belt_pulley.json 的 2/3（深色橡木树皮/截面）。
                tex = dict(tex)
                tex["2"] = "minecraft:block/dark_oak_log"
                tex["3"] = "minecraft:block/dark_oak_log_top"
            model = {"parent": "block/block", "textures": tex, "elements": elements}
            (model_dir / f"{p}_{st}.json").write_text(json.dumps(model, indent="\t") + "\n", encoding="utf-8")

    # ---------------------------------------------------------------- 两端原木外套模型
    pulley_dir = ASSETS / "models" / "block"
    pulley_dir.mkdir(parents=True, exist_ok=True)
    (pulley_dir / "belt_pulley.json").write_text(json.dumps(pulley, indent="\t") + "\n", encoding="utf-8")

    # ---------------------------------------------------------------- CE 物品
    def item_id(p: str, st: str) -> str:
        return f"create:belt_segment_{p}" if st == "still" else f"create:belt_segment_{p}_{st}"

    def variant(p: str, st: str) -> str:
        return p if st == "still" else f"{p}_{st}"

    lines = [
        "# 由 tools/gen_belt_scroll.py 生成，勿手改。",
        "# 传送带分段的展示物品：上下两层合并模型（底面有材质），still 静止，p*/n* 为滚动动画贴图。",
        "# 只作为家具 create:belt 的展示元素，不进分类、不给玩家。",
        "",
        "items:",
    ]
    for p in SEGMENTS:
        for st in all_states:
            lines += [
                f"  {item_id(p, st)}:",
                "    material: paper",
                "    data:",
                "      item_name: '<!i><lang:item.create.belt_connector>'",
                "    model:",
                "      type: minecraft:model",
                f"      path: create:block/belt/segment/{p}_{st}",
                "",
            ]
    lines += [
        "  # 传送带两端的原木外套（原版 AllPartialModels.BELT_PULLEY）**不再是独立家具元素**：",
        "  # 它的几何已经烘焙进 belt_segment_start / belt_segment_end 的模型里（见 bake_pulley），",
        "  # 所以这里不再需要 create:belt_pulley 物品。保留此注释只为解释为什么它消失了。",
        "",
    ]
    (CFG / "items" / "belt_segments.yml").write_text("\n".join(lines), encoding="utf-8")

    # ---------------------------------------------------------------- CE 家具
    f = [
        "# 由 tools/gen_belt_scroll.py 生成，勿手改。",
        "# 传送带分段家具（由 MuCreate 插件 machine/logistics 通过 API 放置，玩家不能直接放）",
        "#",
        "# 口径：",
        "# * 一段传送带 = 每格一件 create:belt 家具，部位 start / middle / end 由插件按位置选择；",
        "#   中段插了传动杆的格子另有 middle_shaft 族（带面 + 两端同款原木包环）；",
        "#   滚动状态拼在变体名后（start_p1 / middle_n1x8 ...），插件只在档位变化时 setVariant；",
        "#   档位表见插件 BeltMath.SCROLL_RUNGS（1 px/tick = 30 RPM，1x32 = 1 px / 32 tick）；",
        "# * 两端/中段轴格的变体，原木外套**已经烘焙进分段模型**（见 bake_pulley），不再是独立 item_display：",
        "#   每格恒定一个 item_display，避免一格两个同位置展示实体叠出两份包环；",
        "#   包环的轴垂直于带走向（带局部 X），不是顺着带 —— 顺着带会把原木躺倒、板子立成门框，",
        "#   还会和带端包边穿插（用户报的「两头两个传动件重叠错位」）；",
        "# * 模型 +Z = 传送带 start → end，插件放置时用 yaw 对齐走向；",
        "# * rotation 0,180,0：原版 ItemDisplayRenderer 渲染物品前固定绕 Y 转 180°，",
        "#   不补这一下模型 +Z 会落到实体 -Z，整条带掉头（左右侧面反、两端圆头朝内）；",
        "# * translation 0,0.5,0：item_display 绕实体居中渲染，抬半格后模型 0..16 正好落在本格；",
        "# * 拆除由插件负责（拆任一端传动杆或任一格 → 整条带移除并退还 1 个 belt_connector）。",
        "",
        "furniture:",
        "  create:belt:",
        "    settings:",
        "      item: create:belt_connector",
        "      hit_times: 1",
        "      sounds:",
        "        break: minecraft:block.wool.break",
        "        place: minecraft:block.wool.place",
        "        hit: minecraft:block.wool.hit",
        "    variants:",
    ]
    for p in SEGMENTS:
        for st in all_states:
            f += [
                f"      {variant(p, st)}:",
                "        loot_spawn_offset: 0,0.5,0",
                "        elements:",
                "          - type: item_display",
                f"            item: {item_id(p, st)}",
                "            display_transform: none",
                "            billboard: fixed",
                "            rotation: 0,180,0",
                "            translation: 0,0.5,0",
            ]
            # 两端不再额外挂 item_display：原木外套的几何已经烘焙进 belt_segment_start/end 模型
            # （见 bake_pulley）。每格恒定一个 item_display，避免多元素变体叠出重复包环。
            f += ["        hitboxes:"]
            # 所有部位一律用 interaction（**无实体碰撞**），这是必须的，不是随手选择：
            #
            # 1) interaction 不产生实体碰撞，所以本家具自己的碰撞体不会反过来挡自己的变体切换。
            #    曾经把中段写成 `shulker`（有实体碰撞）来给带面加踩踏支撑，结果玩家站在带面上时
            #    切档位会撞上碰撞体 → `setVariant` 返回 false → 带面永远停在 `still`，
            #    就是用户报的「中间段滚动动画消失」。
            # 2) 但**真实方块**仍然会挡：CE 的 `CollisionUtils.test` 里带 `getBlockCollisions`，
            #    而本 hitbox 横向铺满整格（position 0,0,0 + width 1），所以该格只要落着任何真实
            #    方块（两端格本来就有 `create:shaft` 驱动轴，中段插轴后也有），非 force 的
            #    `setVariant` 就必然失败。这条由插件侧 `setVariant(name, true)` 绕过，
            #    不是靠改 hitbox 类型能解决的 —— 别再往 shulker 上试。
            #
            # 带面踩踏支撑走插件侧逻辑（`BeltEntityMotion` 把站在带上的实体按带速送走），
            # 不需要 furniture 提供实体碰撞；`blocks_building: true` 仍然阻止在上面放方块。
            #
            # height 1.0 = 用户要的「碰撞也改为 1 格」：interaction 框顶面抬到整格高，
            # 与格内其它碰撞体（插进去的传动杆、相邻格）在高度上对齐，不再留 3/16 的缝。
            f += [
                "          - type: interaction",
                "            position: 0,0,0",
                "            width: 1",
                "            height: 1.0",
                "            blocks_building: true",
                "            interactive: true",
            ]
    f += [
        "    loot:",
        "      template: default:loot_table/furniture",
        "      arguments:",
        "        item: create:belt_connector",
        "",
    ]
    (CFG / "furniture" / "belt.yml").write_text("\n".join(f), encoding="utf-8")
    print(
        f"生成：{len(scroll_states) * 2} 张动画贴图（{len(scroll_states)} 档 × 2 方向），"
        f"{len(SEGMENTS) * len(all_states)} 个分段模型/物品/家具变体"
        f"（{'/'.join(SEGMENTS)}），1 个原木外套模型"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
