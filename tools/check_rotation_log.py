#!/usr/bin/env python3
"""读取 Minecraft 服务器日志，自动判断 MuCreate 转动系统是否正常。

数据来源：`/mucreate debug spinprobe` 生成的 `[probe]` 调试行（10 秒，每 5 tick 一行）。
探针格式（由 probe/SpinProbe.kt 写死）：

    [probe] tick=5 angleA=45.00 angleB=45.00 calls=12 callsA=6 callsB=6 \
            expect=6 ratio=2.00 delta=0.00 mode=modifier \
            boneA=0.0/0.0/0.0 boneB=0.0/0.0/0.0

其中 `calls` 是两根锚点修饰器的累计调用次数**之和**（每 tick 各一次 → 约 2 次/tick），
`ratio = calls / expect`，因为合并了两根杆，正常值约 2.0，**不作为判断阈值**。
另有 `[probe] 开始：…` / `[probe] 结束，…` / `[probe] 生成失败…` 三类无 key=value 的行，
解析时会自动跳过，并单独统计（用于判断探针到底跑没跑起来）。

检查项：
  [1] `calls` 是否随 tick 线性增长，且平均每服务器 tick >= 1 次；
  [2] 两根杆的角度差（按 360° 取模后再比较）是否始终 < 1°；
  [3] 角度每 5 tick 的增量是否恒定：不跳回 0°、不反向、不中途卡住。
      注意：探针的两根杆**故意不带动力源**，所以角度恒定为正确结果，
      「全程零增量」判为通过（并给出提示）；需要验真实转动时加 --require-rotation，
      用玩家手摇曲柄 + 同轴传动件的场景跑同一命令即可。
  [4] 统计 `[place]` / `[crank]` / `[phase]` 行，以及含 MuCreate 的 WARN/ERROR 行。

`[probe]` 行的字段名可能与预期不同，解析对 key=value 形式宽松匹配；
若键名另有一套，可用 `--map` 或修改 DEFAULT_ALIASES 调整。

用法：
    python tools/check_rotation_log.py
    python tools/check_rotation_log.py --log "E:/我的世界插件/create/logs/latest.log"
    python tools/check_rotation_log.py --map angleA=angle_x,angleB=angle_y,calls=cnt,tick=t
    python tools/check_rotation_log.py --min-calls-per-tick 1.0 --max-angle-diff 1.0
    python tools/check_rotation_log.py --require-rotation    # 要求角度必须转动

退出码：0 = 判断项全部通过；1 = 有判断项未通过；2 = 无法分析（缺文件 / 无 `[probe]` 行 / 字段无法识别）。
"""
from __future__ import annotations

import argparse
import gzip
import re
import statistics
import sys
from collections import Counter
from dataclasses import dataclass, field
from pathlib import Path

# ---------------------------------------------------------------- 常量配置 ---

DEFAULT_LOG = Path("E:/我的世界插件/create/logs/latest.log")

PROBE_TAG = "[probe]"
EXTRA_TAGS = ("place", "crank", "phase")

# 逻辑字段 -> 可接受的日志键名（小写比较）。解析时按顺序取第一个出现过的名字。
# 若日志里是别的名字，用 --map 覆盖，或直接改这里。
DEFAULT_ALIASES: dict[str, tuple[str, ...]] = {
    "tick": (
        "tick", "ticks", "t", "servertick", "server_tick", "srv_tick", "spintick",
    ),
    "angleA": (
        "anglea", "angle_a", "angle1", "angle_1", "angle0", "angle_0",
        "shafta", "shaft_a", "rota", "rot_a", "rotationa", "rotation_a", "a",
    ),
    "angleB": (
        "angleb", "angle_b", "angle2", "angle_2", "angle3", "angle_3",
        "shaftb", "shaft_b", "rotb", "rot_b", "rotationb", "rotation_b", "b",
    ),
    "calls": (
        "calls", "call", "callcount", "call_count", "count", "cnt",
        "invocations", "invokes", "hits", "modifiercalls", "modifier_calls",
    ),
}

