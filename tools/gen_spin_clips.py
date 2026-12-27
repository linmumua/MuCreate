"""为 clip 模式生成 spin 的「相位 × 方向」变体；drive clip 由 add_drive_clips.py 单独维护。

============================================================================
重要：本脚本**不再删除 drive clip**
============================================================================
modifier 模式（默认）需要每个模型带 `drive` 系列 clip 作为骨骼修饰器的回调骨架，
clip 模式（回退）需要 `spin` 系列变体。两者必须共存：
- `python tools/gen_spin_clips.py` 只重建 spin 变体，原样保留已有 drive clip；
- `python tools/add_drive_clips.py` 只重建 drive clip，原样保留 spin 变体。

历史上本脚本会顺手删掉全部 drive clip（clip-only 时代），现在若保留那个行为，
每次跑 gen_spin_clips 都会把 modifier 模式弄坏，所以已改为保留。

============================================================================
一、时间单位（BM 3.6.0 反编译 + 实测，build/ref/bm）
============================================================================
BetterModel tick = 25ms（40Hz，Tracker 每 25ms 调一次 AnimationStateHandler.tick()）
客户端 tick     = 50ms（MC 20Hz，DISPLAY_INTERPOLATION_DURATION 的单位）

    AnimationStateHandler.frame() = 40 × (t + 0.001)

`t` 是**相邻关键帧的间隔**，不是绝对时间 —— 这一点必须说清：
bbmodel 里存的是绝对时间，但 BM 加载时 `InterpolationUtil.buildAnimation()` 写
`AnimationKeyframe` 用的是 `roundTime(time - previousTime)`，即每个关键帧只记住
「距离上一帧多久」。所以 frame() 算的是帧距，不是播放进度。

    setAfterKeyframe() → delay = round(frame())                   单位 BM tick
    BoneStateHandler.interpolationDuration() = round(frame() / 2) 单位客户端 tick

换算成墙钟：

    interval = round(40 × t) × 25ms      ← 两次关键帧推进的真实间隔
    duration = round(20 × t) × 50ms      ← 客户端插值时长

两者是 1 : 1，不是 2 : 1。要让插值正好盖住推进间隔，每个关键帧间隔都要落在
同一个 delay 桶里（round(frame()) 在整段内恒为同一个值），否则会出现
2,1,2,1 的抖动推进。

============================================================================
二、为什么是 21 帧 × 0.1 秒
============================================================================
一圈 2 秒、0.1 秒一帧 ⇒ 21 帧（0.0, 0.1, …, 2.0），20 个间隔。

    t = 0.1 → frame = 40 × (0.1 + 0.001) = 4.04
    round(frame)   = 4 → interval = 4 × 25 = 100ms
    round(frame/2) = round(2.02) = 2 → duration = 2 × 50 = 100ms

20 × 100ms = 2.0s，且每一段的 frame 都是 4.04，整段不跨桶。
换速延迟 = 一个帧距 = 100ms，正好卡在「≤100ms」的要求上。

再密（0.05s → 41 帧）只能把文件翻倍：客户端插值最小单位就是 1 tick（50ms），
0.05s 档 interval 也只有 50ms，视觉上已经是下限；0.1s 已满足 ≤100ms。
再疏（0.2s → 11 帧）则换速延迟 200ms，超过要求。

速度 s 下帧距变成 0.1/s，逐档验算见 `check_spin_clips.py --check` 的表：
    s=0.5   frame=8.04 → interval 200ms / duration 200ms
    s=1     frame=4.04 → interval 100ms / duration 100ms
    s=2     frame=2.04 → interval  50ms / duration  50ms
    s=4     frame=1.04 → interval  25ms / duration  50ms（差 0.5 tick）
    s=8.533 frame=0.51 → interval  25ms / duration   0ms（BM 跳过插值，差 0.5 tick）
两者最大差 0.5 个客户端 tick，满足「或差 ≤1 tick」。

============================================================================
三、变体命名与规模
============================================================================
    <base>                 相位 0°、正转（沿用原 clip 名，向后兼容）
    <base>_p225            相位 22.5°、正转
    <base>_p1125           相位 11.25°、正转
    <base>_rev             相位 0°、反转
    <base>_p225_rev        相位 22.5°、反转
    <base>_p1125_rev       相位 11.25°、反转

`<base>` 是模型里已有的 `spin` / `spin_x` / `spin_z` / `spin_up` / `spin_neg_x` / `spin_neg_z`。
齿轮类（6 个模型）出全部 6 个变体，其余带 spin 的件只出 2 个（相位 0° 正/反）。
齿轮名单见 `GEAR_MODELS`，依据 `GearType.kt`：`meshes = true` 只有 SMALL / LARGE，
encased 别名里只有 cogwheel 系列归到它们（encased_shaft 归 SHAFT，不参与啮合）。

旋转轴完全照抄基础 clip：每根自转骨骼取首末帧差值中非零的那个分量，
要求 |差值| == 360°；`_rev` 只把该差值取反，轴向不变。
朝向骨骼（root / orient_*）的常量关键帧原样保留。

用法：
    python tools/gen_spin_clips.py [models 目录]   # 默认仓库根的 models/
"""
from __future__ import annotations

