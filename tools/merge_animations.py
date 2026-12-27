#!/usr/bin/env python3
"""把工具箱的动画轨道合并进服务端的 animations.yml（不覆盖他人轨道）。

`plugins/ArcMenu/animations.yml` 是**全服唯一**的动画目录（tracks / transitions / menus），
里面已经有别的菜单在用。所以必须增量合并：
  * 同名 track / menu 绑定已存在 -> 跳过并报告（不静默覆盖）
  * 写盘前先备份为 `animations.yml.bak-<时间戳>`

用法：
    python tools/merge_animations.py <输入片段> <目标 animations.yml> [--dry-run]
"""
from __future__ import annotations

import shutil
import sys
from datetime import datetime
from pathlib import Path

import yaml


def main() -> int:
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    dry = "--dry-run" in sys.argv
    if len(args) != 2:
        print("用法: python tools/merge_animations.py <片段.yml> <目标.yml> [--dry-run]")
        return 2

    src_path, dst_path = Path(args[0]), Path(args[1])
    if not src_path.is_file():
        print(f"片段不存在: {src_path}")
        return 1
    if not dst_path.is_file():
        print(f"目标不存在: {dst_path}")
        return 1

    src = yaml.safe_load(src_path.read_text(encoding="utf-8")) or {}
    dst = yaml.safe_load(dst_path.read_text(encoding="utf-8")) or {}

    if dst.get("schema-version") != 1:
        print(f"目标 schema-version 异常: {dst.get('schema-version')}")
        return 1

    added_tracks, skipped_tracks = [], []
    dst.setdefault("tracks", {})
    for tid, tr in (src.get("tracks") or {}).items():
        if tid in dst["tracks"]:
            skipped_tracks.append(tid)
        else:
            dst["tracks"][tid] = tr
            added_tracks.append(tid)

    added_menus, skipped_menus = [], []
    dst.setdefault("menus", {})
    for mid, bind in (src.get("menus") or {}).items():
        if mid in dst["menus"]:
            skipped_menus.append(mid)
        else:
            dst["menus"][mid] = bind
            added_menus.append(mid)

    print(f"轨道：新增 {len(added_tracks)} / 跳过同名 {len(skipped_tracks)}")
    print(f"菜单绑定：新增 {len(added_menus)} / 跳过同名 {len(skipped_menus)}")
    if skipped_tracks:
        print("  跳过的轨道:", ", ".join(skipped_tracks[:6]), "..." if len(skipped_tracks) > 6 else "")
    if dry:
        print("[dry-run] 未写盘")
        return 0

    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    backup = dst_path.with_name(f"{dst_path.name}.bak-{stamp}")
    shutil.copy2(dst_path, backup)
    print(f"已备份 -> {backup}")

    dst_path.write_text(
        yaml.safe_dump(dst, allow_unicode=True, sort_keys=False, width=1000),
        encoding="utf-8",
    )
    print(f"已写入 -> {dst_path}（tracks 共 {len(dst['tracks'])}）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