FVALUE = r"-?\d+(?:\.\d+)?(?:[eE][-+]?\d+)?"
KV_RE = re.compile(rf"([A-Za-z_][A-Za-z0-9_\-]*)\s*[=:]\s*({FVALUE})")
# 同一行的非数值字段（mode=modifier、boneA=0.0/0.0/0.0、boneA=no-tracker 等）
RAW_FIELD_RE = re.compile(r"([A-Za-z_][A-Za-z0-9_\-]*)\s*[=:]\s*([^\s\]]+)")
BONE_FIELDS = ("bonea", "boneb")
LEVEL_RE = re.compile(r"\b(WARN|ERROR|SEVERE|FATAL)\b")

PROBE_START_RE = re.compile(r"\[probe\]\s*开始")
PROBE_END_RE = re.compile(r"\[probe\]\s*结束")
PROBE_FAIL_RE = re.compile(r"\[probe\][^\n]*生成失败")

FULL_WIDTH = 60


class ProbeParseError(RuntimeError):
    """无法从日志中得到可用于判断的数据。"""


# ------------------------------------------------------------------ 读取 ---

def read_log_lines(path: Path) -> list[str]:
    """读取日志行；支持 .log 与 .log.gz。"""
    if not path.exists():
        raise ProbeParseError(f"日志文件不存在：{path}")
    opener = gzip.open if path.suffix.lower() == ".gz" else open
    with opener(path, "rt", encoding="utf-8", errors="replace") as fh:
        return fh.read().splitlines()


# ------------------------------------------------------------------ 解析 ---

@dataclass
class ProbeRecord:
    """一条 `[probe]` 行解析出的原始键值对。"""
    lineno: int
    raw: str
    values: dict[str, float]           # 小写键名 -> 数值
    names: dict[str, str]              # 小写键名 -> 原始键名（用于报告展示）
    raw_fields: dict[str, str] = field(default_factory=dict)  # 小写键名 -> 原始字符串值

    def get(self, logical_key: str) -> float | None:
        return self.values.get(logical_key)


def parse_probe_records(lines: list[str]) -> list[ProbeRecord]:
    """从所有 `[probe]` 行里提取 key=value 数字，键名统一转小写。

    没有数值字段的 `[probe]` 行（开始 / 结束 / 生成失败）直接跳过，
    不算解析失败，由 collect_probe_details 单独统计。
    """
    records: list[ProbeRecord] = []
    for idx, line in enumerate(lines, start=1):
        pos = line.find(PROBE_TAG)
        if pos < 0:
            continue
        payload = line[pos + len(PROBE_TAG):]
        values: dict[str, float] = {}
        names: dict[str, str] = {}
        raw_fields: dict[str, str] = {}
        for key, val in KV_RE.findall(payload):
            lk = key.lower()
            try:
                values[lk] = float(val)
            except ValueError:
                continue
            names.setdefault(lk, key)
        for key, val in RAW_FIELD_RE.findall(payload):
            raw_fields.setdefault(key.lower(), val)
        if values:
            records.append(
                ProbeRecord(
                    lineno=idx, raw=line, values=values, names=names, raw_fields=raw_fields
                )
            )
    return records


def resolve_fields(
    records: list[ProbeRecord],
    overrides: dict[str, str] | None = None,
) -> tuple[dict[str, str], Counter]:
    """确定每个逻辑字段对应日志里的哪个键名。

    返回 (逻辑字段 -> 实际键名, 日志中出现过的键名计数)。
    缺少 tick / calls / angleA / angleB 时抛 ProbeParseError。
    """
    overrides = {k: v.lower() for k, v in (overrides or {}).items()}
    seen: Counter = Counter()
    for rec in records:
        seen.update(rec.values.keys())

    mapping: dict[str, str] = {}
    missing: list[str] = []
    for logical, aliases in DEFAULT_ALIASES.items():
        if logical in overrides:
            key = overrides[logical]
            if key not in seen:
                raise ProbeParseError(
                    f"--map 指定的字段 {logical}={key} 在 [probe] 行里找不到。"
                    f"日志中实际出现的键名：{', '.join(sorted(seen))}"
                )
            mapping[logical] = key
            continue
        for alias in aliases:
            if alias in seen:
                mapping[logical] = alias
                break
        else:
            missing.append(logical)

    if missing:
        hint = ", ".join(f"{k}={sorted(DEFAULT_ALIASES[k])[:3]}" for k in missing)
        raise ProbeParseError(
            f"无法识别字段：{', '.join(missing)}。"
            f"日志中实际出现的键名：{', '.join(sorted(seen)) or '（无）'}。"
            f"请用 --map 指定，例如 --map {hint}"
        )
    return mapping, seen


