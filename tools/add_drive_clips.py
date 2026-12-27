"""
为 modifier 模式生成 `drive` 系列 clip（骨骼修饰器的"回调骨架"）。

============================================================================
一、为什么需要 drive clip
============================================================================
BetterModel 3.6.0 的 `Bone.addLocalRotModifier` 只在骨骼**推进到新关键帧**、
`BoneStateHandler.tick → updateAfter → after() → modifiedLocalRot(false)` 时被调用；
其余 BM tick 直接返回缓存值。`spin` clip 只有 0 秒 / 2 秒两个关键帧，无法提供
"每 MC tick 回调一次"的节奏，所以需要一条帧密的 `drive` clip 作为纯骨架：
- 自转骨骼（`_spin` / `_spin_<dir>`）每帧角度都写基础姿态（通常是 0），真实角度由修饰器叠加；
- 朝向骨骼（`_root` / `_orient_<dir>`）只写 1 帧常量，不参与插值。

============================================================================
二、两种 tick 与多档帧距
============================================================================
先分清两种 tick（BM 3.6.0，`build/ref/bm` 反编译实测）：
- **BM tick = 25ms**：`Tracker.TRACKER_TICK_INTERVAL = 25`，`AnimationStateHandler` 每 25ms 推进一次；
  `frame()` / `delay` 的单位都是它。
- **MC tick = 50ms**：客户端 `DISPLAY_INTERPOLATION_DURATION` 的单位（1 客户端 tick = 50ms）。

`frame() = 40 × (关键帧时间 + 0.001)`、`delay = round(frame())` 个 BM tick、
`duration = round(frame() / 2)` 个 MC tick。

**为什么降低更新频率不影响平滑度（本脚本存在的根本理由）**：
BM 的 `duration` 与 `interval` 在墙钟上相等 ——
`interval = delay × 25ms`，`duration = round(frame()/2) × 50ms ≈ frame × 25ms ≈ delay × 25ms`。
也就是说，客户端会把"上一帧姿态 → 下一帧姿态"的插值**铺满整个更新间隔**；
更新频率降低只改变"目标角多久刷新一次"，不会留下静止的空档。客户端固定 20fps 渲染，
低于 50ms 的更新最多只能被看到一次，所以原始 clip 的可感知更新间隔是
`max(50ms, delay × 25ms)`，本脚本的五个档位都满足
`原始间隔 == duration × 50ms`（见 `check()` 里的 `clip_interval_ms` 断言）。
`delay=1` 是唯一例外：服务端 25ms 推进一次，但客户端 20fps 只能看到 50ms 一次，
可感知间隔仍是 duration=50ms（多出来的包是浪费，只留给极端转速）。

**运行时还会再乘 2**：`TrackerRegistry.playDrive` 以 `speed=0.5` 播放 drive clip
（`TreeIterator.time = 关键帧时间 / speed`），关键帧间隔与 `interpolationDuration`
一起翻倍。因此**档位 N 的最终可感知间隔 = N × 50ms（N 个客户端 tick）**：
delay=16 → 800ms = 1.25 次/秒，delay=2 → 100ms，delay=1 → 50ms。
脚本里的 `delay` 是 speed=1 时的原始 BM delay；下表括号同时给出运行时值。

每个 delay 档位的帧距：

    delay=1  → FRAME_START=0.025, LENGTH=0.035   （原始 25ms；运行时 50ms = 1 客户端 tick）
    delay=2  → FRAME_START=0.049, LENGTH=0.059   （原始 50ms；运行时 100ms = 2 客户端 tick，默认档）
    delay=4  → FRAME_START=0.099, LENGTH=0.109   （原始 100ms；运行时 200ms = 4 客户端 tick）
    delay=8  → FRAME_START=0.199, LENGTH=0.209   （原始 200ms；运行时 400ms = 8 客户端 tick）
    delay=16 → FRAME_START=0.399, LENGTH=0.409   （原始 400ms；运行时 800ms = 16 客户端 tick，最慢档）

`STEP=0.0005`、`FRAME_COUNT=21` 不变；21 帧窗口 `[FRAME_START, FRAME_START+0.01]`
必须整体落在同一个 delay 桶里。对目标 delay `d`，合法区间是
`[d/40 - 0.001 - 0.0125, d/40 - 0.001 + 0.0125)`（`round(40×(t+0.001)) == d` 的边界）。
上面的 0.025 / 0.049 / 0.099 / 0.199 / 0.399 都在各档中心，窗口末端也仍在桶内。

============================================================================
三、骨骼过滤
============================================================================
必须覆盖以下四类骨骼，缺一不可（缺 root → 模型整体不跟随朝向；缺 orient → 齿轮箱
四根轴方向不对；缺 spin → 修饰器没有挂载点，角度永远不更新）：
- `_root`
- `_spin`
- `_spin_<dir>`（gear / gearbox 的 east / west / south / north）
- `_orient_<dir>`

其中 `_root` / `_orient_<dir>` 是朝向常量，每个档位只写 **1 帧**（该档的 FRAME_START）；
`_spin` / `_spin_<dir>` 写 **21 帧**（FRAME_START … FRAME_START+0.01）。

============================================================================
四、产物命名与结构
============================================================================
`spin` → `drive`、`spin_x` → `drive_x`、`spin_up` → `drive_up`、
`spin_neg_x` → `drive_neg_x` …（只处理基础 clip，不处理 `_p225` / `_rev` 变体）。

**命名规则（与运行时 `GearKinematics.driveClipName` 必须逐字一致）**：
- `delay=2` 保持原来的名字（向后兼容）：`drive` / `drive_x` / `drive_z` /
  `drive_up` / `drive_neg_x` / `drive_neg_z`；
- 其余档位：`<原名>_i<N>`，N 是该 clip 的 BM delay 值。
  例如 `drive_i1`、`drive_i4`、`drive_x_i1`、`drive_x_i8`、`drive_neg_z_i16`。

每个 drive clip：
- `length` 是该档的 LENGTH、`loop = "loop"`；
- 自转骨骼 21 帧、其它骨骼 1 帧；
- 每一帧的数据点从基础 `spin` clip 的**首帧**复制（自转骨骼通常为 0，朝向骨骼保留常量）。

用法：
    python tools/add_drive_clips.py [models 目录]       # 默认仓库根的 models/
    python tools/add_drive_clips.py --check [models 目录]  # 只校验，不写盘
"""
from __future__ import annotations

