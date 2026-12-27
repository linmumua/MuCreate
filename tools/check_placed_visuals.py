#!/usr/bin/env python3
"""放下后外观资源检查：找出"手持正常、放下透明"的传动件。

放下后的外观来源（以插件代码为准，清单直接从 Kotlin 源码解析，不手抄）：
  ① 旋转层：TrackerRegistry.TAKEOVER_CE_IDS 内的件，SpinLayerTicker 取 CE 物品
     create:<id>_spin_layer，CasingDisplay.displayItem 把 item_model 设成 create:<id>_spin_layer；
  ② BetterModel：其余 GearType 件，模型 id = create_<ceId>（GearType.baseModelIdOf），
     必须在 build.gradle.kts 的 bmCoreModels 打包范围内，且 models/ 下存在；
  ③ 静态外壳：BlockPlacement.spawnCasing —— 接管件只有 SPIN_TAKEOVER_NEEDS_CASING 才生成；
     物品 id = casingItemIdFor(ceId)（BASE_MODEL_CASING_IDS 用本体，否则 <id>_casing），
     姿态来自家具配置第一个 item_display 元素。

对每个引用到的 CE 物品：model.path 文件存在、parent 链可解析、elements 非空、
所有 #槽位 能解析、最终贴图 png 存在。BM 模型：文件存在、textures 非空且内嵌 source、
每个 cube 面引用的贴图下标存在、有元素。

用法：python tools/check_placed_visuals.py     退出码 = 问题数是否 > 0
"""
from __future__ import annotations

import base64
import json
import re
import sys
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parent.parent
KT = ROOT / "plugin/src/main/kotlin/com/linmumua/mucreate"
CFG = ROOT / "craftengine/create/configuration"
ASSETS = ROOT / "craftengine/create/resourcepack/assets"
BM_DIR = ROOT / "models"
GRADLE = ROOT / "plugin/build.gradle.kts"
UPSTREAM_JAR = ROOT / "create-1.21.1-6.0.10.jar"

VANILLA_PREFIX = ("block/", "item/", "builtin/")


# ------------------------------------------------------------------ Kotlin 解析
def kt_set(path: Path, name: str) -> list[str]:
    text = path.read_text(encoding="utf-8")
    m = re.search(name + r"\s*:\s*Set<String>\s*=\s*(?:linkedSetOf|setOf)\((.*?)\n\s*\)", text, re.S)
    if not m:
        raise SystemExit(f"解析失败：{path.name} 里找不到 {name}")
    body = re.sub(r"//[^\n]*", "", m.group(1))
    return re.findall(r'"([a-z0-9_]+)"', body)


def gear_ids() -> list[str]:
    """GearType 主枚举 id + ENCASED_ALIASES 里的 encased 变体 id（后者也是可放置的传动件）。"""
    text = (KT / "gear/GearType.kt").read_text(encoding="utf-8")
    ids = re.findall(r'^\s{4}[A-Z_]+\(\s*"([a-z0-9_]+)",\s*"create_', text, re.M)
    m = re.search(r"ENCASED_ALIASES\s*:\s*Map<String,\s*GearType>\s*=\s*mapOf\((.*?)\)", text, re.S)
    if m:
        for k in re.findall(r'"([a-z0-9_]+)"\s+to\s+', m.group(1)):
            if k not in ids:
                ids.append(k)
    return ids


def bm_core_models() -> set[str]:
    text = GRADLE.read_text(encoding="utf-8")
    m = re.search(r"val bmCoreModels.*?\n}\n", text, re.S)
    body = re.sub(r"//[^\n]*", "", m.group(0))
    out = set()
    for lst in re.findall(r"listOf\((.*?)\)\.forEach", body, re.S):
        out |= {"create_" + s for s in re.findall(r'"([a-z0-9_]+)"', lst)}
    out |= set(re.findall(r'add\("(create_[a-z0-9_]+)"\)', body))
    return out


# ------------------------------------------------------------------ CE 配置
def load_cfg():
    items, furniture = {}, {}
    for p in sorted(CFG.rglob("*.yml")):
        d = yaml.safe_load(p.read_text(encoding="utf-8")) or {}
        items.update(d.get("items") or {})
        furniture.update(d.get("furniture") or {})
    return items, furniture


def first_item_display(furniture: dict, ce_id: str, variant: str = "ground"):
    f = furniture.get("create:" + ce_id) or {}
    v = (f.get("variants") or {}).get(variant) or {}
    for e in v.get("elements") or []:
        if isinstance(e, dict) and e.get("type") == "item_display":
            return e
    return None


# ------------------------------------------------------------------ 方块模型
def split(ref: str):
    ns, sep, rel = ref.partition(":")
    return (ns, rel) if sep else ("minecraft", ref)


_jar = None


