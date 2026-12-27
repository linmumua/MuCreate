#!/usr/bin/env python3
"""把 Create 模组 jar 里的**全部**方块模型与贴图（按依赖闭包）导入 CE 资源包。

导入范围与规则：
  * 入口：build/create_manifest.json 里每个 block 的 models 数组，递归导入模型及其
    parent 链；模型 textures 里引用的 create: 贴图一并导入。
  * PNG 与同名 .png.mcmeta 字节原样一起搬（不重采样、不格式化）。
  * 无命名空间前缀或 minecraft: 开头的模型/贴图 = 原版引用，跳过并计数。
  * atlas 合成变体（manifest 的 atlas_generated_textures）跳过并计数。
  * assets/create/models/item/** 只解析判定依赖，不落盘（物品模型交给 CE 生成）。
  * 幂等：目标已存在且字节相同则跳过写入。

用法：
  python tools/import_all_assets.py
  python tools/import_all_assets.py --clean
  python tools/import_all_assets.py --jar upstream/create-1.21.1-6.0.10.jar \
      --root craftengine/create/resourcepack --report build/import_report.md
"""
from __future__ import annotations

import argparse
import json
import shutil
import zipfile
from pathlib import Path

DEFAULT_JAR = "upstream/create-1.21.1-6.0.10.jar"
DEFAULT_MANIFEST = "build/create_manifest.json"
DEFAULT_ROOT = "craftengine/create/resourcepack"
DEFAULT_REPORT = "build/import_report.md"

NS = "create"
MODEL_PREFIX = f"assets/{NS}/models/"
TEXTURE_PREFIX = f"assets/{NS}/textures/"
ITEM_MODEL_PREFIX = MODEL_PREFIX + "item/"


def split_ref(ref: str) -> tuple[str, str]:
    """把 create:block/x 拆成 (create, block/x)；无前缀视为 minecraft。"""
    if ":" in ref:
        ns, rest = ref.split(":", 1)
        return ns, rest
    return "minecraft", ref


class Importer:
    def __init__(self, jar: Path, root: Path, atlas: set[str]):
        self.zip = zipfile.ZipFile(jar)
        self.names = set(self.zip.namelist())
        self.root = root
        self.atlas = atlas

        self.models_imported: set[str] = set()
        self.item_models_parsed: set[str] = set()
        self.textures_imported: set[str] = set()
        self.mcmeta_imported: set[str] = set()
        self.vanilla_model_refs: set[str] = set()
        self.vanilla_texture_refs: set[str] = set()
        self.atlas_skipped: set[str] = set()
        self.missing: set[str] = set()
        self.missing_from: dict[str, str] = {}  # 缺失资源 -> 引用它的地方

        self.written: list[str] = []
        self.unchanged: list[str] = []

    # ---- 落盘 ----
    def put(self, src: str) -> None:
        dst = self.root / src
        data = self.zip.read(src)
        if dst.exists() and dst.read_bytes() == data:
            self.unchanged.append(src)
            return
        dst.parent.mkdir(parents=True, exist_ok=True)
        dst.write_bytes(data)
        self.written.append(src)

    def add_missing(self, src: str, owner: str) -> None:
        self.missing.add(src)
        self.missing_from.setdefault(src, owner)

    # ---- 模型闭包 ----
    def walk_model(self, ref: str, owner: str) -> None:
        ns, rest = split_ref(ref)
        if ns != NS:
            self.vanilla_model_refs.add(ref)
            return
        src = MODEL_PREFIX + rest + ".json"
        if src not in self.names:
            self.add_missing(src, owner)
            return
        is_item = src.startswith(ITEM_MODEL_PREFIX)
        bucket = self.item_models_parsed if is_item else self.models_imported
        if src in bucket:
            return
        bucket.add(src)
        if not is_item:
            self.put(src)

        try:
            data = json.loads(self.zip.read(src).decode("utf-8"))
        except json.JSONDecodeError as exc:
            self.add_missing(f"{src} (JSON 解析失败: {exc})", owner)
            return

        for value in (data.get("textures") or {}).values():
            if isinstance(value, str):
                if value.startswith("#"):
                    continue  # 变量继承，不是真实资源
                self.walk_texture(value, src)

        for elem in data.get("elements") or []:
            for face in (elem.get("faces") or {}).values():
                tex = face.get("texture") if isinstance(face, dict) else None
                if isinstance(tex, str) and not tex.startswith("#"):
                    self.walk_texture(tex, src)

        for ov in data.get("overrides") or []:
            model = ov.get("model") if isinstance(ov, dict) else None
            if isinstance(model, str):
                self.walk_model(model, src)

        parent = data.get("parent")
        if isinstance(parent, str) and parent:
            self.walk_model(parent, src)

    # ---- 贴图闭包 ----
    def walk_texture(self, ref: str, owner: str) -> None:
        ns, rest = split_ref(ref)
        if ns != NS:
            self.vanilla_texture_refs.add(ref)
            return
        if f"{ns}:{rest}" in self.atlas:
            self.atlas_skipped.add(f"{ns}:{rest}")
            return
        src = TEXTURE_PREFIX + rest + ".png"
        if src not in self.names:
            self.add_missing(src, owner)
            return
        if src in self.textures_imported:
            return
        self.textures_imported.add(src)
        self.put(src)
        mcm = src + ".mcmeta"
        if mcm in self.names:
            self.mcmeta_imported.add(mcm)
            self.put(mcm)


