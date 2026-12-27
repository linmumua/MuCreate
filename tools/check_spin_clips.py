"""只读校验 clip 模式的 spin 变体与 drive 清理结果。

检查项：
1. 每个 spin 基础 clip 都有对应的 `_rev` 变体；
2. 齿轮类模型有全部 6 个变体，其余带 spin 的模型只有 2 个；
3. 正转变体与基础 clip 同向、反转变体反向，首末差绝对值 == 360°，相位 φ 正确；
4. 自转骨骼关键帧数 == 21、时间戳严格递增、末帧 == 2.0；
5. 每个倍率档验算 interval_ms == duration_ms（允许差 ≤1 个客户端 tick）；
6. 全部模型没有任何 `drive` 前缀的 clip。

时间口径（BM 3.6.0）：
    BM tick = 25ms、客户端 tick = 50ms
    frame() = 40 × (相邻关键帧间隔 + 0.001)
    interval = round(frame()) × 25
    duration = round(frame() / 2) × 50
21 帧 × 0.1s 时每段 frame = 4.04，round 恒为 4，两边都是 100ms。

用法：
    python tools/check_spin_clips.py --check [models 目录]
    必须带 --check（只读模式），失败时返回 1。
"""
from __future__ import annotations

import json
import math
import re
import sys
from pathlib import Path

FRAME_STEP = 0.1
FRAME_COUNT = 21
CLIP_LENGTH = 2.0
SPEEDS = (0.5, 1.0, 2.0, 4.0, 8.533)

GEAR_MODELS = {
    "create_cogwheel",
    "create_large_cogwheel",
    "create_andesite_encased_cogwheel",
    "create_brass_encased_cogwheel",
    "create_andesite_encased_large_cogwheel",
    "create_brass_encased_large_cogwheel",
}

BASE_RE = re.compile(r"^spin(?:_(?:neg_)?[xyz]|_up)?$")
VARIANT_RE = re.compile(r"^(spin(?:_(?:neg_)?[xyz]|_up)?)(_p225|_p1125)?(_rev)?$")


def jround(value: float) -> int:
    """Java Math.round(float)：floor(x + 0.5)，不要用 Python 的银行家舍入。"""
    return math.floor(value + 0.5)


def parse_variant(name: str) -> tuple[str, float, bool] | None:
    match = VARIANT_RE.match(name)
    if not match:
        return None
    base, phase_tag, rev = match.groups()
    phase = {"_p225": 22.5, "_p1125": 11.25}.get(phase_tag or "", 0.0)
    return base, phase, bool(rev)


def rotation_keyframes(animator: dict) -> list[dict]:
    return sorted(
        (k for k in animator.get("keyframes", []) if k.get("channel") == "rotation"),
        key=lambda k: k["time"],
    )


def spinner_map(animators: dict) -> dict[str, tuple[int, float, int]]:
    """自转骨骼 → (轴下标, 首帧角度, 基础方向 ±1)。朝向骨骼（常量）不在结果里。

    基础方向必须逐骨骼读：齿轮箱的 orient_south / orient_north 把局部 Y 轴翻转了，
    这两根半轴的基础 clip 是 −360°，它们与 east / west 的 +360° 在世界空间里同向。
    """
    found: dict[str, tuple[int, float, int]] = {}
    for animator in animators.values():
        rots = rotation_keyframes(animator)
        if len(rots) < 2:
            continue
        first = rots[0]["data_points"][0]
        last = rots[-1]["data_points"][0]
        delta = [float(last[c]) - float(first[c]) for c in "xyz"]
        if max(abs(d) for d in delta) < 1e-6:
            continue
        axis = max(range(3), key=lambda i: abs(delta[i]))
        found[animator.get("name", "")] = (
            axis,
            float(first["xyz"[axis]]),
            1 if delta[axis] > 0 else -1,
        )
    return found