import json
import math
import re
import sys
import uuid
from pathlib import Path

# ── 关键帧密度（见头注释推导）───────────────────────────────────────────────
STEP = 0.0005
FRAME_COUNT = 21

#: delay（BM tick）→ (FRAME_START, LENGTH)。LENGTH = FRAME_START + STEP × (FRAME_COUNT-1)。
DELAY_TIERS: dict[int, tuple[float, float]] = {
    1: (0.025, 0.035),
    2: (0.049, 0.059),
    4: (0.099, 0.109),
    8: (0.199, 0.209),
    16: (0.399, 0.409),
}

#: delay=2 是旧版唯一的一套，保留原名；其余档位加 `_i<N>` 后缀。
DEFAULT_DELAY = 2

#: 基础 spin clip：spin / spin_x / spin_z / spin_up / spin_neg_x / spin_neg_z
BASE_RE = re.compile(r"^spin(?:_(?:neg_)?[xyz]|_up)?$")

#: drive clip：drive / drive_x … / drive / drive_x_i4 …
DRIVE_RE = re.compile(r"^drive(?:_(?:neg_)?[xyz]|_up)?(?:_i(\d+))?$")

# 骨骼分类
SPIN_RE = re.compile(r"_spin(?:_[a-z]+)?$")
ORIENT_RE = re.compile(r"_orient_[a-z]+$")
ROOT_RE = re.compile(r"_root$")

NAMESPACE = uuid.UUID("6f0b6a8e-2c1e-4f55-9a43-0d6c1a1f0d77")

ROOT = Path(__file__).resolve().parent.parent
MODELS = ROOT / "models"


def det_uuid(*parts: str) -> str:
    return str(uuid.uuid5(NAMESPACE, "/".join(parts)))


