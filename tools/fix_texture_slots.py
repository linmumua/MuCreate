"""扫描并修复 Create 资源包模型里的纹理槽位问题。

检查范围：`craftengine/create/resourcepack/assets/*/models/**/*.json`

按 Minecraft 模型语义检查四类问题：
1. `textures` 里以 `#` 开头的槽位别名，最终是否指向一张真实存在的贴图；
2. `elements[*].faces.*.texture` 里的 `#` 引用，是否能在本模型 + `parent` 链上解析；
3. 槽位别名是否成环；
4. 解析出的实际贴图（`create:block/xxx`）是否存在对应 `.png`。

默认只报告（dry-run），加 `--fix` 才写入。修复规则是显式登记的语义映射，
不做“按文件名猜贴图”的兜底，避免把变体模型修成同一张图。

用法：
    python tools/fix_texture_slots.py               # 只报告
    python tools/fix_texture_slots.py --fix         # 应用已登记的修复
    python tools/fix_texture_slots.py --check       # 只做自检，退出码表示是否有问题
"""

import argparse
import json
import os
import re
import sys
from collections import OrderedDict, defaultdict

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(ROOT, "craftengine", "create", "resourcepack", "assets")
CONFIG = os.path.join(ROOT, "craftengine", "create", "configuration")
REPORT = os.path.join(ROOT, "build", "texture_slot_report.md")

# 原版父模型：这些父模型不在资源包内，但 Minecraft 自带，不算缺失。
VANILLA_PARENTS = {
    "block/block",
    "block/air",
    "block/cube",
    "block/cube_all",
    "block/cube_column",
    "block/cube_column_horizontal",
    "block/cube_bottom_top",
    "block/cube_top",
    "block/orientable",
    "block/orientable_with_bottom",
    "block/cross",
    "block/tinted_cross",
    "block/slab",
    "block/slab_top",
    "block/stairs",
    "block/inner_stairs",
    "block/outer_stairs",
    "block/fence_post",
    "block/fence_side",
    "block/fence_inventory",
    "block/template_wall_post",
    "block/template_wall_side",
    "block/template_wall_side_tall",
    "block/template_glass_pane_post",
    "block/template_glass_pane_noside",
    "block/template_glass_pane_noside_alt",
    "block/template_glass_pane_side",
    "block/template_glass_pane_side_alt",
    "block/thin_block",
    "block/template_rail_raised_ne",
    "block/template_rail_raised_sw",
    "block/rail_flat",
    "block/rail_curved",
    "item/generated",
    "item/handheld",
    "builtin/generated",
}

# 显式修复表：只有语义明确的槽位才写在这里。
# 键：(模型 id, 槽位名)；值：(贴图路径, 判断依据)。
# 依据来自上游 Create 6.0.10 的 item/mechanical_bearing.json 等模型，
# 以及 models/create_mechanical_bearing.bbmodel 里的贴图命名。
EXPLICIT_FIXES = {
    ("create:block/bearing/item", "bearing_side"): (
        "create:block/mechanical_bearing_side",
        "bearing/item 是机械轴承的基础模型；上游 item/mechanical_bearing 提供 side=mechanical_bearing_side",
    ),
    ("create:block/bearing/item", "particle"): (
        "create:block/mechanical_bearing_side",
        "particle 跟随 bearing_side，使用机械轴承侧面贴图",
    ),
}

# 语义贴图校正：槽位本身能解析，但贴图与同语义方块模型不一致。
# 键：(模型 id, 槽位名)；值：(期望旧值, 新值, 依据)。只有旧值完全匹配才改，保证幂等。
EXPLICIT_TEXTURE_SWAPS = {
    ("create:block/bearing/item_clockwork_bearing", "gearbox"): (
        "create:block/gearbox",
        "create:block/brass_gearbox",
        "钟表轴承方块模型 block/clockwork_bearing 的 back 是 brass_gearbox，上游 item/clockwork_bearing 同",
    ),
}


class Model:
    __slots__ = ("ns", "rel", "key", "path", "data", "parent", "textures", "elements")

    def __init__(self, ns, rel, path, data):
        self.ns = ns
        self.rel = rel
        self.key = "%s:%s" % (ns, rel)
        self.path = path
        self.data = data
        self.parent = data.get("parent") or None
        tex = data.get("textures")
        self.textures = tex if isinstance(tex, dict) else {}
        els = data.get("elements")
        self.elements = els if isinstance(els, list) else []