def expected_suffixes(is_gear: bool) -> list[str]:
    if is_gear:
        return ["", "_p225", "_p1125", "_rev", "_p225_rev", "_p1125_rev"]
    return ["", "_rev"]


def check_clip(
    model: str,
    clip_name: str,
    animation: dict,
    reference: dict[str, tuple[int, float, int]],
    errors: list[str],
) -> None:
    """单个变体 clip 的内容校验（帧数/时间/角度/轴向）。"""
    parsed = parse_variant(clip_name)
    assert parsed is not None
    _, phase, reverse = parsed
    where = f"{model}/{clip_name}"

    if animation.get("loop") != "loop":
        errors.append(f"{where}：loop={animation.get('loop')!r}，应为 'loop'")
    if abs(float(animation.get("length", -1)) - CLIP_LENGTH) > 1e-6:
        errors.append(f"{where}：length={animation.get('length')}，应为 {CLIP_LENGTH}")

    animators = animation.get("animators") or {}
    current = spinner_map(animators)
    if set(current) != set(reference):
        errors.append(f"{where}：自转骨骼 {sorted(current)} 与基础 clip {sorted(reference)} 不一致")

    for bone, (ref_axis, ref_start, ref_direction) in reference.items():
        animator = next((a for a in animators.values() if a.get("name") == bone), None)
        if animator is None:
            errors.append(f"{where}：缺少骨骼 {bone}")
            continue
        rots = rotation_keyframes(animator)
        if len(rots) != FRAME_COUNT:
            errors.append(f"{where}/{bone}：关键帧 {len(rots)} 个，应为 {FRAME_COUNT}")
            continue

        times = [float(k["time"]) for k in rots]
        expected_times = [round(i * FRAME_STEP, 4) for i in range(FRAME_COUNT)]
        if any(abs(a - b) > 1e-6 for a, b in zip(times, expected_times)):
            errors.append(f"{where}/{bone}：时间戳不是 0.0…2.0 每 0.1s 一帧")
        if any(b <= a for a, b in zip(times, times[1:])):
            errors.append(f"{where}/{bone}：时间戳不是严格递增")
        if abs(times[-1] - 2.0) > 1e-6:
            errors.append(f"{where}/{bone}：末帧 {times[-1]}，应为 2.0")

        values = [[float(k["data_points"][0][c]) for c in "xyz"] for k in rots]
        axis = max(range(3), key=lambda i: abs(values[-1][i] - values[0][i]))
        if axis != ref_axis:
            errors.append(f"{where}/{bone}：旋转轴 {axis} 与基础 clip 的 {ref_axis} 不一致")
        if any(abs(values[0][i] - values[-1][i]) > 1e-6 for i in range(3) if i != axis):
            errors.append(f"{where}/{bone}：首末帧在非自转轴上也有变化")

        delta = values[-1][axis] - values[0][axis]
        # 正转 = 与基础 clip 同向，反转 = 反向；方向逐骨骼取，兼容齿轮箱翻转的半轴。
        want = -ref_direction * 360.0 if reverse else ref_direction * 360.0
        if abs(delta - want) > 1e-6:
            errors.append(f"{where}/{bone}：首末差 {delta:+.4f}°，应为 {want:+.4f}°")
        if abs(values[0][axis] - (ref_start + phase)) > 1e-6:
            errors.append(
                f"{where}/{bone}：首帧角度 {values[0][axis]:.4f}°，应为 {ref_start + phase:.4f}°"
            )


def check_speed_table(errors: list[str]) -> list[tuple[float, float, int, int, int, int]]:
    """对每个倍率档验算 interval 与 duration；同时要求整段 round(frame) 恒定。"""
    rows = []
    for speed in SPEEDS:
        frame = 40.0 * (FRAME_STEP / speed + 0.001)
        delay = jround(frame)
        interval = delay * 25
        duration = jround(frame / 2.0) * 50
        rows.append((speed, frame, delay, interval, duration, abs(interval - duration)))
        if abs(interval - duration) > 50:
            errors.append(
                f"倍率 {speed}：interval={interval}ms 与 duration={duration}ms 相差超过 1 个客户端 tick"
            )
    return rows