def iterate_item_models(imp: Importer, manifest: dict) -> None:
    """解析全部物品模型以判定依赖，但不落盘。"""
    files = sorted(n for n in imp.names if n.startswith(ITEM_MODEL_PREFIX) and n.endswith(".json"))
    for src in files:
        ref = f"{NS}:" + src[len(MODEL_PREFIX):-len(".json")]
        imp.walk_model(ref, manifest.get("__jar__", "<jar>"))


def main() -> int:
    ap = argparse.ArgumentParser(description="导入 Create 全部方块模型与贴图到 CE 资源包")
    ap.add_argument("--jar", default=DEFAULT_JAR)
    ap.add_argument("--manifest", default=DEFAULT_MANIFEST)
    ap.add_argument("--root", default=DEFAULT_ROOT)
    ap.add_argument("--report", default=DEFAULT_REPORT)
    ap.add_argument("--clean", action="store_true", help="导入前清空 resourcepack/assets/create")
    args = ap.parse_args()

    root = Path(args.root)
    target_assets = root / "assets" / NS
    if args.clean and target_assets.exists():
        shutil.rmtree(target_assets)

    manifest = json.loads(Path(args.manifest).read_text(encoding="utf-8"))
    atlas = set(manifest.get("atlas_generated_textures") or [])
    imp = Importer(Path(args.jar), root, atlas)

    entry_models = 0
    for block_id, info in sorted(manifest.get("blocks", {}).items()):
        for entry in info.get("models") or []:
            entry_models += 1
            imp.walk_model(entry, f"block:{block_id}")

    iterate_item_models(imp, manifest)

    missing = sorted(imp.missing)
    report = {
        "blocks": len(manifest.get("blocks", {})),
        "entry_models": entry_models,
        "models_imported": len(imp.models_imported),
        "item_models_parsed": len(imp.item_models_parsed),
        "textures_imported": len(imp.textures_imported),
        "mcmeta_imported": len(imp.mcmeta_imported),
        "vanilla_model_refs": len(imp.vanilla_model_refs),
        "vanilla_texture_refs": len(imp.vanilla_texture_refs),
        "atlas_skipped": len(imp.atlas_skipped),
        "missing": missing,
        "files_written": len(imp.written),
        "files_unchanged": len(imp.unchanged),
    }
    total_files = len(imp.models_imported) + len(imp.textures_imported) + len(imp.mcmeta_imported)

    tex_dirs: dict[str, int] = {}
    for t in imp.textures_imported:
        rel = t[len(TEXTURE_PREFIX):]
        key = "textures/" + (rel.rsplit("/", 1)[0] + "/" if "/" in rel else "(根)")
        tex_dirs[key] = tex_dirs.get(key, 0) + 1
    model_dirs: dict[str, int] = {}
    for m in imp.models_imported:
        rel = m[len(MODEL_PREFIX):]
        key = "models/" + (rel.rsplit("/", 1)[0] + "/" if "/" in rel else "(根)")
        model_dirs[key] = model_dirs.get(key, 0) + 1

    lines: list[str] = []
    lines.append("# Create 资源导入报告\n")
    lines.append(f"- 源 jar：`{args.jar}`")
    lines.append(f"- 清单：`{args.manifest}`")
    lines.append(f"- 目标：`{args.root}/assets/{NS}`")
    lines.append(f"- 清空目标：{'是' if args.clean else '否'}\n")
    lines.append("## 汇总\n")
    lines.append("| 项目 | 数量 |")
    lines.append("| --- | ---: |")
    lines.append(f"| 方块条目（blockstate） | {report['blocks']} |")
    lines.append(f"| 入口模型引用（去重前） | {report['entry_models']} |")
    lines.append(f"| **导入模型数** | **{report['models_imported']}** |")
    lines.append(f"| **导入贴图数（.png）** | **{report['textures_imported']}** |")
    lines.append(f"| **导入 mcmeta 数** | **{report['mcmeta_imported']}** |")
    lines.append(f"| 总文件数（模型+贴图+mcmeta） | {total_files} |")
    lines.append(f"| 物品模型（仅解析、不落盘） | {report['item_models_parsed']} |")
    lines.append(f"| 跳过原版模型引用 | {report['vanilla_model_refs']} |")
    lines.append(f"| 跳过原版贴图引用 | {report['vanilla_texture_refs']} |")
    lines.append(f"| 跳过原版引用合计 | {report['vanilla_model_refs'] + report['vanilla_texture_refs']} |")
    lines.append(f"| 跳过 atlas 合成变体 | {report['atlas_skipped']} |")
    lines.append(f"| **缺失数** | **{len(missing)}** |")
    lines.append(f"| 本次写入文件 | {report['files_written']} |")
    lines.append(f"| 已存在且字节相同（跳过写入） | {report['files_unchanged']} |")
    lines.append("")
    lines.append("## 缺失明细\n")
    if missing:
        for m in missing:
            lines.append(f"- `{m}` —— 引用来源：`{imp.missing_from.get(m, '?')}`")
    else:
        lines.append("无（缺失 = 0）。")
    lines.append("")
    lines.append("## 按目录统计\n")
    lines.append("| 目录 | 文件数 |")
    lines.append("| --- | ---: |")
    for k in sorted(model_dirs):
        lines.append(f"| {k} | {model_dirs[k]} |")
    for k in sorted(tex_dirs):
        lines.append(f"| {k} | {tex_dirs[k]} |")
    lines.append("")

    report_path = Path(args.report)
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text("\n".join(lines), encoding="utf-8")

    print(f"模型导入 : {report['models_imported']}")
    print(f"贴图导入 : {report['textures_imported']}")
    print(f"mcmeta   : {report['mcmeta_imported']}")
    print(f"总文件数 : {total_files}")
    print(f"物品解析 : {report['item_models_parsed']} (不落盘)")
    print(f"原版跳过 : {report['vanilla_model_refs'] + report['vanilla_texture_refs']}")
    print(f"atlas跳过: {report['atlas_skipped']}")
    print(f"缺失     : {len(missing)}")
    print(f"写入     : {report['files_written']} (字节相同跳过 {report['files_unchanged']})")
    print(f"报告     : {report_path}")
    if missing:
        print("\n缺失项：")
        for m in missing:
            print("  -", m)
    return 0 if not missing else 1


if __name__ == "__main__":
    raise SystemExit(main())