@dataclass
class Sample:
    """一个采样点（对应一条 `[probe]` 行）。"""
    index: int
    tick: float
    angle_a: float
    angle_b: float
    calls: float
    lineno: int


def build_samples(
    records: list[ProbeRecord],
    mapping: dict[str, str],
    tick_step: float = 5.0,
) -> tuple[list[Sample], list[str]]:
    """把原始记录整理成采样序列。

    若日志没有 tick 字段或 tick 并非严格递增，则按出现顺序合成 tick（每行 tick_step）。
    返回 (采样点列表, 提示信息列表)。
    """
    notes: list[str] = []
    ticks = [rec.values[mapping["tick"]] for rec in records]
    sequential = all(b > a for a, b in zip(ticks, ticks[1:]))
    if not sequential and len(records) > 1:
        notes.append(
            "日志中的 tick 不是严格递增（可能被重启或日志交错），"
            f"已改为按行序合成 tick（步长 {tick_step:g}）。"
        )

    samples: list[Sample] = []
    for i, rec in enumerate(records):
        tick = ticks[i] if sequential else i * tick_step
        samples.append(
            Sample(
                index=i,
                tick=tick,
                angle_a=rec.values[mapping["angleA"]],
                angle_b=rec.values[mapping["angleB"]],
                calls=rec.values[mapping["calls"]],
                lineno=rec.lineno,
            )
        )
    return samples, notes


# -------------------------------------------------------------- 角度工具 ---

def angle_gap(a: float, b: float) -> float:
    """两根杆的角度差，按 360° 取模后取最短弧，范围 [0, 180]。"""
    d = (a - b) % 360.0
    return min(d, 360.0 - d)


def wrap180(delta: float) -> float:
    """把角度差折算到 (-180, 180]，用于跨 0°/360° 时求真实增量。"""
    d = delta % 360.0
    return d - 360.0 if d > 180.0 else d


def _is_number(text: str) -> bool:
    try:
        float(text)
    except ValueError:
        return False
    return True


def linear_fit(xs: list[float], ys: list[float]) -> tuple[float, float, float]:
    """最小二乘直线拟合，返回 (斜率, 截距, R²)。"""
    n = len(xs)
    mx = sum(xs) / n
    my = sum(ys) / n
    sxx = sum((x - mx) ** 2 for x in xs)
    sxy = sum((x - mx) * (y - my) for x, y in zip(xs, ys))
    if sxx == 0:
        return 0.0, my, 0.0
    slope = sxy / sxx
    intercept = my - slope * mx
    ss_tot = sum((y - my) ** 2 for y in ys)
    ss_res = sum((y - (slope * x + intercept)) ** 2 for x, y in zip(xs, ys))
    if ss_tot == 0:
        r2 = 1.0 if ss_res == 0 else 0.0
    else:
        r2 = 1.0 - ss_res / ss_tot
    return slope, intercept, r2


# -------------------------------------------------------------- 判断项 ---

@dataclass
class Check:
    key: str
    title: str
    ok: bool
    detail: list[str] = field(default_factory=list)


