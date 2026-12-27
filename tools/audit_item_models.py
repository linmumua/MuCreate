#!/usr/bin/env python3
"""审计 CE 物品图标模型：与 Create 原版 item 模型对比，找出"图标少半截"的条目。

对每个 items/*.yml 中的物品：
  * 取"图标模型"：minecraft:model → path；minecraft:select(display_context) → fallback
    （fallback 覆盖 gui/手持/掉落；when: none 是家具世界内显示，不算图标）。
  * 在 CE 资源包内解析 parent 链，收集元素（含 neoforge:composite 子模型）、贴图、loader、display.gui。
  * 在原版 jar 内解析 assets/create/models/item/<id>.json 作为基准。

问题分类：
  MISSING   CE 图标元素数 < 原版 item 模型元素数（典型：用了去掉转动件的外壳模型）
  LOADER    CE 链路含 "loader"（原版客户端不支持 neoforge:composite/obj，元素会丢）
  RANGE     元素坐标超出 -16..32（客户端拒绝加载整个模型）
  NOGUI     链路上没有 display.gui，也不以 block/block、item/generated 等原版父模型结尾
  NOMODEL   引用的模型文件不存在
  NOTEX     引用的贴图不存在 / 贴图变量未解析
  DUPID     同一物品 ID 在多个文件中定义

用法：
  python tools/audit_item_models.py               # 审计并写 docs/item-model-audit.md
  python tools/audit_item_models.py --check       # 仅校验（yml/json 可解析、无重复 ID、贴图存在），有错退出码 1
"""
from __future__ import annotations

import json
import sys
import zipfile
from collections import defaultdict
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parent.parent
CFG = ROOT / "craftengine/create/configuration"
ITEMS_DIR = CFG / "items"
PACK = ROOT / "craftengine/create/resourcepack"
JAR = ROOT / "create-1.21.1-6.0.10.jar"
REPORT = ROOT / "docs/item-model-audit.md"

# 原版内置父模型：自带 display（gui 等），链路以它们结尾即视为有 gui 变换
VANILLA_DISPLAY_PARENTS = {
    "minecraft:block/block", "block/block", "minecraft:item/generated", "item/generated",
    "minecraft:item/handheld", "item/handheld", "minecraft:block/cube", "block/cube",
    "minecraft:block/cube_all", "block/cube_all", "minecraft:block/cube_column", "block/cube_column",
    "minecraft:builtin/generated", "builtin/generated",
}


# 原版整方块父模型（elements 在 minecraft 命名空间，不随资源包分发）：按 1 个 6 面立方体计
FULL_CUBE_PARENTS = {"block/cube", "block/cube_all", "block/cube_column", "block/cube_column_horizontal",
                     "block/cube_bottom_top", "block/orientable", "block/cube_directional"}
FULL_CUBE = {"from": [0, 0, 0], "to": [16, 16, 16],
             "faces": {f: {"texture": "#all"} for f in ("north", "south", "east", "west", "up", "down")}}
# 包围盒任一轴小于原版（OBJ 顶点）的该比例 → 判定缺件
BBOX_RATIO = 0.7


def faces_of(els) -> int:
    return sum(len(el.get("faces") or {}) for el in els or [])


def bbox(els):
    if not els:
        return None
    lo = [min(e["from"][i] for e in els) for i in range(3)]
    hi = [max(e["to"][i] for e in els) for i in range(3)]
    return lo, hi


def obj_bbox(jar: zipfile.ZipFile, ref: str):
    """neoforge:obj 的 model 字段（create:models/block/x.obj）→ 顶点包围盒（像素单位）。"""
    ns, p = norm(ref)
    rel = f"assets/{ns}/{p}"
    if rel not in jar.namelist():
        return None
    vs = [list(map(float, ln.split()[1:4])) for ln in jar.read(rel).decode("utf-8").splitlines()
          if ln.startswith("v ")]
    if not vs:
        return None
    return [min(v[i] for v in vs) * 16 for i in range(3)], [max(v[i] for v in vs) * 16 for i in range(3)]


