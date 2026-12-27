#!/usr/bin/env python3
"""解析 Create 资源包，产出结构化清单 + 依赖图 + 分类报告。

只读 jar，不修改任何上游文件。产物：
  build/create_manifest.json     逐资源结构化清单
  build/create_asset_report.md   人读报告（四张表）
  build/create_subset.json       按 selection 生成导入子集（可选）

用法：
  python tools/extract_manifest.py --jar upstream/create-1.21.1-6.0.10.jar
  python tools/extract_manifest.py --manifest build/create_manifest.json --select build/selection.yml
"""
from __future__ import annotations

import argparse
import json
import struct
import sys
import zipfile
from collections import defaultdict
from pathlib import Path

# 完整立方体父模型（命中则视为可安全使用 auto_state: note_block/solid）
FULL_CUBE_PARENTS = {
    "block/cube", "block/cube_all", "block/cube_column", "block/cube_bottom_top",
    "block/cube_directional", "block/cube_mirrored", "block/orientable",
    "block/orientable_with_bottom", "block/cube_top",
}
# 能继承无 elements 的「几何来自父模型」标记
VANILLA_PREFIXES = ("block/", "item/")


def png_size(data: bytes) -> tuple[int, int]:
    """从 PNG IHDR 读宽高，无需 PIL。"""
    if len(data) < 24 or data[:8] != b"\x89PNG\r\n\x1a\n":
        return (0, 0)
    w, h = struct.unpack(">II", data[16:24])
    return (int(w), int(h))


def norm_model(path: str) -> str:
    """create:block/x -> create:block/x（保留命名空间，便于打印）。"""
    return path


def model_file(ns_path: str) -> str:
    """create:block/x -> assets/create/models/block/x.json"""
    if ":" in ns_path:
        ns, rest = ns_path.split(":", 1)
    else:
        ns, rest = "minecraft", ns_path
    return f"assets/{ns}/models/{rest}.json"


def tex_file(ns_path: str) -> str:
    """create:block/x -> assets/create/textures/block/x.png"""
    if ":" in ns_path:
        ns, rest = ns_path.split(":", 1)
    else:
        ns, rest = "minecraft", ns_path
    return f"assets/{ns}/textures/{rest}.png"


class JarIndex:
    def __init__(self, jar: Path):
        self.zip = zipfile.ZipFile(jar)
        self.names = set(self.zip.namelist())
        self._json_cache: dict[str, dict | None] = {}

    def has(self, name: str) -> bool:
        return name in self.names

    def read(self, name: str) -> bytes:
        return self.zip.read(name)

    def json(self, name: str) -> dict | None:
        if name not in self._json_cache:
            if not self.has(name):
                self._json_cache[name] = None
            else:
                try:
                    self._json_cache[name] = json.loads(self.read(name).decode("utf-8"))
                except (json.JSONDecodeError, UnicodeDecodeError):
                    self._json_cache[name] = None
        return self._json_cache[name]


def list_assets(idx: JarIndex) -> dict[str, list[str]]:
    out: dict[str, list[str]] = defaultdict(list)
    for n in sorted(idx.names):
        if not n.startswith("assets/create/"):
            continue
        if n.endswith("/"):
            continue
        parts = n.split("/")
        # assets/create/<kind>/...
        kind = parts[2] if len(parts) > 2 else ""
        out[kind].append(n)
    return out


def parse_model(idx: JarIndex, ns_path: str, seen: set[str] | None = None) -> dict:
    """递归解析 parent 链，聚合 textures / elements 统计 / 末端父模型。"""
    seen = seen or set()
    if ns_path in seen:
        return {"cycle": True}
    seen.add(ns_path)

    f = model_file(ns_path)
    data = idx.json(f)
    if data is None:
        return {"exists": False, "path": ns_path, "file": f}

    elements = data.get("elements") or []
    textures = data.get("textures") or {}
    parent = data.get("parent")

    resolved: dict[str, str] = {}
    chain: list[str] = []
    tail = None
    p = parent
    guard = 0
    while p and guard < 16:
        guard += 1
        chain.append(p)
        if p.startswith("create:"):
            sub = parse_model(idx, p, seen)
            if sub.get("exists"):
                resolved.update({k: v for k, v in (sub.get("raw_textures") or {}).items()})
                if sub.get("elements", 0) > 0:
                    elements = elements or sub.get("_elements_raw") or []
                p = sub.get("parent")
                tail = p or sub.get("tail")
                continue
            else:
                tail = p
                break
        else:  # vanilla 父模型
            tail = p
            break

    raw_textures = {k: v for k, v in textures.items() if isinstance(v, str)}
    # 只保留本层未解析的
    for k, v in raw_textures.items():
        resolved.setdefault(k, v)

    def element_stats(el_list):
        if not el_list:
            return {"count": 0, "fills_cube": False, "has_rotation": False}
        fills = False
        rot = False
        for e in el_list:
            if "rotation" in e:
                rot = True
            try:
                fr, to = e["from"], e["to"]
                if (fr[0] <= 0.01 and fr[1] <= 0.01 and fr[2] <= 0.01
                        and to[0] >= 15.99 and to[1] >= 15.99 and to[2] >= 15.99):
                    fills = True
            except (KeyError, IndexError, TypeError):
                pass
        return {"count": len(el_list), "fills_cube": fills and len(el_list) == 1, "has_rotation": rot}

    st = element_stats(elements)
    return {
        "exists": True,
        "path": ns_path,
        "file": f,
        "parent": parent,
        "parent_chain": chain,
        "tail": tail,
        "cycle": False,
        "element_count": st["count"],
        "fills_cube": st["fills_cube"],
        "has_rotation": st["has_rotation"],
        "textures": resolved,
        "raw_textures": raw_textures,
        "_elements_raw": elements,
    }