import json
import re
import sys
import uuid
from pathlib import Path

# ── 关键帧密度：0.1 秒一帧 × 21 帧 = 2 秒一圈 ────────────────────────────────
FRAME_STEP = 0.1
FRAME_COUNT = 21
CLIP_LENGTH = round(FRAME_STEP * (FRAME_COUNT - 1), 4)   # 2.0

# 齿轮类模型：GearType.SMALL / LARGE 及其 encased 别名（共 6 个）。
GEAR_MODELS = {
    "create_cogwheel",
    "create_large_cogwheel",
    "create_andesite_encased_cogwheel",
    "create_brass_encased_cogwheel",
    "create_andesite_encased_large_cogwheel",
    "create_brass_encased_large_cogwheel",
}

# 变体顺序与命名约定一致；非齿轮模型只取 "(正转, 0°)" 与 "(反转, 0°)" 两项。
PHASES = (("", 0.0), ("_p225", 22.5), ("_p1125", 11.25))
BASE_RE = re.compile(r"^spin(?:_(?:neg_)?[xyz]|_up)?$")
VARIANT_RE = re.compile(r"^(spin(?:_(?:neg_)?[xyz]|_up)?)(_p225|_p1125)?(_rev)?$")

NAMESPACE = uuid.UUID("6f0b6a8e-2c1e-4f55-9a43-0d6c1a1f0d77")


def det_uuid(*parts: str) -> str:
    return str(uuid.uuid5(NAMESPACE, "/".join(parts)))


def fmt(value: float) -> str:
    """角度写成字符串（bbmodel 的 data_points 必须是字符串）。"""
    text = f"{value:.4f}".rstrip("0").rstrip(".")
    return "0" if text in ("", "-0") else text


def parse_variant(name: str) -> tuple[str, float, bool] | None:
    """把 `spin_x_p225_rev` 拆成 (base, 相位, 是否反转)；不是 spin 系返回 None。"""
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


def spin_bones(animators: dict) -> list[tuple[str, dict, int, list[float], int]]:
    """找出自转骨骼：返回 (uuid, animator, 轴下标, 首帧角度, 方向 ±1)。

    判定口径：首末 rotation 差值只有一个分量非零且绝对值 == 360°。
    齿轮箱的 south / north 半轴在局部坐标里是 −360°，所以方向必须逐骨骼读取，
    不能假设全模型同向。
    """
    result = []
    for uid, animator in animators.items():
        rots = rotation_keyframes(animator)
        if len(rots) < 2:
            continue
        first = rots[0]["data_points"][0]
        last = rots[-1]["data_points"][0]
        start = [float(first[c]) for c in "xyz"]
        delta = [float(last[c]) - start[i] for i, c in enumerate("xyz")]
        if max(abs(d) for d in delta) < 1e-6:
            continue
        axis = max(range(3), key=lambda i: abs(delta[i]))
        if abs(abs(delta[axis]) - 360.0) > 1e-6:
            raise ValueError(
                f"骨骼 {animator.get('name')} 的首末差值不是 ±360°：{[round(d, 4) for d in delta]}"
            )
        if any(abs(delta[i]) > 1e-6 for i in range(3) if i != axis):
            raise ValueError(
                f"骨骼 {animator.get('name')} 同时绕多轴旋转：{[round(d, 4) for d in delta]}"
            )
        result.append((uid, animator, axis, start, 1 if delta[axis] > 0 else -1))
    if not result:
        raise ValueError("clip 里找不到自转骨骼")
    return result