def jar_has(member: str) -> bool:
    global _jar
    if _jar is None:
        import zipfile
        _jar = set(zipfile.ZipFile(UPSTREAM_JAR).namelist()) if UPSTREAM_JAR.is_file() else set()
    return member in _jar


def texture_ok(ref: str) -> bool:
    ns, rel = split(ref)
    if ns == "minecraft":
        return True  # 原版贴图客户端自带
    return (ASSETS / ns / "textures" / (rel + ".png")).is_file()


ALLOWED_ANGLES = {-45.0, -22.5, 0.0, 22.5, 45.0}


def geometry_problems(elements: list) -> list[str]:
    """原版 BlockModel 反序列化的硬约束：违反任意一条，整个模型加载失败，客户端拿不到几何。

    - from/to 每个分量必须在 [-16, 32]；
    - rotation.angle 只能是 ±45/±22.5/0，axis 为单轴；
    - face.uv 在 0..16 空间（超出说明 bbmodel 分辨率没换算，会采样到图集邻居/透明区）。
    """
    out = []
    for i, el in enumerate(elements):
        name = el.get("name") or f"#{i}"
        for key in ("from", "to"):
            v = el.get(key) or []
            if any(not -16 <= float(c) <= 32 for c in v):
                out.append(f"元素 {name} {key}={v} 超出 [-16,32]（整模加载失败）")
                break
        rot = el.get("rotation")
        if isinstance(rot, dict):
            if float(rot.get("angle", 0)) not in ALLOWED_ANGLES:
                out.append(f"元素 {name} rotation.angle={rot.get('angle')} 非法（只允许 ±45/±22.5/0，整模加载失败）")
            if rot.get("axis") not in ("x", "y", "z"):
                out.append(f"元素 {name} rotation.axis={rot.get('axis')} 非法")
        for fname, face in (el.get("faces") or {}).items():
            uv = face.get("uv")
            # 原版不拒绝越界 uv（上游 creative_motor 自带 [14,4,20,10]）；只有整张面都在 16 之外
            # 才说明是 bbmodel 分辨率没换算（如 32px 贴图写成 0..32），会采到图集邻居/透明区。
            if uv and min(float(uv[0]), float(uv[2])) >= 0 and max(map(float, uv)) > 16 \
                    and abs(float(uv[2]) - float(uv[0])) > 16:
                out.append(f"元素 {name} 面 {fname} uv={uv} 跨度超过 16（贴图分辨率未换算）")
                break
    # 同类问题常成批出现，只保留前 5 条 + 计数，免得刷屏
    if len(out) > 5:
        out = out[:5] + [f"……另有 {len(out) - 5} 条同类几何问题"]
    return out


def check_model(ref: str) -> list[str]:
    """沿 parent 链合并 textures/elements，返回问题列表。"""
    problems, textures, elements = [], {}, None
    chain, cur = [], ref
    while cur:
        ns, rel = split(cur)
        if ns == "minecraft" and rel.startswith(VANILLA_PREFIX):
            break  # 原版父模型（block/block 等）不提供元素
        p = ASSETS / ns / "models" / (rel + ".json")
        if not p.is_file():
            problems.append(f"模型文件不存在 {cur}")
            return problems
        if cur in chain:
            problems.append(f"parent 成环 {chain}")
            return problems
        chain.append(cur)
        data = json.loads(p.read_text(encoding="utf-8"))
        for k, v in (data.get("textures") or {}).items():
            textures.setdefault(k, v)
        if elements is None and data.get("elements"):
            elements = data["elements"]
        cur = data.get("parent")
    if not elements:
        problems.append(f"elements 为空（链 {chain}）")
        return problems
    problems += geometry_problems(elements)

    def resolve(v, depth=0):
        while isinstance(v, str) and v.startswith("#") and depth < 16:
            v, depth = textures.get(v[1:]), depth + 1
        return v

    used = set()
    for el in elements:
        for face in (el.get("faces") or {}).values():
            t = face.get("texture")
            if t:
                used.add(t)
    for t in sorted(used):
        real = resolve(t)
        if real is None or str(real).startswith("#"):
            problems.append(f"槽位悬空 {t}")
        elif not texture_ok(real):
            problems.append(f"贴图 png 不存在 {real}（槽位 {t}）")
    return problems


def check_item(items: dict, item_id: str) -> list[str]:
    it = items.get("create:" + item_id)
    if it is None:
        return [f"CE 物品未声明 create:{item_id}"]
    model = it.get("model") or {}
    path = model.get("path") if isinstance(model, dict) else None
    if not path:
        return [f"物品 create:{item_id} 没有 model.path（{model}）"]
    return [f"[{path}] {p}" for p in check_model(path)]