def check_calls_linear(
    samples: list[Sample],
    min_per_tick: float = 1.0,
    min_r2: float = 0.99,
) -> Check:
    """[1] 修饰器调用次数随 tick 线性增长，平均每 tick >= min_per_tick。"""
    c = Check("calls", f"修饰器调用次数随 tick 线性增长（阈值 >= {min_per_tick:g} 次/tick）", False)
    if len(samples) < 3:
        c.detail.append(f"采样点太少（{len(samples)} 个），无法判断线性增长。")
        return c

    ticks = [s.tick for s in samples]
    calls = [s.calls for s in samples]
    span = ticks[-1] - ticks[0]
    delta = calls[-1] - calls[0]
    slope, _intercept, r2 = linear_fit(ticks, calls)
    avg = delta / span if span > 0 else 0.0

    decreases = [
        (prev, cur) for prev, cur in zip(samples, samples[1:]) if cur.calls < prev.calls
    ]

    c.detail.append(f"采样点 {len(samples)} 个，tick {ticks[0]:g} → {ticks[-1]:g}（跨度 {span:g}）。")
    c.detail.append(f"调用次数 {calls[0]:g} → {calls[-1]:g}，总增量 {delta:g}。")
    c.detail.append(f"线性拟合斜率 {slope:.4f} 次/tick，R² = {r2:.6f}。")
    c.detail.append(f"平均 {(avg if span > 0 else 0):.4f} 次/tick（要求 >= {min_per_tick:g}）。")

    if decreases:
        first = decreases[0][1]
        c.detail.append(
            f"✗ 出现 {len(decreases)} 处计数回退（首个在第 {first.index + 1} 个采样点，"
            f"日志第 {first.lineno} 行），累计计数不应下降。"
        )
        return c
    if slope <= 0:
        c.detail.append("✗ 拟合斜率为 0 或负数，调用次数没有随 tick 增长。")
        return c
    if r2 < min_r2:
        c.detail.append(
            f"✗ 线性度不足：R² = {r2:.6f} < {min_r2:g}，说明调用次数增长不均匀。"
        )
        return c
    if avg < min_per_tick:
        c.detail.append(
            f"✗ 平均调用频率 {avg:.4f} 次/tick < {min_per_tick:g}，修饰器触发偏少。"
        )
        return c

    c.ok = True
    c.detail.append("✓ 线性增长且调用频率达标。")
    return c


def check_angle_sync(samples: list[Sample], max_diff: float = 1.0) -> Check:
    """[2] 两根杆的角度差始终 < max_diff 度（按 360° 取模）。"""
    c = Check("sync", f"两根杆角度差始终 < {max_diff:g}°（360° 取模后比较）", False)
    if not samples:
        c.detail.append("没有采样点。")
        return c

    gaps = [(angle_gap(s.angle_a, s.angle_b), s) for s in samples]
    worst_gap, worst = max(gaps, key=lambda item: item[0])
    bad = [(g, s) for g, s in gaps if g >= max_diff]

    c.detail.append(f"最大角度差 {worst_gap:.4f}°（第 {worst.index + 1} 个采样点，日志第 {worst.lineno} 行）。")
    if bad:
        g, s = bad[0]
        c.detail.append(
            f"✗ 有 {len(bad)} 个采样点超出阈值；首个超限点 tick={s.tick:g}，"
            f"angleA={s.angle_a:.3f}° angleB={s.angle_b:.3f}° 差值 {g:.4f}°。"
        )
        return c

    c.ok = True
    c.detail.append("✓ 两根杆全程保持同步。")
    return c


