#!/usr/bin/env python3
"""check_rotation_log.py 的单元测试。

用构造的日志覆盖三种情况：
  1. 正常：两根杆同步、匀速、修饰器调用次数线性增长；
  2. 不同步：两根杆角度差超过 1°；
  3. 停转：角度不再变化（并附带一个「跳回 0°」的变体）。

运行：
    python -m pytest tools/test_check_rotation_log.py -q
"""
from __future__ import annotations

import subprocess
import sys
from pathlib import Path

import pytest

TOOLS_DIR = Path(__file__).resolve().parent
SCRIPT = TOOLS_DIR / "check_rotation_log.py"
sys.path.insert(0, str(TOOLS_DIR))

import check_rotation_log as crl  # noqa: E402


# ------------------------------------------------------------ 构造样例日志 ---

def _line(
    tick: int,
    angle_a: float,
    angle_b: float,
    calls: int,
    style: str = "probe",
    mode: str = "modifier",
    bone: str = "0.0/0.0/0.0",
) -> str:
    """生成一条 [probe] 日志行；style 用于切换键名，验证解析的宽松性。"""
    if style == "probe":
        # 与 probe/SpinProbe.kt 的实际输出保持一致
        calls_a = calls // 2
        calls_b = calls - calls_a
        expect = tick + 1
        ratio = calls / expect if expect else 0.0
        delta = crl.angle_gap(angle_a, angle_b)
        body = (
            f"tick={tick} angleA={angle_a:.2f} angleB={angle_b:.2f} "
            f"calls={calls} callsA={calls_a} callsB={calls_b} expect={expect} "
            f"ratio={ratio:.2f} delta={delta:.2f} mode={mode} "
            f"boneA={bone} boneB={bone}"
        )
    elif style == "a":
        body = (
            f"tick={tick} angleA={angle_a:.3f} angleB={angle_b:.3f} calls={calls}"
        )
    elif style == "b":
        # 另一套键名：t / angle_a / angle_b / cnt
        body = (
            f"t={tick} angle_a={angle_a:.3f} angle_b={angle_b:.3f} cnt={calls}"
        )
    else:  # style == "c"，键值顺序打乱 + 多余字段
        body = (
            f"calls:{calls} angleB: {angle_b:.3f} note=spinprobe tick={tick} "
            f"angleA: {angle_a:.3f} extra=1"
        )
    return f"[12:00:00] [Server thread/INFO]: [MuCreate] [probe] {body}"


def build_log(
    *,
    steps: int = 41,
    deg_per_step: float = 20.0,
    calls_per_tick: float = 2.0,
    offset_b: float = 0.2,
    start_angle: float = 0.0,
    stall_from: int | None = None,
    jump_back_at: int | None = None,
    style: str = "probe",
    extra_lines: bool = True,
    lifecycle: bool = True,
    start_fail: bool = False,
) -> str:
    """按参数合成一份日志文本。

    stall_from:   从这个采样点起角度不再变化（模拟停转）
    jump_back_at: 这个采样点角度突然跳回 0° 附近
    lifecycle:    是否包含 `[probe] 开始/结束` 这两条无 key=value 的行
    start_fail:   是否包含 `[probe] 生成失败` 行（此时不产生采样行）
    """
    lines = [
        "[12:00:00] [ServerMain/INFO]: [bootstrap] Loading Paper 26.3-231-main",
        "[12:00:01] [Server thread/INFO]: [MuCreate] Enabling MuCreate v1.0.0",
    ]
    if extra_lines:
        lines += [
            "[12:00:05] [Server thread/INFO]: [MuCreate] [place] placed shaft at 10,64,10",
            "[12:00:05] [Server thread/INFO]: [MuCreate] [place] placed shaft at 11,64,10",
            "[12:00:06] [Server thread/INFO]: [MuCreate] [crank] hand crank registered",
            "[12:00:06] [Server thread/INFO]: [MuCreate] [phase] phase latch -> IDLE",
            "[12:00:07] [Server thread/WARN]: [MuCreate] rotation modifier hot path rebuilt",
        ]

    if start_fail:
        lines.append(
            "[12:00:08] [Server thread/INFO]: [MuCreate] [probe] 生成失败（那两格可能被占用），"
            "请换个空地再试"
        )
        return "\n".join(lines) + "\n"

    if lifecycle:
        lines.append(
            "[12:00:08] [Server thread/INFO]: [MuCreate] [probe] 开始：world 100,64,100 与 "
            "102,64,100，轴 Z，rotation-mode=modifier"
        )

    angle_a = start_angle
    for i in range(steps):
        tick = i * 5
        if stall_from is not None and i >= stall_from:
            pass  # 角度保持不变
        elif jump_back_at is not None and i == jump_back_at:
            angle_a = 0.0  # 突然跳回 0°
        elif i > 0:
            angle_a = (angle_a + deg_per_step) % 360.0
        angle_b = (angle_a + offset_b) % 360.0
        # 与真实实现一致：expect = tick + 1，两根杆各一次 → calls ≈ 2 * expect，ratio ≈ 2.00
        calls = int(round(calls_per_tick * (tick + 1)))
        lines.append(_line(tick, angle_a, angle_b, calls, style=style))

    if lifecycle:
        lines.append("[12:00:18] [Server thread/INFO]: [MuCreate] [probe] 结束，已移除探针锚点")
    if extra_lines:
        lines.append("[12:00:20] [Server thread/ERROR]: [MuCreate] probe finished with 0 errors")
    return "\n".join(lines) + "\n"


