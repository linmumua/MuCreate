#!/usr/bin/env python3
"""按子集把 Create 的模型/贴图导入 CraftEngine 资源包，产出依赖闭包报告。

原则（第 1 阶段）：
  * 只导入 `create:` 命名空间下被选中的资源及其 parent 闭包；原版引用一律不搬。
  * 物品模型（assets/create/models/item/*.json）**不导入**——物品模型交给 CE 生成，
    或直接让 CE 的 items.<id>.model.path 指向 create:block/<id>。
  * PNG 与同名 .png.mcmeta 一起搬，字节原样（不重采样、不格式化）。
  * 不手写 assets/create/items/*.json（CE 会覆盖）。

本地手作资源（箭头图集、字体定义、core shader）不经过本脚本，而是由 `bundleCePack` 整目录打包；
本脚本只负责 (a) 不破坏它们、(b) 在报告里点名。见 LOCAL_KEEP / FONT_GLOB / SHADER_GLOB。

用法：
  python tools/build_pack.py --selection build/selection.yml --out build/create_subset.json
  python tools/build_pack.py --dry-run          # 只看会写什么，不落盘
"""
from __future__ import annotations

import argparse
import json
import zipfile
from pathlib import Path

ASSETS = "assets/create/"
MODELS = ASSETS + "models/"
TEXTURES = ASSETS + "textures/"

# 本地手作资源：不是从上游 jar 搬来的，而是仓库里自己产出的。
# 本脚本是"只搬白名单"的导入器，方向与拷贝相反 —— 它既不写这些路径，
# 也不允许 --clean 把它们删掉（曾经用 rmtree 清空 assets/create，会连带删掉箭头图集）。
LOCAL_KEEP = (
    ASSETS + "textures/gui/",   # 瞄准箭头图集（pointer_up/down.png）
)

# --clean 的清理范围：只有这两个目录会被上游闭包重写，其余一律不动。
CLEAN_SCOPES = (MODELS, TEXTURES,)

# 字体定义所在目录（`assets/<ns>/font/`）。字体不属于上游闭包，永远不参与清理，
# 但要在报告里点名，避免"文件没进包"这类事故被漏掉。
FONT_GLOB = "assets/*/font"

# core shader 所在目录。**和字体一样是跨命名空间的本地资源**：
# 包本身的命名空间是 `create`，但覆盖原版渲染程序必须落在 `assets/minecraft/shaders/core/`
# （客户端按 assets 命名空间找 shader 源文件，与包的身份无关）。
# 它同样不在 CLEAN_SCOPES 里，所以 --clean 不会动它；这里点名只是为了让 --dry-run
# 的报告能看见它，否则"shader 没进包"会静默发生。
SHADER_GLOB = "assets/minecraft/shaders"


def load_selection(path: Path) -> dict[str, list[str]]:
    """极简 YAML 读取（只支持本文件用到的两级 map + 列表），避免引依赖。"""
    cats: dict[str, list[str]] = {}
    cur = None
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.split("#", 1)[0].rstrip()
        if not line.strip():
            continue
        if not line.startswith(" ") and line.rstrip().endswith(":"):
            cur = line.split(":", 1)[0].strip()
            cats[cur] = []
        elif line.strip().startswith("- ") and cur:
            cats[cur].append(line.strip()[2:].strip())
    return cats


class Pack:
    def __init__(self, jar: Path, root: Path, dry_run: bool = False):
        self.zip = zipfile.ZipFile(jar)
        self.names = set(self.zip.namelist())
        self.root = root
        self.dry_run = dry_run
        self.models_used: set[str] = set()
        self.textures_used: set[str] = set()
        self.vanilla_refs: set[str] = set()
        self.missing: set[str] = set()
        self.written: list[str] = []

    def emit(self, rel: str, data: bytes) -> None:
        """落盘一个上游文件；dry_run 时只记账不写。"""
        dst = self.root / rel
        if not self.dry_run:
            dst.parent.mkdir(parents=True, exist_ok=True)
            dst.write_bytes(data)
        self.written.append(rel)

    def model_path(self, ns_path: str) -> str:
        ns, rest = (ns_path.split(":", 1) if ":" in ns_path else ("minecraft", ns_path))
        return f"assets/{ns}/models/{rest}.json"

    def tex_path(self, ns_path: str) -> str:
        ns, rest = (ns_path.split(":", 1) if ":" in ns_path else ("minecraft", ns_path))
        return f"assets/{ns}/textures/{rest}.png"

    def import_blockstate(self, block_id: str) -> list[str]:
        """从 blockstate 读真实模型入口（可能是 block/<id> 或 block/<id>/block）。"""
        src = f"{ASSETS}blockstates/{block_id}.json"
        if src not in self.names:
            self.missing.add(src)
            return []
        data = json.loads(self.zip.read(src).decode("utf-8"))
        entries: list[str] = []
        variants = data.get("variants")
        if isinstance(variants, dict):
            for v in variants.values():
                for e in (v if isinstance(v, list) else [v]):
                    if isinstance(e, dict) and e.get("model"):
                        entries.append(e["model"])
        mp = data.get("multipart")
        if isinstance(mp, list):
            for case in mp:
                ap = case.get("apply")
                for e in (ap if isinstance(ap, list) else [ap]):
                    if isinstance(e, dict) and e.get("model"):
                        entries.append(e["model"])
        uniq: list[str] = []
        for m in entries:
            if m not in uniq:
                uniq.append(m)
        return uniq

    def import_model(self, ns_path: str) -> None:
        """递归导入模型及其 parent 链与贴图引用。"""
        if ns_path in self.models_used:
            return
        if not ns_path.startswith("create:"):
            self.vanilla_refs.add(ns_path)
            return
        src = self.model_path(ns_path)
        if src not in self.names:
            self.missing.add(src)
            return
        self.models_used.add(ns_path)
        data = json.loads(self.zip.read(src).decode("utf-8"))

        self.emit(src, self.zip.read(src))

        for _, tex in (data.get("textures") or {}).items():
            if isinstance(tex, str) and not tex.startswith("#"):
                self.import_texture(tex)

        parent = data.get("parent")
        if parent:
            self.import_model(parent)

    def import_texture(self, ns_path: str) -> None:
        if not ns_path.startswith("create:"):
            self.vanilla_refs.add(ns_path)
            return
        src = self.tex_path(ns_path)
        if src not in self.names:
            self.missing.add(src)
            return
        if src in self.textures_used:
            return
        self.textures_used.add(src)
        self.emit(src, self.zip.read(src))
        # mcmeta 必须字节原样一起搬
        mcm = src + ".mcmeta"
        if mcm in self.names:
            self.emit(mcm, self.zip.read(mcm))


