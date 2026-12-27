#!/usr/bin/env python3
"""校验 CE 资源包的依赖闭包与文件存在性。

检查项：
  [K] 每个模型的 create: parent 是否已导入
  [T] 每个模型的 create: 贴图是否已导入（含 .png.mcmeta 一致性）
  [P] PNG 是否可解析（IHDR 尺寸）
  [M] 顶点是否落在可信渲染范围内（模型 elements 的 from/to）
  [S] 子集清单里的每个 id 是否都有对应模型

用法：python tools/validate_pack.py --subset build/create_subset.json
退出码 0 = 全部通过。
"""
from __future__ import annotations

import argparse
import json
import struct
import sys
from pathlib import Path

ROOT = Path("craftengine/create/resourcepack/assets/create")


def png_size(data: bytes) -> tuple[int, int]:
    if len(data) < 24 or data[:8] != b"\x89PNG\r\n\x1a\n":
        return (0, 0)
    return struct.unpack(">II", data[16:24])


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--subset", default="build/create_subset.json")
    ap.add_argument("--root", default=str(ROOT))
    args = ap.parse_args()

    root = Path(args.root)
    files = {p.relative_to(root).as_posix() for p in root.rglob("*") if p.is_file()}

    failures: list[str] = []
    warns: list[str] = []

    models = sorted(root.rglob("models/**/*.json"))
    textures = sorted(root.rglob("textures/**/*.png"))

    # [K][T] 依赖闭包
    for p in models:
        rel = p.relative_to(root).as_posix()
        try:
            d = json.loads(p.read_text(encoding="utf-8"))
        except json.JSONDecodeError as e:
            failures.append(f"[K] {rel} JSON 解析失败: {e}")
            continue
        par = d.get("parent")
        if par and par.startswith("create:"):
            want = "models/" + par.split(":", 1)[1] + ".json"
            if want not in files:
                failures.append(f"[K] {rel} parent 未导入: {par}")
        for _, t in (d.get("textures") or {}).items():
            if isinstance(t, str) and not t.startswith("#") and t.startswith("create:"):
                want = "textures/" + t.split(":", 1)[1] + ".png"
                if want not in files:
                    failures.append(f"[T] {rel} 贴图未导入: {t}")

    # [P] PNG 可解析
    for p in textures:
        w, h = png_size(p.read_bytes())
        if (w, h) == (0, 0):
            failures.append(f"[P] {p.relative_to(root).as_posix()} 不是有效 PNG")
        mcm = p.with_suffix(p.suffix + ".mcmeta")
        if mcm.exists() and h % w != 0:
            warns.append(f"[T] {p.name} 有 mcmeta 但高{h}不是宽{w}的整数倍")

    # [M] 顶点范围
    for p in models:
        rel = p.relative_to(root).as_posix()
        d = json.loads(p.read_text(encoding="utf-8"))
        for e in d.get("elements") or []:
            fr, to = e.get("from"), e.get("to")
            if not (fr and to):
                continue
            for axis, (lo, hi) in {"x": (-16, 32), "y": (0, 32), "z": (-16, 32)}.items():
                i = "xyz".index(axis)
                if fr[i] < lo or to[i] > hi:
                    warns.append(f"[M] {rel} 顶点 {axis} 越界: {fr[i]}..{to[i]}")

    # [S] 子集覆盖
    subset = Path(args.subset)
    if subset.exists():
        data = json.loads(subset.read_text(encoding="utf-8"))
        for iid, rec in (data.get("items") or {}).items():
            if not rec.get("found"):
                failures.append(f"[S] {iid} 未命中模型")
    else:
        warns.append(f"[S] 子集文件缺失: {subset}")

    print(f"模型 {len(models)} / 贴图 {len(textures)}")
    print(f"失败 {len(failures)} / 提醒 {len(warns)}")
    for f in failures:
        print("  FAIL", f)
    for w in warns:
        print("  WARN", w)
    return 0 if not failures else 1


if __name__ == "__main__":
    sys.exit(main())