def norm(ref: str) -> tuple[str, str]:
    ns, _, p = ref.partition(":") if ":" in ref else ("minecraft", "", ref)
    return ns, p


class Source:
    """模型/贴图来源：CE 资源包目录或原版 jar。"""

    def __init__(self, pack_dir: Path | None = None, jar: zipfile.ZipFile | None = None):
        self.dir, self.jar = pack_dir, jar
        self._names = set(jar.namelist()) if jar else set()

    def _rel(self, ns: str, kind: str, p: str, ext: str) -> str:
        return f"assets/{ns}/{kind}/{p}{ext}"

    def read_model(self, ref: str):
        ns, p = norm(ref)
        rel = self._rel(ns, "models", p, ".json")
        try:
            if self.jar:
                if rel not in self._names:
                    return None
                return json.loads(self.jar.read(rel).decode("utf-8"))
            f = self.dir / rel
            return json.loads(f.read_text(encoding="utf-8")) if f.is_file() else None
        except json.JSONDecodeError as e:
            return {"__error__": str(e)}

    def has_texture(self, ref: str) -> bool:
        ns, p = norm(ref)
        rel = self._rel(ns, "textures", p, ".png")
        return rel in self._names if self.jar else (self.dir / rel).is_file()


def resolve(src: Source, ref: str, depth: int = 0) -> dict:
    """解析模型链。返回 elements/textures/loader/gui/chain/missing/error。"""
    out = {"elements": None, "textures": {}, "loaders": [], "gui": False, "chain": [],
           "missing": [], "error": None, "vanilla_tail": False}
    cur = ref
    seen = set()
    while cur and depth < 32:
        depth += 1
        if cur in seen:
            out["error"] = f"parent 循环 {cur}"
            break
        seen.add(cur)
        ns, _ = norm(cur)
        if ns == "minecraft" or cur.startswith("builtin/"):
            # 原版父模型：不在资源包里，视为提供 display
            out["chain"].append(cur)
            if out["elements"] is None and norm(cur)[1] in FULL_CUBE_PARENTS:
                out["elements"] = [FULL_CUBE]
            if cur in VANILLA_DISPLAY_PARENTS or ("minecraft:" + cur) in VANILLA_DISPLAY_PARENTS \
                    or cur.startswith("minecraft:block/") or cur.startswith("block/") \
                    or cur.startswith("minecraft:item/") or cur.startswith("item/"):
                out["vanilla_tail"] = True
            break
        m = src.read_model(cur)
        out["chain"].append(cur)
        if m is None:
            out["missing"].append(cur)
            break
        if "__error__" in m:
            out["error"] = f"{cur}: {m['__error__']}"
            break
        for k, v in (m.get("textures") or {}).items():
            out["textures"].setdefault(k, v)
        if m.get("loader"):
            out["loaders"].append(f"{cur}={m['loader']}")
            if m.get("model") and "obj" not in out:
                out["obj"] = m["model"]
        if (m.get("display") or {}).get("gui") is not None:
            out["gui"] = True
            out.setdefault("gui_scale", (m["display"]["gui"].get("scale") or [1, 1, 1]))
        if out["elements"] is None and m.get("elements") is not None:
            out["elements"] = list(m["elements"])
        if out["elements"] is None and m.get("children"):
            els = []
            for child in (m["children"] or {}).values():
                if isinstance(child, dict):
                    if child.get("elements"):
                        els.extend(child["elements"])
                    elif child.get("parent"):
                        sub = resolve(src, child["parent"], depth)
                        els.extend(sub["elements"] or [])
                        for k, v in sub["textures"].items():
                            out["textures"].setdefault(k, v)
            out["elements"] = els
        cur = m.get("parent")
    if out["vanilla_tail"]:
        out["gui"] = True
    return out