# ------------------------------------------------------------------ BetterModel
def check_bbmodel(model_id: str, core: set[str]) -> list[str]:
    problems = []
    if model_id not in core:
        problems.append(f"{model_id} 不在 build.gradle.kts bmCoreModels，不会打进 jar")
    p = BM_DIR / (model_id + ".bbmodel")
    if not p.is_file():
        return problems + [f"BM 模型文件不存在 models/{p.name}"]
    d = json.loads(p.read_text(encoding="utf-8"))
    texs = d.get("textures") or []
    if not texs:
        problems.append("bbmodel 没有 textures")
    for i, t in enumerate(texs):
        src = t.get("source") or ""
        if not src.startswith("data:image/png;base64,"):
            problems.append(f"贴图 #{i} {t.get('name')} 未内嵌 source")
            continue
        try:
            base64.b64decode(src.split(",", 1)[1], validate=False)
        except Exception:  # noqa: BLE001
            problems.append(f"贴图 #{i} {t.get('name')} base64 损坏")
    els = d.get("elements") or []
    if not els:
        problems.append("bbmodel elements 为空")
    for el in els:
        for fname, face in (el.get("faces") or {}).items():
            ti = face.get("texture")
            if ti is None:
                continue
            if not isinstance(ti, int) or ti >= len(texs) or ti < 0:
                problems.append(f"元素 {el.get('name')} 面 {fname} 贴图下标 {ti} 越界")
                break
    spin = model_id + "_spin"
    names = set()

    def walk(node):
        if isinstance(node, dict):
            names.add(node.get("name"))
            for c in node.get("children") or []:
                walk(c)

    for n in d.get("outliner") or []:
        walk(n)
    for g in d.get("groups") or []:
        if isinstance(g, dict):
            names.add(g.get("name"))
    if spin not in names and not any(f"{spin}_{s}" in names for s in ("east", "west", "south", "north")):
        problems.append(f"缺 spin 骨骼 {spin}（SpinBones.resolve 找不到 → 不转）")
    return problems


# ------------------------------------------------------------------ 主流程
def main() -> int:
    tr = KT / "model/TrackerRegistry.kt"
    bp = KT / "placement/BlockPlacement.kt"
    takeover = kt_set(tr, "TAKEOVER_CE_IDS")
    supported = kt_set(KT / "rotation/display/SpinLayerTicker.kt", "SUPPORTED_CE_IDS")
    needs_casing = set(kt_set(bp, "SPIN_TAKEOVER_NEEDS_CASING"))
    base_casing = set(kt_set(bp, "BASE_MODEL_CASING_IDS"))
    gears = gear_ids()
    core = bm_core_models()
    items, furniture = load_cfg()

    report: dict[str, list[str]] = {}
    sources: dict[str, list[str]] = {}

    def add(ce, msg):
        report.setdefault(ce, []).append(msg)

    if set(takeover) != set(supported):
        add("<清单>", f"TAKEOVER_CE_IDS 与 SUPPORTED_CE_IDS 不一致：{sorted(set(takeover) ^ set(supported))}")

    for ce in gears:
        src = sources.setdefault(ce, [])
        if ce in takeover:
            layer = f"{ce}_spin_layer"
            src.append(f"旋转层 create:{layer}")
            for p in check_item(items, layer):
                add(ce, f"①旋转层 {p}")
            want_casing = ce in needs_casing
        else:
            mid = f"create_{ce}"
            src.append(f"BM {mid}")
            for p in check_bbmodel(mid, core):
                add(ce, f"②BM {p}")
            want_casing = True
        if not want_casing:
            continue
        el = first_item_display(furniture, ce)
        casing = ce if ce in base_casing else f"{ce}_casing"
        if el is None:
            if ce in needs_casing:
                add(ce, "③外壳 家具 ground 变体没有 item_display，外壳不会生成（旋转层只剩转动件）")
            continue
        src.append(f"外壳 create:{casing}")
        if el.get("item") != "create:" + casing:
            # 只有两者模型不同才算问题（gearbox 家具引用本体、插件取 gearbox_casing，模型同为 block/gearbox/block）
            def mpath(i):
                m = (items.get(str(i)) or {}).get("model") or {}
                return m.get("path") if isinstance(m, dict) else None
            if mpath(el.get("item")) != mpath("create:" + casing):
                add(ce, f"③外壳 家具 item_display 引用 {el.get('item')}，但插件取 create:{casing}，两者模型不同")
        for p in check_item(items, casing):
            add(ce, f"③外壳 {p}")

    print(f"检查 {len(gears)} 个传动件（接管 {len(takeover)}，BM {len(gears) - len(takeover)}）")
    for ce in gears:
        print(f"  {ce:34s} {' + '.join(sources.get(ce, []))}")
    if not report:
        print("\n全部放下后外观资源可解析，无缺失。")
        return 0
    print(f"\n缺失清单（{sum(map(len, report.values()))} 项 / {len(report)} 件）：")
    for ce, ps in report.items():
        print(f"- {ce}")
        for p in ps:
            print(f"    {p}")
    return 1


if __name__ == "__main__":
    sys.exit(main())