def check_delta_stability(
    samples: list[Sample],
    rel_tol: float = 0.25,
    min_step_deg: float = 0.1,
    tick_step: float = 5.0,
    require_rotation: bool = False,
) -> Check:
    """[3] 角度增量恒定：不跳回 0°、不反向、不中途卡住。

    探针的两根杆故意没有动力源，所以角度恒定为正确结果：全程零增量时判通过并给出提示。
    require_rotation=True（--require-rotation）时才要求必须存在真实转动增量。
    """
    c = Check(
        "delta",
        f"角度每 {tick_step:g} tick 的增量恒定（不跳回 0°、不反向、不中途卡住）",
        False,
    )
    if len(samples) < 3:
        c.detail.append(f"采样点太少（{len(samples)} 个），无法判断增量稳定性。")
        return c

    rates: list[float] = []
    refs: list[Sample] = []
    for prev, cur in zip(samples, samples[1:]):
        dt = cur.tick - prev.tick
        if dt <= 0:
            continue
        d = wrap180(cur.angle_a - prev.angle_a)
        rates.append(d / dt * tick_step)  # 归一到每 tick_step 个 tick 的增量
        refs.append(cur)

    if not rates:
        c.detail.append("没有可用的连续采样对（tick 未推进）。")
        return c

    abs_rates = [abs(r) for r in rates]
    median_abs = statistics.median(abs_rates)
    mean_abs = sum(abs_rates) / len(abs_rates)
    stalls = [(r, s) for r, s in zip(rates, refs) if abs(r) < min_step_deg]
    signs = {1 if r > 0 else -1 for r in rates if abs(r) >= min_step_deg}
    # 中位数为 0（过半采样没动）时退回用均值做基准，避免离散度恒显示 0%
    base_abs = median_abs if median_abs > 0 else mean_abs
    spread = (max(abs_rates) - min(abs_rates)) / base_abs if base_abs > 0 else 0.0

    # 全程零增量：探针两根杆未接动力源，角度本来就是常量。
    if not signs:
        angle = samples[0].angle_a
        c.detail.append(
            f"共 {len(rates)} 个增量样本，每 {tick_step:g} tick 增量全为 0"
            f"（angleA 恒定 {angle:.2f}°）。"
        )
        if require_rotation:
            c.detail.append(
                "✗ 已指定 --require-rotation，但角度全程没有变化。"
                "探针本身不带动力源；请让玩家放「手摇曲柄 + 同轴传动杆/齿轮」并摇动后重跑。"
            )
            return c
        c.ok = True
        c.detail.append(
            "✓ 角度恒定无跳变（零增量）。探针两根杆未接入动力源，角度不变属预期结果；"
            "本项只验「不跳回 0°、不反向、不卡顿」，不要求真的在转。"
        )
        c.detail.append(
            "  如需验证真实转动，用玩家手摇曲柄 + 同轴传动件重跑并加 --require-rotation。"
        )
        return c

    c.detail.append(
        f"共 {len(rates)} 个增量样本，每 {tick_step:g} tick 增量："
        f"中位数 {median_abs:.4f}°（带符号中位数 {statistics.median(rates):.4f}°）。"
    )
    c.detail.append(
        f"最小 {min(abs_rates):.4f}°，最大 {max(abs_rates):.4f}°，相对离散度 {spread:.2%}。"
    )

    if stalls:
        r, s = stalls[0]
        c.detail.append(
            f"✗ 有 {len(stalls)} 处角度几乎不动（< {min_step_deg:g}°，而其它采样在转动），"
            f"首个在第 {s.index + 1} 个采样点（日志第 {s.lineno} 行），增量 {r:.4f}° —— 疑似中途停转。"
        )
        return c
    if len(signs) > 1:
        flip = next(
            (s for r, s in zip(rates, refs) if (r > 0) != (rates[0] > 0)),
            refs[0],
        )
        c.detail.append(
            f"✗ 增量方向发生翻转（第 {flip.index + 1} 个采样点，日志第 {flip.lineno} 行）"
            " —— 疑似角度跳回 0° 或反转。"
        )
        return c
    if spread > rel_tol:
        worst_rate, worst_ref = max(zip(abs_rates, refs), key=lambda item: item[0])
        c.detail.append(
            f"✗ 增量波动过大：相对离散度 {spread:.2%} > 允许的 {rel_tol:.0%}，"
            f"最大增量 {worst_rate:.4f}° 出现在第 {worst_ref.index + 1} 个采样点"
            f"（日志第 {worst_ref.lineno} 行）。"
        )
        return c

    c.ok = True
    c.detail.append("✓ 增量恒定，转速均匀无异常。")
    return c


# ------------------------------------------------------- 其余日志行统计 ---

def count_tag_lines(lines: list[str]) -> dict[str, int]:
    """统计 `[place]` / `[crank]` / `[phase]` 行数。"""
    counts = {name: 0 for name in EXTRA_TAGS}
    for line in lines:
        for name in EXTRA_TAGS:
            if f"[{name}]" in line:
                counts[name] += 1
    return counts


def collect_warnings(lines: list[str], limit: int = 10) -> tuple[int, list[str]]:
    """收集 level 为 WARN/ERROR 且提到 MuCreate 的日志行。"""
    hits = [
        line for line in lines
        if LEVEL_RE.search(line) and "mucreate" in line.lower()
    ]
    return len(hits), hits[:limit]