def build_static_probe_log(
    *,
    steps: int = 41,
    angle: float = 45.0,
    calls_per_tick: float = 2.0,
    offset_b: float = 0.0,
    style: str = "probe",
) -> str:
    """探针的真实语义：两根杆无动力源 → 角度恒定不变，delta 恒为 0。"""
    return build_log(
        steps=steps,
        deg_per_step=0.0,
        calls_per_tick=calls_per_tick,
        offset_b=offset_b,
        start_angle=angle,
        style=style,
    )


def write(tmp_path: Path, name: str, text: str) -> Path:
    path = tmp_path / name
    path.write_text(text, encoding="utf-8")
    return path


def _checks_for(path: Path, **kwargs) -> dict[str, crl.Check]:
    """跑一遍解析 + 三项判断，返回 {判断项: 结果}。kwargs 传给 check_delta_stability。"""
    lines = crl.read_log_lines(path)
    records = crl.parse_probe_records(lines)
    mapping, _ = crl.resolve_fields(records)
    samples, _ = crl.build_samples(records, mapping)
    checks = [
        crl.check_calls_linear(samples),
        crl.check_angle_sync(samples),
        crl.check_delta_stability(samples, **kwargs),
    ]
    return {c.key: c for c in checks}


# --------------------------------------------------------------- 解析测试 ---

@pytest.mark.parametrize("style", ["probe", "a", "b", "c"])
def test_parse_loose_key_value_forms(style):
    """四种键名/分隔符风格（含真实探针格式）都能解析出同样的数值。"""
    text = build_log(steps=6, style=style)
    records = crl.parse_probe_records(text.splitlines())
    assert len(records) == 6

    mapping, _seen = crl.resolve_fields(records)
    samples, _notes = crl.build_samples(records, mapping)
    assert [s.tick for s in samples] == [0, 5, 10, 15, 20, 25]
    assert samples[0].angle_a == pytest.approx(0.0)
    assert samples[1].angle_a == pytest.approx(20.0)
    assert samples[1].angle_b == pytest.approx(20.2, abs=0.01)
    assert samples[-1].calls == pytest.approx(52.0)   # 2 次/tick × (25+1)


def test_probe_extra_fields_do_not_break_parsing():
    """真实格式里的 mode / boneA / callsA / expect / ratio / delta 不影响取值。"""
    text = build_log(steps=6, style="probe")
    records = crl.parse_probe_records(text.splitlines())
    mapping, seen = crl.resolve_fields(records)
    # calls 必须选到合计字段，而不是 callsA / callsB
    assert mapping["calls"] == "calls"
    assert "callsa" in seen and "callsb" in seen

    samples, _ = crl.build_samples(records, mapping)
    assert samples[1].calls == pytest.approx(12.0)          # 2 次/tick × (5+1)
    # boneA=0.0/0.0/0.0 里的斜杠不会污染数值解析
    assert records[1].values["bonea"] == pytest.approx(0.0)
    assert records[1].raw_fields["bonea"] == "0.0/0.0/0.0"
    assert records[1].raw_fields["mode"] == "modifier"