def split_id(ref):
    """'create:block/x' / 'block/x' -> ('create'|'minecraft', 'block/x')。"""
    ns, sep, rel = ref.partition(":")
    if not sep:
        return "minecraft", ref
    return ns, rel


def load_models():
    models = {}
    for ns in sorted(os.listdir(ASSETS)):
        models_root = os.path.join(ASSETS, ns, "models")
        if not os.path.isdir(models_root):
            continue
        for dirpath, _, filenames in os.walk(models_root):
            for name in filenames:
                if not name.endswith(".json"):
                    continue
                path = os.path.join(dirpath, name)
                rel = os.path.relpath(path, models_root).replace(os.sep, "/")[:-5]
                try:
                    with open(path, "r", encoding="utf-8-sig") as f:
                        data = json.load(f, object_pairs_hook=OrderedDict)
                except Exception as exc:  # noqa: BLE001
                    print("[WARN] JSON 解析失败：%s（%s）" % (os.path.relpath(path, ROOT), exc))
                    continue
                models["%s:%s" % (ns, rel)] = Model(ns, rel, path, data)
    return models


def texture_files():
    """返回 (本地贴图集合, jar 内贴图集合)，均为相对 textures/ 的路径。"""
    local = set()
    for ns in os.listdir(ASSETS):
        root = os.path.join(ASSETS, ns, "textures")
        if not os.path.isdir(root):
            continue
        for dirpath, _, filenames in os.walk(root):
            for name in filenames:
                if not name.endswith(".png"):
                    continue
                rel = os.path.relpath(os.path.join(dirpath, name), root).replace(os.sep, "/")
                local.add("%s:%s" % (ns, rel))
    jar = set()
    jar_path = os.path.join(ROOT, "create-1.21.1-6.0.10.jar")
    if os.path.isfile(jar_path):
        import zipfile
        with zipfile.ZipFile(jar_path) as z:
            for name in z.namelist():
                if name.startswith("assets/") and "/textures/" in name and not name.endswith("/"):
                    _, _, rest = name.partition("/")
                    ns, _, rel = rest.partition("/textures/")
                    jar.add("%s:%s" % (ns, rel))
    return local, jar


def _walk_strings(node, out):
    if isinstance(node, str):
        out.add(node)
    elif isinstance(node, dict):
        for value in node.values():
            _walk_strings(value, out)
    elif isinstance(node, list):
        for value in node:
            _walk_strings(value, out)


def config_referenced_strings():
    """收集 CE 配置里出现的全部字符串值（用于判断哪些模型会被直接加载）。"""
    values = set()
    try:
        import yaml
    except ImportError:  # 没有 PyYAML 时退回逐行匹配
        pattern = re.compile(r"['\"]?([a-zA-Z0-9_]+:[A-Za-z0-9_./-]+)")
        for dirpath, _, filenames in os.walk(CONFIG):
            for name in filenames:
                if not name.endswith((".yml", ".yaml")):
                    continue
                with open(os.path.join(dirpath, name), "r", encoding="utf-8-sig") as f:
                    for line in f:
                        values.update(pattern.findall(line))
        return values
    for dirpath, _, filenames in os.walk(CONFIG):
        for name in filenames:
            if not name.endswith((".yml", ".yaml")):
                continue
            with open(os.path.join(dirpath, name), "r", encoding="utf-8-sig") as f:
                _walk_strings(yaml.safe_load(f), values)
    return values


def config_root_models(model_keys):
    """配置里被直接当作模型引用的 create:* 路径，这些模型必须能独立解析。"""
    return {v for v in config_referenced_strings() if v in model_keys}


def build_children(models):
    idx = defaultdict(list)
    for m in models.values():
        if m.parent:
            idx[m.parent].append(m)
    return idx


def effective_textures(model, models, cache, stack=None):
    """沿 parent 链合并槽位表（子模型优先）。

    返回 (table, defined, chain, missing_parent)：
      table         槽位名 -> 最靠近本模型的取值；
      defined       链上所有出现过的槽位名（含子模型）；
      chain         从本模型到根的模型 id 列表；
      missing_parent 包内父模型缺失时的 id。
    """
    if model.key in cache:
        return cache[model.key]
    stack = stack or []
    table = OrderedDict()
    defined = set()
    chain = [model.key]
    missing = None
    cur = model
    seen = set()
    while True:
        if cur.key in seen:
            break
        seen.add(cur.key)
        for k, v in cur.textures.items():
            if k not in table:
                table[k] = v
            defined.add(k)
        if not cur.parent:
            break
        ns, rel = split_id(cur.parent)
        if ns != "minecraft":
            nxt = models.get(cur.parent)
            if nxt is None:
                missing = cur.parent
                break
            chain.append(nxt.key)
            cur = nxt
            continue
        # 原版父模型：不在包内，但可能继续提供 display/geometry；这里只记录链尾。
        chain.append(cur.parent)
        break
    result = (table, defined, chain, missing)
    cache[model.key] = result
    return result