def clean_scopes(root: Path) -> list[str]:
    """清理 --clean 的范围，跳过 LOCAL_KEEP 里的本地手作资源。返回被删掉的路径。"""
    removed: list[str] = []
    for scope in CLEAN_SCOPES:
        d = root / scope
        if not d.exists():
            continue
        for p in sorted(d.rglob("*"), key=lambda x: -len(x.parts)):
            if p.is_dir():
                if not any(p.iterdir()):
                    p.rmdir()
                continue
            rel = p.relative_to(root).as_posix()
            if any(rel.startswith(keep) for keep in LOCAL_KEEP):
                continue
            p.unlink()
            removed.append(rel)
    return removed


def local_assets(root: Path) -> list[str]:
    """列出仓库内自产、不由上游闭包提供的资源（箭头图集 + 字体定义 + core shader）。

    这些文件靠 bundleCePack 整目录打包进 jar，本脚本只负责不破坏它们并在报告里点名。
    """
    found: set[str] = set()
    for keep in LOCAL_KEEP:
        d = root / keep
        if d.is_dir():
            found |= {p.relative_to(root).as_posix() for p in d.rglob("*") if p.is_file()}
    for pattern in (FONT_GLOB, SHADER_GLOB):
        for d in sorted(root.glob(pattern)):
            if d.is_dir():
                found |= {p.relative_to(root).as_posix() for p in d.rglob("*") if p.is_file()}
    return sorted(found)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", default="upstream/create-1.21.1-6.0.10.jar")
    ap.add_argument("--selection", default="build/selection.yml")
    ap.add_argument("--root", default="craftengine/create/resourcepack")
    ap.add_argument("--out", default="build/create_subset.json")
    ap.add_argument("--clean", action="store_true",
                    help="导入前清空 models/ 与 textures/（保留 LOCAL_KEEP 里的本地手作资源）")
    ap.add_argument("--dry-run", action="store_true", help="不落盘，只报告会写入哪些文件")
    args = ap.parse_args()

    root = Path(args.root)
    if args.clean:
        removed = clean_scopes(root)
        print(f"清理范围 : 删除 {len(removed)} 个上游文件（本地资源已保留：{', '.join(LOCAL_KEEP)}）")

    sel = load_selection(Path(args.selection))
    pack = Pack(Path(args.jar), root, dry_run=args.dry_run)

    subset: dict[str, dict] = {}
    for cat, ids in sel.items():
        for iid in ids:
            # 入口：先按 blockstate 找真实模型（create:block/<id> 或 create:block/<id>/block）
            entries = pack.import_blockstate(iid)
            before_m = len(pack.models_used)
            before_t = len(pack.textures_used)
            for entry in entries:
                pack.import_model(entry)
            # 兜底：没有 blockstate 时按 create:block/<id> 尝试
            if not entries:
                pack.import_model(f"create:block/{iid}")
            subset[iid] = {
                "category": cat,
                "blockstate": f"{ASSETS}blockstates/{iid}.json",
                "model_entries": entries,
                "models_added": len(pack.models_used) - before_m,
                "textures_added": len(pack.textures_used) - before_t,
                # entries 命中且入口模型确实已进入闭包即算成功（复用同一模型时 added 会是 0）
                "found": bool(entries) and all(e in pack.models_used for e in entries),
            }

    local = local_assets(root)
    report = {
        "selection": sel,
        "items": subset,
        "models_imported": sorted(pack.models_used),
        "textures_imported": sorted(pack.textures_used),
        "vanilla_refs_skipped": sorted(pack.vanilla_refs),
        "local_assets_kept": local,
        "missing": sorted(pack.missing),
        "files_written": len(pack.written),
    }
    if args.dry_run:
        print("dry-run  : 未落盘")
    else:
        Path(args.out).write_text(json.dumps(report, ensure_ascii=False, indent=1), encoding="utf-8")

    print(f"文件写入 : {len(pack.written)}")
    print(f"模型导入 : {len(pack.models_used)}")
    print(f"贴图导入 : {len(pack.textures_used)}")
    print(f"原版跳过 : {len(pack.vanilla_refs)}")
    print(f"本地资源 : {len(local)}（不参与导入，靠 bundleCePack 整目录打包）")
    for f in local:
        print(f"  [KEEP] {f}")
    print(f"缺失     : {len(pack.missing)}")
    for k, v in subset.items():
        flag = "OK  " if v["found"] else "MISS"
        print(f"  [{flag}] {k:26s} models+{v['models_added']:<3d} textures+{v['textures_added']:<3d} {v['model_entries']}")
    if pack.missing:
        print("\n缺失项：")
        for m in sorted(pack.missing):
            print("  -", m)
    return 0 if not pack.missing else 1


if __name__ == "__main__":
    raise SystemExit(main())