def test_probe_details_are_collected():
    """探针生命周期行、mode、ratio、bone 可读性都能统计出来。"""
    text = build_log(style="probe")
    lines = text.splitlines()
    records = crl.parse_probe_records(lines)
    details = crl.collect_probe_details(lines, records)
    assert details.start_lines == 1
    assert details.end_lines == 1
    assert details.fail_lines == []
    assert details.modes == {"modifier": 41}
    assert details.bone_numeric == 82           # 41 行 × boneA/boneB
    assert details.bone_tokens == {}
    assert details.ratio_min == pytest.approx(2.0, abs=0.01)
    assert details.ratio_max == pytest.approx(2.0, abs=0.01)
    assert details.expect_worst_dev == pytest.approx(0.0)


def test_probe_bone_tokens_are_tracked():
    """boneA=no-tracker 这类非数值取值会被单独统计，不算解析失败。"""
    lines = [
        "[12:00:00] [Server thread/INFO]: [probe] tick=0 angleA=1.00 angleB=1.00 "
        "calls=2 mode=modifier boneA=no-tracker boneB=no-bone",
        "[12:00:00] [Server thread/INFO]: [probe] tick=5 angleA=1.00 angleB=1.00 "
        "calls=4 mode=modifier boneA=no-tracker boneB=no-bone",
    ]
    records = crl.parse_probe_records(lines)
    details = crl.collect_probe_details(lines, records)
    assert details.bone_numeric == 0
    assert details.bone_tokens["no-tracker"] == 2
    assert details.bone_tokens["no-bone"] == 2


def test_probe_lifecycle_lines_are_skipped():
    """开始 / 结束 行没有 key=value，解析时跳过但会被计数。"""
    text = build_log(steps=5, style="probe")
    assert "开始：" in text and "结束，" in text
    records = crl.parse_probe_records(text.splitlines())
    assert len(records) == 5            # 只有采样行，生命周期行不算
    details = crl.collect_probe_details(text.splitlines(), records)
    assert (details.start_lines, details.end_lines) == (1, 1)


def test_probe_start_failure_returns_exit_2(tmp_path, capsys):
    """探针生成失败（无任何采样行）时退出码 2，并指出原因。"""
    path = write(tmp_path, "fail.log", build_log(start_fail=True))
    assert crl.main(["--log", str(path)]) == 2
    err = capsys.readouterr().err
    assert "生成失败" in err
    assert "换个空地" in err


def test_map_override_is_respected():
    """--map 能把字段指到非默认键名上。"""
    text = (
        "[12:00:00] [Server thread/INFO]: [probe] tk=0 rot1=0.0 rot2=0.1 hits=0\n"
        "[12:00:00] [Server thread/INFO]: [probe] tk=5 rot1=20.0 rot2=20.1 hits=10\n"
        "[12:00:00] [Server thread/INFO]: [probe] tk=10 rot1=40.0 rot2=40.1 hits=20\n"
    )
    records = crl.parse_probe_records(text.splitlines())
    override = {"tick": "tk", "angleA": "rot1", "angleB": "rot2", "calls": "hits"}
    mapping, _seen = crl.resolve_fields(records, override)
    assert mapping["angleA"] == "rot1"
    samples, _ = crl.build_samples(records, mapping)
    assert samples[-1].calls == pytest.approx(20.0)


def test_unresolvable_fields_raise():
    """键名完全对不上时应当报错，而不是静默通过。"""
    text = "[probe] foo=1 bar=2\n"
    records = crl.parse_probe_records(text.splitlines())
    with pytest.raises(crl.ProbeParseError):
        crl.resolve_fields(records)


def test_no_probe_lines_returns_exit_2(tmp_path, capsys):
    """日志里没有 [probe] 行时退出码为 2。"""
    path = write(tmp_path, "empty.log", "[12:00:00] [Server thread/INFO]: nothing here\n")
    assert crl.main(["--log", str(path)]) == 2
    assert "[probe]" in capsys.readouterr().err


def test_missing_file_returns_exit_2(tmp_path):
    assert crl.main(["--log", str(tmp_path / "nope.log")]) == 2


# ----------------------------------------------------------- 角度工具测试 ---

def test_angle_gap_wraps_across_zero():
    assert crl.angle_gap(359.9, 0.1) == pytest.approx(0.2)
    assert crl.angle_gap(0.1, 359.9) == pytest.approx(0.2)
    assert crl.angle_gap(90.0, 90.5) == pytest.approx(0.5)
    assert crl.angle_gap(0.0, 180.0) == pytest.approx(180.0)