def trace_slot(slot, table, defined):
    """沿 #a -> #b 追踪。返回 (kind, detail, chain)。

    kind: 'path'（真实贴图）/ 'undefined'（悬空槽位）/ 'cycle'（成环）
    """
    seen = [slot]
    cur = slot
    while True:
        if cur not in defined:
            return "undefined", cur, seen
        value = table.get(cur)
        if not isinstance(value, str) or not value:
            return "undefined", cur, seen
        if not value.startswith("#"):
            return "path", value, seen
        nxt = value[1:]
        if nxt in seen:
            return "cycle", nxt, seen + [nxt]
        seen.append(nxt)
        cur = nxt


def texture_exists(path, tex_local, tex_jar):
    """检查贴图路径。返回 (状态, 说明)，状态：ok / missing / external / jar_only。"""
    ns, rel = split_id(path)
    if ns == "minecraft":
        return "external", "原版贴图，不在本包内，未校验"
    full = "%s:%s" % (ns, rel)
    if not full.endswith(".png"):
        full += ".png"
    if full in tex_local:
        return "ok", ""
    if full in tex_jar:
        return "jar_only", "本包缺失，但上游 jar 内存在"
    return "missing", "本包与上游 jar 均不存在"


def children_supply(model, alias, child_idx):
    """是否有直接子模型定义了该槽位（模板占位判定）。"""
    for kid in child_idx.get(model.key, []):
        if alias in kid.textures:
            return kid
    return None