def texture_problems(src: Source, res: dict) -> list[str]:
    probs = []
    tex = res["textures"]
    keys = set()
    for el in res["elements"] or []:
        if el is FULL_CUBE:
            continue  # 原版整方块占位，贴图变量由原版父模型定义
        for face in (el.get("faces") or {}).values():
            t = face.get("texture")
            if t:
                keys.add(t)
    keys.update(v for v in tex.values())
    for k in keys:
        v, hops = k, 0
        while isinstance(v, str) and v.startswith("#") and hops < 16:
            v = tex.get(v[1:])
            hops += 1
        if v is None:
            # 只把元素实际用到的贴图变量算问题
            if k.startswith("#") and any(k == f.get("texture") for el in res["elements"] or []
                                         if el is not FULL_CUBE
                                         for f in (el.get("faces") or {}).values()):
                probs.append(f"变量 {k} 未解析")
            continue
        if isinstance(v, str) and not v.startswith("#") and norm(v)[0] != "minecraft":
            if not src.has_texture(v):
                probs.append(f"贴图缺失 {v}")
    return sorted(set(probs))


def out_of_range(els) -> int:
    n = 0
    for el in els or []:
        for c in list(el.get("from", [])) + list(el.get("to", [])):
            if c < -16 or c > 32:
                n += 1
                break
    return n


def load_items() -> tuple[dict, dict, list[str]]:
    items, where, errs = {}, defaultdict(list), []
    for p in sorted(ITEMS_DIR.glob("*.yml")):
        try:
            d = yaml.safe_load(p.read_text(encoding="utf-8")) or {}
        except yaml.YAMLError as e:
            errs.append(f"[Y] {p.name}: {e}")
            continue
        for k, v in (d.get("items") or {}).items():
            where[k].append(p.name)
            items[k] = (v or {}, p.name)
    return items, where, errs


def icon_model(model: dict) -> tuple[str | None, dict | None]:
    if not isinstance(model, dict):
        return None, None
    if model.get("type") == "minecraft:select":
        fb = model.get("fallback") or {}
        return fb.get("path"), fb.get("generation")
    return model.get("path"), model.get("generation")


def audit() -> tuple[list[dict], list[str]]:
    items, where, errs = load_items()
    ce = Source(pack_dir=PACK)
    van = Source(jar=zipfile.ZipFile(JAR))
    rows = []
    for iid, (cfg, fname) in sorted(items.items()):
        path, gen = icon_model(cfg.get("model"))
        row = {"id": iid, "file": fname, "path": path, "issues": [], "ce_n": None, "van_n": None,
               "van_ref": None, "detail": []}
        if len(where[iid]) > 1:
            row["issues"].append("DUPID")
            row["detail"].append("定义于 " + ", ".join(where[iid]))
        if not path:
            row["issues"].append("NOMODEL")
            rows.append(row)
            continue
        if gen and ce.read_model(path) is None:
            # CE generation 运行期生成：按 generation 内容解析
            res = {"elements": None, "textures": dict(gen.get("textures") or {}), "loaders": [],
                   "gui": True, "chain": [path, gen.get("parent")], "missing": [], "error": None}
            sub = resolve(ce, gen.get("parent")) if gen.get("parent") else None
            if sub:
                res["elements"] = sub["elements"]
                res["missing"] = sub["missing"]
        else:
            res = resolve(ce, path)
        row["ce_n"] = len(res["elements"] or [])
        if res["missing"]:
            row["issues"].append("NOMODEL")
            row["detail"].append("缺模型 " + ", ".join(res["missing"]))
        if res["error"]:
            row["issues"].append("NOMODEL")
            row["detail"].append(res["error"])
        if res["loaders"]:
            row["issues"].append("LOADER")
            row["detail"].append("; ".join(res["loaders"]))
        if out_of_range(res["elements"]):
            row["issues"].append("RANGE")
            row["detail"].append(f"{out_of_range(res['elements'])} 个元素越界")
        if not res["gui"] and res["elements"]:
            row["issues"].append("NOGUI")
        tp = texture_problems(ce, res)
        if tp:
            row["issues"].append("NOTEX")
            row["detail"].extend(tp)
        # 原版基准
        short = iid.split(":", 1)[1]
        vref = f"create:item/{short}"
        vm = van.read_model(vref)
        if vm is not None:
            vres = resolve(van, vref)
            row["van_ref"] = vres["chain"][1] if len(vres["chain"]) > 1 and not vm.get("elements") else vref
            row["van_n"] = len(vres["elements"] or [])
            if vres["loaders"]:
                row["detail"].append("原版用 " + "; ".join(vres["loaders"]))
            ce_f, van_f = faces_of(res["elements"]), faces_of(vres["elements"])
            if row["van_n"] and (row["ce_n"] < row["van_n"] or ce_f < van_f):
                row["issues"].append("MISSING")
                if ce_f < van_f and row["ce_n"] >= row["van_n"]:
                    row["detail"].append(f"面数 {ce_f} < 原版 {van_f}")
            elif vres.get("obj") and not row["van_n"]:
                # 原版是 OBJ：用顶点包围盒对比，任一轴小于 BBOX_RATIO 视为缺件
                ob, cb = obj_bbox(van.jar, vres["obj"]), bbox(res["elements"])
                if ob and cb:
                    for i in range(3):
                        # 按各自 display.gui.scale 换算成 GUI 中的实际尺寸再比（体素模型常缩小坐标、放大 scale）
                        osz = (ob[1][i] - ob[0][i]) * vres.get("gui_scale", [0.625] * 3)[i]
                        csz = (cb[1][i] - cb[0][i]) * res.get("gui_scale", [0.625] * 3)[i]
                        if osz > 0 and csz < osz * BBOX_RATIO:
                            row["issues"].append("MISSING")
                            row["detail"].append(f"包围盒 {'xyz'[i]} 轴 {csz:.1f} < OBJ {osz:.1f}")
                            break
        rows.append(row)
    return rows, errs