def test_wrap180_handles_wraparound():
    assert crl.wrap180(20.0) == pytest.approx(20.0)
    assert crl.wrap180(-20.0) == pytest.approx(-20.0)
    assert crl.wrap180(340.0) == pytest.approx(-20.0)   # 350 → 10 是正向 +20
    assert crl.wrap180(-340.0) == pytest.approx(20.0)


# ------------------------------------------------------- 三个样例日志测试 ---


def test_normal_log_passes(tmp_path, capsys):
    """正常日志：三项判断全通过，退出码 0。"""
    path = write(tmp_path, "normal.log", build_log())
    checks = _checks_for(path)
    assert checks["calls"].ok, checks["calls"].detail
    assert checks["sync"].ok, checks["sync"].detail
    assert checks["delta"].ok, checks["delta"].detail

    # 正常日志里角度会跨越 0°/360°，确认取模后仍判为同步
    lines = crl.read_log_lines(path)
    records = crl.parse_probe_records(lines)
    mapping, _ = crl.resolve_fields(records)
    samples, _ = crl.build_samples(records, mapping)
    assert samples[17].angle_a > samples[18].angle_a  # 确实发生了回绕
    assert crl.angle_gap(samples[17].angle_a, samples[18].angle_a) < 20.5

    assert crl.main(["--log", str(path)]) == 0
    out = capsys.readouterr().out
    assert "全部通过" in out
    assert "【通过】" in out


def test_unsynced_log_fails_sync_only(tmp_path, capsys):
    """不同步日志：仅 [2] 角度差判断失败，退出码 1。"""
    path = write(tmp_path, "unsync.log", build_log(offset_b=5.0, style="b"))
    checks = _checks_for(path)
    assert not checks["sync"].ok
    assert "5.0" in " ".join(checks["sync"].detail)
    assert checks["calls"].ok, checks["calls"].detail
    assert checks["delta"].ok, checks["delta"].detail

    assert crl.main(["--log", str(path)]) == 1
    out = capsys.readouterr().out
    assert "转动系统异常" in out


def test_stalled_log_fails_delta_only(tmp_path, capsys):
    """停转日志：仅 [3] 增量稳定性判断失败（角度卡住不动），退出码 1。"""
    path = write(tmp_path, "stall.log", build_log(stall_from=20))
    checks = _checks_for(path)
    assert not checks["delta"].ok
    assert "停转" in " ".join(checks["delta"].detail)
    assert checks["calls"].ok, checks["calls"].detail
    assert checks["sync"].ok, checks["sync"].detail

    assert crl.main(["--log", str(path)]) == 1
    out = capsys.readouterr().out
    assert "未通过" in out


def test_jump_back_log_fails_delta(tmp_path):
    """角度跳回 0° 的日志：增量稳定性判断应当失败。"""
    path = write(tmp_path, "jump.log", build_log(jump_back_at=10))
    checks = _checks_for(path)
    assert not checks["delta"].ok
    detail = " ".join(checks["delta"].detail)
    assert ("跳回" in detail) or ("翻转" in detail) or ("波动" in detail)


def test_static_probe_passes_without_require_rotation(tmp_path, capsys):
    """探针真实语义：两根杆无动力源 → 角度恒定 → 三项全通过（零增量不算停转）。"""
    path = write(tmp_path, "static.log", build_static_probe_log())
    checks = _checks_for(path)
    assert checks["calls"].ok, checks["calls"].detail
    assert checks["sync"].ok, checks["sync"].detail
    assert checks["delta"].ok, checks["delta"].detail
    assert "零增量" in " ".join(checks["delta"].detail)

    assert crl.main(["--log", str(path)]) == 0
    out = capsys.readouterr().out
    assert "全部通过" in out
    assert "--require-rotation" in out        # 提示怎么验真实转动


def test_static_probe_fails_with_require_rotation(tmp_path, capsys):
    """加 --require-rotation 后，恒定角度必须判失败（要求真的在转）。"""
    path = write(tmp_path, "static.log", build_static_probe_log())
    checks = _checks_for(path, require_rotation=True)
    assert not checks["delta"].ok
    assert "手摇曲柄" in " ".join(checks["delta"].detail)

    assert crl.main(["--log", str(path), "--require-rotation"]) == 1
    out = capsys.readouterr().out
    assert "转动系统异常" in out