def build_variant(
    model: str,
    clip_name: str,
    source: dict,
    phase: float,
    reverse: bool,
) -> dict:
    """按相位/方向重建一个变体：自转骨骼 21 帧，其它骨骼原样保留。"""
    spinners = {item[0]: item for item in spin_bones(source.get("animators") or {})}
    animators: dict[str, dict] = {}
    for uid, animator in (source.get("animators") or {}).items():
        name = animator.get("name", "")
        if uid in spinners:
            _, _, axis, start, direction = spinners[uid]
            sign = -direction if reverse else direction
            keyframes = []
            for index in range(FRAME_COUNT):
                angles = list(start)
                angles[axis] = start[axis] + phase + sign * 360.0 * index / (FRAME_COUNT - 1)
                keyframes.append({
                    "channel": "rotation",
                    "uuid": det_uuid(model, clip_name, name, str(index)),
                    "time": round(index * FRAME_STEP, 4),
                    "color": -1,
                    "interpolation": "linear",
                    "data_points": [{"x": fmt(angles[0]), "y": fmt(angles[1]), "z": fmt(angles[2])}],
                })
        else:
            # 朝向骨骼是常量，保持原 clip 的 2 帧不动：只在首帧下发一次，之后静默。
            keyframes = [
                {
                    **k,
                    "uuid": det_uuid(model, clip_name, name, str(index)),
                    "data_points": [dict(p) for p in k["data_points"]],
                }
                for index, k in enumerate(sorted(animator.get("keyframes", []), key=lambda k: k["time"]))
            ]
        animators[uid] = {**{k: v for k, v in animator.items() if k != "keyframes"}, "keyframes": keyframes}

    return {
        **{k: v for k, v in source.items() if k not in ("name", "uuid", "length", "animators")},
        "name": clip_name,
        "uuid": det_uuid(model, clip_name),
        "length": CLIP_LENGTH,
        "loop": "loop",
        "animators": animators,
    }


def variant_specs(is_gear: bool) -> list[tuple[str, float, bool]]:
    specs = [("", 0.0, False)]
    if is_gear:
        specs += [(tag, phase, False) for tag, phase in PHASES[1:]]
    specs.append(("_rev", 0.0, True))
    if is_gear:
        specs += [(tag + "_rev", phase, True) for tag, phase in PHASES[1:]]
    return specs


def process(path: Path) -> tuple[int, int]:
    """处理一个模型：重建 spin 变体、保留 drive clip。返回 (生成 clip 数, 保留 drive 数)。"""
    data = json.loads(path.read_text(encoding="utf-8"))
    model = path.stem
    animations = data.get("animations") or []

    base_clips: dict[str, dict] = {}
    for animation in animations:
        name = animation.get("name", "")
        if name.startswith("drive"):
            continue
        if BASE_RE.match(name):
            base_clips[name] = animation

    drive_clips = [a for a in animations if a.get("name", "").startswith("drive")]
    if not base_clips:
        # 没有 spin 的模型：保留原文件（含可能存在的 drive），不做任何写入。
        return 0, len(drive_clips)

    is_gear = model in GEAR_MODELS
    rebuilt: dict[str, list[dict]] = {}
    for base_name, source in base_clips.items():
        rebuilt[base_name] = [
            build_variant(model, base_name + suffix, source, phase, reverse)
            for suffix, phase, reverse in variant_specs(is_gear)
        ]

    output: list[dict] = []
    emitted: set[str] = set()
    for animation in animations:
        name = animation.get("name", "")
        # 旧 spin 变体（非基础 clip）丢弃后重建；drive 原样保留。
        if parse_variant(name) is not None and name not in base_clips:
            continue
        if name in base_clips:
            if name not in emitted:
                output.extend(rebuilt[name])
                emitted.add(name)
            continue
        output.append(animation)

    missing = set(base_clips) - emitted
    if missing:
        raise ValueError(f"{model} 有基础 clip 未写出：{sorted(missing)}")

    data["animations"] = output
    path.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    return sum(len(v) for v in rebuilt.values()), len(drive_clips)


def main() -> None:
    root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parent.parent / "models"
    models = clips = drives = 0
    before = after = 0
    for path in sorted(root.glob("create_*.bbmodel")):
        raw = path.read_bytes()
        made, preserved = process(path)
        if not (made or preserved):
            continue
        clips += made
        drives += preserved
        before += len(raw)
        after += path.stat().st_size
        if made:
            models += 1
    delta = after - before
    ratio = f"{delta / before * 100:+.1f}%" if before else "n/a"
    print(f"生成 spin 变体：{models} 个模型，共 {clips} 个 clip")
    print(f"保留 drive clip：{drives} 个（由 add_drive_clips.py 单独重建）")
    print(f"改动文件体积：{before / 1024:.0f} KiB → {after / 1024:.0f} KiB（{delta:+.0f} B / {ratio}）")


if __name__ == "__main__":
    main()