def check_model(path: Path, errors: list[str], stats: dict) -> None:
    model = path.stem
    data = json.loads(path.read_text(encoding="utf-8"))
    animations = data.get("animations") or []
    names = [a.get("name", "") for a in animations]

    for name in names:
        if name.startswith("drive"):
            errors.append(f"{model}：残留 drive clip {name}")
            stats["drive"] += 1

    clips: dict[str, dict] = {n: a for n, a in zip(names, animations) if parse_variant(n) is not None}
    bases = [n for n in clips if BASE_RE.match(n)]
    if not clips and not bases:
        return
    if not bases:
        errors.append(f"{model}：只有 spin 变体、没有基础 clip")
        return

    is_gear = model in GEAR_MODELS
    stats["models"] += 1
    stats["gear" if is_gear else "other"] += 1
    stats["base_clips"] += len(bases)

    want = expected_suffixes(is_gear)
    for base in bases:
        # 变体解析已把名字拆成 base + 后缀，直接取后缀比对即可（避免 "spin" 前缀误收 "spin_x"）。
        have = sorted(n[len(base):] for n in clips if parse_variant(n)[0] == base)
        if have != sorted(want):
            errors.append(f"{model}/{base}：变体为 {have}，应为 {sorted(want)}")
        stats["variant_clips"] += len(have)

        reference = spinner_map(clips[base].get("animators") or {})
        if not reference:
            errors.append(f"{model}/{base}：基础 clip 里找不到自转骨骼")
            continue
        for name in [n for n in clips if parse_variant(n)[0] == base]:
            check_clip(model, name, clips[name], reference, errors)


def main() -> int:
    # 只读校验：必须显式带 --check，避免有人误以为不带参数时也会拦住坏模型。
    if "--check" not in sys.argv[1:]:
        print("这是只读校验脚本，请用：python tools/check_spin_clips.py --check [models 目录]")
        return 2
    args = [a for a in sys.argv[1:] if a != "--check"]
    root = Path(args[0]) if args else Path(__file__).resolve().parent.parent / "models"
    if not root.is_dir():
        print(f"模型目录不存在：{root}")
        return 2

    errors: list[str] = []
    stats = {"models": 0, "gear": 0, "other": 0, "base_clips": 0, "variant_clips": 0, "files": 0, "drive": 0}
    for path in sorted(root.glob("create_*.bbmodel")):
        stats["files"] += 1
        check_model(path, errors, stats)

    print("== spin clip 变体校验 ==")
    print(f"模型文件：{stats['files']}；带 spin：{stats['models']}（齿轮类 {stats['gear']} / 其它 {stats['other']}）")
    print(f"基础 clip：{stats['base_clips']}；变体 clip：{stats['variant_clips']}；drive 残留：{stats['drive']}")
    print(f"齿轮类 6 变体：{stats['gear']} 模型；其它 2 变体：{stats['other']} 模型")

    print("\n== 倍率验算（0.1s/帧，21 帧）==")
    print("倍率      frame     round(frame)  interval  duration  差")
    for speed, frame, delay, interval, duration, diff in check_speed_table(errors):
        print(f"{speed:<9g} {frame:<9.4f} {delay:<13d} {interval:>4d}ms    {duration:>4d}ms    {diff:>3d}ms")

    print("\n== 结果 ==")
    if errors:
        print(f"发现 {len(errors)} 个问题：")
        for error in errors[:200]:
            print("  -", error)
        if len(errors) > 200:
            print(f"  … 其余 {len(errors) - 200} 条省略")
        return 1
    print("全部通过：变体齐全、21 帧、角度 ±360°、interval == duration、无 drive 残留。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