def test_rotating_log_passes_with_require_rotation(tmp_path):
    """真实转动（手摇曲柄场景）+ --require-rotation 仍然通过。"""
    path = write(tmp_path, "crank.log", build_log())
    checks = _checks_for(path, require_rotation=True)
    assert checks["delta"].ok, checks["delta"].detail
    assert crl.main(["--log", str(path), "--require-rotation"]) == 0


def test_calls_too_slow_fails_check1(tmp_path):
    """修饰器调用频率不足：判断 [1] 失败。"""
    path = write(tmp_path, "slow.log", build_log(calls_per_tick=0.2))
    checks = _checks_for(path)
    assert not checks["calls"].ok
    assert checks["sync"].ok
    assert checks["delta"].ok


def test_counter_regression_fails_check1(tmp_path):
    """累计调用次数回退：判断 [1] 失败。"""
    text = build_log()
    lines = text.splitlines()
    # 把中段的 calls 调回一个更小的值，模拟计数被重置（tick=100 时正常应为 calls=200）
    for i, line in enumerate(lines):
        if "[probe] tick=100 " in line:
            assert "calls=202" in line
            lines[i] = line.replace("calls=202", "calls=40")
    path = write(tmp_path, "regress.log", "\n".join(lines) + "\n")
    checks = _checks_for(path)
    assert not checks["calls"].ok
    assert "回退" in " ".join(checks["calls"].detail)


# ------------------------------------------------------------- 报告与统计 ---

def test_tag_and_warning_counts(tmp_path, capsys):
    """[place]/[crank]/[phase] 与 WARN/ERROR 行统计正确。"""
    path = write(tmp_path, "normal.log", build_log())
    lines = crl.read_log_lines(path)
    assert crl.count_tag_lines(lines) == {"place": 2, "crank": 1, "phase": 1}

    warn_count, warn_lines = crl.collect_warnings(lines)
    # WARN + ERROR 各一条，都提到 MuCreate
    assert warn_count == 2
    assert all("MuCreate" in line for line in warn_lines)

    crl.main(["--log", str(path)])
    out = capsys.readouterr().out
    assert "place] 行数：2" in out
    assert "crank] 行数：1" in out
    assert "phase] 行数：1" in out
    assert "WARN/ERROR 行数：2" in out


def test_show_samples_output(tmp_path, capsys):
    """--show-samples 会打印采样表。"""
    path = write(tmp_path, "normal.log", build_log())
    crl.main(["--log", str(path), "--show-samples", "5"])
    out = capsys.readouterr().out
    assert "angleA" in out and "calls" in out
    assert "仅显示前 5 个" in out


# ------------------------------------------------------- 命令行端到端测试 ---

def test_cli_subprocess_exit_codes(tmp_path):
    """以子进程方式运行脚本，验证真实退出码。"""
    cases = [
        ("normal.log", build_log(), 0),
        ("unsync.log", build_log(offset_b=5.0), 1),
        ("stall.log", build_log(stall_from=20), 1),
    ]
    for name, text, expected in cases:
        path = write(tmp_path, name, text)
        proc = subprocess.run(
            [sys.executable, str(SCRIPT), "--log", str(path)],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        assert proc.returncode == expected, f"{name}: {proc.stdout}\n{proc.stderr}"
        assert "MuCreate 转动系统自检报告" in proc.stdout


def test_cli_map_argument(tmp_path):
    """命令行 --map 走通端到端。"""
    text = "\n".join(
        f"[12:00:00] [Server thread/INFO]: [probe] tk={i * 5} rot1={i * 20.0:.3f} "
        f"rot2={i * 20.0 + 0.2:.3f} hits={i * 10}"
        for i in range(41)
    ) + "\n"
    path = write(tmp_path, "mapped.log", text)
    proc = subprocess.run(
        [
            sys.executable, str(SCRIPT), "--log", str(path),
            "--map", "tick=tk,angleA=rot1,angleB=rot2,calls=hits",
        ],
        capture_output=True, text=True, encoding="utf-8", errors="replace",
    )
    assert proc.returncode == 0, proc.stdout + proc.stderr


def test_gzip_log_supported(tmp_path):
    """支持 .log.gz 输入。"""
    import gzip

    path = tmp_path / "normal.log.gz"
    with gzip.open(path, "wt", encoding="utf-8") as fh:
        fh.write(build_log())
    assert crl.main(["--log", str(path)]) == 0