@dataclass
class ProbeDetails:
    """探针自身的运行细节（只用于报告，不单独作为判断项）。"""
    start_lines: int = 0
    end_lines: int = 0
    fail_lines: list[str] = field(default_factory=list)
    modes: Counter = field(default_factory=Counter)
    bone_numeric: int = 0
    bone_tokens: Counter = field(default_factory=Counter)
    ratio_min: float | None = None
    ratio_max: float | None = None
    expect_samples: int = 0
    expect_worst_dev: float = 0.0     # max(|calls - 2*expect| / (2*expect))
    expect_worst_tick: float | None = None


def collect_probe_details(lines: list[str], records: list[ProbeRecord]) -> ProbeDetails:
    """汇总探针的辅助信息：生命周期行、rotation-mode、bone 可读性、ratio 与 expect 一致性。

    注意 `calls` 是两根杆的合计，所以与 `expect` 比时应按 2 倍计算；`ratio` ≈ 2.0 属正常。
    """
    d = ProbeDetails()
    for line in lines:
        if PROBE_FAIL_RE.search(line):
            d.fail_lines.append(line.strip())
        elif PROBE_START_RE.search(line):
            d.start_lines += 1
        elif PROBE_END_RE.search(line):
            d.end_lines += 1

    for rec in records:
        mode = rec.raw_fields.get("mode")
        if mode is not None:
            d.modes[mode] += 1

        for field_name in BONE_FIELDS:
            raw = rec.raw_fields.get(field_name)
            if raw is None:
                continue
            # boneA 形如 0.0/0.0/0.0（故意用 / 分隔），也兼容 no-tracker 等标记
            parts = raw.split("/")
            if parts and all(_is_number(part) for part in parts):
                d.bone_numeric += 1
            else:
                d.bone_tokens[raw] += 1

        # calls 是两个锚点的合计，正常应约等于 2 * expect；
        # tick=0 时计数可能还是初始值，跳过 calls<=0 的样本避免噪声。
        ratio = rec.values.get("ratio")
        calls = rec.values.get("calls")
        if ratio is not None and calls is not None and calls > 0:
            d.ratio_min = ratio if d.ratio_min is None else min(d.ratio_min, ratio)
            d.ratio_max = ratio if d.ratio_max is None else max(d.ratio_max, ratio)

        expect = rec.values.get("expect")
        if expect and calls is not None and calls > 0 and expect > 0:
            dev = abs(calls - 2.0 * expect) / (2.0 * expect)
            if d.expect_samples == 0 or dev > d.expect_worst_dev:
                d.expect_worst_dev = dev
                d.expect_worst_tick = rec.values.get("tick")
            d.expect_samples += 1
    return d


# ---------------------------------------------------------------- 报告 ---

def banner(title: str) -> str:
    return "=" * FULL_WIDTH + f"\n{title}\n" + "=" * FULL_WIDTH


