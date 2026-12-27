#!/usr/bin/env python3
"""CE 配置一致性校验：YAML 是否自洽、引用的模型/贴图/物品是否都真实存在。

检查项：
  [Y] YAML 语法
  [I] 每个 items.<id>.model.path 指向的模型文件存在（select 时同时校验 when==none 分支与 fallback）
  [B] 每个 blocks.<id>.state.model.path 存在，且 auto_state 用于完整立方体
  [F] 每个 furniture 的 elements[].item 指向已声明的物品 ID
  [G] 每个 furniture ground 变体的 translation.y 让模型底面**不低于地面**（不卡地下；select 取 when==none 分支模型）
  [C] categories 引用的物品/子分类 ID 都真实存在
  [L] 每个 <lang:xxx> 都在 lang.yml 里有键

用法：python tools/check_ce_config.py
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

import yaml

CFG = Path("craftengine/create/configuration")
PACK = Path("craftengine/create")
ASSETS = PACK / "resourcepack" / "assets" / "create"

# [G] 落地容差：单位=格。生成器按 4 位小数取整，手写文件按 3 位（如 0.188 vs
# 精确 0.1875 = 0.0005 误差），故取 0.01 格（= 0.16 像素，肉眼不可见）为阈值；
# 真正"卡在地下"的偏差都在 0.07 以上（mechanical_plough -0.133、encased_fan -0.072）。
GROUND_TOL = 0.01


def model_exists(ns_path: str) -> bool:
    if ":" not in ns_path:
        return True  # 原版路径，跳过
    ns, rest = ns_path.split(":", 1)
    if ns != "create":
        return True
    return (ASSETS / "models" / (rest + ".json")).is_file()


def select_none_path(model: dict) -> str | None:
    """select 模型 when==none 分支的 model.path；非 select / 无该分支返回 None。

    CE 的 minecraft:select(display_context)：cases[when=none] = 家具世界内显示模型，
    fallback = GUI/手持/掉落模型。旧代码只读 model.path，select 会被静默跳过，
    导致曾卡地下的布谷鸟钟失去 [G] 落地校验。
    """
    if not isinstance(model, dict) or model.get("type") != "minecraft:select":
        return None
    for case in model.get("cases") or []:
        if isinstance(case, dict) and case.get("when") == "none":
            return ((case.get("model") or {}).get("path"))
    return None


def _check_model_path(iid: str, label: str, sub: dict) -> list[str]:
    """校验单个模型节点（含 path/generation），返回 [I] 失败列表。"""
    out: list[str] = []
    path = sub.get("path")
    gen = sub.get("generation")
    tag = f"[I] {iid}" + (f" {label}" if label else "")
    # CE 官方 item-models「Generation」：设置 generation 后 CE 在 path 处自动生成模型 JSON，
    # 无需手动提供文件。故 path 文件不存在属正常；改为校验 generation 引用的贴图存在。
    # 只有 path 处已有手工模型文件时，generation 才会覆盖美术产出 → 判失败。
    if gen is not None and path:
        if model_exists(path):
            out.append(f"{tag} generation 会覆盖已存在的模型文件: {path}")
        for slot, tex in ((gen.get("textures") or {}) if isinstance(gen, dict) else {}).items():
            if isinstance(tex, str) and tex.startswith("create:") and not \
                    (ASSETS / "textures" / (tex.split(":", 1)[1] + ".png")).is_file():
                out.append(f"{tag} generation 贴图不存在: {slot}={tex}")
    elif path and not model_exists(path):
        out.append(f"{tag} model.path 不存在: {path}")
    return out


def main() -> int:
    fails: list[str] = []

    docs: dict[Path, dict] = {}
    for p in sorted(CFG.rglob("*.yml")):
        try:
            docs[p] = yaml.safe_load(p.read_text(encoding="utf-8")) or {}
        except yaml.YAMLError as e:
            fails.append(f"[Y] {p} 解析失败: {e}")

    items: dict[str, dict] = {}
    blocks: dict[str, dict] = {}
    furniture: dict[str, dict] = {}
    categories: dict[str, dict] = {}
    lang: dict[str, dict] = {}

    for p, d in docs.items():
        for k, v in (d.get("items") or {}).items():
            items[k] = v or {}
        for k, v in (d.get("blocks") or {}).items():
            blocks[k] = v or {}
        for k, v in (d.get("furniture") or {}).items():
            furniture[k] = v or {}
        for k, v in (d.get("categories") or {}).items():
            categories[k] = v or {}
        if d.get("lang"):
            # 按 locale 深合并：多个 lang 文件（手写 lang.yml + lang_generated.yml）并存，
            # generated 只补充自己的键、**不覆盖**手写文件已有的键（与 lang_generated.yml 头部口径一致）。
            # 旧实现 `lang.update(d["lang"])` 会整块替换 zh_cn，导致只写在 lang.yml 里的键（如 goggles）被吞。
            for loc, sub in (d["lang"] or {}).items():
                if isinstance(sub, dict):
                    dst = lang.setdefault(loc, {})
                    for k, v in sub.items():
                        dst.setdefault(k, v)  # 先到先得：手写 lang.yml 先于 generated 载入，故手写键不被覆盖
                else:
                    lang[loc] = sub

    # [I] 物品模型
    for iid, rec in items.items():
        model = rec.get("model") or {}
        if isinstance(model, dict) and model.get("type") == "minecraft:select":
            # select：when==none 分支（家具世界内显示）与 fallback（GUI/手持/掉落）都必须存在
            none_model = {}
            for case in model.get("cases") or []:
                if isinstance(case, dict) and case.get("when") == "none":
                    none_model = case.get("model") or {}
                    break
            fails.extend(_check_model_path(iid, "cases[when=none]", none_model))
            fails.extend(_check_model_path(iid, "fallback", model.get("fallback") or {}))
        else:
            fails.extend(_check_model_path(iid, "", model))
        bh = rec.get("behavior") or {}
        if bh.get("type") == "block_item" and bh.get("block") not in blocks:
            fails.append(f"[I] {iid} block_item 指向未声明的方块: {bh.get('block')}")
        if bh.get("type") == "furniture_item" and bh.get("furniture") not in furniture:
            fails.append(f"[I] {iid} furniture_item 指向未声明的家具: {bh.get('furniture')}")

    # [B] 方块
    for bid, rec in blocks.items():
        st = rec.get("state") or {}
        mp = ((st.get("model") or {}).get("path"))
        if mp and not model_exists(mp):
            fails.append(f"[B] {bid} state.model.path 不存在: {mp}")
        if st.get("auto_state") == "note_block" and mp:
            # note_block 是完整立方体组：模型必须继承 cube_* 或自身填满
            import json
            ns, rest = mp.split(":", 1)
            f = ASSETS / "models" / (rest + ".json")
            if f.is_file():
                d = json.loads(f.read_text(encoding="utf-8"))
                par = (d.get("parent") or "").split(":", 1)[-1]
                els = d.get("elements") or []
                full = False
                if els and len(els) == 1:
                    e = els[0]
                    fr, to = e.get("from"), e.get("to")
                    if fr and to:
                        full = all(fr[i] <= 0.01 and to[i] >= 15.99 for i in range(3))
                if par not in {"block/cube_all", "block/cube", "block/cube_column",
                               "block/orientable", "block/cube_bottom_top"} and not full:
                    fails.append(f"[B] {bid} 用 auto_state: note_block 但模型非完整立方体（CE-1）")

    # [F] 家具元素引用
    for fid, rec in furniture.items():
        for vname, variant in (rec.get("variants") or {}).items():
            for el in (variant or {}).get("elements") or []:
                ref = (el or {}).get("item")
                if ref and ref not in items:
                    fails.append(f"[F] {fid}/{vname} elements.item 未声明为物品: {ref}")
        loot = ((rec.get("loot") or {}).get("arguments") or {}).get("item")
        if loot and loot not in items:
            fails.append(f"[F] {fid} loot.arguments.item 未声明为物品: {loot}")
        if not rec.get("settings") or not rec.get("variants") or not rec.get("loot"):
            fails.append(f"[F] {fid} settings/variants/loot 三者必须同级齐备")

    # [G] 家具落地校准：ground 变体下模型底面不能低于地面（"卡在地下"的成因）
    #
    # 坐标系来自 CE 字节码（见 furniture/components.yml 顶部"坐标口径"）：
    #   item_display 的物品模型**绕展示实体居中**渲染，0..16 的方块模型落在 entity ±0.5；
    #   ground 变体的 origin.y = 目标格底面 → 要让底面贴地必须
    #       (minY - 8) / 16 + translation.y == 0   =>   translation.y = (8 - minY)/16
    #   其中 minY 取模型沿 parent 链的**旋转感知**包围盒最低点（元素 rotation 会把
    #   犁刀/轮子转到地面以下）。只查 ground：wall/ceiling 的 translation 在俯仰之内，
    #   语义不同，不在此项范围。
    try:
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        import gen_ce_config as G  # noqa: E402
    except Exception as e:  # pragma: no cover - 环境缺依赖时不该静默通过
        fails.append(f"[G] 无法导入 gen_ce_config 做落地校验: {e}")
        G = None
    warn: list[str] = []
    if G is not None:
        checked = 0
        for fid, rec in furniture.items():
            ground = (rec.get("variants") or {}).get("ground") or {}
            for el in ground.get("elements") or []:
                el = el or {}
                if el.get("type") not in (None, "item_display"):
                    continue
                tr = el.get("translation")
                ref = el.get("item")
                if tr is None or not ref:
                    continue
                vy = tr if isinstance(tr, (int, float)) else None
                if isinstance(tr, str):
                    parts = [p.strip() for p in tr.split(",")]
                    if len(parts) != 3:
                        fails.append(f"[G] {fid}/ground translation 格式错误: {tr}")
                        continue
                    try:
                        vy = float(parts[1])
                    except ValueError:
                        fails.append(f"[G] {fid}/ground translation 无法解析: {tr}")
                        continue
                model = ((items.get(ref) or {}).get("model") or {})
                if isinstance(model, dict) and model.get("type") == "minecraft:select":
                    # select：取 cases[when=none]（家具世界内显示）的 model.path，
                    # 否则布谷鸟钟等 select 物品会被静默跳过、失去落地校验。
                    mpath = select_none_path(model)
                else:
                    mpath = model if isinstance(model, str) else model.get("path")
                if not mpath:
                    warn.append(f"[G] {fid}/ground 承载物品 {ref} 没有 model.path，跳过落地校验")
                    continue
                why: list = []
                _plain, rot = G.model_bbox_pair(mpath, why=why)
                if rot is None:
                    warn.append(f"[G] {fid}/ground 模型几何解析不出（{mpath}）："
                                f"{'; '.join(sorted(set(why))) or '未知原因'}，跳过落地校验")
                    continue
                bottom = round((rot[1] - 8.0) / 16.0 + float(vy), 4)
                checked += 1
                if bottom < -GROUND_TOL:
                    want = round((8.0 - rot[1]) / 16.0, 4)
                    fails.append(
                        f"[G] {fid}/ground 模型底面低于地面 {bottom:+.4f} 格"
                        f"（minY={rot[1]:.3f}，当前 translation.y={vy}，应为 {want}）")
        print(f"[G] 落地校验 {checked} 个 ground 元素")

    # [C] 分类引用
    for cid, rec in categories.items():
        for ref in ((rec.get("source") or {}).get("list") or []):
            if isinstance(ref, str) and ref.startswith("#"):
                if ref[1:] not in categories:
                    fails.append(f"[C] {cid} 引用未声明子分类: {ref}")
            elif isinstance(ref, str) and ref not in items:
                fails.append(f"[C] {cid} 引用未声明物品: {ref}")

    # [L] lang 键
    zh = lang.get("zh_cn") or {}
    for p in CFG.rglob("*.yml"):
        for m in re.finditer(r"<lang:([a-zA-Z0-9_.]+)>", p.read_text(encoding="utf-8")):
            if m.group(1) not in zh:
                fails.append(f"[L] {p.name} 引用未登记 lang 键: {m.group(1)}")

    print(f"items {len(items)} / blocks {len(blocks)} / furniture {len(furniture)} / categories {len(categories)}")
    print(f"警告 {len(warn)}（不停机项，逐条列出不静默）")
    for w in warn:
        print("  WARN", w)
    print(f"失败 {len(fails)}")
    for f in fails:
        print("  FAIL", f)
    return 0 if not fails else 1


if __name__ == "__main__":
    sys.exit(main())