def write_report(rows: list[dict], errs: list[str]) -> None:
    by = defaultdict(list)
    for r in rows:
        for i in r["issues"]:
            by[i].append(r)
    lines = ["# 物品图标模型审计", "",
             "由 `python tools/audit_item_models.py` 生成。图标模型 = items yml 中 `minecraft:model.path`，"
             "或 `minecraft:select` 的 `fallback`（`when: none` 为家具世界内显示，不参与审计）。", "",
             f"物品总数：{len(rows)}", ""]
    lines += ["| 分类 | 含义 | 数量 |", "|---|---|---|"]
    meaning = {"MISSING": "元素数少于原版 item 模型（缺件）", "LOADER": "链路含 neoforge loader",
               "RANGE": "元素坐标超出 -16..32", "NOGUI": "无 display.gui", "NOMODEL": "模型不存在/解析失败",
               "NOTEX": "贴图缺失/变量未解析", "DUPID": "ID 重复定义"}
    for k, m in meaning.items():
        lines.append(f"| {k} | {m} | {len(by[k])} |")
    if errs:
        lines += ["", "## YAML 解析错误", ""] + [f"- {e}" for e in errs]
    for k in meaning:
        if not by[k]:
            continue
        lines += ["", f"## {k}", "", "| 物品 | 文件 | 图标模型 | CE 元素 | 原版元素 | 原版模型 | 说明 |",
                  "|---|---|---|---|---|---|---|"]
        for r in by[k]:
            lines.append(f"| {r['id']} | {r['file']} | {r['path']} | {r['ce_n']} | {r['van_n']} | "
                         f"{r['van_ref'] or '-'} | {'; '.join(r['detail']) or '-'} |")
    lines += ["", NOTES.strip()]
    REPORT.parent.mkdir(parents=True, exist_ok=True)
    REPORT.write_text("\n".join(lines) + "\n", encoding="utf-8")


