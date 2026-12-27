#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
生成 Create 合成配方（crafting_shaped / crafting_shapeless）到 CraftEngine 配置。

来源：create-1.21.1-6.0.10.jar 的 data/create/recipe/crafting/<类>/<名>.json
目标：craftengine/create/configuration/recipes/crafting.yml

规则（faithful，不臆造加工替代）：
- 只移植 工作台合成（shaped/shapeless）。加工类（crushing/milling/pressing/mixing…）另由插件处理。
- 结果物品必在本包物品集（configuration/items/*.yml）内才输出。
- 原料解析：
    minecraft:<id>            -> 保留
    #minecraft:<tag>          -> 保留
    create:<id>（包内已有）     -> 保留
    create:<id>（包内缺、但有贴图）-> 记为“需补建中间物品”，并加入 intermediates.yml
    #c:<tag>                  -> 用 TAG_MAP 映射到具体原版/本包物品
    #create:<tag>             -> 无法稳定映射，跳过该配方（多为装饰色板分组）
- 中间物品只“补定义”（用已有贴图），不给它编造工作台配方；仍无法通过合成获得的中间物在报告里列出。

运行：python tools/gen_recipes.py   （在项目根目录）
"""
import zipfile, json, re, glob, os, sys
from collections import OrderedDict

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAR = os.path.join(ROOT, "create-1.21.1-6.0.10.jar")
CFG = os.path.join(ROOT, "craftengine", "create", "configuration")
ITEMS_DIR = os.path.join(CFG, "items")
TEX_DIR = os.path.join(ROOT, "craftengine", "create", "resourcepack", "assets", "create", "textures", "item")

# ---- 1. 本包已有物品 ----
def load_item_ids():
    ids = set()
    for f in glob.glob(os.path.join(ITEMS_DIR, "*.yml")):
        for ln in open(f, encoding="utf-8"):
            m = re.match(r"^  (create:[a-z0-9_]+):\s*$", ln)
            if m:
                ids.add(m.group(1))
    return ids

def load_textures():
    s = set()
    for fn in os.listdir(TEX_DIR):
        if fn.endswith(".png"):
            s.add("create:" + fn[:-4])
    return s

# ---- 2. #c: 约定标签 -> 具体物品 ----
TAG_MAP = {
    "c:ingots/iron": "minecraft:iron_ingot",
    "c:ingots/copper": "minecraft:copper_ingot",
    "c:ingots/gold": "minecraft:gold_ingot",
    "c:ingots/zinc": "create:zinc_ingot",
    "c:ingots/brass": "create:brass_ingot",
    "c:nuggets/iron": "minecraft:iron_nugget",
    "c:nuggets/gold": "minecraft:gold_nugget",
    "c:nuggets/zinc": "create:zinc_nugget",
    "c:nuggets/brass": "create:brass_nugget",
    "c:dusts/redstone": "minecraft:redstone",
    "c:storage_blocks/iron": "minecraft:iron_block",
    "c:storage_blocks/copper": "minecraft:copper_block",
    "c:storage_blocks/gold": "minecraft:gold_block",
    "c:storage_blocks/brass": "create:brass_block",
    "c:plates/iron": "create:iron_sheet",
    "c:plates/copper": "create:copper_sheet",
    "c:plates/gold": "minecraft:gold_ingot",  # 本包无 gold_sheet 贴图，退化为金锭
    "c:plates/brass": "create:brass_sheet",
    "c:stones": "minecraft:stone",
    "c:slimeballs": "minecraft:slime_ball",
    "c:rods/wooden": "minecraft:stick",
    "c:strings": "minecraft:string",
    "c:leathers": "minecraft:leather",
    "c:chests/wooden": "minecraft:chest",
    "c:barrels/wooden": "minecraft:barrel",
    "c:glass_blocks": "minecraft:glass",
    "c:glass_blocks/colorless": "minecraft:glass",
    "c:gunpowders": "minecraft:gunpowder",
    "c:cobblestones": "minecraft:cobblestone",
}
def map_tag(tag):
    # tag like "c:xxx" or "create:xxx" or "minecraft:xxx"
    if tag.startswith("minecraft:"):
        return "#" + tag
    if tag in TAG_MAP:
        return TAG_MAP[tag]
    if tag.startswith("c:dyes/"):
        color = tag.split("/", 1)[1]
        return "minecraft:%s_dye" % color
    return None  # 无法稳定映射

# ---- 3. 读配方 ----
def load_recipes():
    zf = zipfile.ZipFile(JAR)
    out = []
    for n in zf.namelist():
        if not n.startswith("data/create/recipe/crafting/") or not n.endswith(".json"):
            continue
        try:
            d = json.loads(zf.read(n))
        except Exception:
            continue
        t = d.get("type", "")
        if t not in ("minecraft:crafting_shaped", "minecraft:crafting_shapeless"):
            continue
        out.append((n, d))
    return out

def result_of(d):
    r = d.get("result", {})
    if isinstance(r, list):
        r = r[0]
    return (r.get("id") or r.get("item")), int(r.get("count", 1))

def ingredient_objs(d):
    """返回 ['key'/index] -> {'item'|'tag': value} 的扁平列表。"""
    res = []
    if "pattern" in d:
        for k, v in d.get("key", {}).items():
            res.append(v)
    else:
        for v in d.get("ingredients", []):
            if isinstance(v, list):  # 嵌套候选
                res.extend(v)
            else:
                res.append(v)
    return res

def zh_names():
    zf = zipfile.ZipFile(JAR)
    for cand in ("assets/create/lang/zh_cn.json", "assets/create/lang/en_us.json"):
        try:
            return json.loads(zf.read(cand))
        except Exception:
            continue
    return {}

def main():
    pack = load_item_ids()
    tex = load_textures()
    lang = zh_names()
    recipes = load_recipes()

    added = OrderedDict()  # create:id -> zh name（需补建中间物品）

    def need_item(cid):
        """cid 不在 pack 时，如果有贴图则登记为需补建；返回是否可用。"""
        if cid in pack:
            return True
        if cid in added:
            return True
        if cid in tex:
            nm = lang.get("item.create." + cid.split(":", 1)[1], cid.split(":", 1)[1])
            added[cid] = nm
            return True
        return False

    def resolve_ing(obj):
        """返回 CE 可用的原料字符串；无法解析返回 None。"""
        if "item" in obj:
            it = obj["item"]
            if it.startswith("minecraft:"):
                return it
            if it.startswith("create:"):
                return it if need_item(it) else None
            return it  # 其它命名空间原样（一般没有）
        if "tag" in obj:
            m = map_tag(obj["tag"])
            if m is not None and m.startswith("create:"):
                return m if need_item(m) else None
            return m
        return None

    # 迭代到稳定：补建中间物品会让更多配方可解析
    good = []
    changed = True
    seen = set()
    while changed:
        changed = False
        good = []
        for n, d in recipes:
            ri, cnt = result_of(d)
            if ri not in pack and ri not in added:
                continue
            objs = ingredient_objs(d)
            resolved = [resolve_ing(o) for o in objs]
            if any(x is None for x in resolved):
                continue
            for a in added:  # 新补建的 item 也要在 pack 里
                pass
            good.append((n, d, ri, cnt))
        # resolve_ing 可能在循环中新增 added；若新增则再来一轮
        if added and len(good) != len(seen):
            pass
        # 检测 added 是否变化
        if len(added) > len(seen):
            seen = set(added)
            changed = True

    # 去重：同一结果只保留第一条（避免配方书里同一物品多份冗余）
    final = []
    used_results = set()
    for n, d, ri, cnt in good:
        if ri in used_results:
            continue
        used_results.add(ri)
        final.append((n, d, ri, cnt))

    write_intermediates(added)
    write_recipes(final)
    # 报告
    print("pack items:", len(pack))
    print("crafting recipes total:", len(recipes))
    print("emitted recipes:", len(final))
    print("intermediate items added:", len(added))
    for k, v in added.items():
        has_recipe = any(result_of(d)[0] == k for _, d in recipes)
        print("   +", k, "(%s)" % v, "" if has_recipe else " [无工作台配方]")
    # 哪些“结果在包内”的机器仍被跳过？
    emitted_results = {ri for _, _, ri, _ in final}
    skipped = []
    for n, d in recipes:
        ri, _ = result_of(d)
        if ri in pack and ri not in emitted_results:
            reasons = []
            for o in ingredient_objs(d):
                r = resolve_ing(o)
                if r is None:
                    reasons.append(o.get("tag") or o.get("item"))
            skipped.append((ri, sorted(set(reasons))))
    print("\nskipped (result in pack but ingredient unresolved):", len(skipped))
    for ri, rs in skipped:
        print("   -", ri, rs)

def write_intermediates(added):
    if not added:
        return
    path = os.path.join(ITEMS_DIR, "intermediates.yml")
    lines = ["# 中间产物物品（由 tools/gen_recipes.py 生成，勿手改）",
             "# 这些是 Create 合成树里被引用、但本包原先未定义的中间物品，贴图已存在于",
             "# resourcepack/assets/create/textures/item/<id>.png。",
             "items:"]
    for cid, nm in added.items():
        base = cid.split(":", 1)[1]
        lines += [
            "  %s:" % cid,
            "    material: paper",
            "    data:",
            "      item_name: '<!i><#c9c9c9>%s</#c9c9c9>'" % nm,
            "      lore:",
            "        - '<gray>材料与建材</gray>'",
            "    model:",
            "      type: minecraft:model",
            "      path: create:item/%s" % base,
            "      generation:",
            "        parent: minecraft:item/generated",
            "        textures:",
            "          layer0: create:item/%s" % base,
        ]
    open(path, "w", encoding="utf-8").write("\n".join(lines) + "\n")
    print("wrote", path)

def sanitize(rid):
    return re.sub(r"[^a-z0-9_/]", "_", rid.lower())

def write_recipes(final):
    rdir = os.path.join(CFG, "recipes")
    os.makedirs(rdir, exist_ok=True)
    path = os.path.join(rdir, "crafting.yml")
    lines = ["# Create 工作台合成配方（由 tools/gen_recipes.py 从 create jar 生成，勿手改）",
             "# 只含 crafting_shaped / crafting_shapeless；加工配方由插件 ProcessingRecipes/BasinRecipes 负责。",
             "recipes:"]
    used_ids = set()
    for n, d, ri, cnt in final:
        rid = "create:" + sanitize(ri.split(":", 1)[1])
        base_id, i = rid, 2
        while rid in used_ids:
            rid = "%s_%d" % (base_id, i); i += 1
        used_ids.add(rid)
        if "pattern" in d:
            lines.append("  %s:" % rid)
            lines.append("    type: shaped")
            lines.append("    pattern:")
            for row in d["pattern"]:
                lines.append("      - \"%s\"" % row)
            lines.append("    ingredients:")
            for k, v in d.get("key", {}).items():
                val = ing_scalar(v)
                # 键可能是 # 等 YAML 特殊字符，必须加引号，否则被当成注释丢弃
                lines.append("      \"%s\": \"%s\"" % (k, val))
            lines.append("    result: { id: %s, count: %d }" % (ri, cnt))
        else:
            lines.append("  %s:" % rid)
            lines.append("    type: shapeless")
            lines.append("    ingredients:")
            for v in d.get("ingredients", []):
                if isinstance(v, list):
                    v = v[0]
                lines.append("      - \"%s\"" % ing_scalar(v))
            lines.append("    result: { id: %s, count: %d }" % (ri, cnt))
    open(path, "w", encoding="utf-8").write("\n".join(lines) + "\n")
    print("wrote", path)

def ing_scalar(obj):
    """把 {'item'|'tag':...} 转成 CE 字符串（与 resolve_ing 同口径）。"""
    if "item" in obj:
        return obj["item"]
    if "tag" in obj:
        m = map_tag(obj["tag"])
        return m
    return ""

if __name__ == "__main__":
    main()