def fmt(value: float) -> str:
    """bbmodel 的 data_points 必须是字符串；去掉无意义的 .0 尾巴。"""
    text = f"{value:.4f}".rstrip("0").rstrip(".")
    return "0" if text in ("", "-0") else text


def jround(value: float) -> int:
    """Java Math.round(float)：floor(x + 0.5)。Python 的 round 是银行家舍入，会算错 4.5。"""
    return math.floor(value + 0.5)


def drive_name(spin_name: str, delay: int) -> str:
    """按命名规则把 spin clip 名转成某档的 drive clip 名（见头注释第四节）。"""
    base = "drive" + spin_name.removeprefix("spin")
    return base if delay == DEFAULT_DELAY else f"{base}_i{delay}"


def drive_delay_of(clip_name: str) -> int | None:
    """从 drive clip 名解析所属 delay 档；不是 drive 名返回 None。"""
    match = DRIVE_RE.match(clip_name)
    if not match:
        return None
    return int(match.group(1)) if match.group(1) else DEFAULT_DELAY


def bone_kind(bone_name: str) -> str:
    """返回 spin / orient / root / other；drive 只处理前三类。"""
    if SPIN_RE.search(bone_name):
        return "spin"
    if ORIENT_RE.search(bone_name) or ROOT_RE.search(bone_name):
        return "orient"
    return "other"


def first_point(animator: dict) -> dict:
    """取 animator 首帧的 rotation 数据点（缺失时返回 0,0,0）。"""
    keyframes = sorted(
        (k for k in animator.get("keyframes", []) if k.get("channel") == "rotation"),
        key=lambda k: k["time"],
    )
    if not keyframes:
        return {"x": "0", "y": "0", "z": "0"}
    return dict(keyframes[0]["data_points"][0])


def build_drive_clip(model: str, base: dict, delay: int) -> dict:
    """把一个基础 spin clip 转成指定 delay 档的 drive clip。"""
    frame_start, length = DELAY_TIERS[delay]
    clip_name = drive_name(base.get("name", "spin"), delay)
    animators: dict[str, dict] = {}
    for uid, animator in (base.get("animators") or {}).items():
        name = animator.get("name", "")
        kind = bone_kind(name)
        if kind == "other":
            # 非骨骼动画（例如表盘指针）不放进 drive：它们有独立的 clip 通道。
            continue
        point = first_point(animator)
        if kind == "spin":
            # 21 帧：FRAME_START … FRAME_START+0.01，全部保持基础首帧姿态，真实角度由骨骼修饰器给。
            keyframes = [
                {
                    "channel": "rotation",
                    "uuid": det_uuid(model, clip_name, name, str(index)),
                    "time": round(frame_start + index * STEP, 6),
                    "color": -1,
                    "interpolation": "linear",
                    "data_points": [dict(point)],
                }
                for index in range(FRAME_COUNT)
            ]
        else:
            # root / orient_<dir>：朝向常量只写 1 帧，避免多余的插值。
            keyframes = [
                {
                    "channel": "rotation",
                    "uuid": det_uuid(model, clip_name, name, "0"),
                    "time": frame_start,
                    "color": -1,
                    "interpolation": "linear",
                    "data_points": [dict(point)],
                }
            ]
        animators[uid] = {
            **{k: v for k, v in animator.items() if k != "keyframes"},
            "keyframes": keyframes,
        }
    return {
        **{k: v for k, v in base.items() if k not in ("name", "uuid", "length", "animators")},
        "name": clip_name,
        "uuid": det_uuid(model, clip_name),
        "length": length,
        "loop": "loop",
        "animators": animators,
    }