NOTES = """
## 根因与修复记录（手写，随脚本输出）

### 根因
1. **图标用了家具外壳模型（缺件）**：为防止世界内重影，家具 item_display 用去掉转动件/门/指针的
   `block/*/block` 外壳；物品 `model.path` 直接复用了同一外壳，图标就少了零件。
   涉及 cuckoo_clock、mysterious_cuckoo_clock（缺门/指针 4 件）、gearbox（缺 2 根轴）、
   mechanical_roller（只剩整格外壳，缺滚筒）。
2. **上游 item 模型是 neoforge:obj，原版客户端不渲染**：CE 侧换成了体素/外壳替代品，但 radial_chassis
   的 `base` 只有上下 2 个面（侧面由 connected-texture 补），图标缺 4 个侧面；blaze_burner 的体素模型
   无 display.gui，GUI 用的是默认变换，与上游 `[30,315,0] ×0.7` 不一致。
3. GUI 裁剪不是原因：CE 26.8 `oversized_in_gui` 默认 true；全部元素坐标都在 -16..32 内（RANGE=0）。

### 修复方式
- 物品改为 `minecraft:select` + `display_context`：`when: none`（家具 item_display，`display_transform: none`）
  仍指向原外壳模型，世界内显示不变；`fallback`（GUI/手持/掉落）指向新的 `create:item/<id>`。
- 新增 `models/item/cuckoo_clock.json`（parent 上游完整 `block/cuckoo_clock/item`，14 元素）、
  `mechanical_roller.json`（parent 体素化完整 `create_mechanical_roller_item` + 上游 display）、
  `radial_chassis.json`（与上游一致：`block/cube_column` + end/side）、
  `blaze_burner.json`（体素模型 + 上游 display.gui）、`gearbox.json`（parent `block/gearbox/item`，5 元素）。

### 未改
- **gearbox**：物品定义在 `items/components.yml`（本任务不可改）。模型 `create:item/gearbox` 已就绪，
  需主代理把 model 改为 select（none → `create:block/gearbox/block`，fallback → `create:item/gearbox`）。
  注意 `KineticCasingCEConfigTest.encasedShowCasingOnly` 直接读 `model.path`，改成 select 后需同步测试
  （读 `cases[none].model.path`）。
- **NOGUI 的 `*_casing` 承载物品**：无 behavior、不进分类，只给家具 `display_transform: none` 用，
  不在创造栏出现，按设计不加 GUI 变换。
"""


def check() -> int:
    """全量校验：yml 可解析、items 无重复 ID、所有模型 json 可解析且贴图存在。"""
    fails = []
    for p in sorted(CFG.rglob("*.yml")):
        try:
            yaml.safe_load(p.read_text(encoding="utf-8"))
        except yaml.YAMLError as e:
            fails.append(f"[Y] {p.relative_to(ROOT)}: {e}")
    _, where, _ = load_items()
    for k, fs in where.items():
        if len(fs) > 1:
            fails.append(f"[D] 重复 ID {k}: {fs}")
    ce = Source(pack_dir=PACK)
    n = 0
    for f in sorted((PACK / "assets").rglob("models/**/*.json")):
        n += 1
        try:
            m = json.loads(f.read_text(encoding="utf-8"))
        except json.JSONDecodeError as e:
            fails.append(f"[J] {f.relative_to(ROOT)}: {e}")
            continue
        for k, v in (m.get("textures") or {}).items():
            if isinstance(v, str) and not v.startswith("#") and norm(v)[0] != "minecraft" \
                    and not ce.has_texture(v):
                fails.append(f"[T] {f.relative_to(ROOT)}: {k}={v} 贴图不存在")
    for x in fails:
        print(x)
    print(f"校验 {n} 个模型 json、{len(where)} 个物品 ID：{'失败 ' + str(len(fails)) if fails else '通过'}")
    return 1 if fails else 0


def main() -> int:
    if "--check" in sys.argv:
        return check()
    rows, errs = audit()
    write_report(rows, errs)
    cnt = defaultdict(int)
    for r in rows:
        for i in r["issues"]:
            cnt[i] += 1
    print(f"物品 {len(rows)}，问题分布：{dict(cnt)} → {REPORT.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