def format_report(
    log_path: Path,
    total_lines: int,
    records: list[ProbeRecord],
    mapping: dict[str, str],
    samples: list[Sample],
    checks: list[Check],
    notes: list[str],
    tag_counts: dict[str, int],
    warn_count: int,
    warn_lines: list[str],
    details: ProbeDetails,
    args: argparse.Namespace,
) -> str:
    out: list[str] = [banner("MuCreate 转动系统自检报告")]
    out.append(f"日志文件：{log_path}")
    out.append(f"日志行数：{total_lines}    [probe] 采样行：{len(records)}")
    if samples:
        out.append(
            f"采样区间：tick {samples[0].tick:g} → {samples[-1].tick:g}"
            f"（{len(samples)} 个采样点）"
        )
    judged = ", ".join(
        f"{logical}→{next((r.names[key] for r in records if key in r.names), key)}"
        for logical, key in mapping.items()
    )
    out.append(f"字段映射：{judged}")
    for note in notes:
        out.append(f"提示：{note}")
    out.append("")

    passed = 0
    for idx, check in enumerate(checks, start=1):
        mark = "通过" if check.ok else "未通过"
        out.append(f"[{idx}] {check.title}    【{mark}】")
        for line in check.detail:
            out.append(f"    {line}")
        out.append("")
        passed += 1 if check.ok else 0

    out.append("--- 其余日志统计 ---")
    for name in EXTRA_TAGS:
        out.append(f"    [{name}] 行数：{tag_counts.get(name, 0)}")
    out.append(f"    含 MuCreate 的 WARN/ERROR 行数：{warn_count}")
    for line in warn_lines:
        out.append(f"      {line.strip()}")
    if warn_count > len(warn_lines):
        out.append(f"      ……（仅显示前 {len(warn_lines)} 行）")
    out.append("")

    out.append("--- 探针附加信息（不作判断项） ---")
    out.append(
        f"    [probe] 生命周期行：开始 {details.start_lines} / 结束 {details.end_lines}"
        f" / 生成失败 {len(details.fail_lines)}"
    )
    for line in details.fail_lines:
        out.append(f"      {line}")
    if details.modes:
        modes = "、".join(f"{k} x{v}" for k, v in details.modes.most_common())
        out.append(f"    rotation-mode：{modes}")
    else:
        out.append("    rotation-mode：日志中未记录 mode 字段")
    if details.ratio_min is not None:
        out.append(
            f"    ratio（calls/expect）范围：{details.ratio_min:.3f} ~ {details.ratio_max:.3f}"
            "  ← 两根杆合计，正常约 2.0，不作阈值"
        )
    if details.expect_samples:
        out.append(
            f"    calls vs 2*expect：最大偏差 {details.expect_worst_dev:.2%}"
            f"（tick={details.expect_worst_tick:g}），共校验 {details.expect_samples} 个采样点"
        )
    bone_parts = [f"数值 x{details.bone_numeric}"]
    bone_parts += [f"{k} x{v}" for k, v in details.bone_tokens.most_common()]
    out.append(f"    boneA/boneB 取值：{'、'.join(bone_parts)}")
    out.append("")

    out.append("-" * FULL_WIDTH)
    if passed == len(checks):
        out.append(f"结论：{len(checks)} 项判断全部通过，转动系统正常。")
    else:
        failed = [c.title for c in checks if not c.ok]
        out.append(f"结论：{len(checks) - passed}/{len(checks)} 项未通过，转动系统异常。")
        for title in failed:
            out.append(f"      未通过：{title}")
    if details.fail_lines:
        out.append("结论补充：日志中出现「[probe] 生成失败」，探针没跑起来，结果不可信。")
    out.append("-" * FULL_WIDTH)
    return "\n".join(out)


def format_samples(samples: list[Sample], limit: int = 0) -> str:
    """调试用：把采样点以表格形式列出。"""
    rows = ["  idx   tick      angleA      angleB     diff     calls"]
    shown = samples if limit <= 0 else samples[:limit]
    for s in shown:
        rows.append(
            f"  {s.index:>3}  {s.tick:>6g}  {s.angle_a:>10.3f}  {s.angle_b:>10.3f}"
            f"  {angle_gap(s.angle_a, s.angle_b):>6.3f}  {s.calls:>9g}"
        )
    if limit > 0 and len(samples) > limit:
        rows.append(f"  ……（共 {len(samples)} 个采样点，仅显示前 {limit} 个）")
    return "\n".join(rows)


# ----------------------------------------------------------------- 主流程 ---

def parse_map_arg(text: str | None) -> dict[str, str]:
    """解析 --map "angleA=angle_x,angleB=angle_y" 形式的参数。"""
    if not text:
        return {}
    mapping: dict[str, str] = {}
    for chunk in text.split(","):
        chunk = chunk.strip()
        if not chunk:
            continue
        if "=" not in chunk:
            raise ProbeParseError(f"--map 参数格式错误：{chunk!r}，应为 逻辑字段=日志键名")
        logical, actual = (part.strip() for part in chunk.split("=", 1))
        if logical not in DEFAULT_ALIASES:
            raise ProbeParseError(
                f"--map 中的逻辑字段 {logical!r} 无效，可选：{', '.join(DEFAULT_ALIASES)}"
            )
        mapping[logical] = actual
    return mapping