def is_irregular_item(item_model: dict) -> bool:
    """不规则物品判据：item 模型 parent 指向 create:block/* 或自身含 elements。"""
    if not item_model.get("exists"):
        return False
    par = item_model.get("parent") or ""
    if par.startswith("create:block/"):
        return True
    if item_model.get("element_count", 0) > 0:
        return True
    return False


def item_kind(item_model: dict) -> str:
    if not item_model.get("exists"):
        return "missing"
    if is_irregular_item(item_model):
        return "irregular(复用方块模型)"
    par = item_model.get("parent") or ""
    if par.endswith("item/generated") or par == "item/generated":
        return "generated(2D)"
    if par.endswith("item/handheld"):
        return "handheld(2D)"
    if item_model.get("element_count", 0) > 0:
        return "elements(3D 自建)"
    return f"other({par})"


def _strip_ns(model_path: str) -> str:
    """minecraft:block/cube_all -> block/cube_all；create:block/x -> block/x。"""
    if model_path and ":" in model_path:
        return model_path.split(":", 1)[1]
    return model_path or ""


def is_full_cube_by_parent(tails: list[str]) -> bool:
    """父模型全部落在原版完整立方体集合内（允许 minecraft: 前缀）。"""
    if not tails:
        return False
    return all(_strip_ns(t) in FULL_CUBE_PARENTS for t in tails)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar")
    ap.add_argument("--out", default="build/create_manifest.json")
    ap.add_argument("--report", default="build/create_asset_report.md")
    ap.add_argument("--select")
    ap.add_argument("--manifest")
    args = ap.parse_args()

    if not args.jar:
        print("本阶段仅实现 --jar 模式（--select 待清单产出后再用）", file=sys.stderr)
        return 2

    jar = Path(args.jar)
    idx = JarIndex(jar)
    kinds = list_assets(idx)

    blockstates = [n for n in kinds.get("blockstates", []) if n.endswith(".json")]
    block_models = [n for n in kinds.get("models", []) if "/models/block/" in n and n.endswith(".json")]
    item_models = [n for n in kinds.get("models", []) if "/models/item/" in n and n.endswith(".json")]

    # --- 贴图 ---
    textures: dict[str, dict] = {}
    for n in kinds.get("textures", []):
        if not n.endswith(".png"):
            continue
        w, h = png_size(idx.read(n))
        mcmeta = n + ".mcmeta"
        frames = None
        if h and w and h > w:
            frames = h // w
        textures[n] = {
            "w": w, "h": h, "frames_by_ratio": frames,
            "mcmeta": idx.has(mcmeta), "refs": 0,
        }

    # --- 方块 ---
    blocks: dict[str, dict] = {}
    for bs in blockstates:
        bid = Path(bs).stem
        data = idx.json(bs) or {}
        models: set[str] = set()
        axes: set[str] = set()
        facings: set[str] = set()
        variant_count = 0
        variants = data.get("variants")
        if isinstance(variants, dict):
            variant_count = len(variants)
            for key, v in variants.items():
                for part in key.split(","):
                    if part.startswith("axis="):
                        axes.add(part.split("=", 1)[1])
                    if part.startswith("facing="):
                        facings.add(part.split("=", 1)[1])
                entries = v if isinstance(v, list) else [v]
                for e in entries:
                    if isinstance(e, dict) and e.get("model"):
                        models.add(e["model"])
        mp = data.get("multipart")
        if isinstance(mp, list):
            variant_count = len(mp)
            for case in mp:
                apply = case.get("apply")
                entries = apply if isinstance(apply, list) else [apply]
                for e in entries:
                    if isinstance(e, dict) and e.get("model"):
                        models.add(e["model"])

        parsed = [parse_model(idx, m) for m in sorted(models)]
        elem_counts = [p.get("element_count", 0) for p in parsed if p.get("exists")]
        fills = [p.get("fills_cube") for p in parsed if p.get("exists")]
        tails = {(p.get("tail") or "") for p in parsed if p.get("exists")}

        # 方块是否完整立方体：自身 elements 填满，或父模型是原版 cube_*（剥命名空间比较）
        full_cube = bool(fills) and all(fills)
        if not any(elem_counts) and tails:
            full_cube = is_full_cube_by_parent([t for t in tails if t])

        item_model_path = f"create:item/{bid}"
        item = parse_model(idx, item_model_path)

        blocks[bid] = {
            "blockstate": bs,
            "variant_count": variant_count,
            "models": sorted(models),
            "axes": sorted(axes),
            "facings": sorted(facings),
            "element_count_max": max(elem_counts) if elem_counts else 0,
            "is_full_cube": bool(full_cube),
            "tail_parents": sorted(t for t in tails if t),
            "has_item_model": item.get("exists", False),
            "item_kind": item_kind(item),
            "is_irregular_item": is_irregular_item(item),
            "missing_models": [p["path"] for p in parsed if not p.get("exists")],
        }

    # --- 物品（无同名方块的独立物品） ---
    items: dict[str, dict] = {}
    for im in item_models:
        iid = Path(im).stem
        m = parse_model(idx, f"create:item/{iid}")
        items[iid] = {
            "file": im,
            "parent": m.get("parent"),
            "kind": item_kind(m),
            "irregular": is_irregular_item(m),
            "element_count": m.get("element_count", 0),
            "textures": m.get("textures", {}),
        }

    # --- 引用的贴图统计 + 缺失贴图 ---
    # 原版 atlas 会把「基础贴图 + 调色板」合成变体（如 create:trims/items/x_amethyst），
    # 这些文件本就不在 jar 内，不能算缺失。先把 atlas 的 paletted 前缀收集起来。
    atlas_generated_prefixes: set[str] = set()
    for n in idx.names:
        if not (n.startswith("assets/minecraft/atlases/") and n.endswith(".json")):
            continue
        d = idx.json(n) or {}
        for s in d.get("sources", []):
            if s.get("type") == "paletted_permutations":
                for t in s.get("textures", []):
                    atlas_generated_prefixes.add(t)

    def is_atlas_generated(tp: str) -> bool:
        return any(tp.startswith(p) for p in atlas_generated_prefixes)

    missing_textures: set[str] = set()
    atlas_textures: set[str] = set()
    vanilla_textures: set[str] = set()
    for group in (blocks.values(), items.values()):
        for rec in group:
            if "textures" in rec:
                texs = rec["textures"]
            else:
                # blocks 记录里没有 textures 字段，从模型补
                texs = {}
                for mp in rec.get("models", []):
                    texs.update(parse_model(idx, mp).get("textures", {}))
            for _, tp in texs.items():
                if not isinstance(tp, str) or tp.startswith("#"):
                    continue
                # 无命名空间前缀 = 指向 minecraft:（原版贴图，不在本 jar 内）
                ns = tp.split(":", 1)[0] if ":" in tp else "minecraft"
                if ns == "minecraft":
                    vanilla_textures.add(tp)
                    continue
                tf = tex_file(tp)
                if idx.has(tf):
                    textures[tf]["refs"] = textures.get(tf, {}).get("refs", 0) + 1
                elif is_atlas_generated(tp):
                    atlas_textures.add(tp)
                else:
                    missing_textures.add(tp)

    # --- 语言 ---
    lang = {}
    for ln in ("en_us", "zh_cn"):
        f = f"assets/create/lang/{ln}.json"
        d = idx.json(f) or {}
        lang[ln] = {
            k: v for k, v in d.items()
            if k.startswith(("block.create.", "item.create."))
        }

    # --- 音效 ---
    sounds_raw = idx.json("assets/create/sounds.json") or {}
    sounds = {k: v for k, v in sounds_raw.items()}

    counts = {
        "blockstates": len(blockstates),
        "block_models": len(block_models),
        "item_models": len(item_models),
        "textures": len(textures),
        "textures_animated_ratio": sum(1 for t in textures.values() if t["frames_by_ratio"]),
        "textures_with_mcmeta": sum(1 for t in textures.values() if t["mcmeta"]),
        "lang_keys_en": len(lang["en_us"]),
        "sounds": len(sounds),
    }

    manifest = {
        "jar": str(jar),
        "counts": counts,
        "blocks": blocks,
        "items": items,
        "textures": textures,
        "animated_textures": sorted(t for t, v in textures.items() if v["frames_by_ratio"] or v["mcmeta"]),
        "missing_textures": sorted(missing_textures),
        "atlas_generated_textures": sorted(atlas_textures),
        "vanilla_textures": sorted(vanilla_textures),
        "lang": lang,
        "sounds_events": sorted(sounds),
    }
    Path(args.out).write_text(json.dumps(manifest, ensure_ascii=False, indent=1), encoding="utf-8")

    # --- 报告 ---
    irr_items = [i for i, v in items.items() if v["irregular"]]
    irr_blocks = [b for b, v in blocks.items() if v["is_irregular_item"]]
    full_cubes = [b for b, v in blocks.items() if v["is_full_cube"]]
    axed = [b for b, v in blocks.items() if v["axes"] and not v["is_full_cube"]]
    shared = {t: v for t, v in textures.items() if v["refs"] >= 2}

    L: list[str] = []
    L.append("# Create 6.0.10 资源解析报告\n")
    L.append("## 0. 规模\n")
    L.append("| 项 | 数量 |\n| --- | --- |")
    for k, v in counts.items():
        L.append(f"| {k} | {v} |")

    L.append("\n## 1. 不规则物品（item 模型复用方块模型 → CE 用 `path: create:block/<id>`）\n")
    L.append("| 物品 ID | item 模型 parent | elements | 判定 |\n| --- | --- | --- | --- |")
    for i in sorted(set(irr_items) | set(irr_blocks))[:80]:
        v = items.get(i) or blocks.get(i, {})
        L.append(f"| `{i}` | `{v.get('parent') or '—'}` | {v.get('element_count') or v.get('element_count_max') or 0} | 不规则 |")
    L.append(f"\n合计 **{len(set(irr_items) | set(irr_blocks))}** 项（含方块对应物品）。\n")

    L.append("## 2. 薄片/有轴向部件（**禁止** `auto_state: note_block`，CE-1）\n")
    L.append("| 方块 ID | variants | axis | 自身 elements | 判定 |\n| --- | --- | --- | --- | --- |")
    for b in sorted(axed)[:60]:
        v = blocks[b]
        L.append(f"| `{b}` | {v['variant_count']} | {','.join(v['axes']) or '—'} | {v['element_count_max']} | 非完整立方体 |")
    L.append(f"\n合计 **{len(axed)}** 个带轴方块。\n")

    L.append("## 3. 完整立方体（可用 `auto_state` 进 blocks）\n")
    L.append("| 方块 ID | 父模型 |\n| --- | --- |")
    for b in sorted(full_cubes)[:60]:
        L.append(f"| `{b}` | `{','.join(blocks[b]['tail_parents']) or '自身 elements 填满'}` |")
    L.append(f"\n合计 **{len(full_cubes)}** 个。\n")

    L.append("## 4. 动画贴图（必须连 `.png.mcmeta` 一起搬）\n")
    anim = [t for t, v in textures.items() if v["frames_by_ratio"] or v["mcmeta"]]
    L.append("| 贴图 | 尺寸 | 推断帧数 | mcmeta |\n| --- | --- | --- | --- |")
    for t in anim[:60]:
        v = textures[t]
        L.append(f"| `{t}` | {v['w']}×{v['h']} | {v['frames_by_ratio'] or '—'} | {'✅' if v['mcmeta'] else '❌'} |")
    L.append(f"\n合计 **{len(anim)}** 张。\n")

    L.append("## 5. 共享贴图（被 ≥2 个模型引用）\n")
    L.append("| 贴图 | 引用次数 | 尺寸 |\n| --- | --- | --- |")
    for t, v in sorted(shared.items(), key=lambda x: -x[1]["refs"])[:40]:
        L.append(f"| `{t}` | {v['refs']} | {v['w']}×{v['h']} |")
    L.append(f"\n合计 **{len(shared)}** 张共享贴图。\n")

    L.append("## 6. 缺失引用（模型引用了不存在的贴图/模型）\n")
    if missing_textures:
        for t in sorted(missing_textures)[:40]:
            L.append(f"- 缺失贴图 `{t}`")
    else:
        L.append("- 无（`create:` 命名空间下引用全部落地）\n")
    L.append(f"\n另有 **{len(vanilla_textures)}** 条原版贴图引用（无命名空间前缀 → `minecraft:`，由原版提供，无需导入）：")
    for t in sorted(vanilla_textures)[:12]:
        L.append(f"- `{t}`")
    if len(vanilla_textures) > 12:
        L.append(f"- …… 其余 {len(vanilla_textures) - 12} 条见 manifest.json `vanilla_textures`")
    L.append(f"\n以及 **{len(atlas_textures)}** 条 atlas 合成变体（`paletted_permutations` 在客户端生成，jar 内本无同名文件）：")
    for t in sorted(atlas_textures)[:6]:
        L.append(f"- `{t}`")

    Path(args.report).write_text("\n".join(L) + "\n", encoding="utf-8")
    print(f"manifest -> {args.out}")
    print(f"report   -> {args.report}")
    print("counts   ->", json.dumps(counts, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