def analyze(models, tex_local, tex_jar, roots):
    child_idx = build_children(models)
    cache = {}
    issues = []
    templates = []
    parent_gaps = []
    external_textures = set()
    parent_unknown = set()

    for key in sorted(models):
        m = models[key]
        table, defined, chain, missing = effective_textures(m, models, cache)
        if missing:
            parent_gaps.append((m, missing))
        if m.parent and m.parent.startswith("minecraft:") is False and ":" not in m.parent:
            # 无命名空间的 parent 按 Minecraft 语义解析；包内不存在且原版清单也没有时提示。
            if m.parent not in VANILLA_PARENTS:
                parent_unknown.add(m.parent)

        # 1) textures 槽位别名
        for slot, value in m.textures.items():
            if not isinstance(value, str) or not value:
                continue
            if value.startswith("#"):
                kind, detail, slot_chain = trace_slot(slot, table, defined)
                if kind == "path":
                    status, note = texture_exists(detail, tex_local, tex_jar)
                    if status in ("missing", "jar_only"):
                        issues.append({
                            "model": m,
                            "field": "textures.%s" % slot,
                            "kind": "贴图缺失",
                            "detail": "%s -> %s（%s）" % (value, detail, note),
                            "suggestion": "补齐贴图或改为存在的路径",
                        })
                    elif status == "external":
                        external_textures.add(detail)
                    continue
                if kind == "cycle":
                    issues.append({
                        "model": m,
                        "field": "textures.%s" % slot,
                        "kind": "槽位循环",
                        "detail": " -> ".join("#" + s for s in slot_chain),
                        "suggestion": "打断循环，改为真实贴图路径",
                    })
                    continue
                kid = children_supply(m, detail, child_idx)
                if kid is not None and m.key not in roots:
                    templates.append({
                        "model": m,
                        "field": "textures.%s" % slot,
                        "value": value,
                        "provider": kid.key,
                        "chain": " -> ".join("#" + s for s in slot_chain),
                    })
                    continue
                issues.append({
                    "model": m,
                    "field": "textures.%s" % slot,
                    "kind": "槽位悬空",
                    "detail": "%s（%s）" % (" -> ".join("#" + s for s in slot_chain), "模型被配置直接使用" if m.key in roots else "无子模型提供该槽位"),
                    "suggestion": suggest_slot(m, slot, detail),
                })
            else:
                status, note = texture_exists(value, tex_local, tex_jar)
                if status in ("missing", "jar_only"):
                    issues.append({
                        "model": m,
                        "field": "textures.%s" % slot,
                        "kind": "贴图缺失",
                        "detail": "%s（%s）" % (value, note),
                        "suggestion": "补齐贴图文件",
                    })
                elif status == "external":
                    external_textures.add(value)

        # 2) elements 面引用
        for i, element in enumerate(m.elements):
            if not isinstance(element, dict):
                continue
            faces = element.get("faces")
            if not isinstance(faces, dict):
                continue
            for face, face_data in faces.items():
                if not isinstance(face_data, dict):
                    continue
                value = face_data.get("texture")
                if not isinstance(value, str) or not value:
                    issues.append({
                        "model": m,
                        "field": "elements[%d].faces.%s.texture" % (i, face),
                        "kind": "面引用缺失",
                        "detail": "没有 texture 字段",
                        "suggestion": "补 texture",
                    })
                    continue
                if value.startswith("#"):
                    slot = value[1:]
                    kind, detail, slot_chain = trace_slot(slot, table, defined)
                    if kind == "path":
                        status, note = texture_exists(detail, tex_local, tex_jar)
                        if status in ("missing", "jar_only"):
                            issues.append({
                                "model": m,
                                "field": "elements[%d].faces.%s.texture" % (i, face),
                                "kind": "贴图缺失",
                                "detail": "%s -> %s（%s）" % (value, detail, note),
                                "suggestion": "补齐贴图或改为存在的路径",
                            })
                        elif status == "external":
                            external_textures.add(detail)
                        continue
                    if kind == "cycle":
                        issues.append({
                            "model": m,
                            "field": "elements[%d].faces.%s.texture" % (i, face),
                            "kind": "槽位循环",
                            "detail": " -> ".join("#" + s for s in slot_chain),
                            "suggestion": "打断循环，改为真实贴图路径",
                        })
                        continue
                    kid = children_supply(m, detail, child_idx)
                    if kid is not None and m.key not in roots:
                        templates.append({
                            "model": m,
                            "field": "elements[%d].faces.%s.texture" % (i, face),
                            "value": value,
                            "provider": kid.key,
                            "chain": " -> ".join("#" + s for s in slot_chain),
                        })
                        continue
                    issues.append({
                        "model": m,
                        "field": "elements[%d].faces.%s.texture" % (i, face),
                        "kind": "面引用悬空",
                        "detail": " -> ".join("#" + s for s in slot_chain),
                        "suggestion": suggest_slot(m, slot, detail),
                    })
                else:
                    status, note = texture_exists(value, tex_local, tex_jar)
                    if status in ("missing", "jar_only"):
                        issues.append({
                            "model": m,
                            "field": "elements[%d].faces.%s.texture" % (i, face),
                            "kind": "贴图缺失",
                            "detail": "%s（%s）" % (value, note),
                            "suggestion": "补齐贴图文件",
                        })
                    elif status == "external":
                        external_textures.add(value)

    return issues, templates, parent_gaps, parent_unknown, external_textures


def suggest_slot(model, slot, alias):
    """给悬空槽位生成说明（只提示候选，不自动写入）。"""
    return "把 #%s 改为真实贴图；若 %s 是模板占位，应由子模型提供" % (alias, slot)


def dump(data):
    return json.dumps(data, ensure_ascii=False, indent=2) + "\n"


def apply_fixes(models):
    """应用显式登记的修复，返回 [(模型, 槽位, 旧值, 新值, 依据)]。"""
    applied = []
    for (key, slot), (new_value, reason) in sorted(EXPLICIT_FIXES.items()):
        model = models.get(key)
        if model is None:
            continue
        old = model.textures.get(slot)
        if old == new_value:
            continue
        if not isinstance(old, str) or not old.startswith("#"):
            continue
        # 确认旧值确实无法解析，避免误改已正常的槽位。
        table, defined, _, _ = effective_textures(model, models, {})
        kind, _, _ = trace_slot(slot, table, defined)
        if kind == "path":
            continue
        model.textures[slot] = new_value
        applied.append((model, slot, old, new_value, reason))
    for (key, slot), (expected_old, new_value, reason) in sorted(EXPLICIT_TEXTURE_SWAPS.items()):
        model = models.get(key)
        if model is None:
            continue
        old = model.textures.get(slot)
        if old != expected_old or old == new_value:
            continue
        model.textures[slot] = new_value
        applied.append((model, slot, old, new_value, reason))
    return applied


def write_models(applied):
    touched = OrderedDict()
    for model, _slot, _old, _new, _reason in applied:
        touched[model.key] = model
    for model in touched.values():
        with open(model.path, "w", encoding="utf-8", newline="\n") as f:
            f.write(dump(model.data))
    return len(touched)