def build_arg_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        description="读取 Minecraft 服务器日志，判断 MuCreate 转动系统是否正常。",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "退出码：0 = 全部通过；1 = 有判断项未通过；2 = 无法分析（缺文件/无 [probe] 行/字段无法识别）"
        ),
    )
    p.add_argument("--log", type=Path, default=DEFAULT_LOG,
                   help=f"日志路径（默认 {DEFAULT_LOG}），支持 .log / .log.gz")
    p.add_argument("--map", dest="key_map", default=None,
                   help="覆盖字段映射，如 angleA=angle_x,angleB=angle_y,calls=cnt,tick=t")
    p.add_argument("--min-calls-per-tick", type=float, default=1.0,
                   help="[1] 平均每个 tick 的最少修饰器调用次数（默认 1.0）")
    p.add_argument("--min-r2", type=float, default=0.99,
                   help="[1] 线性拟合 R² 下限（默认 0.99）")
    p.add_argument("--max-angle-diff", type=float, default=1.0,
                   help="[2] 两根杆允许的最大角度差，单位度（默认 1.0）")
    p.add_argument("--delta-tolerance", type=float, default=0.25,
                   help="[3] 角度增量允许的相对离散度（默认 0.25，即 25%%）")
    p.add_argument("--min-step-deg", type=float, default=0.1,
                   help="[3] 单个步进增量的最小值，低于此值视为角度没动（默认 0.1°）")
    p.add_argument("--require-rotation", action="store_true",
                   help="[3] 要求角度必须真实转动；探针两根杆无动力源、角度恒定时会判失败。"
                        "验真实转动请用手摇曲柄 + 同轴传动件场景并加上本参数")
    p.add_argument("--tick-step", type=float, default=5.0,
                   help="采样间隔（tick），用于缺 tick 字段时合成，以及增量归一（默认 5）")
    p.add_argument("--show-samples", type=int, default=0, metavar="N",
                   help="额外打印前 N 行采样数据，0 表示不打印")
    return p


def run(argv: list[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    try:
        lines = read_log_lines(args.log)
    except ProbeParseError as exc:
        print(f"[错误] {exc}", file=sys.stderr)
        return 2

    records = parse_probe_records(lines)
    if not records:
        fail_lines = [ln.strip() for ln in lines if PROBE_FAIL_RE.search(ln)]
        if fail_lines:
            print("[错误] 探针启动失败，日志里没有采样行：", file=sys.stderr)
            for line in fail_lines[:5]:
                print(f"       {line}", file=sys.stderr)
            print("       请换一块空地再执行 /mucreate debug spinprobe。", file=sys.stderr)
            return 2
        print(f"[错误] 日志里没有 {PROBE_TAG} 采样行：{args.log}", file=sys.stderr)
        print("       请先在游戏内执行 /mucreate debug spinprobe，再运行本脚本。", file=sys.stderr)
        return 2

    try:
        overrides = parse_map_arg(args.key_map)
        mapping, _seen = resolve_fields(records, overrides)
    except ProbeParseError as exc:
        print(f"[错误] {exc}", file=sys.stderr)
        return 2

    samples, notes = build_samples(records, mapping, tick_step=args.tick_step)
    if len(samples) < 3:
        notes.append(f"只有 {len(samples)} 个采样点，判断结果可信度很低。")

    checks = [
        check_calls_linear(samples, args.min_calls_per_tick, args.min_r2),
        check_angle_sync(samples, args.max_angle_diff),
        check_delta_stability(
            samples,
            args.delta_tolerance,
            args.min_step_deg,
            args.tick_step,
            require_rotation=args.require_rotation,
        ),
    ]
    tag_counts = count_tag_lines(lines)
    warn_count, warn_lines = collect_warnings(lines)
    details = collect_probe_details(lines, records)

    report = format_report(
        log_path=args.log,
        total_lines=len(lines),
        records=records,
        mapping=mapping,
        samples=samples,
        checks=checks,
        notes=notes,
        tag_counts=tag_counts,
        warn_count=warn_count,
        warn_lines=warn_lines,
        details=details,
        args=args,
    )
    print(report)
    if args.show_samples:
        print()
        print(format_samples(samples, args.show_samples))

    return 0 if all(c.ok for c in checks) else 1


def main(argv: list[str] | None = None) -> int:
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure is not None:
            try:
                reconfigure(encoding="utf-8", errors="replace")
            except (ValueError, OSError):
                pass
    return run(argv)


if __name__ == "__main__":
    sys.exit(main())