def process(path: Path) -> int:
    """
    处理一个 .bbmodel：删掉旧 drive clip，按基础 spin clip × 全部档位重建。

    @return 生成的 drive clip 数量（= 基础 clip 数 × 档位数）
    """
    data = json.loads(path.read_text(encoding="utf-8"))
    model = path.stem
    animations = data.get("animations") or []

    bases = [a for a in animations if BASE_RE.match(a.get("name", ""))]
    if not bases:
        # 没有 spin 的模型不生成 drive；如果残留旧 drive，应清掉
        remaining = [a for a in animations if drive_delay_of(a.get("name", "")) is None]
        if len(remaining) != len(animations):
            data["animations"] = remaining
            path.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
        return 0

    # 保留除 drive 以外的全部动画（含 spin 相位/方向变体），再按「基础 clip × 档位」追加。
    output = [a for a in animations if drive_delay_of(a.get("name", "")) is None]
    made = 0
    for base in bases:
        for delay in sorted(DELAY_TIERS):
            output.append(build_drive_clip(model, base, delay))
            made += 1
    data["animations"] = output
    path.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    return made


def bm_frame(t: float) -> float:
    """BM `AnimationStateHandler.frame()`：40 × (关键帧时间 + 0.001)。"""
    return 40.0 * (t + 0.001)


def delay_of(t: float) -> int:
    """BM `delay = round(frame())`，单位 BM tick。"""
    return jround(bm_frame(t))


def duration_of(t: float) -> int:
    """BM `interpolationDuration = round(frame() / 2)`，单位 MC tick（50ms）。"""
    return jround(bm_frame(t) / 2.0)


def clip_interval_ms(delay: int) -> int:
    """
    原始 clip 的客户端可见更新间隔（毫秒，未含运行时 speed=0.5 的拉伸）。

    客户端固定 20fps（50ms 一帧），比 50ms 更密的更新不会被看见；
    因此「原始间隔 = max(50ms, delay × 25ms)」。它与 duration × 50ms 相等，
    正是「降低更新频率仍平滑」的原因（见头注释第二节）。
    运行时以 speed=0.5 播放后两者一起翻倍，档位 N 的最终间隔 = N × 50ms。
    """
    return max(50, delay * 25)


def tolerance_interval(delay: int) -> tuple[float, float]:
    """该档 FRAME_START 的合法区间：round(40×(t+0.001)) == delay。"""
    center = delay / 40.0 - 0.001
    return center - 0.0125, center + 0.0125


def validate_tiers() -> list[str]:
    """脚本自身的参数自检：返回问题列表（空 = 通过）。"""
    problems: list[str] = []
    for delay, (frame_start, length) in sorted(DELAY_TIERS.items()):
        low, high = tolerance_interval(delay)
        expected_length = round(frame_start + STEP * (FRAME_COUNT - 1), 6)
        if not (low <= frame_start < high):
            problems.append(f"delay={delay}: FRAME_START={frame_start} 不在 [{low}, {high})")
        if abs(length - expected_length) > 1e-9:
            problems.append(f"delay={delay}: LENGTH={length} != {expected_length}")
        for index in range(FRAME_COUNT):
            t = frame_start + index * STEP
            if delay_of(t) != delay:
                problems.append(f"delay={delay}: 第 {index} 帧 {t} 的 delay={delay_of(t)} 跨桶")
                break
        duration = duration_of(frame_start)
        if clip_interval_ms(delay) != duration * 50:
            problems.append(
                f"delay={delay}: 原始间隔 {clip_interval_ms(delay)}ms != duration {duration * 50}ms"
            )
    return problems