def print_report(issues, templates, parent_gaps, parent_unknown, external_textures,
                 model_count, tex_count, rules):
    by_kind = defaultdict(int)
    for issue in issues:
        by_kind[issue["kind"]] += 1
    print("=" * 72)
    print("Create 资源包纹理槽位扫描")
    print("=" * 72)
    print("模型：%d 个；本地贴图：%d 张" % (model_count, tex_count))
    print("真实问题：%d 处" % len(issues))
    for kind, count in sorted(by_kind.items()):
        print("  - %s：%d" % (kind, count))
    print("模板占位（由子模型提供，不计问题）：%d 处" % len(templates))
    fixed = sum(1 for row in rules if row[4] == "已修复")
    print("已登记修复规则：%d 条，其中已修复 %d 条" % (len(rules), fixed))
    if parent_gaps:
        print("包内父模型缺失：%d 处" % len(parent_gaps))
    if parent_unknown:
        print("原版父模型未知：%d 个（%s）" % (len(parent_unknown), ", ".join(sorted(parent_unknown))))
    print()
    if issues:
        print("问题清单：")
        for issue in issues:
            m = issue["model"]
            print("  [%s] %s  %s" % (issue["kind"], m.key, issue["field"]))
            print("      详情：%s" % issue["detail"])
            print("      建议：%s" % issue["suggestion"])
        print()
    if templates:
        print("模板占位明细：")
        for item in templates[:50]:
            print("  %s  %s = %s  <- %s" % (item["model"].key, item["field"], item["value"], item["provider"]))
        if len(templates) > 50:
            print("  ……其余 %d 条省略" % (len(templates) - 50))
        print()
    if parent_gaps:
        print("包内父模型缺失：")
        for model, parent in parent_gaps:
            print("  %s  parent=%s" % (model.key, parent))
        print()
    if external_textures:
        print("原版命名空间贴图（未校验）：%s" % ", ".join(sorted(external_textures)))
        print()


def rule_status(models):
    """把显式修复规则换算成当前文件状态，便于报告在任何一次运行后都能说明改了什么。"""
    rows = []
    for (key, slot), (new, reason) in sorted(EXPLICIT_FIXES.items()):
        model = models.get(key)
        cur = model.textures.get(slot) if model else None
        if cur == new:
            state = "已修复"
        elif isinstance(cur, str) and cur.startswith("#"):
            state = "待修复"
        else:
            state = "不适用"
        rows.append((key, slot, cur, new, state, reason))
    for (key, slot), (expected, new, reason) in sorted(EXPLICIT_TEXTURE_SWAPS.items()):
        model = models.get(key)
        cur = model.textures.get(slot) if model else None
        if cur == new:
            state = "已修复"
        elif cur == expected:
            state = "待校正"
        else:
            state = "不适用"
        rows.append((key, slot, cur, new, state, reason))
    return rows


def template_summary(templates):
    """模板占位按模型汇总，避免报告里出现几百行同义明细。"""
    groups = OrderedDict()
    for item in templates:
        key = item["model"].key
        group = groups.setdefault(key, {"count": 0, "fields": [], "provider": item["provider"]})
        group["count"] += 1
        if len(group["fields"]) < 3:
            group["fields"].append(item["field"])
    return groups


