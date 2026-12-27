#!/usr/bin/env python3
"""按 ArcMenu 官方 YAML 规范校验生成的菜单与动画（离线静态校验）。

校验项来自 `arcmenu-yaml-config-knowledge.md`：
  根字段白名单 / schema-version / canvas 四字段为正 / 前端元素类型与必填字段 /
  image.source 以 `/` 开头且文件真实存在 / text 字段 / item 字段 / backend 必填与坐标 /
  动作目标引用存在 / animations 轨道关键帧规范 / menus 绑定引用存在

用法：python tools/validate_arcmenu.py
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

MENUS = Path("arcmenu/menus")
ANIMS = Path("arcmenu/animations-toolbox.yml")
IMAGES = Path("arcmenu/images")

ROOT_KEYS = {"schema-version", "id", "canvas", "frontend", "backend", "permission",
             "main-menu", "title", "transition", "tracks", "open-actions"}
ELEMENT_TYPES = {"rectangle", "group", "text", "line", "frame", "image", "item", "block"}
BACKEND_KEYS = {"x", "y", "width", "height", "priority", "tooltip", "update",
                "condition", "actions", "deny"}


def fail(msg: str, errs: list[str]) -> None:
    errs.append(msg)


def validate_menu(path: Path, errors: list[str], warnings: list[str]) -> dict:
    doc = json.loads(path.read_text(encoding="utf-8"))
    name = path.name

    extra = set(doc) - ROOT_KEYS
    if extra:
        fail(f"{name}: 非法根字段 {sorted(extra)}", errors)

    if doc.get("schema-version") != 1:
        fail(f"{name}: schema-version 必须为 1", errors)

    canvas = doc.get("canvas") or {}
    for k in ("width", "height", "pixels-per-block", "distance"):
        v = canvas.get(k)
        if not isinstance(v, (int, float)) or v <= 0:
            fail(f"{name}: canvas.{k} 必须为大于 0 的数字", errors)

    frontend = doc.get("frontend") or {}
    backend = doc.get("backend") or {}

    # --- 前端 ---
    for eid, el in frontend.items():
        t = el.get("type")
        if t not in ELEMENT_TYPES:
            fail(f"{name}: 元素 {eid} 类型非法 {t!r}", errors)
            continue
        if t == "image":
            src = el.get("source")
            if not isinstance(src, str) or not src.startswith("/"):
                fail(f"{name}: {eid} image.source 必须以 / 开头（当前 {src!r}）", errors)
            else:
                f = IMAGES / src.lstrip("/")
                if not f.is_file():
                    fail(f"{name}: {eid} 图片不存在 {f}", errors)
            for k in ("width", "height"):
                if k in el and not (isinstance(el[k], (int, float)) and el[k] > 0):
                    fail(f"{name}: {eid} image.{k} 必须大于 0", errors)
        if t == "text":
            if "content" not in el:
                fail(f"{name}: {eid} text 缺 content", errors)
            if not (isinstance(el.get("size"), (int, float)) and el["size"] > 0):
                fail(f"{name}: {eid} text.size 必须大于 0", errors)
        if t == "item":
            mat = el.get("material")
            if not isinstance(mat, str) or ":" not in mat:
                fail(f"{name}: {eid} item.material 需带命名空间（当前 {mat!r}）", errors)
        if t == "frame":
            if el.get("width", 0) <= 2 or el.get("height", 0) <= 2:
                fail(f"{name}: {eid} frame 宽高需 > 2（否则整菜单加载失败）", errors)
        if not el.get("offset"):
            fail(f"{name}: {eid} 缺 offset", errors)

    # --- 后端 ---
    for rid, rg in backend.items():
        extra_b = set(rg) - BACKEND_KEYS
        if extra_b:
            fail(f"{name}: 后端 {rid} 非法字段 {sorted(extra_b)}", errors)
        for k in ("width", "height"):
            v = rg.get(k)
            if not (isinstance(v, (int, float)) and v > 0):
                fail(f"{name}: 后端 {rid}.{k} 必须大于 0", errors)
        if "x" not in rg or "y" not in rg:
            fail(f"{name}: 后端 {rid} 缺 x/y", errors)

    # 重叠检测（同坐标同尺寸的命中区会让点击落到 priority 高者，容易误伤）
    seen: dict[tuple, str] = {}
    for rid, rg in backend.items():
        key = (round(rg.get("x", 0), 2), round(rg.get("y", 0), 2),
               round(rg.get("width", 0), 2), round(rg.get("height", 0), 2))
        if key in seen:
            warnings.append(f"{name}: 后端 {rid} 与 {seen[key]} 完全重叠")
        seen[key] = rid

    return doc


def validate_animations(path: Path, menus: dict[str, dict], errors: list[str]) -> None:
    if not path.is_file():
        return
    doc = json.loads(path.read_text(encoding="utf-8"))
    if set(doc) - {"schema-version", "transitions", "tracks", "menus"}:
        fail(f"{path.name}: 非法根字段", errors)
    if doc.get("schema-version") != 1:
        fail(f"{path.name}: schema-version 必须为 1", errors)

    tracks = doc.get("tracks") or {}
    for tid, tr in tracks.items():
        prop = tr.get("property")
        if prop not in {"offset", "rotation", "scale", "content", "opacity"}:
            fail(f"{path.name}: 轨道 {tid} property 非法 {prop!r}", errors)
        if not (isinstance(tr.get("duration"), int) and 1 <= tr["duration"] <= 72000):
            fail(f"{path.name}: 轨道 {tid} duration 需为 1..72000 整数", errors)
        if tr.get("loop") not in {"once", "repeat", "ping-pong"}:
            fail(f"{path.name}: 轨道 {tid} loop 非法", errors)
        if tr.get("trigger") not in {"open", "api"}:
            fail(f"{path.name}: 轨道 {tid} trigger 非法", errors)
        kfs = tr.get("keyframes") or []
        if len(kfs) < 2:
            fail(f"{path.name}: 轨道 {tid} 关键帧少于 2", errors)
            continue
        if kfs[0].get("at") != 0:
            fail(f"{path.name}: 轨道 {tid} 首帧 at 必须为 0", errors)
        if kfs[-1].get("at") != 1:
            fail(f"{path.name}: 轨道 {tid} 末帧 at 必须为 1", errors)
        ats = [k.get("at") for k in kfs]
        if ats != sorted(ats) or len(set(ats)) != len(ats):
            fail(f"{path.name}: 轨道 {tid} 关键帧 at 必须严格递增", errors)

    # 绑定引用
    for mid, bind in (doc.get("menus") or {}).items():
        if mid not in menus:
            fail(f"{path.name}: 绑定了不存在的菜单 {mid}", errors)
        for tid in bind.get("tracks") or []:
            if tid not in tracks:
                fail(f"{path.name}: 菜单 {mid} 绑定不存在的轨道 {tid}", errors)

    # 菜单动作里引用的轨道必须已绑定
    for mid, doc_m in menus.items():
        bound = set(((doc.get("menus") or {}).get(mid) or {}).get("tracks") or [])
        for rid, rg in (doc_m.get("backend") or {}).items():
            acts = rg.get("actions")
            groups = acts.values() if isinstance(acts, dict) else [acts]
            for group in groups:
                for a in group or []:
                    if isinstance(a, str) and a.startswith("play-animation:"):
                        tname = a.split(":", 1)[1].strip()
                        if tname not in bound:
                            fail(f"菜单 {mid} 后端 {rid} 播放了未绑定轨道 {tname}", errors)


def main() -> int:
    errors: list[str] = []
    warnings: list[str] = []
    menus: dict[str, dict] = {}

    for p in sorted(MENUS.rglob("*.yml")):
        doc = validate_menu(p, errors, warnings)
        menus[doc.get("id", p.stem)] = doc

    mains = [mid for mid, d in menus.items() if d.get("main-menu")]
    if len(mains) > 1:
        fail(f"menus/ 下存在多个 main-menu: {mains}", errors)

    validate_animations(ANIMS, menus, errors)

    print(f"菜单 {len(menus)} 个 / 错误 {len(errors)} / 提醒 {len(warnings)}")
    for e in errors:
        print("  FAIL", e)
    for w in warnings:
        print("  WARN", w)
    return 0 if not errors else 1


if __name__ == "__main__":
    sys.exit(main())