def check_model(path: Path) -> list[str]:
    """校验一个模型的全部 drive clip：返回错误列表（空 = 通过）。"""
    problems: list[str] = []
    data = json.loads(path.read_text(encoding="utf-8"))
    animations = data.get("animations") or []
    bases = [a for a in animations if BASE_RE.match(a.get("name", ""))]
    drives = [a for a in animations if drive_delay_of(a.get("name", "")) is not None]

    if not bases:
        if drives:
            problems.append(f"{path.name}: 没有 spin clip 却残留 {len(drives)} 条 drive")
        return problems

    # 每个基础 clip 必须正好拥有全部 5 个档位（名字逐字匹配命名规则）
    expected_names = {
        drive_name(base.get("name", ""), delay)
        for base in bases
        for delay in DELAY_TIERS
    }
    actual_names = {clip.get("name", "") for clip in drives}
    missing = sorted(expected_names - actual_names)
    extra = sorted(actual_names - expected_names)
    if missing:
        problems.append(f"{path.name}: 缺少档位 {missing}")
    if extra:
        problems.append(f"{path.name}: 多出未知 drive {extra}")

    for clip in drives:
        clip_name = clip.get("name", "?")
        delay = drive_delay_of(clip_name)
        if delay not in DELAY_TIERS:
            continue
        frame_start, length = DELAY_TIERS[delay]
        if abs(float(clip.get("length", -1)) - length) > 1e-9:
            problems.append(f"{path.name}/{clip_name}: length={clip.get('length')} != {length}")
        for animator in (clip.get("animators") or {}).values():
            bone = animator.get("name", "")
            kind = bone_kind(bone)
            keyframes = sorted(
                (k for k in animator.get("keyframes", []) if k.get("channel") == "rotation"),
                key=lambda k: k["time"],
            )
            if kind == "spin":
                expected = [round(frame_start + i * STEP, 6) for i in range(FRAME_COUNT)]
                if [round(float(k["time"]), 6) for k in keyframes] != expected:
                    problems.append(f"{path.name}/{clip_name}/{bone}: 自转骨骼帧数/时间不符")
                    continue
            else:
                if len(keyframes) != 1 or abs(float(keyframes[0]["time"]) - frame_start) > 1e-9:
                    problems.append(
                        f"{path.name}/{clip_name}/{bone}: 朝向骨骼应只有 1 帧 @ {frame_start}"
                    )
                    continue
            # 逐帧 delay / duration / 桶一致性
            delays = {delay_of(float(k["time"])) for k in keyframes}
            durations = {duration_of(float(k["time"])) for k in keyframes}
            if delays != {delay}:
                problems.append(f"{path.name}/{clip_name}/{bone}: delay={sorted(delays)} != [{delay}]")
            nominal_duration = duration_of(frame_start)
            if durations != {nominal_duration}:
                problems.append(
                    f"{path.name}/{clip_name}/{bone}: duration={sorted(durations)} != [{nominal_duration}]"
                )
            # interval_ms == duration_ms（原始 clip 口径，见 clip_interval_ms）
            if clip_interval_ms(delay) != nominal_duration * 50:
                problems.append(
                    f"{path.name}/{clip_name}/{bone}: interval={clip_interval_ms(delay)}ms "
                    f"!= duration={nominal_duration * 50}ms"
                )
    return problems


def check_all(models_dir: Path) -> int:
    files = sorted(models_dir.glob("*.bbmodel"))
    bad = 0
    total_drives = 0
    problems: list[str] = validate_tiers()
    for path in files:
        found = [
            a for a in (json.loads(path.read_text(encoding="utf-8")).get("animations") or [])
            if drive_delay_of(a.get("name", "")) is not None
        ]
        total_drives += len(found)
        problems.extend(check_model(path))
    if problems:
        print(f"[FAIL] 发现 {len(problems)} 个问题：")
        for problem in problems[:80]:
            print("  -", problem)
        bad = 1
    else:
        print(
            f"[OK] {len(files)} 个模型、{total_drives} 条 drive clip 全部通过："
            f"档位={sorted(DELAY_TIERS)}、每档 length/delay/duration/interval 一致"
        )
    return bad


def main(argv: list[str] | None = None) -> int:
    args = list(argv if argv is not None else sys.argv[1:])
    tier_problems = validate_tiers()
    if tier_problems:
        for problem in tier_problems:
            print(problem, file=sys.stderr)
        return 2
    check_only = "--check" in args
    args = [a for a in args if a != "--check"]
    models_dir = Path(args[0]) if args else MODELS
    if not models_dir.is_dir():
        print(f"目录不存在：{models_dir}", file=sys.stderr)
        return 1
    if check_only:
        return check_all(models_dir)
    total = 0
    for path in sorted(models_dir.glob("*.bbmodel")):
        made = process(path)
        if made:
            total += made
            print(f"{path.name:45s} drive={made}")
    print(
        f"完成：{total} 条 drive clip（档位 {sorted(DELAY_TIERS)}，"
        f"STEP={STEP}, FRAME_COUNT={FRAME_COUNT}）"
    )
    return check_all(models_dir)


if __name__ == "__main__":
    raise SystemExit(main())