def write_markdown(issues, templates, parent_gaps, parent_unknown, external_textures,
                   model_count, tex_count, applied, rules):
    by_kind = defaultdict(int)
    for issue in issues:
        by_kind[issue["kind"]] += 1
    lines = []
    lines.append("# Create 资源包纹理槽位报告")
    lines.append("")
    lines.append("扫描范围：`craftengine/create/resourcepack/assets/*/models/**/*.json`，共 %d 个模型；本地贴图 %d 张。" % (model_count, tex_count))
    lines.append("")
    lines.append("## 汇总")
    lines.append("")
    lines.append("| 项目 | 数量 |")
    lines.append("| --- | --- |")
    lines.append("| 真实问题 | %d |" % len(issues))
    for kind, count in sorted(by_kind.items()):
        lines.append("| 其中：%s | %d |" % (kind, count))
    lines.append("| 模板占位（由子模型提供，正常设计） | %d |" % len(templates))
    lines.append("| 包内父模型缺失 | %d |" % len(parent_gaps))
    lines.append("")
    if issues:
        lines.append("## 问题清单")
        lines.append("")
        lines.append("| 模型 | 字段 | 类型 | 详情 | 建议 |")
        lines.append("| --- | --- | --- | --- | --- |")
        for issue in issues:
            lines.append("| `%s` | `%s` | %s | %s | %s |" % (
                issue["model"].key, issue["field"], issue["kind"], issue["detail"].replace("|", "\\|"),
                issue["suggestion"].replace("|", "\\|")))
        lines.append("")
    if applied:
        lines.append("## 本次写盘修复")
        lines.append("")
        lines.append("| 模型 | 槽位 | 改前 | 改后 | 依据 |")
        lines.append("| --- | --- | --- | --- | --- |")
        for model, slot, old, new, reason in applied:
            lines.append("| `%s` | `%s` | `%s` | `%s` | %s |" % (model.key, slot, old, new, reason))
        lines.append("")
    if rules:
        lines.append("## 已登记的修复规则")
        lines.append("")
        lines.append("| 模型 | 槽位 | 当前值 | 目标值 | 状态 | 依据 |")
        lines.append("| --- | --- | --- | --- | --- | --- |")
        for key, slot, cur, new, state, reason in rules:
            lines.append("| `%s` | `%s` | `%s` | `%s` | %s | %s |" % (
                key, slot, cur, new, state, reason.replace("|", "\\|")))
        lines.append("")
    if templates:
        lines.append("## 模板占位（由子模型提供，不计问题）")
        lines.append("")
        lines.append("| 模型 | 条目数 | 代表字段 | 提供者 |")
        lines.append("| --- | --- | --- | --- |")
        for key, group in template_summary(templates).items():
            lines.append("| `%s` | %d | %s | `%s` |" % (
                key, group["count"], "、".join("`%s`" % f for f in group["fields"]), group["provider"]))
        lines.append("")
    if parent_gaps:
        lines.append("## 包内父模型缺失")
        lines.append("")
        for model, parent in parent_gaps:
            lines.append("- `%s` parent=`%s`" % (model.key, parent))
        lines.append("")
    if parent_unknown:
        lines.append("## 原版父模型未收录")
        lines.append("")
        lines.append("以下 parent 不是本包模型，也不在脚本已知的原版父模型清单内，需确认是否为原版或其它模组提供：")
        lines.append("")
        for name in sorted(parent_unknown):
            lines.append("- `%s`" % name)
        lines.append("")
    if external_textures:
        lines.append("## 原版命名空间贴图（未校验）")
        lines.append("")
        lines.append("以下贴图以 `minecraft:` 或无命名空间形式引用，属于原版资源，本包不提供：")
        lines.append("")
        lines.append("、".join("`%s`" % t for t in sorted(external_textures)))
        lines.append("")
    with open(REPORT, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines))


def main(argv):
    parser = argparse.ArgumentParser(description="扫描/修复 Create 资源包模型纹理槽位")
    parser.add_argument("--fix", action="store_true", help="应用已登记的修复并写盘（默认只报告）")
    parser.add_argument("--check", action="store_true", help="只做检查，退出码表示是否存在问题")
    parser.add_argument("--no-report", action="store_true", help="不写 build/texture_slot_report.md")
    args = parser.parse_args(argv)

    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")
    except Exception:  # noqa: BLE001
        pass

    if not os.path.isdir(ASSETS):
        print("[ERROR] 目录不存在：%s" % ASSETS)
        return 2

    models = load_models()
    tex_local, tex_jar = texture_files()
    roots = config_root_models(set(models))

    applied = []
    if args.fix:
        applied = apply_fixes(models)
        if applied:
            count = write_models(applied)
            print("[FIX] 已写入 %d 个模型文件，修复 %d 个槽位。" % (count, len(applied)))
            for model, slot, old, new, reason in applied:
                print("   %s  textures.%s：%s -> %s（%s）" % (model.key, slot, old, new, reason))
            # 重新加载，保证下面的报告反映落盘后的真实状态
            models = load_models()
        else:
            print("[FIX] 没有可应用的修复。")

    issues, templates, parent_gaps, parent_unknown, external_textures = analyze(
        models, tex_local, tex_jar, roots)
    rules = rule_status(models)
    print_report(issues, templates, parent_gaps, parent_unknown, external_textures,
                 len(models), len(tex_local), rules)
    if not args.no_report:
        write_markdown(issues, templates, parent_gaps, parent_unknown, external_textures,
                       len(models), len(tex_local), applied, rules)
        print("[REPORT] %s" % os.path.relpath(REPORT, ROOT))
    return 0 if not issues else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
